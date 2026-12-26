package com.imaging.capability

import android.net.Uri
import android.util.Half
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.imaging.capability.data.InputItem
import com.imaging.capability.data.PreviewMode
import com.imaging.capability.data.ProcessConfig
import com.imaging.capability.data.TaskItem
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
        verify: (TaskItem, RawJxl.RawImageEx, RawJxl.DngInfo) -> Unit,
    ) {
        val source = File.createTempFile("raw_payload_", ".dng", context.cacheDir)
        val opts = RawJxl.WriteOptions(
            width = size, height = size, tileWidth = size, tileLength = size,
            rawInIfd0 = true, privateData = payload,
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
                config = ProcessConfig(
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
}
