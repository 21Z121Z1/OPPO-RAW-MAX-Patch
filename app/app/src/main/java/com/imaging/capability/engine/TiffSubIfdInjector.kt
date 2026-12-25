package com.imaging.capability.engine

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Classic TIFF (little-endian or big-endian, magic 42) SubIFD injector for appending a
 * lossless JPEG XL HDR GainMap IFD into the DNG's IFD0 SubIFDs (tag 330) array.
 *
 * Design guarantees:
 * - Never loads whole DNG into RAM: uses RandomAccessFile positional writes only.
 * - Never touches existing RAW tiles, SubIFD directories or NewRawImageDigest (tag 51111).
 * - Normal case (IFD0 already has SubIFDs tag 330 — true whenever RAW is in SubIFDs):
 *   writes new tile + new GainMap IFD + external values + new LONG[] SubIFDs array at 4-byte-aligned EOF,
 *   and patches ONLY the 12-byte tag 330 slot inside IFD0 in place (IFD0 offset & entry count unchanged).
 * - Fallback (IFD0 missing tag 330, rare): relocates IFD0 directory block to EOF preserving all existing
 *   raw 12-byte slots (their external value pointers stay valid because pixel/tag bytes never move),
 *   inserts sorted tag 330 entry, and updates header first-IFD offset (byte 4).
 *
 * Pure Java I/O: runs identically on Android device and host JVM unit tests.
 */
object TiffSubIfdInjector {
    const val TAG_SUB_IFDS = 330
    const val TAG_NEW_SUB_FILE_TYPE = 254
    const val TAG_IMAGE_WIDTH = 256
    const val TAG_IMAGE_LENGTH = 257
    const val TAG_BITS_PER_SAMPLE = 258
    const val TAG_COMPRESSION = 259
    const val TAG_PHOTOMETRIC = 262
    const val TAG_SAMPLES_PER_PIXEL = 277
    const val TAG_PLANAR_CONFIGURATION = 284
    const val TAG_TILE_WIDTH = 322
    const val TAG_TILE_LENGTH = 323
    const val TAG_TILE_OFFSETS = 324
    const val TAG_TILE_BYTE_COUNTS = 325
    const val TAG_XMP = 700
    const val TAG_ICC_PROFILE = 34675
    const val TAG_JXL_DISTANCE = 52553          // Float 11 (= 0.0 for lossless)
    const val TAG_JXL_EFFORT = 52554            // Long 4
    const val PHOTO_METRIC_GAIN_MAP = 52553     // Photometric enum piGainMap (namespace differs from tag 52553)
    const val COMPRESSION_JXL = 52546
    const val SF_PREVIEW_GAIN_MAP = 33          // NewSubFileType sfPreviewGainMap (exempt from ColorimetricReference=2 requirement)
    const val TAG_GAIN_MAP_METADATA_ISO_21496_1 = 52557

    private val JXL_CONTAINER_SIG = byteArrayOf(
        0x00, 0x00, 0x00, 0x0C, 0x4A, 0x58, 0x4C, 0x20, 0x0D, 0x0A, 0x87.toByte(), 0x0A
    )

    private fun isJxlContainer(bytes: ByteArray): Boolean {
        if (bytes.size < JXL_CONTAINER_SIG.size) return false
        for (i in JXL_CONTAINER_SIG.indices) {
            if (bytes[i] != JXL_CONTAINER_SIG[i]) return false
        }
        return true
    }

    fun typeSize(type: Int): Int = when (type) {
        1, 2, 6, 7 -> 1
        3, 8 -> 2
        4, 9, 11, 13 -> 4
        5, 10, 12 -> 8
        else -> throw IllegalArgumentException("unsupported TIFF type $type")
    }

    private fun align4(x: Long): Long = (x + 3L) and 3L.inv()

    data class Entry(val tag: Int, val type: Int, val count: Long, val valueBytes: ByteArray)

    data class RawEntrySlot(val tag: Int, val slotBytes: ByteArray)

