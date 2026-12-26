package com.imaging.capability.data

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import com.imaging.capability.service.RawJxlProcessService
import io.rawjxl.RawJxl
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Shared in-memory + persisted task queue shared between Activity and Foreground Service.
 * Survives Activity finish / back-press / task-card removal because the service reads and writes this repository directly.
 */
class JobRepository(private val context: Context) {
    private val lock = Any()
    private val _tasks = MutableStateFlow<List<TaskItem>>(emptyList())
    val tasks: StateFlow<List<TaskItem>> = _tasks.asStateFlow()

    private val _inputs = MutableStateFlow<List<InputItem>>(emptyList())
    val inputs: StateFlow<List<InputItem>> = _inputs.asStateFlow()

    private val _config = MutableStateFlow(ProcessConfig.DEFAULT)
    val config: StateFlow<ProcessConfig> = _config.asStateFlow()

    @Volatile
    var cancelRequested: Boolean = false
        private set

    private val prefs = context.getSharedPreferences("rawjxl_studio_prefs", Context.MODE_PRIVATE)
    private val outputDir: File
        get() {
            val ext = context.getExternalFilesDir("RawJxl") ?: File(context.filesDir, "output")
            if (!ext.exists()) ext.mkdirs()
            return ext
        }

    init {
        restorePersistedState()
    }

    fun outputDirectory(): File = outputDir

    fun thumbDirectory(): File {
        val d = File(context.filesDir, "thumbs")
        if (!d.exists()) d.mkdirs()
        return d
    }

    fun setConfig(newConfig: ProcessConfig) {
        _config.value = newConfig
        prefs.edit()
            .putString("process_config", configToJson(newConfig).toString())
            .putInt("config_schema_ver", CONFIG_SCHEMA_VERSION)
            .apply()
    }

    fun updateConfig(transform: (ProcessConfig) -> ProcessConfig) = setConfig(transform(_config.value))

    /**
     * Build InputItem from content Uri, taking persistable permission where offered and probing metadata lazily.
     */
    fun buildInputFromUri(uri: Uri, fallbackName: String? = null): InputItem {
        try {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
            )
        } catch (_: Exception) { /* Photo Picker or SAF without persistable flags still works for current session */ }

