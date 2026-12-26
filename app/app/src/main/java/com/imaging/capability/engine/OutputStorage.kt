package com.imaging.capability.engine

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.InputStream

/**
 * Publishes converted DNG files into shared storage (`DCIM/Camera`) via MediaStore so they are
 * indexed by the system gallery and counted as photos rather than app-private data, while keeping
 * seamless read/share/export/delete compatibility with legacy app-private file paths.
 */
object OutputStorage {
    const val DCIM_CAMERA_RELATIVE_PATH = "DCIM/Camera"
    private const val DNG_MIME_TYPE = "image/x-adobe-dng"

    data class PublishedOutput(
        val outputPath: String,
        val outputUri: String?,
        val displayName: String,
        val savedInGallery: Boolean,
        val locationLabel: String,
    )

    /**
     * Atomically publishes [sourceFile] to `DCIM/Camera` via MediaStore (`IS_PENDING = 1 -> 0`).
     * Deletes no caller files; caller should remove temporary [sourceFile] after success.
     */
    fun publishDngToDcimCamera(
        context: Context,
        sourceFile: File,
        desiredDisplayName: String,
    ): PublishedOutput? {
        val resolver = context.contentResolver
        val safeName = if (desiredDisplayName.endsWith(".dng", ignoreCase = true)) {
            desiredDisplayName
        } else {
            "$desiredDisplayName.dng"
        }
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, safeName)
            put(MediaStore.Images.Media.MIME_TYPE, DNG_MIME_TYPE)
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/Camera")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        try {
            resolver.openOutputStream(uri, "w")?.use { out ->
                sourceFile.inputStream().use { input ->
                    input.copyTo(out, 512 * 1024)
                }
                out.flush()
            } ?: throw java.io.IOException("无法打开相册输出流")

            val doneValues = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }
            resolver.update(uri, doneValues, null, null)

            var actualName = safeName
            var actualDataPath: String? = null
            var actualRelPath = DCIM_CAMERA_RELATIVE_PATH
            runCatching {
                @Suppress("DEPRECATION")
                val proj = arrayOf(
                    MediaStore.Images.Media.DISPLAY_NAME,
                    MediaStore.Images.Media.DATA,
                    MediaStore.Images.Media.RELATIVE_PATH,
                )
                resolver.query(uri, proj, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val nameIdx = c.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
                        val dataIdx = c.getColumnIndex(MediaStore.Images.Media.DATA)
                        val relIdx = c.getColumnIndex(MediaStore.Images.Media.RELATIVE_PATH)
                        if (nameIdx >= 0 && !c.isNull(nameIdx)) actualName = c.getString(nameIdx)
                        if (dataIdx >= 0 && !c.isNull(dataIdx)) actualDataPath = c.getString(dataIdx)
                        if (relIdx >= 0 && !c.isNull(relIdx)) actualRelPath = c.getString(relIdx).trimEnd('/')
                    }
                }
            }
            val displayPath = actualDataPath?.takeIf { it.isNotBlank() }
                ?: "${Environment.getExternalStorageDirectory().absolutePath}/$actualRelPath/$actualName"
            return PublishedOutput(
                outputPath = displayPath,
                outputUri = uri.toString(),
                displayName = actualName,
                savedInGallery = true,
                locationLabel = "$actualRelPath/$actualName",
            )
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
    }

    /** Checks whether a completed task's output still exists (MediaStore URI or local File). */
    fun exists(context: Context, outputPath: String?, outputUri: String?): Boolean {
        if (!outputUri.isNullOrBlank()) {
            val uri = Uri.parse(outputUri)
            val ok = runCatching {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
            }.getOrDefault(false)
            if (ok) return true
        }
        if (!outputPath.isNullOrBlank()) {
            if (outputPath.startsWith("content://")) {
                return runCatching {
                    context.contentResolver.openAssetFileDescriptor(Uri.parse(outputPath), "r")?.use { true } ?: false
                }.getOrDefault(false)
            }
            return File(outputPath).isFile
        }
        return false
    }

    /** Opens an input stream for exporting or reading a completed output (supports MediaStore URI & File). */
    fun openInputStream(context: Context, outputPath: String?, outputUri: String?): InputStream? {
        if (!outputUri.isNullOrBlank()) {
            runCatching { context.contentResolver.openInputStream(Uri.parse(outputUri)) }.getOrNull()?.let { return it }
        }
        if (!outputPath.isNullOrBlank()) {
            if (outputPath.startsWith("content://")) {
                return runCatching { context.contentResolver.openInputStream(Uri.parse(outputPath)) }.getOrNull()
            }
            val f = File(outputPath)
            if (f.isFile) return f.inputStream()
        }
        return null
    }

    /** Returns a clean filename for SAF export dialogs. */
    fun displayName(outputPath: String?, fallbackName: String): String {
        val raw = outputPath?.takeIf { it.isNotBlank() && !it.startsWith("content://") }?.let { File(it).name }
        if (!raw.isNullOrBlank()) return raw
        val stem = fallbackName.substringBeforeLast('.', fallbackName).ifBlank { "RAW" }
        return "${stem}.dng"
    }

    /** Deletes an output file owned by this app (MediaStore row or legacy app-private file). */
    fun delete(context: Context, outputPath: String?, outputUri: String?) {
        if (!outputUri.isNullOrBlank()) {
            val deleted = runCatching { context.contentResolver.delete(Uri.parse(outputUri), null, null) }.getOrDefault(0)
            if (deleted > 0) return
        }
        if (!outputPath.isNullOrBlank()) {
            if (outputPath.startsWith("content://")) {
                runCatching { context.contentResolver.delete(Uri.parse(outputPath), null, null) }
            } else {
                runCatching { File(outputPath).delete() }
            }
        }
    }

    /** Formats a user-facing storage location string (e.g. `DCIM/Camera` vs app directory). */
    fun locationSummary(outputPath: String?, outputUri: String?): String {
        val p = outputPath.orEmpty()
        val dcimIdx = p.indexOf("DCIM/", ignoreCase = true)
        if (dcimIdx >= 0) {
            return p.substring(dcimIdx).substringBeforeLast('/', DCIM_CAMERA_RELATIVE_PATH)
        }
        if (!outputUri.isNullOrBlank() && outputUri.startsWith("content://media/")) {
            return DCIM_CAMERA_RELATIVE_PATH
        }
        return "应用目录"
    }
}
