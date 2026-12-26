// SPDX-License-Identifier: Apache-2.0
package io.rawjxl

/**
 * Thrown when a native rawjxl call fails.
 * [code] is one of the RAWJXL_ERR_* codes:
 *  -1 INVALID_ARG, -2 NOMEM, -3 ENCODE, -4 IO, -5 FORMAT, -6 DIGEST, -7 UNSUPPORTED, -8 TRANSFORM, -9 TOO_LARGE.
 */
class RawJxlException(val code: Int, message: String) : RuntimeException(message)

/**
 * Minimal Kotlin binding for the self-contained librawjxl_jni.so.
 *
 * Build (produces a single self-contained librawjxl_jni.so with static libc++):
 *   scripts/build_android.sh  (sets -DRAWJXL_BUILD_JNI=ON -DANDROID_STL=c++_static -DCMAKE_SHARED_LINKER_FLAGS=-static-libstdc++)
 * Or integrate the core directly from C++ via #include <rawjxl/rawjxl.h> + librawjxl.so.
 *
 * All fd-based methods never close caller-supplied file descriptors; use [closeFd] if you passed detachFd() and
 * want explicit native close, or use the path-based helpers which open and close files internally.
 */
class RawJxl private constructor() {

    /** TIFF tag whose value bytes are little-endian (uncompressed value bytes, not a file offset). */
    data class Tag(val tag: Int, val type: Int, val data: ByteArray)

    /** Already-encoded preview image bytes (JPEG, uncompressed RGB, or JXL). Core has no JPEG lossy encoder. */
    data class ImageBlob(
        val width: Int,
        val height: Int,
        val bitsPerSample: Int = 8,
        val compression: Int = 7,       // 1 = uncompressed, 7 = JPEG, 52546 = JXL (6 also accepted -> 7)
        val samplesPerPixel: Int = 3,
        val photometric: Int = 6,       // 6 = YCbCr (JPEG), 2 = RGB, 1 = BlackIsZero
        val newSubFileType: Int = 1,    // 1 = preview/thumbnail
        val data: ByteArray,
    )

    data class WriteOptions(
        val width: Int,
        val height: Int,
        val tileWidth: Int = 0,         // 0 = Adobe FindTileSize(1024*1024) formula (keeps tiles well below 1 MiB)
        val tileLength: Int = 0,
        val rowInterleave: Int = 1,     // RIF: 1 or 2 (repackFd: 0 = inherit from input)
        val colInterleave: Int = 1,     // CIF: 1 or 2 (repackFd: 0 = inherit; CIF>1 sets DNGBackwardVersion 1.7.1.0)
        val bitsPerSampleTag: Int = 16,
        val photometric: Int = 32803,   // 32803 = CFA
        val rawInIfd0: Boolean = false, // effective true when ifd0Image == null (pixel-less IFD0 is invalid)
        val effort: Int = 1,            // Android real-time recommendation: 1 (very fast); 2 balanced; avoid >=3 on capture path
        val maxLeaves: Int = 0,
        val groupShift: Int = 1,        // 1 -> 256px JXL groups, 0 -> 128px
        val edgeMode: Int = 0,          // 0 = EDGE_REPEAT, 1 = EDGE_ZERO
        val numThreads: Int = 0,        // 0 = inherit global setting, 1 = serial
        val digestPolicy: Int = 0,      // 0 = NewRawImageDigest (Adobe tile MD5 rule), 1 = omit
        val includeJxlMetaTags: Boolean = false,
        val ifd0Image: ImageBlob? = null,     // small thumbnail/preview; NULL -> RAW placed directly in IFD0
        val extraPreview: ImageBlob? = null,  // extra preview SubIFD; keep null to externalize large preview
        val ifd0ExtraTags: Array<Tag> = emptyArray(),
        val rawExtraTags: Array<Tag> = emptyArray(),
        val previewExtraTags: Array<Tag> = emptyArray(),
        val exifIfdTags: Array<Tag> = emptyArray(),
        val includeExifSubifd: Boolean = true,
        /**
         * Raw DNGPrivateData payload (e.g. Python ria._pack_recovery* result which ALREADY starts with
         * "RawMaxCompact\0"). Leave privateOwner = null to write these bytes verbatim in IFD0.
         */
        val privateData: ByteArray? = null,
        val privateOwner: String? = null,
    )

