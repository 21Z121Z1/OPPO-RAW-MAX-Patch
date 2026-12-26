package com.imaging.capability

import android.net.Uri
import android.util.Half
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.imaging.capability.data.InputItem
import com.imaging.capability.data.PreviewMode
import com.imaging.capability.data.ProcessConfig
import com.imaging.capability.data.TaskItem
import com.imaging.capability.data.RestoreMode
import com.imaging.capability.engine.DngPipeline
import io.rawjxl.RawJxl
import io.rawjxl.RawJxlException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class FloatPayloadTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val size = 128

    private fun process(
        pixels: ShortArray,
        fp16: Boolean,
        skip: Boolean,
        payload: ByteArray? = null,
        mode: RestoreMode? = null,
        preview: RawJxl.ImageBlob? = null,
        verifyExtra: (Int) -> Unit = {},
        verify: (TaskItem, RawJxl.RawImageEx, RawJxl.DngInfo) -> Unit,
    ) {
        val source = File.createTempFile("raw_payload_", ".dng", context.cacheDir)
        val opts = RawJxl.WriteOptions(
            width = size, height = size, tileWidth = size, tileLength = size,
            rawInIfd0 = preview == null, ifd0Image = preview, privateData = payload,
            rawExtraTags = arrayOf(
                RawJxl.Tag(33421, 3, byteArrayOf(2, 0, 2, 0)),
                RawJxl.Tag(33422, 1, byteArrayOf(2, 1, 1, 0)),
            ),
        )
        try {
            if (fp16) RawJxl.writeDngFp16Path(opts, pixels, size, source.path)
            else RawJxl.writeDngPath(opts, pixels, size, source.path)
            val task = TaskItem(
                id = source.nameWithoutExtension,
                input = InputItem(Uri.fromFile(source).toString(), source.name, source.length()),
                config = mode?.let { ProcessConfig().forRestore(it) } ?: ProcessConfig(
                    previewMode = PreviewMode.REMOVE, enableRestore = true,
                    keepPrivateData = true, skipIfMissingPayload = skip,
                ),
            )
            val result = DngPipeline.processOne(context, task, DngPipeline.ProgressReporter { _, _, _, _ -> }) { false }
            val uri = result.outputUri?.let(Uri::parse)
            val file = File(requireNotNull(result.outputPath))
            try {
                assertEquals(TaskItem.Status.DONE, result.status)
                val fd = requireNotNull(context.contentResolver.openFileDescriptor(uri ?: Uri.fromFile(file), "r"))
                fd.use {
                    verifyExtra(it.fd)
                    verify(result, RawJxl.readRawAnyFd(it.fd), RawJxl.inspectFd(it.fd))
                }
            } finally {
                if (uri != null) context.contentResolver.delete(uri, null, null) else file.delete()
            }
        } finally {
            source.delete()
        }
    }

    @Test fun missingFloatPayloadPreservesEveryNormalizedHalfCode() {
        val bits = ShortArray(size * size) { (it % 0x3c01).toShort() }
        process(bits, fp16 = true, skip = true) { result, raw, info ->
            assertFalse(result.restoreDone)
            assertNull(result.restoreSha256)
            assertEquals(3, raw.sampleFormat)
            assertArrayEquals(bits, raw.pixels)
            assertFalse(info.hasPrivateData)
            assertTrue(info.hasNewRawDigest)
            assertFalse(File(result.outputPath!!).name.contains("_restored_"))
        }
    }

    @Test fun strictMissingFloatPayloadStillFails() {
        try {
            process(ShortArray(size * size), fp16 = true, skip = false) { _, _, _ -> fail("unexpected output") }
            fail("missing recovery data should stop the task")
        } catch (e: RawJxlException) {
            assertEquals(-5, e.code)
        }
    }

    @Test fun integerSkipStillUsesIntegerProcessing() {
        val pixels = ShortArray(size * size) { it.toShort() }
        process(pixels, fp16 = false, skip = true) { result, raw, _ ->
            assertFalse(result.restoreDone)
            assertEquals(1, raw.sampleFormat)
            assertArrayEquals(pixels, raw.pixels)
        }
    }

    @Test fun validFloatWithLegacyPayloadStillRestoresIntegers() {
        val pixels = ShortArray(size * size) { (it % 1024).toShort() }
        val payload = RawJxl.oppoDenoise(pixels, size, size, RawJxl.DenoiseOptions(forceGen = "OTHER")).payload
        val half = ShortArray(pixels.size) { Half.toHalf(pixels[it].toFloat() / 65535f) }
        process(half, fp16 = true, skip = true, payload = payload) { result, raw, _ ->
            assertTrue(result.restoreDone)
            assertEquals(1, raw.sampleFormat)
            assertArrayEquals(pixels, raw.pixels)
        }
    }

    @Test fun recoverNoiseWritesLjpegOriginalAndNoObsoletePayload() {
        val pixels = ShortArray(size * size) { (it % 1024).toShort() }
        val payload = RawJxl.oppoDenoise(pixels, size, size, RawJxl.DenoiseOptions(forceGen = "OTHER")).payload
        val half = ShortArray(pixels.size) { Half.toHalf(pixels[it].toFloat() / 65535f) }
        process(half, true, false, payload, RestoreMode.ORIGINAL) { result, raw, info ->
            assertTrue(result.restoreDone)
            assertEquals(7, info.compression)
            assertEquals(1, raw.sampleFormat)
            assertFalse(info.hasPrivateData)
            assertArrayEquals(pixels, raw.pixels)
        }
    }

    @Test fun ljpegRetainsFullRangeAndPartialEdgeTiles() {
        val w = 516
        val h = 342
        val input = ShortArray(w * h) { (it * 32769).toShort() }
        val path = File.createTempFile("ljpeg_", ".dng", context.cacheDir)
        try {
            android.os.ParcelFileDescriptor.open(path, android.os.ParcelFileDescriptor.MODE_READ_WRITE).use {
                RawJxl.writeLjpegFd(RawJxl.WriteOptions(w, h, rawInIfd0 = true), input, w, it.fd)
                assertEquals(7, RawJxl.inspectFd(it.fd).compression)
                assertArrayEquals(input, RawJxl.readRawAnyFd(it.fd).pixels)
            }
        } finally {
            path.delete()
        }
    }

    @Test fun previewReconstructionRetainsJxlSamplesPayloadAndExactJpeg() {
        val pixels = ShortArray(size * size) { (it * 3).toShort() }
        val payload = RawJxl.oppoDenoise(pixels, size, size, RawJxl.DenoiseOptions(forceGen = "OTHER")).payload
        val bmp = android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.ARGB_8888)
        bmp.eraseColor(0xff5075ca.toInt())
        val source = java.io.ByteArrayOutputStream()
        assertTrue(bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, source))
        bmp.recycle()
        val jpeg = source.toByteArray()
        val jxl = requireNotNull(io.rawjxl.RawJxlJt.encodeJpegTranscode(jpeg, 3, 1))
        val preview = RawJxl.ImageBlob(64, 64, 8, 52546, 3, 2, 1, jxl)
        process(pixels, false, false, payload, RestoreMode.PREVIEW, preview,
            verifyExtra = { fd ->
                assertArrayEquals(payload, RawJxl.readPrivateFd(fd))
                val restored = RawJxl.extractPreviewsFd(fd).single()
                assertEquals(7, restored.compression)
                assertArrayEquals(jpeg, restored.bytes)
            }) { result, raw, info ->
            assertFalse(result.restoreDone)
            assertEquals(52546, info.compression)
            assertEquals(1, raw.sampleFormat)
            assertArrayEquals(pixels, raw.pixels)
        }
    }

    @Test fun noiseAndPreviewCanBeRestoredTogetherOrIndependently() {
        val pixels = ShortArray(size * size) { (it % 1024).toShort() }
        val payload = RawJxl.oppoDenoise(pixels, size, size, RawJxl.DenoiseOptions(forceGen = "OTHER")).payload
        val half = ShortArray(pixels.size) { Half.toHalf(pixels[it].toFloat() / 65535f) }
        val bmp = android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.ARGB_8888)
        val bytes = java.io.ByteArrayOutputStream()
        assertTrue(bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, bytes))
        bmp.recycle()
        val jpeg = bytes.toByteArray()
        val jxl = requireNotNull(io.rawjxl.RawJxlJt.encodeJpegTranscode(jpeg, 3, 1))
        val archived = RawJxl.ImageBlob(64, 64, 8, 52546, 3, 2, 1, jxl)
        for (mode in listOf(RestoreMode.PREVIEW, RestoreMode.ORIGINAL, RestoreMode.BOTH)) {
            process(half, true, false, payload, mode, archived, verifyExtra = { fd ->
                val pv = RawJxl.extractPreviewsFd(fd).single()
                assertEquals(if (mode.preview) 7 else 52546, pv.compression)
                assertArrayEquals(if (mode.preview) jpeg else jxl, pv.bytes)
            }) { result, raw, info ->
                assertEquals(mode.noise, result.restoreDone)
                assertEquals(!mode.noise, info.hasPrivateData)
                assertEquals(if (mode.noise) 7 else 52546, info.compression)
                assertArrayEquals(if (mode.noise) pixels else half, raw.pixels)
            }
        }
    }

    @Test fun missingOriginalOrRemovedPreviewDoesNotProduceFakeSuccess() {
        for (mode in RestoreMode.entries) {
            try {
                process(ShortArray(size * size), true, false, mode = mode) { _, _, _ -> fail("unexpected output") }
                fail("missing source data")
            } catch (e: RawJxlException) {
                assertEquals(if (mode.noise) -5 else -7, e.code)
            }
        }
    }
}
