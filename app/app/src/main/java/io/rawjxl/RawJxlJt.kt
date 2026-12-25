package io.rawjxl

/**
 * JPEG Lossless Transcoding (JPEG Recompression) entry point.
 *
 * Encodes traditional 8-bit Huffman JPEG-1 (baseline/progressive, SOF0/SOF1/SOF2) directly at the
 * quantized-DCT coefficient level into standalone JPEG XL containers (VarDCT -d 0 + jbrd + brob boxes).
 * Not to be confused with LJPEG (SOF3) or lossless pixel-space Modular JXL re-encoding:
 *  - Original JPEG bitstream can be recovered byte-for-byte via [restoreJpegFromJxl] or `djxl`.
 *  - Typical size saving on OPPO RAW Max preview & Gain Map JPEGs is ~19-30% (~0.2-0.9 s on device).
 *  - Unsupported JPEG variants (LJPEG SOF3, arithmetic, 12-bit, etc.) return null/false cleanly so callers can fall back.
 */
object RawJxlJt {
    init {
        System.loadLibrary("rawjxl_jni")
    }

    /** Fast microsecond marker pre-check: true iff JPEG is supported 8-bit Huffman JPEG-1. */
    @JvmStatic
    external fun isJpegTranscodable(jpeg: ByteArray): Boolean

    /**
     * Transcodes one JPEG into a standalone JXL container with jbrd reconstruction data.
     * @param effort 1..7 (3 is the size/time sweet spot; 8+ is clamped to 7 internally)
     * @param threads worker threads (1 = single-threaded, 4 = default balanced)
     * @return JXL container bytes, or null if unsupported/failed. Throws OutOfMemoryError on OOM.
     */
    @JvmStatic
    external fun encodeJpegTranscode(jpeg: ByteArray, effort: Int, threads: Int): ByteArray?

    /**
     * Concurrently transcodes Base JPEG and (optional) Gain Map JPEG using independent native runner lanes.
     * Typical wall time equals Base-only time because Gain Map overlaps Base's serial Huffman decode.
     * @return array of size 2: [baseJxl, gmJxlOrNull]; or null if Base transcode failed. Throws OutOfMemoryError on OOM.
     */
    @JvmStatic
    external fun encodeJpegPairTranscode(baseJpeg: ByteArray, gmJpeg: ByteArray?, effort: Int): Array<ByteArray?>?

    /**
     * Recovers the byte-identical original JPEG from a JPEG Lossless Transcoding JXL container (uses jbrd).
     * @return original JPEG bytes, or null if jbrd reconstruction unavailable / invalid JXL.
     */
    @JvmStatic
    external fun restoreJpegFromJxl(jxl: ByteArray, threads: Int): ByteArray?
}
