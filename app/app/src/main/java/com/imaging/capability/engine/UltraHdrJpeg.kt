package com.imaging.capability.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Strict JPEG marker parser and Ultra HDR container splitter.
 * Pure Kotlin (zero Android framework imports) so it is unit-testable on the host JVM.
 *
 * Ultra HDR (OPPO Find X9 Ultra / Android) embeds HDR gain map JPEG *inside* the IFD0 single strip
 * right after the primary JPEG EOI (FF D9), described by MPF (APP2 "MPF\0") and XMP Container:Directory.
 */
object UltraHdrJpeg {
    private val URN_ISO_BYTES = "urn:iso:std:iso:ts:21496:-1".toByteArray(Charsets.US_ASCII) + byteArrayOf(0)
    private val XMP_HEADER_BYTES = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.ISO_8859_1)
    private val ICC_HEADER_BYTES = "ICC_PROFILE\u0000".toByteArray(Charsets.ISO_8859_1)
    private val MPF_HEADER_BYTES = "MPF\u0000".toByteArray(Charsets.ISO_8859_1)

    data class Segment(
        val marker: Int,
        val start: Int,       // offset of first FF of marker prefix
        val end: Int,         // exclusive end (start of next marker)
        val payloadStart: Int,
        val payloadLen: Int,
    )

    data class JpegScan(
        val sofWidth: Int,
        val sofHeight: Int,
        val sofPrecision: Int,
        val components: Int,
        val sofMarker: Int,
        val isDisplayableJpeg: Boolean,  // SOF0/1/2 (baseline / extended sequential / progressive Huffman)
        val isLosslessJpeg: Boolean,     // SOF3 / SOF7 etc. (LJPEG) - NOT displayable via BitmapFactory
        val eoiEndExclusive: Int,
        val complete: Boolean,
        val segments: List<Segment>,
    )

    private fun u8(b: ByteArray, i: Int): Int = b[i].toInt() and 0xFF
    private fun be16(b: ByteArray, i: Int): Int = (u8(b, i) shl 8) or u8(b, i + 1)
    private fun be32(b: ByteArray, i: Int): Long =
        ((u8(b, i).toLong() shl 24) or (u8(b, i + 1).toLong() shl 16) or (u8(b, i + 2).toLong() shl 8) or u8(b, i + 3).toLong())

    fun isSofMarker(m: Int): Boolean = when (m) {
        0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF -> true
        else -> false
    }

    /**
     * Parse JPEG structure starting at [startOffset]. Walks markers strictly, respecting byte stuffing (FF 00),
     * restart markers (FF D0..D7) and progressive multi-SOS scans. Never naive-scans raw bytes for FF D9 inside entropy data.
     */
    fun parseJpeg(data: ByteArray, startOffset: Int = 0, limit: Int = data.size): JpegScan {
        val lim = limit.coerceAtMost(data.size)
        require(startOffset + 1 < lim && u8(data, startOffset) == 0xFF && u8(data, startOffset + 1) == 0xD8) {
            "not a JPEG stream (missing FF D8 SOI)"
        }
        var pos = startOffset + 2
        val segments = ArrayList<Segment>()
        var sofW = 0
        var sofH = 0
        var precision = 0
        var comps = 0
        var sofM = -1
        var complete = false
        var eoiEnd = -1
        var guard = 0

        while (pos < lim && guard++ < 200000) {
            // Locate next marker prefix 0xFF
            if (u8(data, pos) != 0xFF) {
                // Outside entropy-coded data, non-FF means malformed marker boundary -> stop cleanly
                break
            }
            val firstFF = pos
            var p = pos
            while (p < lim && u8(data, p) == 0xFF) p++
            if (p >= lim) break
            val marker = u8(data, p)
            val afterMarker = p + 1
            pos = afterMarker

            if (marker == 0xD9) { // EOI
                complete = true
                eoiEnd = afterMarker
                break
            }
            if (marker == 0x00 || marker in 0xD0..0xD7 || marker == 0x01 || marker == 0xD8) {
                // Standalone markers without length (or stray SOI) - skip marker only
                pos = afterMarker
                continue
            }
            if (afterMarker + 2 > lim) break
            val len = be16(data, afterMarker)
            if (len < 2 || afterMarker + len > lim) break
            val segEnd = afterMarker + len
            val payloadStart = afterMarker + 2
            val payloadLen = len - 2
            segments.add(Segment(marker, firstFF, segEnd, payloadStart, payloadLen))

            if (isSofMarker(marker) && sofM == -1 && payloadLen >= 6) {
                precision = u8(data, payloadStart)
                sofH = be16(data, payloadStart + 1)
                sofW = be16(data, payloadStart + 3)
                comps = u8(data, payloadStart + 5)
                sofM = marker
            }

            if (marker == 0xDA) {
                // Entropy-coded scan data follows; walk FF sequences handling FF00 and RSTn.
                var q = segEnd
                var nextMarkerPos = lim
                while (q < lim) {
                    if (u8(data, q) != 0xFF) {
                        q++
                        continue
                    }
                    val ffStart = q
                    while (q < lim && u8(data, q) == 0xFF) q++
                    if (q >= lim) {
                        nextMarkerPos = lim
                        break
                    }
                    val nm = u8(data, q)
                    if (nm == 0x00 || nm in 0xD0..0xD7) {
                        q++
                        continue
                    }
                    nextMarkerPos = ffStart
                    break
                }
                pos = nextMarkerPos
                continue
            } else {
                pos = segEnd
            }
        }

        val isDisplayable = sofM == 0xC0 || sofM == 0xC1 || sofM == 0xC2
        val isLossless = sofM == 0xC3 || sofM == 0xC7 || sofM == 0xCB || sofM == 0xCF
        return JpegScan(sofW, sofH, precision, comps, sofM, isDisplayable, isLossless, if (complete) eoiEnd else lim, complete, segments)
    }

    private fun qAtEnd(pos: Int, lim: Int, data: ByteArray): Boolean {
        var i = pos
        while (i < lim && u8(data, i) == 0xFF) i++
        return i >= lim
    }

    private fun startsWith(data: ByteArray, offset: Int, len: Int, prefix: ByteArray): Boolean {
        if (len < prefix.size) return false
        for (i in prefix.indices) if (data[offset + i] != prefix[i]) return false
        return true
    }

    fun extractXmp(jpg: ByteArray, scan: JpegScan): ByteArray? {
        for (s in scan.segments) {
            if (s.marker == 0xE1 && startsWith(jpg, s.payloadStart, s.payloadLen, XMP_HEADER_BYTES)) {
                val start = s.payloadStart + XMP_HEADER_BYTES.size
                val n = s.payloadLen - XMP_HEADER_BYTES.size
                if (n > 0) return jpg.copyOfRange(start, start + n)
            }
        }
        return null
    }

    /**
     * Extract ICC profile from APP2 ICC_PROFILE segments, reassembling multi-chunk profiles in sequence order.
     */
    fun extractIcc(jpg: ByteArray, scan: JpegScan): ByteArray? {
        val chunks = TreeMapCompat()
        for (s in scan.segments) {
            if (s.marker == 0xE2 && startsWith(jpg, s.payloadStart, s.payloadLen, ICC_HEADER_BYTES)) {
                val seq = u8(jpg, s.payloadStart + 12)
                val start = s.payloadStart + 14
                val len = s.payloadLen - 14
                if (len > 0) chunks.put(seq, jpg.copyOfRange(start, start + len))
            }
        }
        return chunks.concatIfNotEmpty()
    }

    /**
     * Raw ISO 21496-1 GainMapMetadata payload (after the 28-byte URN+NUL prefix).
     * Only accept full metadata blocks (>= 21 bytes), never the 4-byte version-only stub seen on primary JPEG.
     */
    fun extractFullIso21496Payload(jpg: ByteArray, scan: JpegScan): ByteArray? {
        for (s in scan.segments) {
            if (s.marker == 0xE2 && startsWith(jpg, s.payloadStart, s.payloadLen, URN_ISO_BYTES)) {
                val start = s.payloadStart + URN_ISO_BYTES.size
                val len = s.payloadLen - URN_ISO_BYTES.size
                if (len >= 21) return jpg.copyOfRange(start, start + len)
            }
        }
        return null
    }

    data class IsoMetaSummary(
        val rawBytes: Int,
        val minVersion: Int,
        val writerVersion: Int,
        val isMultiChannel: Boolean,
        val useBaseColourSpace: Boolean,
        val baseHdrHeadroom: Float?,
        val alternateHdrHeadroom: Float?,
    )

    fun parseIsoSummary(payload: ByteArray?): IsoMetaSummary? {
        if (payload == null || payload.size < 5) return null
        val minV = be16(payload, 0)
        val wrV = be16(payload, 2)
        val flags = u8(payload, 4)
        val multi = (flags and 0x80) != 0
        val baseCs = (flags and 0x40) != 0
        var baseHead: Float? = null
        var altHead: Float? = null
        if (payload.size >= 21) {
            val bNum = payload.getIntBE(5)
            val bDen = payload.getIntBE(9)
            val aNum = payload.getIntBE(13)
            val aDen = payload.getIntBE(17)
            if (bDen != 0) baseHead = bNum.toFloat() / bDen.toFloat()
            if (aDen != 0) altHead = aNum.toFloat() / aDen.toFloat()
        }
        return IsoMetaSummary(payload.size, minV, wrV, multi, baseCs, baseHead, altHead)
    }

    private fun ByteArray.getIntBE(off: Int): Int =
        (u8(this, off) shl 24) or (u8(this, off + 1) shl 16) or (u8(this, off + 2) shl 8) or u8(this, off + 3)

    /**
     * Locate GainMap JPEG offset via MPF APP2 (type 7 tag 0xB002, 16-byte MPEntry per image, offsets relative to MPF TIFF base).
     * Returns absolute offset in [strip] or null if MPF missing/inconsistent.
     */
    fun findGainMapOffsetViaMpf(strip: ByteArray, scan: JpegScan): Int? =
        declaredGainMapOffset(strip, scan)?.takeIf { pos ->
            pos in 1..(strip.size - 2) && u8(strip, pos) == 0xFF && u8(strip, pos + 1) == 0xD8
        }

    // During JPEG reconstruction the secondary stream is still separate. Honor any MPF padding.
    internal fun declaredGainMapOffset(strip: ByteArray, scan: JpegScan): Int? {
        for (s in scan.segments) {
            if (s.marker != 0xE2) continue
            if (!startsWith(strip, s.payloadStart, s.payloadLen, MPF_HEADER_BYTES)) continue
            val tiffBase = s.payloadStart + 4
            if (tiffBase + 8 > strip.size) return null
            val c0 = u8(strip, tiffBase)
            val c1 = u8(strip, tiffBase + 1)
            val bo: ByteOrder = when {
                c0 == 'M'.code && c1 == 'M'.code -> ByteOrder.BIG_ENDIAN
                c0 == 'I'.code && c1 == 'I'.code -> ByteOrder.LITTLE_ENDIAN
                else -> return null
            }
            fun r16(off: Int): Int {
                if (off + 2 > strip.size) throw IndexOutOfBoundsException()
                return if (bo == ByteOrder.BIG_ENDIAN) be16(strip, off) else (u8(strip, off) or (u8(strip, off + 1) shl 8))
            }
            fun r32(off: Int): Long {
                if (off + 4 > strip.size) throw IndexOutOfBoundsException()
                return if (bo == ByteOrder.BIG_ENDIAN) be32(strip, off) else (
                    u8(strip, off).toLong() or (u8(strip, off + 1).toLong() shl 8) or
                        (u8(strip, off + 2).toLong() shl 16) or (u8(strip, off + 3).toLong() shl 24)
                    )
            }
            try {
                val ifdRel = r32(tiffBase + 4)
                val ifdPos = (tiffBase.toLong() + ifdRel).toInt()
                if (ifdPos < 0 || ifdPos + 2 > strip.size) continue
                val n = r16(ifdPos)
                for (i in 0 until n) {
                    val ep = ifdPos + 2 + 12 * i
                    if (ep + 12 > strip.size) break
                    if (r16(ep) == 0xB002) {
                        val count = r32(ep + 4)
                        if (count < 32) return null
                        val valOff = if (count * 1L > 4) (tiffBase.toLong() + r32(ep + 8)).toInt() else ep + 8
                        val entry2 = valOff + 16
                        if (valOff < 0 || entry2 + 16 > strip.size) return null
                        val size1 = r32(valOff + 4).toInt()
                        val offsetRel1 = r32(valOff + 8).toLong()
                        val offsetRel2 = r32(entry2 + 8).toLong()
                        val gmAbs = tiffBase.toLong() + offsetRel2
                        if (offsetRel1 >= 0 && gmAbs in 1..Int.MAX_VALUE.toLong()) return gmAbs.toInt()
                        return null
                    }
                }
            } catch (_: IndexOutOfBoundsException) {
                return null
            }
        }
        return null
    }

    /**
     * Locate GainMap JPEG start from XMP Container:Directory (Item:Semantic="GainMap", Item:Length="...").
     * Tries Item:Length-based end bound starting right after primary EOI.
     */
    private fun findGainMapLengthFromXmp(xmp: ByteArray?): Int? {
        if (xmp == null) return null
        val txt = String(xmp, Charsets.UTF_8)
        // Find rdf:li / Item blocks containing Semantic="GainMap"
        val semanticRegex = Regex("""(?:Item:Semantic|Semantic)\s*=\s*["']GainMap["']""", RegexOption.IGNORE_CASE)
        val m = semanticRegex.find(txt) ?: return null
        // Look within enclosing rdf:li ... </rdf:li> (or +-500 chars window) for Item:Length
        val winStart = (m.range.first - 400).coerceAtLeast(0)
        val winEnd = (m.range.last + 400).coerceAtMost(txt.length)
        val win = txt.substring(winStart, winEnd)
        val lenMatch = Regex("""(?:Item:Length|Length)\s*=\s*["'](\d+)["']""").find(win)
        return lenMatch?.groupValues?.get(1)?.toIntOrNull()
    }

    data class UltraHdrSplit(
        val primaryJpeg: ByteArray,
        val primaryWidth: Int,
        val primaryHeight: Int,
        val isDisplayablePrimary: Boolean,
        val gainMapJpeg: ByteArray?,
        val gainMapWidth: Int,
        val gainMapHeight: Int,
        val isoPayload: ByteArray?,          // Full ISO 21496-1 GainMapMetadata (>= 21B) for tag 52557
        val gmXmp: ByteArray?,
        val gmIcc: ByteArray?,
        val primaryXmp: ByteArray?,
        val primaryIcc: ByteArray?,
        val hasHdrXmp: Boolean,
        val gainMapSource: String,           // "MPF", "XMP-Length", "EOI-Adjacent", or "None"
    )

    fun splitStrip(strip: ByteArray): UltraHdrSplit {
        val pScan = parseJpeg(strip, 0, strip.size)
        val pEoi = pScan.eoiEndExclusive
        val primaryJpeg = strip.copyOfRange(0, pEoi)
        val primaryXmp = extractXmp(strip, pScan)
        val primaryIcc = extractIcc(strip, pScan)
        val primaryIso = extractFullIso21496Payload(strip, pScan)
        val xmpStr = primaryXmp?.let { String(it, Charsets.UTF_8) } ?: ""
        val hasHdrXmp = xmpStr.contains("hdrgm") || xmpStr.contains("GainMap") || primaryIso != null

        var gmBytes: ByteArray? = null
        var source = "None"

        if (pScan.complete) {
            // 1) MPF-based exact offset
            val mpfOff = findGainMapOffsetViaMpf(strip, pScan)
            if (mpfOff != null && mpfOff >= pEoi) {
                try {
                    val gmScan = parseJpeg(strip, mpfOff, strip.size)
                    if (gmScan.complete && gmScan.eoiEndExclusive > mpfOff) {
                        gmBytes = strip.copyOfRange(mpfOff, gmScan.eoiEndExclusive)
                        source = "MPF"
                    }
                } catch (_: Exception) { }
            }
            // 2) XMP Item:Length fallback (immediately after primary EOI)
            if (gmBytes == null) {
                val xmpLen = findGainMapLengthFromXmp(primaryXmp)
                if (xmpLen != null && xmpLen > 4 && pEoi + xmpLen <= strip.size &&
                    u8(strip, pEoi) == 0xFF && u8(strip, pEoi + 1) == 0xD8
                ) {
                    try {
                        val gmScan = parseJpeg(strip, pEoi, pEoi + xmpLen)
                        if (gmScan.complete) {
                            gmBytes = strip.copyOfRange(pEoi, gmScan.eoiEndExclusive)
                            source = "XMP-Length"
                        }
                    } catch (_: Exception) { }
                }
            }
            // 3) EOI-adjacent strict FF D8 + Ultra HDR marker fallback
            if (gmBytes == null && pEoi + 4 <= strip.size && u8(strip, pEoi) == 0xFF && u8(strip, pEoi + 1) == 0xD8 && hasHdrXmp) {
                try {
                    val gmScan = parseJpeg(strip, pEoi, strip.size)
                    val gmXmpTmp = extractXmp(strip, gmScan)
                    val gmIsoTmp = extractFullIso21496Payload(strip, gmScan)
                    val looksLikeGainMap = gmIsoTmp != null ||
                        (gmXmpTmp?.let { String(it, Charsets.UTF_8).contains("hdrgm") } == true)
                    if (gmScan.complete && looksLikeGainMap) {
                        gmBytes = strip.copyOfRange(pEoi, gmScan.eoiEndExclusive)
                        source = "EOI-Adjacent"
                    }
                } catch (_: Exception) { }
            }
        }

        var gmXmp: ByteArray? = null
        var gmIcc: ByteArray? = null
        var gmIso: ByteArray? = null
        var gmW = 0
        var gmH = 0
        if (gmBytes != null) {
            val gs = parseJpeg(gmBytes)
            gmW = gs.sofWidth
            gmH = gs.sofHeight
            gmXmp = extractXmp(gmBytes, gs)
            gmIcc = extractIcc(gmBytes, gs)
            gmIso = extractFullIso21496Payload(gmBytes, gs)
        }

        // Prefer GM JPEG's own ISO metadata; only fall back to primary ISO if GM JPEG had none and primary had full block.
        val isoToWrite = gmIso ?: primaryIso

        return UltraHdrSplit(
            primaryJpeg = primaryJpeg,
            primaryWidth = pScan.sofWidth,
            primaryHeight = pScan.sofHeight,
            isDisplayablePrimary = pScan.isDisplayableJpeg && pScan.complete,
            gainMapJpeg = gmBytes,
            gainMapWidth = gmW,
            gainMapHeight = gmH,
            isoPayload = if (gmBytes != null || isoToWrite != null) isoToWrite else null,
            gmXmp = gmXmp,
            gmIcc = gmIcc,
            primaryXmp = primaryXmp,
            primaryIcc = primaryIcc,
            hasHdrXmp = hasHdrXmp,
            gainMapSource = source,
        )
    }

    /**
     * Remove Container:Directory and hdrgm:Version attributes from main preview XMP when preview becomes JXL:
     * once the main preview is no longer a JPEG Ultra HDR stream, embedded "image/jpeg GainMap container" pointers in XMP
     * would point to a non-existent JPEG byte container inside the DNG. Native GainMap lives in the JXL piGainMap SubIFD instead.
     */
    fun cleanPrimaryXmpForJxl(xmp: ByteArray): ByteArray {
        var txt = String(xmp, Charsets.UTF_8)
        txt = txt.replace(Regex("""<Container:Directory\b[^>]*>.*?</Container:Directory\s*>""", setOf(RegexOption.DOT_MATCHES_ALL)), "")
        txt = txt.replace(Regex("""<Container:Directory\b[^>]*/>"""), "")
        txt = txt.replace(Regex("\\s+hdrgm:Version\\s*=\\s*\"[^\"]*\""), "")
        return txt.toByteArray(Charsets.UTF_8)
    }

    /** Small TreeMap-free sorted map wrapper to keep imports minimal & deterministic. */
    private class TreeMapCompat {
        private val map = java.util.TreeMap<Int, ByteArray>()
        fun put(k: Int, v: ByteArray) { map[k] = v }
        fun concatIfNotEmpty(): ByteArray? {
            if (map.isEmpty()) return null
            val total = map.values.sumOf { it.size }
            val out = ByteArray(total)
            var o = 0
            for (v in map.values) {
                System.arraycopy(v, 0, out, o, v.size)
                o += v.size
            }
            return out
        }
    }
}