    data class RepackOptions(
        val write: WriteOptions,
        val keepPreviewsInDng: Boolean = true,
        val keepPrivateData: Boolean = true,
        val externalPreviewFd: Int = -1,
        val externalPreviewPath: String? = null,
    )

    data class DngInfo(
        val width: Int,
        val height: Int,
        val compression: Int,
        val photometric: Int,
        val bitsPerSample: Int,
        val tileWidth: Int,
        val tileLength: Int,
        val rowInterleave: Int,
        val colInterleave: Int,
        val rawIsIfd0: Boolean,
        val hasPrivateData: Boolean,
        val hasNewRawDigest: Boolean,
        val hasLinearizationTable: Boolean,
        val sampleFormat: Int = 1,
    )

    data class OwnedPreview(
        val width: Int,
        val height: Int,
        val compression: Int,
        val sourceKind: Int,  // 0 = IFD0, 1 = SubIFD, 2 = chained IFD
        val isJpeg: Boolean,
        val bytes: ByteArray,
    )

    data class TagBundle(
        val ifd0: Array<Tag>,
        val raw: Array<Tag>,
        val exif: Array<Tag>,
    )

    data class RawImage(val width: Int, val height: Int, val pixels: ShortArray)

    data class RawImageEx(val width: Int, val height: Int, val sampleFormat: Int, val pixels: ShortArray)

    data class RestoreResult(val originalBayer: ShortArray, val sha256Hex: String)

    /** Options for forward OPPO RAW MAX reversible denoise (maps 1:1 to rawjxl_oppo_denoise_options). */
    data class DenoiseOptions(
        val make: String? = null,
        val model: String? = null,
        val uniqueCameraModel: String? = null,
        val forceGen: String? = null,       // optional "X7U"/"X8U"/"X9"/"X9U"/"OTHER"; null = detect
        val focalMm: Double = 0.0,          // EXIF FocalLength in mm
        val whiteLevel: Int = 0,            // WhiteLevel tag; lens presets require 65535
        val zeroBlackLevel: Boolean = true, // true = camera black level is zero
        val cfaId: Int = -1,                // 0=RGGB,1=GRBG,2=GBRG,3=BGGR; -1 = read cfaPattern
        val cfaPattern: String? = null,     // "RGGB"/"GRBG"/"GBRG"/"BGGR" when cfaId < 0
        val forceBranch: Int = 0,           // 0=auto, 1=force profile, 2=force field, 3=force X7U
        val disableHwSin: Boolean = false,
        val numThreads: Int = 0,            // 0 = global (default), 1 = serial, >=2 = N threads
        val skipSelfVerify: Boolean = false,
    )

    /**
     * Denoise statistics (mirrors rawjxl_oppo_denoise_info).
     * [stageMs] layout: [shift, model(field), profile, inverse, floor, pack, verify, total].
     */
    class DenoiseInfo(
        val mode: Int,                  // 0 = passthrough(clean==orig), 1 = profile(predictor=1), 2 = field(predictor=0)
        val predictor: Int,             // payload predictor byte (0 or 1)
        val sinId: Int,                 // 0=ieee32, 1=adreno840, 2=mali, 3=x7u_750
        val cfaId: Int,
        val isX7u: Boolean,
        val codec: Int,                 // 0 = sparse, 1 = dense
        val fallbackReason: Int,        // 0 none, 1 size, 2 gen, 3 X7U black level, 4 X7U phase, 5 corr<0.08, 6 profile->field, 7 self-check fallback
        val gen: String,
        val profileTag: String,
        val shift: Double,
        val correlation: Double,
        val params: DoubleArray,
        val payloadSize: Long,
        val diffPixels: Long,
        val floorTouched: Long,
        val stageMs: DoubleArray,
    )

    /** Result of forward denoise: denoised Bayer [clean] plus RMAXBAY2 [payload] (with RawMaxCompact\0 owner prefix). */
    data class DenoiseResult(val clean: ShortArray, val payload: ByteArray, val info: DenoiseInfo)

