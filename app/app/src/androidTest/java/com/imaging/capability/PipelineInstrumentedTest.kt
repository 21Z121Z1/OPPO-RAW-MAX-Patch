package com.imaging.capability

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.imaging.capability.data.InputItem
import com.imaging.capability.data.PreviewMode
import com.imaging.capability.data.ProcessConfig
import com.imaging.capability.data.TaskItem
import com.imaging.capability.engine.DngPipeline
import com.imaging.capability.engine.TiffSubIfdInjector
import com.imaging.capability.engine.UltraHdrJpeg
import io.rawjxl.RawJxl
import io.rawjxl.RawJxlException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(AndroidJUnit4::class)
class PipelineInstrumentedTest {

    private val appContext
        get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    private fun testInputsDir(): File {
        val internal = File(appContext.filesDir, "test_inputs")
        if (internal.isDirectory && (internal.listFiles()?.isNotEmpty() == true)) return internal
        return File(appContext.getExternalFilesDir(null), "test_inputs").apply { mkdirs() }
    }

    private fun testOutDir(): File =
        File(appContext.filesDir, "test_outputs").apply { mkdirs() }

    private fun findInput(prefix: String): File {
        val dir = testInputsDir()
        val exact = File(dir, prefix)
        if (exact.exists()) return exact
        val match = dir.listFiles()?.firstOrNull { it.name.startsWith(prefix.take(18)) }
        check(match != null) { "Missing test input in ${dir.absolutePath}: expected $prefix (found ${dir.listFiles()?.map { it.name }})" }
        return match
    }

    private fun writeRef(name: String, bytes: ByteArray) {
        FileOutputStream(File(testOutDir(), "ref_$name")).use { it.write(bytes) }
    }

    private fun readPrivateAndRaw(file: File): Triple<Int, ShortArray, ByteArray> {
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val fd = pfd.detachFd()
        try {
            val payload = RawJxl.readPrivateFd(fd)
            val img = RawJxl.readRawU16Fd(fd)
            return Triple(img.width, img.pixels, payload)
        } finally {
            RawJxl.closeFd(fd)
            pfd.close()
        }
    }

    @Test(timeout = 600_000)
    fun oppoRestorePositiveShaAndNegativeMinus6OnDevice() {
        val dng = findInput("IMG20261218224215_inverse.dng")
        val (w, clean, payload) = readPrivateAndRaw(dng)
        val h = clean.size / w
        assertEquals(8160, w)
        assertEquals(6120, h)
        assertTrue(payload.size > 10000)
        assertEquals("RawMaxCompact", String(payload.copyOfRange(0, 13), Charsets.US_ASCII).trim('\u0000'))

        val expectedSha = "b3c3496a6b092e8e9e8dfc7bd44eee9e678de4a933767b609d6ee0447a9963ca"

        // Positive: clean Bayer + matching 50740 -> original Bayer with exact orig_sha
        val pos = RawJxl.oppoRestore(clean, w, h, payload)
        assertEquals("orig_sha SHA-256 must match host C++ ground truth", expectedSha, pos.sha256Hex)
        assertEquals(w * h, pos.originalBayer.size)

        // Save digest summary (full SHA verified in C++; do NOT keep 100MB arrays around)
        val summary = JSONObject().apply {
            put("restore_sha256", pos.sha256Hex)
            put("expected_sha256", expectedSha)
            put("positive_ok", pos.sha256Hex == expectedSha)
        }

        // Negative: flip just ONE pixel in clean Bayer -> orig_sha MUST fail with code -6
        val tampered = clean.copyOf()
        tampered[1000] = (tampered[1000].toInt() xor 1).toShort()
        var caughtCode: Int? = null
        try {
            RawJxl.oppoRestore(tampered, w, h, payload)
        } catch (e: RawJxlException) {
            caughtCode = e.code
        }
        summary.put("negative_code", caughtCode ?: -999)
        File(testOutDir(), "restore_summary.json").writeText(summary.toString(2))

        assertEquals("Tampered Bayer must fail orig_sha verification with -6 (RAWJXL_ERR_DIGEST)", -6, caughtCode)
    }