    private class IfdHeader(
        val numEntries: Int,
        val rawSlots: List<RawEntrySlot>,
        val entries: List<Entry>,
        val nextIfd: Long,
        val subIfdTagEntryPos: Long?, // file position of 12-byte tag 330 slot inside IFD0 if present
    )

    private fun readU16(rf: RandomAccessFile, pos: Long, le: Boolean): Int {
        rf.seek(pos)
        val a = rf.read() and 0xFF
        val b = rf.read() and 0xFF
        return if (le) (a or (b shl 8)) else ((a shl 8) or b)
    }

    private fun readU32(rf: RandomAccessFile, pos: Long, le: Boolean): Long {
        rf.seek(pos)
        val b0 = rf.read().toLong() and 0xFF
        val b1 = rf.read().toLong() and 0xFF
        val b2 = rf.read().toLong() and 0xFF
        val b3 = rf.read().toLong() and 0xFF
        return if (le) (b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24))
        else (b3 or (b2 shl 8) or (b1 shl 16) or (b0 shl 24))
    }

    private fun putU16(arr: ByteArray, off: Int, v: Int, le: Boolean) {
        if (le) { arr[off] = (v and 0xFF).toByte(); arr[off + 1] = ((v shr 8) and 0xFF).toByte() }
        else { arr[off] = ((v shr 8) and 0xFF).toByte(); arr[off + 1] = (v and 0xFF).toByte() }
    }

    private fun putU32(arr: ByteArray, off: Int, v: Long, le: Boolean) {
        if (le) {
            arr[off] = (v and 0xFF).toByte()
            arr[off + 1] = ((v shr 8) and 0xFF).toByte()
            arr[off + 2] = ((v shr 16) and 0xFF).toByte()
            arr[off + 3] = ((v shr 24) and 0xFF).toByte()
        } else {
            arr[off] = ((v shr 24) and 0xFF).toByte()
            arr[off + 1] = ((v shr 16) and 0xFF).toByte()
            arr[off + 2] = ((v shr 8) and 0xFF).toByte()
            arr[off + 3] = (v and 0xFF).toByte()
        }
    }

    private fun readIfdHeader(rf: RandomAccessFile, ifdOff: Long, le: Boolean): IfdHeader {
        val n = readU16(rf, ifdOff, le)
        require(n < 65535) { "Invalid IFD entry count $n at $ifdOff" }
        val slots = ArrayList<RawEntrySlot>(n)
        val parsed = ArrayList<Entry>(n)
        var tag330Pos: Long? = null
        for (i in 0 until n) {
            val ep = ifdOff + 2L + 12L * i
            rf.seek(ep)
            val slot = ByteArray(12)
            rf.readFully(slot)
            val tag = if (le) (slot[0].toInt() and 0xFF) or ((slot[1].toInt() and 0xFF) shl 8)
                      else ((slot[0].toInt() and 0xFF) shl 8) or (slot[1].toInt() and 0xFF)
            val typ = if (le) (slot[2].toInt() and 0xFF) or ((slot[3].toInt() and 0xFF) shl 8)
                      else ((slot[2].toInt() and 0xFF) shl 8) or (slot[3].toInt() and 0xFF)
            val cnt = if (le) {
                (slot[4].toLong() and 0xFF) or ((slot[5].toLong() and 0xFF) shl 8) or
                    ((slot[6].toLong() and 0xFF) shl 16) or ((slot[7].toLong() and 0xFF) shl 24)
            } else {
                (slot[7].toLong() and 0xFF) or ((slot[6].toLong() and 0xFF) shl 8) or
                    ((slot[5].toLong() and 0xFF) shl 16) or ((slot[4].toLong() and 0xFF) shl 24)
            }
            slots.add(RawEntrySlot(tag, slot))
            if (tag == TAG_SUB_IFDS) tag330Pos = ep

            val tsz = try { typeSize(typ) } catch (_: Exception) { 1 }
            val totalBytes = tsz.toLong() * cnt
            if (cnt >= 0 && cnt <= 16777216L && totalBytes <= 64L * 1024 * 1024) {
                val data = ByteArray(totalBytes.toInt())
                if (totalBytes <= 4L) {
                    System.arraycopy(slot, 8, data, 0, data.size)
                } else {
                    val valOff = if (le) {
                        (slot[8].toLong() and 0xFF) or ((slot[9].toLong() and 0xFF) shl 8) or
                            ((slot[10].toLong() and 0xFF) shl 16) or ((slot[11].toLong() and 0xFF) shl 24)
                    } else {
                        (slot[11].toLong() and 0xFF) or ((slot[10].toLong() and 0xFF) shl 8) or
                            ((slot[9].toLong() and 0xFF) shl 16) or ((slot[8].toLong() and 0xFF) shl 24)
                    }
                    if (valOff >= 0 && valOff + totalBytes <= rf.length()) {
                        rf.seek(valOff)
                        rf.readFully(data)
                    }
                }
                parsed.add(Entry(tag, typ, cnt, data))
            }
        }
        val nextIfd = readU32(rf, ifdOff + 2L + 12L * n, le)
        return IfdHeader(n, slots, parsed, nextIfd, tag330Pos)
    }

    data class InjectResult(
        val gainMapIfdOffset: Long,
        val tileOffset: Long,
        val subIfdArrayOffset: Long,
        val totalSubIfds: Int,
        val isoMetadataWritten: Boolean,
        val isoMetadataBytes: Int,
        val xmpWritten: Boolean,
        val iccWritten: Boolean,
        val spp: Int,
    )

    fun appendGainMapSubIfd(
        file: File,
        jxlBytes: ByteArray,
        width: Int,
        height: Int,
        spp: Int,
        isoPayload: ByteArray?,
        gmXmp: ByteArray?,
        gmIcc: ByteArray?,
        newSubFileType: Int = SF_PREVIEW_GAIN_MAP,
    ): InjectResult {
        require(jxlBytes.size >= 4 && (jxlBytes[0].toInt() and 0xFF) == 0xFF && (jxlBytes[1].toInt() and 0xFF) == 0x0A ||
            isJxlContainer(jxlBytes)) {
            "gainMap JPEG XL must be a bare JPEG XL codestream (FF 0A) or a JPEG XL ISO BMFF container (signature box)"
        }
        require(spp == 1 || spp == 3) { "piGainMap supports spp=1 or 3" }
        require(width > 0 && height > 0) { "invalid gain map dimensions" }

        RandomAccessFile(file, "rw").use { rf ->
            rf.seek(0)
            val hdr = ByteArray(8)
            rf.readFully(hdr)
            val bo: ByteOrder
            val le: Boolean
            when {
                hdr[0] == 'I'.code.toByte() && hdr[1] == 'I'.code.toByte() -> { le = true; bo = ByteOrder.LITTLE_ENDIAN }
                hdr[0] == 'M'.code.toByte() && hdr[1] == 'M'.code.toByte() -> { le = false; bo = ByteOrder.BIG_ENDIAN }
                else -> throw IllegalArgumentException("not a classic TIFF file (bad byte order magic)")
            }
            val magic = readU16(rf, 2, le)
            require(magic == 42) { "only classic TIFF (magic 42) supported, got $magic" }
            val ifd0Off = readU32(rf, 4, le)
            val ifd0 = readIfdHeader(rf, ifd0Off, le)

            // 1) Write pixel JPEG XL codestream at 4-byte aligned EOF
            val tileOff = align4(rf.length())
            if (rf.length() < tileOff) {
                rf.seek(rf.length())
                rf.write(ByteArray((tileOff - rf.length()).toInt()))
            }
            rf.seek(tileOff)
            rf.write(jxlBytes)

            // 2) Build sorted GainMap SubIFD entries
            val bps = ByteBuffer.allocate(2 * spp).order(bo)
            repeat(spp) { bps.putShort(8) }

            fun u16Bytes(v: Int): ByteArray = ByteBuffer.allocate(2).order(bo).putShort(v.toShort()).array()
            fun u32Bytes(v: Int): ByteArray = ByteBuffer.allocate(4).order(bo).putInt(v).array()
            fun f32Bytes(v: Float): ByteArray = ByteBuffer.allocate(4).order(bo).putFloat(v).array()

            val entries = arrayListOf(
                Entry(TAG_NEW_SUB_FILE_TYPE, 4, 1, u32Bytes(newSubFileType)),
                Entry(TAG_IMAGE_WIDTH, 4, 1, u32Bytes(width)),
                Entry(TAG_IMAGE_LENGTH, 4, 1, u32Bytes(height)),
                Entry(TAG_BITS_PER_SAMPLE, 3, spp.toLong(), bps.array()),
                Entry(TAG_COMPRESSION, 3, 1, u16Bytes(COMPRESSION_JXL)),
                Entry(TAG_PHOTOMETRIC, 3, 1, u16Bytes(PHOTO_METRIC_GAIN_MAP)),
                Entry(TAG_SAMPLES_PER_PIXEL, 3, 1, u16Bytes(spp)),
                Entry(TAG_PLANAR_CONFIGURATION, 3, 1, u16Bytes(1)),
                Entry(TAG_TILE_WIDTH, 4, 1, u32Bytes(width)),
                Entry(TAG_TILE_LENGTH, 4, 1, u32Bytes(height)),
                Entry(TAG_TILE_BYTE_COUNTS, 4, 1, u32Bytes(jxlBytes.size)),
                Entry(TAG_JXL_DISTANCE, 11, 1, f32Bytes(0.0f)),
                Entry(TAG_JXL_EFFORT, 4, 1, u32Bytes(1)),
            )
            // TileOffsets needs tileOff value (may exceed 32-bit only for >4GB files; DNG classic TIFF is <4GB here)
            val tileOffInt = tileOff.toInt()
            entries.add(Entry(TAG_TILE_OFFSETS, 4, 1, u32Bytes(tileOffInt)))

            val validIso = isoPayload != null && isoPayload.size >= 21
            if (validIso) entries.add(Entry(TAG_GAIN_MAP_METADATA_ISO_21496_1, 7, isoPayload!!.size.toLong(), isoPayload))
            if (gmXmp != null && gmXmp.isNotEmpty()) entries.add(Entry(TAG_XMP, 1, gmXmp.size.toLong(), gmXmp))
            if (gmIcc != null && gmIcc.isNotEmpty()) entries.add(Entry(TAG_ICC_PROFILE, 7, gmIcc.size.toLong(), gmIcc))

            entries.sortBy { it.tag }
            val n = entries.size
            val ifdOff = align4(rf.length())
            val dirBlock = ByteArray(2 + 12 * n + 4)
            putU16(dirBlock, 0, n, le)
            var cur = align4(ifdOff + dirBlock.size.toLong())
            val externalWrites = arrayListOf<Pair<Long, ByteArray>>()

            for ((idx, e) in entries.withIndex()) {
                val ep = 2 + 12 * idx
                putU16(dirBlock, ep, e.tag, le)
                putU16(dirBlock, ep + 2, e.type, le)
                putU32(dirBlock, ep + 4, e.count, le)
                val byteLen = typeSize(e.type) * e.count
                require(byteLen.toLong() == e.valueBytes.size.toLong()) {
                    "entry ${e.tag} length mismatch: expected $byteLen got ${e.valueBytes.size}"
                }
                if (byteLen <= 4) {
                    System.arraycopy(e.valueBytes, 0, dirBlock, ep + 8, e.valueBytes.size)
                } else {
                    putU32(dirBlock, ep + 8, cur, le)
                    externalWrites.add(cur to e.valueBytes)
                    cur = align4(cur + byteLen)
                }
            }
            putU32(dirBlock, 2 + 12 * n, 0L, le) // SubIFD next_ifd = 0 (linked via SubIFDs array, matching Adobe)

            rf.seek(ifdOff)
            rf.write(dirBlock)
            for ((pos, bytes) in externalWrites) {
                rf.seek(pos)
                rf.write(bytes)
            }

            // 3) Update IFD0 tag 330 SubIFDs array
            val oldSubs = ArrayList<Long>()
            val existing330 = ifd0.entries.firstOrNull { it.tag == TAG_SUB_IFDS }
            if (existing330 != null && existing330.type == 4) {
                val bb = ByteBuffer.wrap(existing330.valueBytes).order(bo)
                repeat(existing330.count.toInt()) { oldSubs.add(bb.int.toLong() and 0xFFFFFFFFL) }
            }
            oldSubs.add(ifdOff)
            val arrBytes = ByteBuffer.allocate(4 * oldSubs.size).order(bo).apply {
                for (o in oldSubs) putInt(o.toInt())
            }.array()
            val arrOff = align4(cur)
            rf.seek(arrOff)
            rf.write(arrBytes)

            if (ifd0.subIfdTagEntryPos != null) {
                // Patch only the 12-byte tag 330 slot inside existing IFD0 in place
                val patch = subIfd330Slot(oldSubs, arrOff, le)
                rf.seek(ifd0.subIfdTagEntryPos)
                rf.write(patch)
            } else {
                // Rare fallback: relocate IFD0 directory block to EOF, insert tag 330 sorted, repoint header IFD0 offset
                val mergedSlots = ArrayList<RawEntrySlot>()
                var inserted = false
                for (s in ifd0.rawSlots) {
                    if (s.tag > TAG_SUB_IFDS && !inserted) {
                        mergedSlots.add(RawEntrySlot(TAG_SUB_IFDS, subIfd330Slot(oldSubs, arrOff, le)))
                        inserted = true
                    }
                    mergedSlots.add(s)
                }
                if (!inserted) mergedSlots.add(RawEntrySlot(TAG_SUB_IFDS, subIfd330Slot(oldSubs, arrOff, le)))
                val m = mergedSlots.size
                val newIfd0Off = align4(arrOff + arrBytes.size)
                val newDir = ByteArray(2 + 12 * m + 4)
                putU16(newDir, 0, m, le)
                for ((idx, s) in mergedSlots.withIndex()) {
                    System.arraycopy(s.slotBytes, 0, newDir, 2 + 12 * idx, 12)
                }
                putU32(newDir, 2 + 12 * m, ifd0.nextIfd, le)
                rf.seek(newIfd0Off)
                rf.write(newDir)
                val hdrPtr = ByteBuffer.allocate(4).order(bo).putInt(newIfd0Off.toInt()).array()
                rf.seek(4)
                rf.write(hdrPtr)
            }

            val finalLen = maxOf(rf.length(), arrOff + arrBytes.size)
            rf.setLength(finalLen)
            rf.fd.sync()

            return InjectResult(
                gainMapIfdOffset = ifdOff,
                tileOffset = tileOff,
                subIfdArrayOffset = arrOff,
                totalSubIfds = oldSubs.size,
                isoMetadataWritten = validIso,
                isoMetadataBytes = if (validIso) isoPayload!!.size else 0,
                xmpWritten = gmXmp != null && gmXmp.isNotEmpty(),
                iccWritten = gmIcc != null && gmIcc.isNotEmpty(),
                spp = spp,
            )
        }
    }

    /**
     * Build tag 330 (SubIFDs) 12-byte entry following classic TIFF inline rule:
     * when count == 1 (4 bytes total), the 4-byte value field IS the single SubIFD offset (inline);
     * when count > 1, value field points to the external LONG array at arrOff.
     */
    private fun subIfd330Slot(oldSubs: List<Long>, arrOff: Long, le: Boolean): ByteArray {
        val b = ByteArray(12)
        putU16(b, 0, TAG_SUB_IFDS, le)
        putU16(b, 2, 4, le)
        putU32(b, 4, oldSubs.size.toLong(), le)
        val valueField = if (oldSubs.size == 1) oldSubs[0] else arrOff
        putU32(b, 8, valueField, le)
        return b
    }

    /** Lightweight helper for reading scalar tag values (IFD0 Photometric etc.) without core changes. */
    fun readIfdScalarLongs(file: File, ifdOffset: Long? = null, wantedTags: Set<Int>): Map<Int, List<Long>> {
        val out = hashMapOf<Int, MutableList<Long>>()
        RandomAccessFile(file, "r").use { rf ->
            rf.seek(0)
            val h = ByteArray(8)
            rf.readFully(h)
            val le = h[0] == 'I'.code.toByte() && h[1] == 'I'.code.toByte()
            if (!le && !(h[0] == 'M'.code.toByte() && h[1] == 'M'.code.toByte())) return emptyMap()
            val off = ifdOffset ?: readU32(rf, 4, le)
            val n = readU16(rf, off, le)
            for (i in 0 until n) {
                val ep = off + 2L + 12L * i
                val tag = readU16(rf, ep, le)
                if (tag !in wantedTags) continue
                val typ = readU16(rf, ep + 2, le)
                val cnt = readU32(rf, ep + 4, le).toInt()
                val tsz = typeSize(typ)
                val byteLen = tsz * cnt
                val buf = ByteArray(byteLen)
                if (byteLen <= 4) {
                    rf.seek(ep + 8)
                    rf.readFully(buf)
                } else {
                    rf.seek(readU32(rf, ep + 8, le))
                    rf.readFully(buf)
                }
                val bb = ByteBuffer.wrap(buf).order(if (le) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
                val vals = arrayListOf<Long>()
                repeat(cnt) {
                    when (typ) {
                        3 -> vals.add((bb.short.toInt() and 0xFFFF).toLong())
                        4 -> vals.add(bb.int.toLong() and 0xFFFFFFFFL)
                        1, 7 -> vals.add(bb.get().toLong() and 0xFFL)
                    }
                }
                out[tag] = vals
            }
        }
        return out
    }

    /** Find first IFD offset in file (reads classic TIFF header at byte 4). */
    fun readFirstIfdOffset(file: File): Long = RandomAccessFile(file, "r").use { rf ->
        val le = run {
            rf.seek(0)
            val b0 = rf.read()
            val b1 = rf.read()
            b0 == 'I'.code && b1 == 'I'.code
        }
        readU32(rf, 4, le)
    }

    /** Returns list of SubIFD offsets from IFD0's tag 330 (for tests/verification). */
    fun readSubIfdOffsets(file: File): List<Long> {
        val out = arrayListOf<Long>()
        RandomAccessFile(file, "r").use { rf ->
            rf.seek(0)
            val b = ByteArray(2); rf.readFully(b)
            val le = b[0] == 'I'.code.toByte()
            val ifd0 = readU32(rf, 4, le)
            val n = readU16(rf, ifd0, le)
            for (i in 0 until n) {
                val ep = ifd0 + 2 + 12 * i
                if (readU16(rf, ep, le) == TAG_SUB_IFDS) {
                    val cnt = readU32(rf, ep + 4, le).toInt()
                    val bytes = ByteArray(4 * cnt)
                    if (bytes.size <= 4) { rf.seek(ep + 8); rf.readFully(bytes) }
                    else { rf.seek(readU32(rf, ep + 8, le)); rf.readFully(bytes) }
                    val bb = ByteBuffer.wrap(bytes).order(if (le) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
                    repeat(cnt) { out.add(bb.int.toLong() and 0xFFFFFFFFL) }
                    break
                }
            }
        }
        return out
    }

    /** Reads IFD entries (tag -> (type, bytes)) for verification & tag extraction. */
    fun readEntriesOfIfd(file: File, ifdOffset: Long): Map<Int, Pair<Int, ByteArray>> {
        val map = linkedMapOf<Int, Pair<Int, ByteArray>>()
        RandomAccessFile(file, "r").use { rf ->
            rf.seek(0)
            val b = ByteArray(2); rf.readFully(b)
            val le = b[0] == 'I'.code.toByte()
            val bo = if (le) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
            val n = readU16(rf, ifdOffset, le)
            for (i in 0 until n) {
                val ep = ifdOffset + 2L + 12L * i
                val tag = readU16(rf, ep, le)
                val typ = readU16(rf, ep + 2, le)
                val cnt = readU32(rf, ep + 4, le)
                val len = typeSize(typ) * cnt.toInt()
                val data = ByteArray(len)
                if (len <= 4) {
                    rf.seek(ep + 8); rf.readFully(data)
                } else {
                    rf.seek(readU32(rf, ep + 8, le)); rf.readFully(data)
                }
                map[tag] = typ to data
            }
        }
        return map
    }
}