    /** Result of high-quality FP16 forward denoise: IEEE-754 binary16 [pixels] when [isFp16] is true, else uint16. */
    data class DenoiseFp16Result(
        val pixels: ShortArray,
        val isFp16: Boolean,
        val payload: ByteArray,
        val info: DenoiseInfo,
    )

    /** Options for one-step OPPO denoise + JXL -d 0 repack (maps to rawjxl_oppo_dng_options). */
    data class OppoDngOptions(
        val jxlEffort: Int = 2,             // 1..4; default 2 (near libjxl -e 10 ratio with much lower runtime)
        val jxlGroupShift: Int = 1,         // group_dim = 128 << group_shift: 1 = 256px, 2 = 512px, 3 = 1024px (default 1)
        val rowInterleave: Int = 2,         // 2 = 2x2 S raster (best ratio), 1 = 1x1 Bayer, -1 = inherit input
        val colInterleave: Int = 2,         // 2 = 2x2 (default), 1 = 1x1, -1 = inherit input
        // true: keep previews in DNG; false: drop SubIFD preview (IFD0 thumbnail stays in IFD0 for DNG validity),
        //       writing it to externalPreviewFd/externalPreviewPath when provided. fd/path are never closed.
        val keepPreviewsInDng: Boolean = false,
        val externalPreviewFd: Int = -1,    // >=3 receives largest SubIFD preview JPEG bytes; fd ownership stays with caller
        val externalPreviewPath: String? = null,
        val numThreads: Int = 0,
        val cfaIdOverride: Int = -1,        // -1 = auto from CFAPattern, 0..3 override
    )

    /**
     * Result of [oppoDenoiseDngFd].
     * [timingMs] layout: [decodeMs, writeMs, e2eMs].
     */
    class OppoDngInfo(
        val denoise: DenoiseInfo,
        val rawWidth: Int,
        val rawHeight: Int,
        val inputCompression: Int,
        val alreadyHadPayload: Boolean,
        val rowInterleave: Int,
        val colInterleave: Int,
        val timingMs: DoubleArray,
    )

