package com.imaging.capability

import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.imaging.capability.data.InputItem
import com.imaging.capability.data.PreviewMode
import com.imaging.capability.data.ProcessConfig
import com.imaging.capability.data.TaskItem
import com.imaging.capability.engine.DngPipeline
import io.rawjxl.RawJxl
import io.rawjxl.RawJxlExt
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale

/**
 * Backend-only verification suite for the v3 / v7-fast compression backend integration.
 * Lives in androidTest so it never modifies frontend UI sources.
 * Optional instrumentation arg: -e rawPath <absolute path to a fresh camera RAW DNG readable by app uid>.
 */
@RunWith(AndroidJUnit4::class)
class BackendV3LiveRawTest {

    private val appContext
        get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    private fun outDir(): File = File(appContext.getExternalFilesDir(null), "v3_live").apply { mkdirs() }

    private fun sha256File(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(f).use { ins ->
            val buf = ByteArray(1 shl 20)
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sha256ShortsLE(pixels: ShortArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteBuffer.allocate(1 shl 20).order(ByteOrder.LITTLE_ENDIAN)
        var i = 0
        while (i < pixels.size) {
            buf.clear()
            val end = minOf(i + (1 shl 19), pixels.size)
            while (i < end) {
                buf.putShort(pixels[i])
                i++
            }
            md.update(buf.array(), 0, buf.position())
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    @Test(timeout = 120_000)
    fun backendV3SmokeCoreAndPreview() {
        val ver = RawJxl.version()
        assertTrue("Expected v7-fast core, got $ver", ver.contains("v7-fast"))
        val bmp = Bitmap.createBitmap(333, 217, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(333 * 217) { i ->
            val x = i % 333; val y = i / 333
            val r = (x * 3 + y * 7) and 255
            val g = (x * 5 - y * 2) and 255
            val b = (x xor y) and 255
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        bmp.setPixels(pixels, 0, 333, 0, 0, 333, 217)
        val e1 = RawJxlExt.encodeBitmapJxl(bmp, 3, 1, 1, 0, -1, 1, false)
        val e2 = RawJxlExt.encodeBitmapJxl(bmp, 3, 2, 1, 0, -1, 1, false)
        assertTrue(e1.size > 20 && (e1[0].toInt() and 0xFF) == 0xFF && (e1[1].toInt() and 0xFF) == 0x0A)
        assertTrue(e2.size > 20 && (e2[0].toInt() and 0xFF) == 0xFF && (e2[1].toInt() and 0xFF) == 0x0A)
        val d = outDir()
        File(d, "preview_e1.jxl").writeBytes(e1)
        File(d, "preview_e2.jxl").writeBytes(e2)
        File(d, "preview_ref.ppm").writeBytes(buildRgbPpm(bmp))
        bmp.recycle()
        println("BackendV3 smoke OK: version=$ver, preview333x217 e1=${e1.size} B, e2=${e2.size} B")
    }

    @Test(timeout = 600_000)
    fun liveRawEndToEndAndVerify() {
        val rawPath = InstrumentationRegistry.getArguments().getString("rawPath")
        Assume.assumeTrue("rawPath arg not provided; skipping live RAW benchmark", !rawPath.isNullOrBlank())
        val inputFile = File(rawPath!!)
        assertTrue("rawPath does not exist: ${inputFile.absolutePath}", inputFile.exists())
        assertTrue("rawPath cannot be read by app uid: ${inputFile.absolutePath}", inputFile.canRead())

        val d = outDir()
        val inPfd = ParcelFileDescriptor.open(inputFile, ParcelFileDescriptor.MODE_READ_ONLY)
        val fd = inPfd.detachFd()
        val origSha: String
        val w: Int
        val h: Int
        try {
            val ri = RawJxl.readRawU16Fd(fd)
            w = ri.width; h = ri.height
            origSha = sha256ShortsLE(ri.pixels)
        } finally {
            RawJxl.closeFd(fd)
            inPfd.close()
        }
        val inputBytes = inputFile.length()
        val summary = JSONObject()
        summary.put("raw_version", RawJxl.version())
        summary.put("input_path", inputFile.absolutePath)
        summary.put("input_name", inputFile.name)
        summary.put("width", w)
        summary.put("height", h)
        summary.put("mp", String.format(Locale.US, "%.2f", w.toDouble() * h / 1e6))
        summary.put("input_bytes", inputBytes)
        summary.put("orig_bayer_sha256_le", origSha)
        val jobs = JSONArray()

        // Job 1: UI default effort=1 ("极速") with KEEP_ORIGINAL (Ultra HDR byte-preserving preview)
        runPipelineJob(
            label = "ui_e1_keep_orig_preview",
            config = ProcessConfig(
                enableRestore = false,
                previewMode = PreviewMode.KEEP_ORIGINAL,
                encodeGainMapToJxl = true,
                keepPrivateData = true,
                effort = 1,
                useRifCif2 = true,
                enableLiveActivity = false,
            ),
            inputFile = inputFile,
            inputBytes = inputBytes,
            jobs = jobs,
        )

        // Job 2: UI effort=2 ("更小") with App default JXL_LOSSLESS preview + HDR GainMap JPEG XL SubIFD
        runPipelineJob(
            label = "ui_e2_jxl_lossless_preview",
            config = ProcessConfig(
                enableRestore = false,
                previewMode = PreviewMode.JXL_LOSSLESS,
                encodeGainMapToJxl = true,
                keepPrivateData = true,
                effort = 2,
                useRifCif2 = true,
                enableLiveActivity = false,
            ),
            inputFile = inputFile,
            inputBytes = inputBytes,
            jobs = jobs,
        )

        // Job 3: Native one-shot oppoDenoiseDngFd (max internal effort=4, groupShift=2, S-grid RIF/CIF=2, preview kept)
        run {
            val nativeOut = File(d, "native_oppo_denoise_fd_e4.dng")
            if (nativeOut.exists()) nativeOut.delete()
            val inP = ParcelFileDescriptor.open(inputFile, ParcelFileDescriptor.MODE_READ_ONLY)
            val outP = ParcelFileDescriptor.open(nativeOut, ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE)
            val inFd = inP.detachFd()
            val outFd = outP.detachFd()
            val t0 = System.nanoTime()
            try {
                val opt = RawJxl.OppoDngOptions(
                    jxlEffort = 4,
                    jxlGroupShift = 2,
                    rowInterleave = 2,
                    colInterleave = 2,
                    keepPreviewsInDng = true,
                    externalPreviewFd = -1,
                    externalPreviewPath = null,
                    numThreads = 8,
                    cfaIdOverride = -1,
                )
                val info = RawJxl.oppoDenoiseDngFd(inFd, outFd, opt)
                val wallMs = (System.nanoTime() - t0) / 1e6
                assertTrue(nativeOut.exists() && nativeOut.length() > 0)
                val oInfo = RawJxl.inspectPath(nativeOut.absolutePath)
                assertEquals(52546, oInfo.compression)
                assertTrue(oInfo.hasNewRawDigest)

                // Pass-2 idempotency check on our own output
                val pass2Out = File(d, "pass2_tmp.dng")
                val in2P = ParcelFileDescriptor.open(nativeOut, ParcelFileDescriptor.MODE_READ_ONLY)
                val out2P = ParcelFileDescriptor.open(pass2Out, ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE)
                val in2Fd = in2P.detachFd()
                val out2Fd = out2P.detachFd()
                val tp0 = System.nanoTime()
                val info2 = try {
                    RawJxl.oppoDenoiseDngFd(in2Fd, out2Fd, opt)
                } finally {
                    RawJxl.closeFd(in2Fd)
                    in2P.close()
                    RawJxl.closeFd(out2Fd)
                    out2P.close()
                }
                val pass2Ms = (System.nanoTime() - tp0) / 1e6
                val sameBytes = pass2Out.length() == nativeOut.length() && sha256File(pass2Out) == sha256File(nativeOut)
                pass2Out.delete()
                RawJxl.closeFd(inFd)
                inP.close()
                RawJxl.closeFd(outFd)
                outP.close()

                val job = JSONObject()
                    .put("label", "native_oppoDenoiseDngFd_e4_gs2")
                    .put("wall_ms", wallMs)
                    .put("input_bytes", inputBytes)
                    .put("output_bytes", nativeOut.length())
                    .put("saved_pct", (1.0 - nativeOut.length().toDouble() / inputBytes.toDouble()) * 100.0)
                    .put("denoise_mode", info.denoise.mode)
                    .put("fallback_reason", info.denoise.fallbackReason)
                    .put("denoise_info_total_ms", info.denoise.stageMs.last())
                    .put("payload_size", info.denoise.payloadSize)
                    .put("timing_decode_ms", info.timingMs.getOrElse(0) { 0.0 })
                    .put("timing_write_ms", info.timingMs.getOrElse(1) { 0.0 })
                    .put("timing_e2e_ms", info.timingMs.getOrElse(2) { 0.0 })
                    .put("output_file", nativeOut.absolutePath)
                    .put("output_sha256", sha256File(nativeOut))
                    .put("pass2_already_had_payload", info2.alreadyHadPayload)
                    .put("pass2_byte_identical", sameBytes)
                    .put("pass2_ms", pass2Ms)
                assertTrue("Pass 2 must be idempotent byte-identical", info2.alreadyHadPayload && sameBytes)
                jobs.put(job)
            } catch (t: Throwable) {
                try { RawJxl.closeFd(inFd) } catch (_: Throwable) {}
                try { inP.close() } catch (_: Throwable) {}
                try { RawJxl.closeFd(outFd) } catch (_: Throwable) {}
                try { outP.close() } catch (_: Throwable) {}
                throw t
            }
        }

        summary.put("jobs", jobs)
        File(d, "summary.json").writeText(summary.toString(2))
        println("LIVE_SUMMARY_PATH=" + File(d, "summary.json").absolutePath)
        println(summary.toString(2))
    }

    private fun runPipelineJob(
        label: String,
        config: ProcessConfig,
        inputFile: File,
        inputBytes: Long,
        jobs: JSONArray,
    ) {
        val id = "live_${label}_${System.currentTimeMillis()}"
        val inputItem = InputItem(uriString = Uri.fromFile(inputFile).toString(), displayName = inputFile.name, sizeBytes = inputBytes)
        val task = TaskItem(id = id, input = inputItem, config = config)
        val t0 = System.nanoTime()
        val result = DngPipeline.processOne(appContext, task, DngPipeline.ProgressReporter { _, _, _, _ -> }) { false }
        val wallMs = (System.nanoTime() - t0) / 1e6
        assertEquals("$label failed: ${result.error}\n${result.detailReport}", TaskItem.Status.DONE, result.status)
        val outFile = File(result.outputPath!!)
        val info = RawJxl.inspectPath(outFile.absolutePath)
        assertEquals(52546, info.compression)
        assertTrue(info.hasNewRawDigest)

        // Copy a uniquely named snapshot into our v3_live dir so host can pull & verify with official djxl
        val snap = File(outDir(), "${label}_out.dng")
        if (snap.exists()) snap.delete()
        outFile.copyTo(snap, overwrite = true)
        // Also write report sidecar for inspection
        File(outDir(), "${label}_report.txt").writeText(result.detailReport, Charsets.UTF_8)

        jobs.put(
            JSONObject()
                .put("label", label)
                .put("wall_ms", wallMs)
                .put("input_bytes", inputBytes)
                .put("output_bytes", snap.length())
                .put("saved_pct", (1.0 - snap.length().toDouble() / inputBytes.toDouble()) * 100.0)
                .put("compression", info.compression)
                .put("has_new_raw_digest", info.hasNewRawDigest)
                .put("has_private_data", info.hasPrivateData)
                .put("rif", info.rowInterleave)
                .put("cif", info.colInterleave)
                .put("output_file", snap.absolutePath)
                .put("app_output_path", outFile.absolutePath)
                .put("detail_report", result.detailReport),
        )
    }

    private fun buildRgbPpm(bmp: Bitmap): ByteArray {
        val w = bmp.width; val h = bmp.height
        val header = "P6\n$w $h\n255\n".toByteArray(Charsets.US_ASCII)
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val out = ByteArray(header.size + w * h * 3)
        System.arraycopy(header, 0, out, 0, header.size)
        var p = header.size
        for (c in px) {
            out[p++] = ((c shr 16) and 0xFF).toByte()
            out[p++] = ((c shr 8) and 0xFF).toByte()
            out[p++] = (c and 0xFF).toByte()
        }
        return out
    }
}
