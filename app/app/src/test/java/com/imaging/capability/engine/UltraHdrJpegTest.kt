package com.imaging.capability.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UltraHdrJpegTest {

    private fun resBytes(name: String): ByteArray =
        javaClass.getResourceAsStream("/jpegs/$name")!!.use { it.readBytes() }

    @Test
    fun realFindX9UltraStripSplitsPrimaryAndGainMapByteExact() {
        val primary = resBytes("primary.jpg")
        val gainMap = resBytes("gainmap.jpg")
        assertEquals(11318582, primary.size)
        assertEquals(3478809, gainMap.size)

        val strip = primary + gainMap // exact 14,891,151 B IFD0 strip from Find X9 Ultra DNG
        val split = UltraHdrJpeg.splitStrip(strip)

        assertEquals(8160, split.primaryWidth)
        assertEquals(6120, split.primaryHeight)
        assertTrue(split.isDisplayablePrimary)
        assertArrayEquals(primary, split.primaryJpeg)

        assertNotNull("Gain Map JPEG must be found after primary EOI", split.gainMapJpeg)
        assertEquals(4080, split.gainMapWidth)
        assertEquals(3060, split.gainMapHeight)
        assertArrayEquals("Extracted Gain Map JPEG must be 100% byte-identical to original", gainMap, split.gainMapJpeg!!)
        assertTrue("GainMap source must be a real container anchor, got ${split.gainMapSource}", split.gainMapSource != "None")

        // ISO 21496-1 full GainMapMetadata payload from GainMap APP2 (61 bytes on Find X9 Ultra)
        assertNotNull(split.isoPayload)
        assertEquals(61, split.isoPayload!!.size)
        val summary = UltraHdrJpeg.parseIsoSummary(split.isoPayload)
        assertNotNull(summary)
        assertFalse("flags=0x40 means is_multichannel=0 (monochrome multichannel flag false)", summary!!.isMultiChannel)
        assertNotNull(summary.alternateHdrHeadroom)

        // Primary XMP must carry HDR container directory and gain map version, cleanPrimaryXmpForJxl must strip them idempotently
        assertNotNull(split.primaryXmp)
        val origXmpStr = String(split.primaryXmp!!, Charsets.UTF_8)
        assertTrue(origXmpStr.contains("hdrgm"))
        val cleaned = UltraHdrJpeg.cleanPrimaryXmpForJxl(split.primaryXmp!!)
        val cleanedStr = String(cleaned, Charsets.UTF_8)
        assertFalse("Container:Directory must be removed for standalone JPEG XL preview", cleanedStr.contains("Container:Directory"))
        assertFalse("hdrgm:Version must be removed", cleanedStr.contains("hdrgm:Version"))
        val cleanedTwice = UltraHdrJpeg.cleanPrimaryXmpForJxl(cleaned)
        assertArrayEquals("cleanPrimaryXmpForJxl must be idempotent", cleaned, cleanedTwice)
    }

    @Test
    fun isoPayloadIgnores4ByteVersionStub() {
        // Synthetic minimal JPEG: SOI + APP2 ISO stub (4 bytes) + SOF0 + SOS + EOI
        val urn = "urn:iso:std:iso:ts:21496:-1\u0000".toByteArray(Charsets.US_ASCII)
        fun app2(payload: ByteArray): ByteArray {
            val len = 2 + urn.size + payload.size
            return byteArrayOf(0xFF.toByte(), 0xE2.toByte(), (len shr 8).toByte(), (len and 0xFF).toByte()) + urn + payload
        }
        val sof0 = byteArrayOf(
            0xFF.toByte(), 0xC0.toByte(), 0x00, 11,
            8, 0, 4, 0, 4, 1, 1, 0x11, 0,
        )
        val sos = byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 8, 1, 1, 0, 0, 63, 0, 0x12)
        val eoi = byteArrayOf(0xFF.toByte(), 0xD9.toByte())
        val soi = byteArrayOf(0xFF.toByte(), 0xD8.toByte())

        val stubJpg = soi + app2(byteArrayOf(0, 1, 0, 1)) + sof0 + sos + eoi
        val scanStub = UltraHdrJpeg.parseJpeg(stubJpg)
        assertNull(UltraHdrJpeg.extractFullIso21496Payload(stubJpg, scanStub))

        val fullPayload = ByteArray(61) { it.toByte() }
        val fullJpg = soi + app2(fullPayload) + sof0 + sos + eoi
        val scanFull = UltraHdrJpeg.parseJpeg(fullJpg)
        assertArrayEquals(fullPayload, UltraHdrJpeg.extractFullIso21496Payload(fullJpg, scanFull))
    }

    @Test
    fun losslessJpegSof3IsNotMarkedDisplayable() {
        val soi = byteArrayOf(0xFF.toByte(), 0xD8.toByte())
        val sof3 = byteArrayOf(
            0xFF.toByte(), 0xC3.toByte(), 0x00, 11,
            16, 0, 4, 0, 4, 1, 1, 0x11, 0,
        )
        val eoi = byteArrayOf(0xFF.toByte(), 0xD9.toByte())
        val scan = UltraHdrJpeg.parseJpeg(soi + sof3 + eoi)
        assertTrue(scan.isLosslessJpeg)
        assertFalse(scan.isDisplayableJpeg)
    }
}