        var name = fallbackName ?: uri.lastPathSegment?.substringAfterLast('/') ?: "input.dng"
        var size = -1L
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        } catch (_: Exception) { }

        if (size <= 0L) {
            try {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length > 0) size = afd.length
                }
            } catch (_: Exception) { }
        }
        return InputItem(uri.toString(), cleanDisplayName(name), if (size > 0) size else 0L)
    }

    private fun cleanDisplayName(raw: String): String {
        val n = raw.substringAfterLast('/')
        return if (n.isBlank()) "input.dng" else n
    }

    fun addInputs(items: List<InputItem>) {
        synchronized(lock) {
            val existingUris = _inputs.value.map { it.uriString }.toHashSet().toMutableSet()
            val merged = _inputs.value.toMutableList()
            for (it in items) {
                if (it.uriString !in existingUris) {
                    existingUris.add(it.uriString)
                    merged.add(it)

                }
            }
            val added = merged.drop(_inputs.value.size)
            _inputs.value = merged
            added.forEach(::probeInputAsync)
            persistInputs()
        }
    }

    private val metadataWorkers = java.util.concurrent.Executors.newFixedThreadPool(2)

    private fun probeInputAsync(input: InputItem) {
        metadataWorkers.execute {
            // An immediate start moves the photo out of inputs before this worker runs.
            if (_inputs.value.none { it.uriString == input.uriString } &&
                _tasks.value.none { it.input.uriString == input.uriString && it.thumbCachePath == null }) return@execute
            try {
                val uri = Uri.parse(input.uriString)
                val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return@execute
                var thumbPath: String? = null
                var hasPriv: Boolean? = null
                var hasHdr: Boolean? = null
                val rawFd = pfd.detachFd()
                try {
                    val info = RawJxl.inspectFd(rawFd)
                    hasPriv = info.hasPrivateData
                    val ifd0Tags = try { RawJxl.collectTagsFd(rawFd).ifd0 } catch (_: Throwable) { null }
                    val previews = try { RawJxl.extractPreviewsFd(rawFd) } catch (_: Throwable) { emptyArray<RawJxl.OwnedPreview>() }
                    val pv = previews.firstOrNull { it.sourceKind == 0 } ?: previews.firstOrNull()
                    val jpeg = when (pv?.compression) {
                        7 -> pv.bytes
                        52546 -> io.rawjxl.RawJxlJt.restoreJpegFromJxl(pv.bytes, 2)
                        else -> null
                    }
                    if (jpeg != null && jpeg.isNotEmpty()) {
                        val orient = com.imaging.capability.engine.DngPipeline.resolvePreviewOrientation(ifd0Tags, jpeg)
                        val maxDec = jpeg.size
                        val opts = BitmapFactory.Options().apply {
                            inJustDecodeBounds = false
                            inSampleSize = 8
                            inPreferredConfig = Bitmap.Config.ARGB_8888
                        }
                        val bmp = try { BitmapFactory.decodeByteArray(jpeg, 0, maxDec, opts) } catch (_: Throwable) { null }
                        if (bmp != null) {
                            val upright = com.imaging.capability.engine.DngPipeline.applyExifOrientation(bmp, orient)
                            val tf = File(thumbDirectory(), "in_v2_" + input.uriString.hashCode().toString() + "_" + upright.width + ".jpg")
                            try {
                                java.io.FileOutputStream(tf).use { upright.compress(Bitmap.CompressFormat.JPEG, 88, it) }
                                thumbPath = tf.absolutePath
                            } catch (_: Exception) { }
                            if (upright !== bmp) upright.recycle()
                            bmp.recycle()
                        }
                        hasHdr = try {
                            val scan = com.imaging.capability.engine.UltraHdrJpeg.parseJpeg(jpeg)
                            val xmp = com.imaging.capability.engine.UltraHdrJpeg.extractXmp(jpeg, scan)
                            (xmp != null && String(xmp, Charsets.UTF_8).contains("hdrgm")) ||
                                com.imaging.capability.engine.UltraHdrJpeg.findGainMapOffsetViaMpf(jpeg, scan) != null
                        } catch (_: Throwable) { false }
                    }
                } finally {
                    try { RawJxl.closeFd(rawFd) } catch (_: Throwable) {}
                    try { pfd.close() } catch (_: Throwable) {}
                }
                val finalThumb = thumbPath
                val finalPriv = hasPriv
                val finalHdr = hasHdr
                synchronized(lock) {
                    _inputs.value = _inputs.value.map {
                        if (it.uriString == input.uriString) {
                            it.copy(
                                hasPrivateData = finalPriv,
                                hasUltraHdr = finalHdr,
                                thumbCachePath = finalThumb ?: it.thumbCachePath,
                            )
                        } else it
                    }
                    if (finalThumb != null) {
                        _tasks.value = _tasks.value.map { task ->
                            if (task.input.uriString == input.uriString && task.input.addedAt == input.addedAt &&
                                task.thumbCachePath == null) task.copy(thumbCachePath = finalThumb) else task
                        }
                    }
                    persistInputs()
                }
            } catch (_: Throwable) { }
        }
    }

    fun removeInput(uriString: String) {
        synchronized(lock) {
            _inputs.value = _inputs.value.filterNot { it.uriString == uriString }
            persistInputs()
        }
    }

    fun clearInputs() {
        synchronized(lock) {
            _inputs.value = emptyList()
            persistInputs()
        }
    }

    fun enqueueNewBatch(items: List<InputItem>, config: ProcessConfig): List<TaskItem> {
        val created = items.map {
            TaskItem(id = UUID.randomUUID().toString(), input = it, config = config, thumbCachePath = it.thumbCachePath)
        }
        synchronized(lock) {
            cancelRequested = false
            _tasks.value = created + _tasks.value
        }
        persistHistory()
        startProcessingService()
        return created
    }

    fun requestCancel() {
        cancelRequested = true
    }

    fun clearCancelFlag() {
        cancelRequested = false
    }

    fun updateTask(id: String, transform: (TaskItem) -> TaskItem) {
        synchronized(lock) {
            _tasks.value = _tasks.value.map { if (it.id == id) transform(it) else it }
        }
    }

    fun getTask(id: String): TaskItem? = synchronized(lock) { _tasks.value.firstOrNull { it.id == id } }

    fun clearTerminalTasks() {
        synchronized(lock) {
            _tasks.value = _tasks.value.filterNot { it.isTerminal }
            persistHistory()
        }
    }

    fun deleteTask(task: TaskItem) {
        synchronized(lock) {
            if (task.isTerminal) {
                _tasks.value = _tasks.value.filterNot { it.id == task.id }
                com.imaging.capability.engine.OutputStorage.delete(context, task.outputPath, task.outputUri)
                persistHistory()
            }
        }
    }

    private fun startProcessingService() {
        val intent = Intent(context, RawJxlProcessService::class.java).setAction(RawJxlProcessService.ACTION_START)
        try {
            context.startForegroundService(intent)
        } catch (_: Throwable) {
            context.startService(intent)
        }
    }

    /** Persist lightweight task summaries + queue state so activity recreation or process relaunch shows accurate state. */
    fun persistHistory() {
        try {
            val arr = JSONArray()
            val snapshot = _tasks.value.take(120)
            for (t in snapshot) {
                arr.put(taskToJson(t))
            }
            val allJson = JSONArray()
            for (t in _tasks.value) allJson.put(t.id)
            prefs.edit().putString("tasks_json", arr.toString()).apply()
        } catch (_: Exception) { }
    }

    private fun persistInputs() {
        try {
            val arr = JSONArray()
            for (it in _inputs.value) {
                arr.put(JSONObject().apply {
                    put("u", it.uriString)
                    put("n", it.displayName)
                    put("s", it.sizeBytes)
                    put("a", it.addedAt)
                    it.hasPrivateData?.let { v -> put("hp", v) }
                    it.hasUltraHdr?.let { v -> put("hh", v) }
                    it.thumbCachePath?.let { v -> put("th", v) }
                })
            }
            prefs.edit().putString("inputs_json", arr.toString()).apply()
        } catch (_: Exception) { }
    }

    private fun restorePersistedState() {
        try {
            val cfgStr = prefs.getString("process_config", null)
            val storedSchema = prefs.getInt("config_schema_ver", 1)
            if (cfgStr != null) {
                val o = JSONObject(cfgStr)
                val loaded = ProcessConfig(
                    enableRestore = o.optBoolean("restore", false),
                    restoreMode = RestoreMode.fromName(o.optString("restoreMode")),
                    previewMode = migratePersistedPreviewMode(
                        o.optString("pm", PreviewMode.KEEP_ORIGINAL.name),
                        storedSchema,
                    ),
                    encodeGainMapToJxl = o.optBoolean("gmjxl", true),
                    keepPrivateData = o.optBoolean("kpriv", true),
                    effort = o.optInt("effort", 1).coerceIn(1, 2),
                    useRifCif2 = o.optBoolean("rif2", true),
                    enableLiveActivity = o.optBoolean("la", true),
                    skipIfMissingPayload = o.optBoolean("skipp", false),
                )
                _config.value = loaded
                if (storedSchema < CONFIG_SCHEMA_VERSION) {
                    prefs.edit()
                        .putString("process_config", configToJson(loaded).toString())
                        .putInt("config_schema_ver", CONFIG_SCHEMA_VERSION)
                        .apply()
                }
            } else if (storedSchema < CONFIG_SCHEMA_VERSION) {
                prefs.edit().putInt("config_schema_ver", CONFIG_SCHEMA_VERSION).apply()
            }
            val inStr = prefs.getString("inputs_json", null)
            if (inStr != null) {
                val a = JSONArray(inStr)
                val list = arrayListOf<InputItem>()
                for (i in 0 until a.length()) {
                    val o = a.getJSONObject(i)
                    list.add(InputItem(
                        o.getString("u"), o.getString("n"), o.getLong("s"), o.optLong("a"),
                        if (o.has("hp")) o.getBoolean("hp") else null,
                        if (o.has("hh")) o.getBoolean("hh") else null,
                        if (o.has("th")) o.getString("th") else null,
                    ))
                }
                _inputs.value = list
            }
            val tStr = prefs.getString("tasks_json", null)
            if (tStr != null) {
                val a = JSONArray(tStr)
                val list = arrayListOf<TaskItem>()
                for (i in 0 until a.length()) {
                    list.add(jsonToTask(a.getJSONObject(i)))
                }
                // Tasks that were RUNNING when process died cannot be assumed alive; mark as FAILED (interrupted)
                _tasks.value = list.map {
                    if (it.status == TaskItem.Status.RUNNING || it.status == TaskItem.Status.QUEUED) {
                        it.copy(status = TaskItem.Status.FAILED, error = "上次处理中断，请重试", phase = "已中断")
                    } else it
                }
            }
        } catch (_: Exception) { }
    }

    private fun configToJson(c: ProcessConfig) = JSONObject().apply {
        put("restore", c.enableRestore)
        c.restoreMode?.let { put("restoreMode", it.name) }
        put("pm", c.previewMode.name)
        put("gmjxl", c.encodeGainMapToJxl)
        put("kpriv", c.keepPrivateData)
        put("effort", c.effort)
        put("rif2", c.useRifCif2)
        put("la", c.enableLiveActivity)
        put("skipp", c.skipIfMissingPayload)
    }

    private fun taskToJson(t: TaskItem) = JSONObject().apply {
        put("id", t.id)
        put("u", t.input.uriString)
        put("n", t.input.displayName)
        put("s", t.input.sizeBytes)
        put("cfg", configToJson(t.config))
        // Only persist terminal tasks as DONE/FAILED/CANCELLED; non-terminal become FAILED on relaunch
        val st = if (t.status == TaskItem.Status.QUEUED || t.status == TaskItem.Status.RUNNING) "FAILED" else t.status.name
        put("st", st)
        put("ph", if (t.status == TaskItem.Status.RUNNING || t.status == TaskItem.Status.QUEUED) "已中断" else t.phase)
        put("pc", t.overallPercent)
        put("ob", t.outputBytes)
        put("op", t.outputPath ?: JSONObject.NULL)
        put("ou", t.outputUri ?: JSONObject.NULL)
        put("rd", t.restoreDone)
        put("rs", t.restoreSha256 ?: JSONObject.NULL)
        put("pm", t.previewModeUsed ?: JSONObject.NULL)
        put("hs", t.hdrSummary)
        put("dr", t.detailReport.take(4000))
        put("tc", t.thumbCachePath ?: JSONObject.NULL)
        put("er", if (t.status == TaskItem.Status.QUEUED || t.status == TaskItem.Status.RUNNING) "上次处理被中断" else (t.error ?: JSONObject.NULL))
        put("ca", t.createdAt)
        put("fi", t.finishedAt ?: JSONObject.NULL)
    }

    private fun jsonToTask(o: JSONObject): TaskItem {
        val co = o.getJSONObject("cfg")
        val cfg = ProcessConfig(
            enableRestore = co.optBoolean("restore", false),
            restoreMode = RestoreMode.fromName(co.optString("restoreMode")),
            previewMode = PreviewMode.fromNameOrDefault(co.optString("pm", PreviewMode.KEEP_ORIGINAL.name)),
            encodeGainMapToJxl = co.optBoolean("gmjxl", true),
            keepPrivateData = co.optBoolean("kpriv", true),
            effort = co.optInt("effort", 1).coerceIn(1, 2),
            useRifCif2 = co.optBoolean("rif2", true),
            enableLiveActivity = co.optBoolean("la", true),
            skipIfMissingPayload = co.optBoolean("skipp", false),
        )
        val input = InputItem(o.getString("u"), o.getString("n"), o.getLong("s"))
        val st = try { TaskItem.Status.valueOf(o.getString("st")) } catch (_: Exception) { TaskItem.Status.FAILED }
        return TaskItem(
            id = o.getString("id"),
            input = input,
            config = cfg,
            status = st,
            phase = o.optString("ph", ""),
            overallPercent = o.optInt("pc", 100),
            error = if (o.isNull("er")) null else o.optString("er"),
            outputPath = if (o.isNull("op")) null else o.optString("op"),
            outputUri = if (o.isNull("ou")) null else o.optString("ou"),
            outputBytes = o.optLong("ob", 0),
            restoreDone = o.optBoolean("rd", false),
            restoreSha256 = if (o.isNull("rs")) null else o.optString("rs"),
            previewModeUsed = if (o.isNull("pm")) null else o.optString("pm"),
            hdrSummary = o.optString("hs", ""),
            detailReport = o.optString("dr", ""),
            thumbCachePath = if (o.isNull("tc")) null else o.optString("tc"),
            createdAt = o.optLong("ca", System.currentTimeMillis()),
            finishedAt = if (o.isNull("fi")) null else o.optLong("fi", 0),
        )
    }

    companion object {
        internal const val CONFIG_SCHEMA_VERSION = 2

        internal fun migratePersistedPreviewMode(storedModeName: String?, storedSchemaVersion: Int): PreviewMode {
            val parsed = PreviewMode.fromNameOrDefault(storedModeName)
            if (storedSchemaVersion < CONFIG_SCHEMA_VERSION && parsed == PreviewMode.JXL_LOSSLESS) {
                return PreviewMode.KEEP_ORIGINAL
            }
            return parsed
        }
    }
}