    companion object {
        init {
            System.loadLibrary("rawjxl_jni")
        }

        @JvmStatic external fun version(): String
        @JvmStatic external fun lastError(): String
        @JvmStatic external fun setNumThreads(numThreads: Int)
        @JvmStatic external fun getNumThreads(): Int
        @JvmStatic external fun closeFd(fd: Int)

        /** Encode 16-bit single-channel (or pre-arranged CFA S-grid) pixels to a bare JXL codestream (FF 0A ...). */
        @JvmStatic external fun encodeU16(
            src: ShortArray, srcStride: Int, srcW: Int, srcH: Int,
            outW: Int, outH: Int, effort: Int, maxLeaves: Int, groupShift: Int, edgeMode: Int,
        ): ByteArray

        /**
         * Write JXL DNG 1.7.1 to an already-open seekable file descriptor (local file or SAF ParcelFileDescriptor).
         * Caller retains ownership of [outFd] (native code writes with pwrite + ftruncate and never closes it).
         */
        @JvmStatic external fun writeDngFd(opts: WriteOptions, pixels: ShortArray, stridePixels: Int, outFd: Int)

        /** Write verified integer Bayer samples in camera-style lossless JPEG-92 tiles. */
        @JvmStatic external fun writeLjpegFd(opts: WriteOptions, pixels: ShortArray, stridePixels: Int, outFd: Int)

        /** Write JXL DNG 1.7.1 to a filesystem path, opening and closing the file internally. */
        @JvmStatic external fun writeDngPath(opts: WriteOptions, pixels: ShortArray, stridePixels: Int, path: String)

        /** Write FP16 lossless JXL DNG 1.7.1 (SampleFormat=3, BitsPerSample=16, WhiteLevel=1) to fd. */
        @JvmStatic external fun writeDngFp16Fd(opts: WriteOptions, fp16Bits: ShortArray, stridePixels: Int, outFd: Int)

        /** Write FP16 lossless JXL DNG 1.7.1 to a filesystem path. */
        @JvmStatic external fun writeDngFp16Path(opts: WriteOptions, fp16Bits: ShortArray, stridePixels: Int, path: String)

        /**
         * Repack an existing LJPEG-92 (Compression=7) or uncompressed (Compression=1) DNG to JXL DNG 1.7.1.
         * Input already JXL returns UNSUPPORTED (-7) by design (core omits JXL decoder to stay tiny).
         */
        @JvmStatic external fun repackFd(inFd: Int, outFd: Int, opts: RepackOptions)

        @JvmStatic external fun repackPath(inPath: String, outPath: String, opts: RepackOptions)

        @JvmStatic external fun inspectFd(fd: Int): DngInfo
        @JvmStatic external fun inspectPath(path: String): DngInfo

        @JvmStatic external fun readPrivateFd(fd: Int): ByteArray
        @JvmStatic external fun readPrivatePath(path: String): ByteArray

        /** Decode RAW from a Compression=1 or Compression=7 (LJPEG) DNG. JXL input returns UNSUPPORTED by design. */
        @JvmStatic external fun readRawU16Fd(fd: Int): RawImage

        /** Decode RAW from Compression=1, 7 (LJPEG-92), or 52546 (lossless JXL uint16 or FP16). */
        @JvmStatic external fun readRawAnyFd(fd: Int): RawImageEx

        @JvmStatic external fun extractPreviewsFd(fd: Int): Array<OwnedPreview>
        @JvmStatic external fun extractPreviewsPath(path: String): Array<OwnedPreview>

        @JvmStatic external fun collectTagsFd(fd: Int): TagBundle
        @JvmStatic external fun collectTagsPath(path: String): TagBundle

        /**
         * Bit-exact OPPO recovery (--restore direction): clean Bayer + DNGPrivateData bytes -> original Bayer.
         * Payload may include "RawMaxCompact\0" owner prefix, RMAXAPP2 frame wrapper, or bare RMAXBAY1/RMAXBAY2 header.
         * Verifies SHA-256 of restored pixels against orig_sha inside payload; throws RawJxlException(-6) on mismatch.
         * NOTE: pure CPU fixed-point/IEEE path — unlike macOS Python Metal GPU emulation, it matches native Adreno840 SHA.
         */
        @JvmStatic external fun oppoRestore(clean: ShortArray, width: Int, height: Int, payload: ByteArray): RestoreResult

        /** Bit-exact OPPO recovery from IEEE-754 binary16 FP16 Bayer + RMAXFP16 or RMAXBAY2 payload. */
        @JvmStatic external fun oppoRestoreFp16(fp16Bits: ShortArray, width: Int, height: Int, payload: ByteArray): RestoreResult

        /**
         * Forward OPPO reversible denoise on logical Bayer pixels: orig -> clean + RMAXBAY2 payload.
         * Self-verifies orig recovery unless [DenoiseOptions.skipSelfVerify] is true; on failure or model miss
         * falls back to lossless passthrough (mode=0, clean == orig). Reversible with [oppoRestore]:
         * restore(clean, payload) == orig bit-for-bit. Caller retains ownership of returned arrays (JVM GC).
         */
        @JvmStatic external fun oppoDenoise(orig: ShortArray, width: Int, height: Int, opts: DenoiseOptions): DenoiseResult

        /**
         * High-quality FP16 forward reversible denoise:
         * Runs cross-device auto noise-field & RGB fit + shadowFloat (<32 DN) sub-integer refinement -> FP16 + compact RMAXFP16 payload.
         * Falls back to uint16 ([DenoiseFp16Result.isFp16] == false) when passthrough (mode=0) or field fallback (mode=2).
         */
        @JvmStatic external fun oppoDenoiseFp16(orig: ShortArray, width: Int, height: Int, opts: DenoiseOptions): DenoiseFp16Result

        /**
         * One-step DNG pipeline: LJPEG/uncompressed OPPO DNG (in_fd) -> reversible OPPO denoise ->
         * JXL -d 0 (mathematically lossless for clean) DNG 1.7.1 with embedded RMAXBAY2 payload in IFD0
         * DNGPrivateData, plus optional external preview extraction.
         * Input DNGs that already contain an RMAXBAY payload are repacked without re-denoising (alreadyHadPayload=true).
         * Input DNGs with JXL compression (52546) are rejected with UNSUPPORTED (-7). Never closes caller fds.
         */
        @JvmStatic external fun oppoDenoiseDngFd(inFd: Int, outFd: Int, opts: OppoDngOptions): OppoDngInfo
    }
}
