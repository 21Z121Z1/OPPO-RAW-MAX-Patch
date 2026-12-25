package com.imaging.capability.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class TiffSubIfdInjectorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class TiffBuilder(val le: Boolean) {
        private val bo: ByteOrder = if (le) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
        private val buf = ByteArrayOutputStream()

        fun u16(v: Int) = b4(ByteBuffer.allocate(2).order(bo).putShort(v.toShort()).array())
        fun u32(v: Long) = b4(ByteBuffer.allocate(4).order(bo).putInt(v.toInt()).array())
        fun b4(b: ByteArray) = apply { buf.write(b) }

        fun toByteArray(): ByteArray = buf.toByteArray()
    }

    /** Build a small synthetic classic TIFF with IFD0 + RAW SubIFD (linked via tag 330) and external ColorMatrix1. */
    private fun makeTiff(le: Boolean, withTag330: Boolean, inline330: Boolean = false): File {
        val bo = if (le) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
        // Layout offsets
        val ifd0Tags = sortedMapOf<Int, Pair<Int, ByteArray>>()
        fun u16(v: Int) = ByteBuffer.allocate(2).order(bo).putShort(v.toShort()).array()
        fun u32(v: Int) = ByteBuffer.allocate(4).order(bo).putInt(v).array()
        ifd0Tags[254] = 4 to u32(0)
        ifd0Tags[256] = 4 to u32(512)
        ifd0Tags[257] = 4 to u32(512)
        ifd0Tags[258] = 3 to u16(16)
        ifd0Tags[259] = 3 to u16(7)
        ifd0Tags[262] = 3 to u16(32803)
        ifd0Tags[274] = 3 to u16(1)
        // ColorMatrix1: type 10 (SRATIONAL), 9 values (72 bytes external)
        val cmBytes = ByteBuffer.allocate(72).order(bo)
        repeat(9) { cmBytes.putInt(it + 1); cmBytes.putInt(10) }
        ifd0Tags[50721] = 10 to cmBytes.array()

        val rawTags = sortedMapOf(
            254 to (4 to u32(0)),
            256 to (4 to u32(512)),
            257 to (4 to u32(512)),
            259 to (3 to u16(7)),
            262 to (3 to u16(32803)),
        )

        val with330Count = if (withTag330) ifd0Tags.size + 1 else ifd0Tags.size
        val ifd0DirSize = 2 + 12 * with330Count + 4
        val ifd0Off = 8
        val cmOff = (ifd0Off + ifd0DirSize).let { (it + 3) and 3.inv() }
        val afterCm = (cmOff + 72).let { (it + 3) and 3.inv() }
        val rawIfdOff = afterCm
        val rawDirSize = 2 + 12 * rawTags.size + 4
        val rawIfdBytesOff = (rawIfdOff + rawDirSize).let { (it + 3) and 3.inv() }

        if (withTag330) {
            // For offset-mode, point to rawIfdBytesOff's first 4 bytes holding rawIfdOff pointer; for inline, value holds rawIfdOff directly
            ifd0Tags[330] = if (inline330) {
                4 to u32(rawIfdOff)
            } else {
                4 to u32(rawIfdBytesOff)
            }
        }

        val total = rawIfdBytesOff + 1024
        val arr = ByteArray(total)
        fun put16(pos: Int, v: Int) { System.arraycopy(u16(v), 0, arr, pos, 2) }
        fun put32(pos: Int, v: Int) { System.arraycopy(u32(v), 0, arr, pos, 4) }

        arr[0] = (if (le) 'I' else 'M').code.toByte()
        arr[1] = arr[0]
        put16(2, 42)
        put32(4, ifd0Off)

        var p = ifd0Off
        put16(p, ifd0Tags.size); p += 2
        for ((tag, pair) in ifd0Tags) {
            put16(p, tag)
            put16(p + 2, pair.first)
            put32(p + 4, if (tag == 330) 1 else pair.second.size / if (pair.first == 10) 8 else if (pair.first == 3) 2 else 4)
            val sz = pair.second.size
            if (sz <= 4) System.arraycopy(pair.second, 0, arr, p + 8, sz)
            else put32(p + 8, cmOff)
            p += 12
        }
        put32(p, 0) // next_ifd = 0

        System.arraycopy(cmBytes.array(), 0, arr, cmOff, 72)

        p = rawIfdOff
        put16(p, rawTags.size); p += 2
        for ((tag, pair) in rawTags) {
            put16(p, tag)
            put16(p + 2, pair.first)
            put32(p + 4, 1)
            System.arraycopy(pair.second, 0, arr, p + 8, pair.second.size)
            p += 12
        }
        put32(p, 0)

        if (withTag330 && !inline330) {
            put32(rawIfdBytesOff, rawIfdOff)
        }
        // write fake LJPEG marker FF D8 in raw payload for visual sanity
        arr[rawIfdBytesOff + 4] = 0xFF.toByte()
        arr[rawIfdBytesOff + 5] = 0xD8.toByte()

        val f = tmp.newFile("t_${le}_${withTag330}_${inline330}_${System.nanoTime()}.dng")
        f.writeBytes(arr)
        return f
    }

    @Test
    fun injectsGrayGainMapWithExactIsoMetadataAndPreservesTags() {
        val f = makeTiff(le = true, withTag330 = true, inline330 = false)
        val jxl = byteArrayOf(0xFF.toByte(), 0x0A) + ByteArray(1500) { (it * 7 % 251).toByte() }
        val iso = ByteArray(61) { (it * 3).toByte() }
        val xmp = "<x:xmpmeta>gainmap-xmp-test</x:xmpmeta>".toByteArray()
        val icc = ByteArray(548) { (it % 128).toByte() }

        val beforeRawScalars = TiffSubIfdInjector.readIfdScalarLongs(f, wantedTags = setOf(259, 262, 256))

        val res = TiffSubIfdInjector.appendGainMapSubIfd(
            file = f, jxlBytes = jxl, width = 512, height = 384, spp = 1,
            isoPayload = iso, gmXmp = xmp, gmIcc = icc,
        )

        assertTrue(res.isoMetadataWritten)
        assertEquals(61, res.isoMetadataBytes)
        assertEquals(2, res.totalSubIfds) // existing raw SubIFD + new GM SubIFD

        val subs = TiffSubIfdInjector.readSubIfdOffsets(f)
        assertEquals(2, subs.size)
        assertTrue(res.gainMapIfdOffset in subs)
        assertTrue(subs.any { it != res.gainMapIfdOffset }) // original SubIFD still linked!

        val gmEntries = TiffSubIfdInjector.readEntriesOfIfd(f, res.gainMapIfdOffset)
        val scalars = TiffSubIfdInjector.readIfdScalarLongs(f, res.gainMapIfdOffset, setOf(254, 256, 257, 259, 262, 277, 52554))
        assertEquals(33L, scalars[254]!![0])
        assertEquals(256L.let { 512L }, scalars[256]!![0])
        assertEquals(384L, scalars[257]!![0])
        assertEquals(52546L, scalars[259]!![0])
        assertEquals(52553L, scalars[262]!![0])
        assertEquals(1L, scalars[277]!![0])
        assertEquals(1L, scalars[52554]!![0])

        // tag 52557 type 7 byte-identical ISO payload
        val tag52557 = gmEntries[52557]
        assertNotNull(tag52557)
        assertEquals(7, tag52557!!.first)
        assertArrayEquals(iso, tag52557.second)

        // GM XMP & ICC preserved
        assertArrayEquals(xmp, gmEntries[700]!!.second)
        assertArrayEquals(icc, gmEntries[34675]!!.second)

        // JXLDistance = 0.0f (tag 52553 type 11 FLOAT)
        val distBytes = gmEntries[52553]!!.second
        assertEquals(0.0f, ByteBuffer.wrap(distBytes).order(ByteOrder.LITTLE_ENDIAN).float)

        // RAW IFD / IFD0 original tags unchanged
        val afterScalars = TiffSubIfdInjector.readIfdScalarLongs(f, wantedTags = setOf(259, 262, 256))
        assertEquals(beforeRawScalars, afterScalars)

        // Verify JPEG XL tile bytes written at tileOffset identical
        val bytes = f.readBytes()
        val off = res.tileOffset.toInt()
        assertArrayEquals(jxl, bytes.copyOfRange(off, off + jxl.size))
    }

    @Test
    fun fallbackWithoutTag330RelocatesIfd0SafelyAndHandlesBigEndian() {
        val f = makeTiff(le = false, withTag330 = false)
        val jxl = byteArrayOf(0xFF.toByte(), 0x0A, 0x00, 0x11)
        val res = TiffSubIfdInjector.appendGainMapSubIfd(
            file = f, jxlBytes = jxl, width = 128, height = 96, spp = 3,
            isoPayload = null, gmXmp = null, gmIcc = null,
        )
        assertFalse(res.isoMetadataWritten)
        val subs = TiffSubIfdInjector.readSubIfdOffsets(f)
        assertEquals(1, subs.size)
        assertEquals(res.gainMapIfdOffset, subs[0])
        val scalars = TiffSubIfdInjector.readIfdScalarLongs(f, res.gainMapIfdOffset, setOf(277, 262))
        assertEquals(3L, scalars[277]!![0])
        assertEquals(52553L, scalars[262]!![0])

        // Original IFD0 tags (e.g. 274 Orientation) still present after relocation
        val ifd0Entries = TiffSubIfdInjector.readEntriesOfIfd(f, TiffSubIfdInjector.readFirstIfdOffset(f))
        assertTrue(ifd0Entries.containsKey(274))
        assertTrue(ifd0Entries.containsKey(50721))
        assertTrue(ifd0Entries.containsKey(330))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNonBareJxlSignature() {
        val f = makeTiff(le = true, withTag330 = true)
        TiffSubIfdInjector.appendGainMapSubIfd(
            file = f, jxlBytes = byteArrayOf(0x00, 0x00, 0x00, 0x0C), width = 10, height = 10, spp = 1,
            isoPayload = null, gmXmp = null, gmIcc = null,
        )
    }
}