    @Test(timeout = 900_000)
    fun pipelineKeepOriginalPreviewPreservesHdrContainerByteForByte() {
        val dng = findInput("IMG20261218224215.dng")
        assertFalse("Source IMG20261218224215.dng should be non-inverse original file", dng.name.contains("_inverse"))
        val inputItem = InputItem(uriString = Uri.fromFile(dng).toString(), displayName = dng.name, sizeBytes = dng.length())
        val cfg = ProcessConfig(
            enableRestore = false,
            previewMode = PreviewMode.KEEP_ORIGINAL,
            encodeGainMapToJxl = true,
            keepPrivateData = true,
            effort = 1,
            useRifCif2 = true,
            enableLiveActivity = false,
        )
        val task = TaskItem(id = "test_keep_${System.currentTimeMillis()}", input = inputItem, config = cfg)
        val result = DngPipeline.processOne(appContext, task, DngPipeline.ProgressReporter { _, _, _, _ -> }) { false }
        assertEquals("KEEP_ORIGINAL pipeline failed: ${result.error}", TaskItem.Status.DONE, result.status)
        assertTrue(File(result.outputPath!!).exists())

        // Compute original IFD0 strip SHA-256 on device to compare with host file SHA-256
        val origStripSha = computeOriginalIfd0StripSha(dng)
        File(testOutDir(), "keep_result.json").writeText(JSONObject().apply {
            put("output_path", result.outputPath)
            put("output_bytes", result.outputBytes)
            put("original_bytes", result.originalBytes)
            put("orig_strip_sha256", origStripSha)
            put("hdr_summary", result.hdrSummary)
            put("restore_done", result.restoreDone)
        }.toString(2))
        assertTrue(result.hdrSummary.contains("HDR"))
    }

    @Test(timeout = 900_000)
    fun pipelineJxlPreviewEncodesGainMapLosslessAndPassesThroughHdrMetadata() {
        val dng = findInput("IMG20261218224215.dng")
        val inputItem = InputItem(uriString = Uri.fromFile(dng).toString(), displayName = dng.name, sizeBytes = dng.length())
        val cfg = ProcessConfig(
            enableRestore = false,
            previewMode = PreviewMode.JXL_LOSSLESS,
            encodeGainMapToJxl = true,
            keepPrivateData = true,
            effort = 1,
            useRifCif2 = true,
            enableLiveActivity = false,
        )
        val task = TaskItem(id = "test_jxl_${System.currentTimeMillis()}", input = inputItem, config = cfg)
        val result = DngPipeline.processOne(appContext, task, DngPipeline.ProgressReporter { _, _, _, _ -> }) { false }
        assertEquals("JXL_LOSSLESS pipeline failed: ${result.error}", TaskItem.Status.DONE, result.status)
        val outFile = File(result.outputPath!!)

        // Independent verification inside test: locate SubIFD with NewSubFileType=33, check Photometric=52553, Compression=52546, ISO tag 52557
        val subs = TiffSubIfdInjector.readSubIfdOffsets(outFile)
        var gmIfd: Long? = null
        for (s in subs) {
            val sc = TiffSubIfdInjector.readIfdScalarLongs(outFile, s, setOf(254))
            if (sc[254]?.firstOrNull() == 33L) gmIfd = s
        }
        assertNotNull("GainMap SubIFD (NewSubFileType=33) must be linked from IFD0 SubIFDs", gmIfd)
        val gmScalars = TiffSubIfdInjector.readIfdScalarLongs(outFile, gmIfd!!, setOf(256, 257, 259, 262, 277))
        assertEquals(52553L, gmScalars[262]!![0])
        assertEquals(52546L, gmScalars[259]!![0])
        assertEquals(4080L, gmScalars[256]!![0])
        assertEquals(3060L, gmScalars[257]!![0])

        // Export exact BitmapFactory reference pixels for host djxl pixel-by-pixel comparison
        val origPfd = ParcelFileDescriptor.open(dng, ParcelFileDescriptor.MODE_READ_ONLY)
        val origFd = origPfd.detachFd()
        var refIsoSize = 0
        try {
            val previews = RawJxl.extractPreviewsFd(origFd)
            val pv = previews.first { it.sourceKind == 0 && it.compression == 7 }
            val sp = UltraHdrJpeg.splitStrip(pv.bytes)
            val iso = sp.isoPayload
            assertNotNull(iso)
            refIsoSize = iso!!.size

            val gmEntries = TiffSubIfdInjector.readEntriesOfIfd(outFile, gmIfd)
            val tag52557 = gmEntries[52557]?.second
            assertNotNull("tag 52557 GainMapMetadata_ISO_21496_1 must be written", tag52557)
            assertTrue("tag 52557 must equal original ISO 21496-1 bytes", iso.contentEquals(tag52557!!))

            // Primary reference RGB (from BitmapFactory ARGB_8888 decoded primary JPEG)
            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inPreferredColorSpace = android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB)
                inScaled = false
            }
            val pBmp = BitmapFactory.decodeByteArray(sp.primaryJpeg, 0, sp.primaryJpeg.size, opts)!!
            writeRef("primary_ref.ppm", buildRgbPpm(pBmp))
            pBmp.recycle()

            // GainMap reference Gray8 luma (since ISO is_multichannel=0)
            val gBmp = BitmapFactory.decodeByteArray(sp.gainMapJpeg!!, 0, sp.gainMapJpeg!!.size, opts)!!
            writeRef("gm_ref.pgm", buildGrayPgm(gBmp))
            gBmp.recycle()
        } finally {
            RawJxl.closeFd(origFd)
            origPfd.close()
        }

        // Also save source Bayer reference via core readRawU16Fd? Do it in small hash or write raw binary to filesDir for host compare.
        File(testOutDir(), "jxl_result.json").writeText(JSONObject().apply {
            put("output_path", outFile.absolutePath)
            put("output_bytes", outFile.length())
            put("original_bytes", result.originalBytes)
            put("gm_ifd_offset", gmIfd)
            put("gm_tile_offsets", gmScalarsGmTiles(outFile, gmIfd).first[0])
            put("gm_tile_byte_counts", gmScalarsGmTiles(outFile, gmIfd).second[0])
            put("iso_payload_bytes", refIsoSize)
            put("hdr_summary", result.hdrSummary)
            put("ratio_text", result.ratioText)
        }.toString(2))
    }

    @Test(timeout = 900_000)
    fun pipelineIntegratedRestoreOnRawMaxDngAndMissingPayloadRules() {
        // 1. Positive end-to-end restore integrated with JPEG XL (KEEP_ORIGINAL to save preview encoding time)
        val rawmax = findInput("IMG20261218224215_inverse.dng")
        val inItem = InputItem(uriString = Uri.fromFile(rawmax).toString(), displayName = rawmax.name, sizeBytes = rawmax.length())
        val cfg = ProcessConfig(
            enableRestore = true,
            previewMode = PreviewMode.KEEP_ORIGINAL,
            encodeGainMapToJxl = true,
            keepPrivateData = true,
            effort = 1,
            useRifCif2 = true,
            enableLiveActivity = false,
            skipIfMissingPayload = false,
        )
        val task = TaskItem(id = "test_restore_${System.currentTimeMillis()}", input = inItem, config = cfg)
        val result = DngPipeline.processOne(appContext, task, DngPipeline.ProgressReporter { _, _, _, _ -> }) { false }
        assertEquals("Integrated restore pipeline failed: ${result.error}", TaskItem.Status.DONE, result.status)
        assertTrue("restoreDone flag must be true", result.restoreDone)
        assertEquals("b3c3496a6b092e8e9e8dfc7bd44eee9e678de4a933767b609d6ee0447a9963ca", result.restoreSha256)

        val info = RawJxl.inspectPath(result.outputPath!!)
        assertEquals(52546, info.compression)
        assertTrue("NewRawImageDigest must be written for JPEG XL RAW", info.hasNewRawDigest)
        assertTrue("keepPrivateData=true keeps tag 50740", info.hasPrivateData)

        // 2. Missing 50740 with skipIfMissingPayload=false -> friendly failure (thrown RawJxlException -5)
        val noPriv = findInput("IMG20261218224215.dng")
        val cfgStrict = cfg.copy(enableRestore = true, skipIfMissingPayload = false)
        val task2 = TaskItem(
            id = "test_strict_${System.currentTimeMillis()}",
            input = InputItem(Uri.fromFile(noPriv).toString(), noPriv.name, noPriv.length()),
            config = cfgStrict,
        )
        var strictCode: Int? = null
        try {
            DngPipeline.processOne(appContext, task2, DngPipeline.ProgressReporter { _, _, _, _ -> }) { false }
            fail("Expected RawJxlException(-5) when 50740 missing and skipIfMissingPayload=false")
        } catch (e: RawJxlException) {
            strictCode = e.code
        }
        assertEquals(-5, strictCode)

        // 3. Missing 50740 with skipIfMissingPayload=true -> skips restore and still succeeds
        val cfgSkip = cfg.copy(enableRestore = true, skipIfMissingPayload = true, previewMode = PreviewMode.REMOVE)
        val task3 = TaskItem(
            id = "test_skip_${System.currentTimeMillis()}",
            input = InputItem(Uri.fromFile(noPriv).toString(), noPriv.name, noPriv.length()),
            config = cfgSkip,
        )
        val res3 = DngPipeline.processOne(appContext, task3, DngPipeline.ProgressReporter { _, _, _, _ -> }) { false }
        assertEquals("skipIfMissingPayload=true path failed: ${res3.error}", TaskItem.Status.DONE, res3.status)
        assertFalse(res3.restoreDone)
        assertTrue(res3.detailReport.contains("跳过还原原始噪点"))
        assertTrue("REMOVE mode promotes RAW to IFD0", RawJxl.inspectPath(res3.outputPath!!).rawIsIfd0)

        File(testOutDir(), "restore_pipeline_result.json").writeText(JSONObject().apply {
            put("restored_output_path", result.outputPath)
            put("restore_sha256", result.restoreSha256)
            put("restored_out_bytes", result.outputBytes)
            put("original_bytes", result.originalBytes)
            put("skip_case_output_path", res3.outputPath)
            put("skip_case_bytes", res3.outputBytes)
            put("strict_missing_payload_code", strictCode)
        }.toString(2))
    }

    @Test(timeout = 120_000)
    fun jxlEncoderExtensionEncodeSignaturesAndTinySizes() {
        val bmp = Bitmap.createBitmap(333, 217, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(333 * 217) { i ->
            val x = i % 333; val y = i / 333
            val r = (x * 3 + y * 7) and 255
            val g = (x * 5 - y * 2) and 255
            val b = (x xor y) and 255
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        bmp.setPixels(pixels, 0, 333, 0, 0, 333, 217)
        val rgbJxl = io.rawjxl.RawJxlExt.encodeBitmapJxl(bmp, 3, 1, 1, 0, -1, 1, false)
        assertTrue(rgbJxl.size > 10 && rgbJxl[0].toInt() and 0xFF == 0xFF && rgbJxl[1].toInt() and 0xFF == 0x0A)
        writeRef("ext_rgb_333x217.jxl", rgbJxl)
        writeRef("ext_rgb_ref.ppm", buildRgbPpm(bmp))
        bmp.recycle()
    }


    @Test(timeout = 300_000)
    fun previewBitmapDecodeDeterminismAndDngCodestreamMatch() {
        val dng = findInput("IMG20261218224215.dng")
        val origPfd = ParcelFileDescriptor.open(dng, ParcelFileDescriptor.MODE_READ_ONLY)
        val origFd = origPfd.detachFd()
        val primaryJpegBytes: ByteArray
        try {
            val previews = RawJxl.extractPreviewsFd(origFd)
            val pv = previews.first { it.sourceKind == 0 && it.compression == 7 }
            primaryJpegBytes = UltraHdrJpeg.splitStrip(pv.bytes).primaryJpeg
        } finally {
            RawJxl.closeFd(origFd)
            origPfd.close()
        }
        android.util.Log.i("RawJxlDet", "primaryJpegBytes=" + primaryJpegBytes.size)

        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inPreferredColorSpace = android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB)
            inScaled = false
        }
        val b1 = BitmapFactory.decodeByteArray(primaryJpegBytes, 0, primaryJpegBytes.size, opts)!!
        android.util.Log.i("RawJxlDet", "b1 decoded " + b1.width + "x" + b1.height + " cfg=" + b1.config + " premul=" + b1.isPremultiplied + " cs=" + b1.colorSpace)
        val w = b1.width; val h = b1.height
        val md1 = java.security.MessageDigest.getInstance("SHA-256")
        val rowInts = IntArray(w * 32)
        val rowBytes = ByteArray(w * 32 * 4)
        var y = 0
        while (y < h) {
            val rows = minOf(32, h - y)
            b1.getPixels(rowInts, 0, w, 0, y, w, rows)
            var k = 0
            for (i in 0 until w * rows) {
                val v = rowInts[i]
                rowBytes[k++] = (v shr 16).toByte()
                rowBytes[k++] = (v shr 8).toByte()
                rowBytes[k++] = v.toByte()
            }
            md1.update(rowBytes, 0, k)
            y += rows
        }
        // Encode b1 while b1 is the only large object alive
        android.util.Log.i("RawJxlDet", "encoding b1 via encodeBitmapJxl")
        val jxl1 = io.rawjxl.RawJxlExt.encodeBitmapJxl(b1, 3, 1, 1, 0, -1, 1, false)
        android.util.Log.i("RawJxlDet", "b1 jxl size=" + jxl1.size)
        writeRef("b1_jxl.jxl", jxl1)
        writeRef("b1_ref.ppm", buildRgbPpm(b1))
        b1.recycle()
        System.gc()

        val b2 = BitmapFactory.decodeByteArray(primaryJpegBytes, 0, primaryJpegBytes.size, opts)!!
        val md2 = java.security.MessageDigest.getInstance("SHA-256")
        y = 0
        while (y < h) {
            val rows = minOf(32, h - y)
            b2.getPixels(rowInts, 0, w, 0, y, w, rows)
            var k = 0
            for (i in 0 until w * rows) {
                val v = rowInts[i]
                rowBytes[k++] = (v shr 16).toByte()
                rowBytes[k++] = (v shr 8).toByte()
                rowBytes[k++] = v.toByte()
            }
            md2.update(rowBytes, 0, k)
            y += rows
        }
        b2.recycle()
        System.gc()

        val hex = { arr: ByteArray -> arr.joinToString("") { "%02x".format(it) } }
        val sha1 = hex(md1.digest())
        val sha2 = hex(md2.digest())

        val jres = JSONObject(File(testOutDir(), "jxl_result.json").readText())
        val outDng = File(jres.getString("output_path"))
        var dngTileMatches = false
        var dngTileSize = 0L
        if (outDng.exists()) {
            val t0 = TiffSubIfdInjector.readEntriesOfIfd(outDng, TiffSubIfdInjector.readFirstIfdOffset(outDng))
            val toff = java.nio.ByteBuffer.wrap(t0[324]!!.second).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
            val tbc = java.nio.ByteBuffer.wrap(t0[325]!!.second).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
            dngTileSize = tbc
            val raf = java.io.RandomAccessFile(outDng, "r")
            raf.seek(toff)
            val bytes = ByteArray(tbc.toInt())
            raf.readFully(bytes)
            raf.close()
            dngTileMatches = bytes.contentEquals(jxl1)
        }

        File(testOutDir(), "preview_determinism.json").writeText(JSONObject().apply {
            put("primary_jpeg_bytes", primaryJpegBytes.size)
            put("b1_rgb_sha256", sha1)
            put("b2_rgb_sha256", sha2)
            put("decode_twice_equal", sha1 == sha2)
            put("device_jxl1_size", jxl1.size)
            put("device_jxl1_equals_dng_ifd0_tile", dngTileMatches)
            put("dng_ifd0_tile_size", dngTileSize)
        }.toString(2))
        assertEquals(sha1, sha2)
    }

    private fun gmScalarsGmTiles(outFile: File, gmIfd: Long): Pair<LongArray, LongArray> {
        val e = TiffSubIfdInjector.readEntriesOfIfd(outFile, gmIfd)
        val ob = e[324]!!.second; val cb = e[325]!!.second
        val offArr = ByteBuffer.wrap(ob).order(ByteOrder.LITTLE_ENDIAN).int
        val cntArr = ByteBuffer.wrap(cb).order(ByteOrder.LITTLE_ENDIAN).int
        return longArrayOf(offArr.toLong() and 0xFFFFFFFFL) to longArrayOf(cntArr.toLong() and 0xFFFFFFFFL)
    }

    private fun computeOriginalIfd0StripSha(dng: File): String {
        val pfd = ParcelFileDescriptor.open(dng, ParcelFileDescriptor.MODE_READ_ONLY)
        val fd = pfd.detachFd()
        try {
            val previews = RawJxl.extractPreviewsFd(fd)
            val pv = previews.first { it.sourceKind == 0 && it.compression == 7 }
            return DngPipeline.sha256Hex(pv.bytes)
        } finally {
            RawJxl.closeFd(fd)
            pfd.close()
        }
    }

    private fun buildRgbPpm(bmp: Bitmap): ByteArray {
        val w = bmp.width; val h = bmp.height
        val ints = IntArray(w * h)
        bmp.getPixels(ints, 0, w, 0, 0, w, h)
        val header = "P6\n$w $h\n255\n".toByteArray(Charsets.US_ASCII)
        val out = ByteArray(header.size + w * h * 3)
        System.arraycopy(header, 0, out, 0, header.size)
        var pos = header.size
        for (p in ints) {
            out[pos++] = ((p ushr 16) and 255).toByte()
            out[pos++] = ((p ushr 8) and 255).toByte()
            out[pos++] = (p and 255).toByte()
        }
        return out
    }

    private fun buildGrayPgm(bmp: Bitmap): ByteArray {
        val w = bmp.width; val h = bmp.height
        val ints = IntArray(w * h)
        bmp.getPixels(ints, 0, w, 0, 0, w, h)
        val header = "P5\n$w $h\n255\n".toByteArray(Charsets.US_ASCII)
        val out = ByteArray(header.size + w * h)
        System.arraycopy(header, 0, out, 0, header.size)
        var pos = header.size
        for (p in ints) {
            val r = (p ushr 16) and 255; val g = (p ushr 8) and 255; val b = p and 255
            out[pos++] = ((299 * r + 587 * g + 114 * b + 500) / 1000).toByte()
        }
        return out
    }
}
