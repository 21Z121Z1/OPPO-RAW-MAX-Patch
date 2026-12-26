/*
 * rawjxl-android-core — Lightweight RAW JPEG XL + DNG 1.7.1 + OPPO recovery core library.
 *
 * Pure C/C++17 core designed for Android (arm64-v8a, API 30+, 16KB page aligned) and host testing.
 * - Self-contained encoder: self-developed v6 jxl_max_enc (modular lossless math coding, NO libjxl needed to encode).
 * - DNG 1.7.1 writer: multi-tile or single-tile bare JXL (FF 0A) codestreams, RIF/CIF interleave, edge padding,
 *   streaming positional writes (fd / SAF ParcelFileDescriptor / custom sink), preview separation,
 *   DNGPrivateData (tag 50740 in IFD0), and NewRawImageDigest (tag 51111 in IFD0, Adobe JXL compressed-stream MD5 rule).
 * - OPPO recovery: deterministic bit-exact --restore direction (clean Bayer + recovery payload -> original Bayer)
 *   for v1 (RMAXBAY1) and v2 (RMAXBAY2) payloads, using pure IEEE-754 arithmetic with hardware FMA semantics only
 *   where explicitly specified.
 *
 * SPDX-License-Identifier: Apache-2.0
 */
#ifndef RAWJXL_H_
#define RAWJXL_H_

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#if defined(_WIN32)
#define RAWJXL_API __declspec(dllexport)
#else
#define RAWJXL_API __attribute__((visibility("default")))
#endif

/* Error / status codes (returned as int32_t; 0 == success). */
enum {
    RAWJXL_OK = 0,
    RAWJXL_ERR_INVALID_ARG = -1,
    RAWJXL_ERR_NOMEM = -2,
    RAWJXL_ERR_ENCODE = -3,
    RAWJXL_ERR_IO = -4,
    RAWJXL_ERR_FORMAT = -5,
    RAWJXL_ERR_DIGEST = -6,
    RAWJXL_ERR_UNSUPPORTED = -7,
    RAWJXL_ERR_TRANSFORM = -8,
    RAWJXL_ERR_TOO_LARGE = -9
};

/* Edge padding mode for tiles whose right/bottom extends past ImageWidth/ImageLength.
 * Readers (Adobe DNG SDK dng_ifd::TileArea / dng_read_image) read full TileWidth x TileLength from the JXL stream,
 * then crop to the image bounds. Both modes give identical logical pixels. */
enum {
    RAWJXL_EDGE_REPEAT = 0, /* repeat last valid column/row (default; slightly better compression) */
    RAWJXL_EDGE_ZERO = 1    /* zero fill (what Adobe DNG writer uses for lossless JXL) */
};

/* Digest policy for NewRawImageDigest (tag 51111 / 0xC7A7), written in IFD 0 per DNG spec (Usage IFD 0).
 * Adobe SDK places JXL (Compression=52546) in RawLossyCompressedImage and stores/compares the digest of
 * concatenated per-tile compressed-byte MD5s: md5(concat(md5(jxl_tile_bytes))).
 * Verified with Adobe SDK 1.7.1 dng_validate (0 digest errors) and DNG Converter 16.5 (-u pixel diff = 0). */
enum {
    RAWJXL_DIGEST_JXL_TILE_MD5 = 0, /* default: Adobe's official JXL rule */
    RAWJXL_DIGEST_OMIT = 1          /* omit 0xC7A7 entirely (Optional per spec; also passes dng_validate) */
};

/* TIFF tag types (for rawjxl_tag passthrough). Value bytes in rawjxl_tag.data MUST be little-endian. */
enum {
    RAWJXL_TT_BYTE = 1,
    RAWJXL_TT_ASCII = 2,
    RAWJXL_TT_SHORT = 3,
    RAWJXL_TT_LONG = 4,
    RAWJXL_TT_RATIONAL = 5,
    RAWJXL_TT_SBYTE = 6,
    RAWJXL_TT_UNDEFINED = 7,
    RAWJXL_TT_SSHORT = 8,
    RAWJXL_TT_SLONG = 9,
    RAWJXL_TT_SRATIONAL = 10,
    RAWJXL_TT_FLOAT = 11,
    RAWJXL_TT_DOUBLE = 12,
    RAWJXL_TT_IFD = 13
};

typedef struct rawjxl_tag {
    uint16_t tag;
    uint16_t type;
    uint32_t count;
    const uint8_t* data; /* count * type_size bytes, little-endian; inlined by writer if <=4 bytes */
} rawjxl_tag;

/* Positional write callback (like pwrite). Return 0 on success, non-zero to abort. */
typedef int32_t (*rawjxl_write_at_fn)(void* user, uint64_t offset, const uint8_t* data, size_t size);
typedef struct rawjxl_sink {
    void* user;
    rawjxl_write_at_fn write_at;
} rawjxl_sink;

typedef struct rawjxl_encode_options {
    uint32_t struct_size; /* set to sizeof(rawjxl_encode_options); 0 treated as current size */
    int32_t effort;       /* v6 effort 0..4 (all JXL -d 0 modular lossless): 0 fastest, 1 fast, 2 recommended near-e10 (wp, max_leaves=300), 3..4 max_leaves=450 (tiny gain); default 2 */
    int32_t max_leaves;   /* 0 = auto by effort (8/16/64/128); default 0 */
    int32_t group_shift;  /* JXL group shift 0..3: group_dim = 128 << group_shift. 1 -> 256px (default), 0 -> 128px.
                             NOTE: 0 is a valid explicit setting; pass -1 (not 0) to select default 1 from a zeroed struct. */
    int32_t edge_mode;    /* RAWJXL_EDGE_REPEAT (0, default) or RAWJXL_EDGE_ZERO (1) */
} rawjxl_encode_options;

/* Preview image bytes to embed. Caller supplies already-encoded bytes (JPEG, uncompressed RGB, or JXL) —
 * the core library deliberately contains NO JPEG lossy encoder (keeps binary tiny). */
typedef struct rawjxl_image_blob {
    uint32_t width;
    uint32_t height;
    uint16_t bits_per_sample;    /* 8 for JPEG, 8 or 16 for uncompressed, 16 for JXL */
    uint16_t compression;        /* 1 = uncompressed strips, 6/7 = JPEG single strip (data is one JPEG image), 52546 = JXL */
    uint16_t samples_per_pixel;  /* 1 or 3 */
    uint16_t photometric;        /* 2 = RGB, 1 = BlackIsZero, 6 = YCbCr (typical JPEG), 32803 = CFA (not for preview) */
    uint32_t new_subfile_type;   /* 1 = reduced-resolution preview (default if 0 for previews); 0 only for RAW in IFD0 */
    const uint8_t* data;
    size_t size;
} rawjxl_image_blob;

typedef struct rawjxl_dng_write_options {
    uint32_t struct_size;         /* set to sizeof(rawjxl_dng_write_options); 0 treated as current size */
    uint32_t width;               /* logical RAW width */
    uint32_t height;              /* logical RAW height */
    uint32_t tile_width;          /* 0 (auto) -> Adobe FindTileSize(1024*1024) formula (e.g. 688 on 4096-wide RAW; keeps tiles under Adobe's 1 MiB parallel-decode threshold). */
    uint32_t tile_length;         /* 0 -> auto formula if tile_width also 0; otherwise square from tile_width. */
    uint32_t row_interleave;      /* RowInterleaveFactor: 1 (default, no tag) or 2; in rawjxl_dng_repack_fd 0 = inherit from input */
    uint32_t col_interleave;      /* ColumnInterleaveFactor: 1 (default, no tag; requires DNGBackwardVersion >= 1.7.1.0 when >1) or 2; repack 0 = inherit */
    uint16_t bits_per_sample_tag; /* TIFF BitsPerSample tag value (e.g. 12 or 16); JXL stream itself is 16-bit gray. 0 -> 16. */
    uint16_t photometric;         /* default 32803 (CFA) if 0 */
    int32_t raw_in_ifd0;          /* 0: RAW in SubIFD when ifd0_image != NULL, else auto-promoted to IFD0 (pixel-less IFD0 is invalid in DNG). 1: RAW directly in IFD0. */

    /* JXL encoding parameters */
    int32_t effort;               /* 0..4 (all -d 0 mathematical lossless): 0 fastest, 1 fast, 2 recommended sweet spot near libjxl e10 size, 3..4 marginal size gain for extra time; <0 or >4 -> 2.
                                     CAUTION: a plain memset(0) leaves effort=0 and group_shift=0; set both explicitly. */
    int32_t max_leaves;           /* 0 = auto by effort */
    int32_t group_shift;          /* 1 -> 256px groups (recommended default), 0 -> 128px groups; pass -1 or >3 for default 1 */
    int32_t edge_mode;            /* 0 repeat, 1 zero */
    int32_t num_threads;          /* threads for internal JXL group parallelism: 0 = inherit global, 1 = serial, N >= 2 */
    int32_t digest_policy;        /* RAWJXL_DIGEST_JXL_TILE_MD5 (0) or RAWJXL_DIGEST_OMIT (1) */
    int32_t include_jxl_meta_tags;/* if non-zero, also write JXLEffort (52554 LONG) hint derived from effort */

    /* Preview layout (DNG 1.7.1 forbids a pixel-less IFD0: every IFD requires NewSubFileType, dimensions and strips/tiles):
     * - ifd0_image != NULL and raw_in_ifd0 == 0: IFD0 = ifd0_image (thumbnail/preview, NewSubFileType normalized to 1), RAW in SubIFD.
     * - ifd0_image == NULL (regardless of raw_in_ifd0): RAW is placed directly in IFD0 (NewSubFileType = 0) so no IFD0 thumbnail is
     *   embedded (ideal when preview is saved externally). DNGPrivateData (50740) and NewRawImageDigest (51111) are always written
     *   to IFD0, matching DNG spec Usage = IFD 0 and rawmax_inverse_all.py lookup.
     * - extra_preview != NULL: embedded as an additional preview SubIFD (NewSubFileType=1). Pass NULL to keep large/full-res
     *   preview OUTSIDE the DNG (preview separation / --extract-preview equivalent). */
    const rawjxl_image_blob* ifd0_image;
    const rawjxl_image_blob* extra_preview;
    int32_t include_exif_subifd;  /* if non-zero and exif_ifd_tags non-empty, create ExifIFD (tag 34665 in IFD0 pointing to it) */

    /* Metadata passthrough (raw little-endian tag values). Structural/pixel/DNG-version/offset tags owned by the writer
     * are ignored here automatically to prevent duplicate or conflicting tags. Tag lists are sorted by tag ID. */
    const rawjxl_tag* ifd0_extra_tags;
    uint32_t ifd0_extra_count;
    const rawjxl_tag* raw_extra_tags;
    uint32_t raw_extra_count;
    const rawjxl_tag* preview_extra_tags;
    uint32_t preview_extra_count;
    const rawjxl_tag* exif_ifd_tags;
    uint32_t exif_ifd_count;

    /* DNGPrivateData (tag 50740, type BYTE) written in IFD 0.
     * If private_owner != NULL (a C string without embedded NUL, e.g. "RawMaxCompact"), the tag value is
     * private_owner + '\0' + private_data[0..private_data_size]. Setting private_owner = "RawMaxCompact" makes
     * RawMax / rawmax_inverse_all.py --restore able to read it directly.
     * If private_owner == NULL, private_data bytes are written verbatim. */
    const char* private_owner;
    const uint8_t* private_data;
    size_t private_data_size;

    /* Optional Bayer transform hook, run BEFORE any output bytes are written (all-or-nothing on failure).
     * Use this to plug an external OPPO denoiser / GPU pipeline on Android: src -> dst (both width*height u16).
     * Return 0 on success, non-zero to abort without touching the output sink. */
    int32_t (*transform_bayer)(void* user, const uint16_t* src, uint16_t* dst, uint32_t width, uint32_t height);
    void* transform_user;
} rawjxl_dng_write_options;

/* Inspect summary of a classic TIFF / BigTIFF DNG (little or big endian input supported by reader). */
typedef struct rawjxl_dng_info {
    uint32_t width;
    uint32_t height;
    uint32_t compression;         /* RAW IFD Compression tag (1, 7, 52546, ...) */
    uint32_t photometric;
    uint32_t bits_per_sample;
    uint32_t tile_width;          /* 0 if strip-based */
    uint32_t tile_length;
    uint32_t row_interleave;      /* 1 if absent */
    uint32_t col_interleave;      /* 1 if absent */
    uint32_t raw_is_ifd0;         /* 1 if RAW is IFD0, else 0 */
    uint32_t has_private_data;    /* non-zero if IFD0 has DNGPrivateData (50740) */
    uint32_t has_new_raw_digest;  /* non-zero if IFD0 has NewRawImageDigest (51111) */
    uint32_t has_linearization_table;
    uint32_t sample_format;       /* RAW IFD SampleFormat tag (1 = uint, 3 = IEEE float); 1 if absent */
} rawjxl_dng_info;

/* Extracted preview blob owned by the library (free via rawjxl_free_preview_blobs). */
typedef struct rawjxl_owned_blob {
    rawjxl_image_blob view; /* view.data points to owned byte buffer */
    uint32_t source_kind;   /* 0 = IFD0, 1 = SubIFD, 2 = next IFD chain */
    uint32_t is_jpeg;       /* 1 if bytes start with FF D8 */
} rawjxl_owned_blob;

/* ---------------- Version, errors, thread control ---------------- */

RAWJXL_API const char* rawjxl_version_string(void);
RAWJXL_API const char* rawjxl_last_error(void); /* thread-local message, empty string when none */
RAWJXL_API void rawjxl_set_num_threads(int num_threads); /* 0 = auto (min(8, hw_concurrency)), 1 = serial */
RAWJXL_API int32_t rawjxl_get_num_threads(void);         /* effective thread count (1..64) */
RAWJXL_API void rawjxl_free(void* ptr);

/* ---------------- Pure JXL encoding (bare codestream starting FF 0A) ---------------- */

/* Encode 16-bit grayscale image into a BARE JXL codestream (FF 0A ...), single channel 16-bit.
 * The encoded codestream dimensions are always (out_w, out_h), padded from (src_w, src_h) using opt->edge_mode.
 * For CFA 2x2 interleaved DNG, first arrange the whole stored raster (or let rawjxl_dng_write_* do it directly per tile)
 * and pass the S-tile pixels here with cfa_interleave = 0 (v6 internal quadrant pack equivalent).
 * On success returns RAWJXL_OK and sets *out_data (free with rawjxl_free) and *out_size. */
RAWJXL_API int32_t rawjxl_encode_u16_pad(const uint16_t* src, size_t src_stride_pixels,
                                         uint32_t src_w, uint32_t src_h,
                                         uint32_t out_w, uint32_t out_h,
                                         const rawjxl_encode_options* opt,
                                         uint8_t** out_data, size_t* out_size);

/* ---------------- DNG 1.7.1 streaming writer ---------------- */

/* Write a complete DNG 1.7.1 file whose RAW IFD uses Compression=52546 (JPEG XL lossless) via positional sink.
 * Only one tile's pixel buffer is allocated at a time (O(tile_width * tile_length) RAM).
 * Writes IFD 0 (and optional preview SubIFD / ExifIFD) and RAW IFD with 4-byte aligned offsets. */
RAWJXL_API int32_t rawjxl_dng_write_u16(const rawjxl_dng_write_options* opt,
                                        const uint16_t* pixels, size_t stride_pixels,
                                        rawjxl_sink sink);

/* Convenience wrapper over rawjxl_dng_write_u16 using pwrite() on a seekable fd
 * (works with local files and Android SAF ParcelFileDescriptor from MediaStore / FileProvider).
 * Also calls ftruncate() on out_fd to final size. Does NOT close out_fd. */
RAWJXL_API int32_t rawjxl_dng_write_fd(const rawjxl_dng_write_options* opt,
                                       const uint16_t* pixels, size_t stride_pixels, int out_fd);

/* Write a DNG 1.7.1 file whose RAW IFD stores IEEE-754 binary16 (FP16) samples normalized to [0, 1]
 * using lossless JPEG XL (Compression=52546, SampleFormat=3, BitsPerSample=16, WhiteLevel=1).
 * `fp16_bits` holds width*height IEEE-754 binary16 bit patterns in logical Bayer order.
 * Encoded natively by self-developed v7-fast JXL Modular FP16 encoder using `opt->effort` (0..4).
 * Also calls ftruncate() on out_fd to final size. Does NOT close out_fd. */
RAWJXL_API int32_t rawjxl_dng_write_fp16_fd(const rawjxl_dng_write_options* opt,
                                            const uint16_t* fp16_bits, size_t stride_pixels, int out_fd);

/* Lossless JPEG-92 in 256 x 256 Bayer tiles. Accepts restored integer samples only. */
RAWJXL_API int32_t rawjxl_dng_write_ljpeg_fd(const rawjxl_dng_write_options* opt,
                                            const uint16_t* pixels, size_t stride_pixels, int out_fd);

/* Memory-buffer variant (allocates output with malloc; free with rawjxl_free). */
RAWJXL_API int32_t rawjxl_dng_write_buffer(const rawjxl_dng_write_options* opt,
                                           const uint16_t* pixels, size_t stride_pixels,
                                           uint8_t** out_data, size_t* out_size);

/* Repack an existing uncompressed (Compression=1) or LJPEG-92 lossless (Compression=7) DNG into a JXL DNG 1.7.1.
 * Automatically copies non-structural camera/color tags (IFD0/RAW), ExifIFD tags, DNGPrivateData (unless replaced),
 * and handles previews according to parameters:
 *   - Standard two-preview input (IFD0 thumbnail + SubIFD full preview): input's IFD0 preview is kept in IFD0
 *     (unless opt->write.ifd0_image overrides it) so IFD0 is never pixel-less; RAW stays in a SubIFD.
 *   - keep_previews_in_dng = 1 (default) and no external target: also embeds the largest input SubIFD preview
 *     as an extra preview SubIFD (NewSubFileType=1).
 *   - external_preview_path != NULL (and largest SubIFD preview exists): writes largest preview bytes to that path
 *     and additional SubIFD previews to "<stem>_<i><ext>"; omits SubIFD previews from the DNG; keeps IFD0 thumbnail.
 *   - external_preview_fd >= 0 (and largest SubIFD preview exists): writes largest SubIFD preview bytes at offset 0
 *     with pwrite() and ftruncate()s that fd (does NOT close it); omits SubIFD previews from the DNG.
 *     ALWAYS pass -1 (never leave 0 from memset!) when you do not want fd 0 (stdin) to be written!
 *   - IFD0-only-preview input (no SubIFD preview, RAW not already in IFD0, opt->write.ifd0_image == NULL) with
 *     keep_previews_in_dng == 0 AND an external target: writes that IFD0 preview externally and promotes RAW to
 *     IFD0 (NewSubFileType=0) so IFD0 is never pixel-less.
 *   - keep_previews_in_dng = 0 with external_preview_fd == -1 and external_preview_path == NULL: drops extra
 *     SubIFD previews without saving them (IFD0 thumbnail is still kept when present in input).
 * RAW decoding supports Compression=1 (strips/tiles) and Compression=7 (LJPEG-92 SOF3 single-strip tiles or strips),
 * and applies de-interleaving if input RIF/CIF != 1. Input already-JXL (Compression=52546) returns RAWJXL_ERR_UNSUPPORTED
 * (decode with libjxl / Adobe SDK first — kept out of the lightweight core on purpose). */
typedef struct rawjxl_repack_options {
    uint32_t struct_size;
    rawjxl_dng_write_options write; /* width/height overridden from input RAW IFD; encoding/preview/DNGPrivateData options honored */
    int32_t keep_previews_in_dng;   /* set 1 to keep input SubIFD preview in DNG; 0 omits it. Set struct_size = sizeof(...). */
    int32_t keep_private_data;      /* default 1; if write.private_data != NULL, write.private_data takes precedence */
    int32_t external_preview_fd;    /* ALWAYS set -1 for none (memset 0 leaves fd=0=stdin!); >= 0 writes largest preview */
    const char* external_preview_path; /* NULL or file path for largest preview (extension auto if NULL uses ".jpg") */
} rawjxl_repack_options;

RAWJXL_API int32_t rawjxl_dng_repack_fd(int in_fd, int out_fd, const rawjxl_repack_options* opt);

/* ---------------- TIFF / DNG reader helpers (no libtiff needed) ---------------- */

RAWJXL_API int32_t rawjxl_dng_inspect_fd(int fd, rawjxl_dng_info* info);

/* Decode RAW IFD of a Compression=1 or Compression=7 (LJPEG-92) DNG into logical (un-interleaved) uint16 W*H pixels.
 * Output is malloc'd; free with rawjxl_free. */
RAWJXL_API int32_t rawjxl_dng_read_raw_u16_fd(int fd, uint16_t** out_pixels, uint32_t* out_w, uint32_t* out_h);

/* Decode RAW IFD of Compression=1, 7 (LJPEG-92), or 52546 (lossless JXL uint16 or FP16) into logical W*H 16-bit units.
 * When SampleFormat==3 (FP16), `*out_sample_format` is set to 3 and `*out_pixels` holds IEEE-754 binary16 bit patterns;
 * otherwise `*out_sample_format` is set to 1 and `*out_pixels` holds uint16 Bayer samples. Free with rawjxl_free. */
RAWJXL_API int32_t rawjxl_dng_read_raw_any_fd(int fd, uint16_t** out_pixels, uint32_t* out_w, uint32_t* out_h,
                                              uint32_t* out_sample_format);

/* Read DNGPrivateData (tag 50740) from IFD0 into a malloc'd buffer (free with rawjxl_free). Returns RAWJXL_ERR_FORMAT if absent. */
RAWJXL_API int32_t rawjxl_dng_read_private_fd(int fd, uint8_t** out_data, size_t* out_size);

/* Extract IFD0 preview + preview SubIFD/IFD images into malloc'd descriptors. Free with rawjxl_free_preview_blobs. */
RAWJXL_API int32_t rawjxl_dng_extract_previews_fd(int fd, rawjxl_owned_blob** out_blobs, uint32_t* out_count);
RAWJXL_API void rawjxl_free_preview_blobs(rawjxl_owned_blob* blobs, uint32_t count);

/* Collect safe metadata tags (little-endian values) from an existing DNG so you can pass them to rawjxl_dng_write_*.
 * Strips structural/pixel/offset-owned tags. Tag values are owned by library; free with rawjxl_free_tags. */
RAWJXL_API int32_t rawjxl_dng_collect_tags_fd(int fd,
                                              rawjxl_tag** out_ifd0_tags, uint32_t* out_ifd0_count,
                                              rawjxl_tag** out_raw_tags, uint32_t* out_raw_count,
                                              rawjxl_tag** out_exif_tags, uint32_t* out_exif_count);
RAWJXL_API void rawjxl_free_tags(rawjxl_tag* tags, uint32_t count);

/* ---------------- OPPO deterministic recovery (restore original Bayer) ---------------- */

/* Bit-exact restore (--restore direction) from clean Bayer + DNGPrivateData tag bytes.
 * `payload` is the full DNGPrivateData tag byte array (either starting with "RawMaxCompact\0" owner string,
 * or frame-wrapped "RawMaxCompact\0RMAXAPP2...", or starting directly with "RMAXBAY1"/"RMAXBAY2" magic for convenience).
 * Requires width*height == header (w,h), all even, w*h <= 2^26.
 * Reconstructs original Bayer into out_orig (may alias clean), and checks SHA-256 of little-endian output bytes
 * against orig_sha recorded in payload; returns RAWJXL_ERR_DIGEST on mismatch.
 * If out_sha256_hex != NULL (buffer of at least 65 bytes), writes lowercase hex of computed SHA-256 (or "" on early error). */
RAWJXL_API int32_t rawjxl_oppo_restore_u16(const uint16_t* clean, uint16_t* out_orig,
                                           uint32_t width, uint32_t height,
                                           const uint8_t* payload, size_t payload_size,
                                           char* out_sha256_hex);

/* Bit-exact restore from IEEE-754 FP16 (binary16, normalized [0, 1]) Bayer + DNGPrivateData tag bytes.
 * Supports both compact two-stage RMAXFP16 payloads (bucket refinement -> exact clean_u16 -> RMAXBAY2)
 * and legacy RMAXBAY2 payloads (rounds fp16 * 65535.0f to uint16 then restores).
 * Verifies SHA-256 of restored original Bayer against orig_sha inside payload. */
RAWJXL_API int32_t rawjxl_oppo_restore_fp16(const uint16_t* fp16_bits, uint16_t* out_orig,
                                            uint32_t width, uint32_t height,
                                            const uint8_t* payload, size_t payload_size,
                                            char* out_sha256_hex);


/* -------------------------------------------------------------------------
 * OPPO RAW MAX forward reversible denoise (phone-side --inverse direction)
 * + fast -d 0 JXL DNG packing with RMAXBAY2 payload & preview separation.
 *
 * Mathematical reversibility model (identical to rawmax_inverse_all.py):
 *   orig = denoised clean Bayer + residuals stored in RMAXBAY2 payload.
 *   For every pixel, err = orig - guess(clean) where guess() is the exact same
 *   deterministic predictor used by rawjxl_oppo_restore_u16; all non-zero
 *   residuals (positions + signed values) are zlib-compressed into payload
 *   with SHA-256(clean) and SHA-256(orig) bound inside the header.
 *   Therefore round-trip restore is guaranteed bit-exact for ANY input Bayer
 *   (and self-verified inside rawjxl_oppo_denoise_u16 unless skip_self_verify=1).
 *
 * Lossless scope:
 *   - rawjxl_oppo_restore_u16(clean, payload) == orig bit-for-bit (no loss).
 *   - clean -> JXL (any effort 0..4) is JXL modular distance=0 mathematical lossless on clean.
 *     (Meaning: djxl(JXL(clean)) == clean bit-for-bit. Restoring camera orig additionally
 *      requires the tag-50740 RMAXBAY2 payload; JXL alone stores denoised clean pixels.)
 *   - Combined "denoise + JXL -d 0 + restore" is 100% lossless on original orig.
 * ------------------------------------------------------------------------- */
typedef struct rawjxl_oppo_denoise_options {
    uint32_t struct_size;             /* sizeof(rawjxl_oppo_denoise_options); 0 tolerated if fully zeroed */
    const char* make;                 /* TIFF Make (0x010F); NULL/"" accepted as OPPO */
    const char* model;                /* TIFF Model (0x0110), e.g. "OPPO Find X9 Ultra" or "PMA110" */
    const char* unique_camera_model;  /* DNG UniqueCameraModel (0xC614), optional NULL */
    const char* force_gen;            /* optional override "X7U"/"X8U"/"X9"/"X9U"/"OTHER" (NULL = detect) */
    double focal_mm;                  /* EXIF FocalLength in mm; 0.0 if unknown */
    uint32_t white_level;             /* RAW IFD WhiteLevel (0xC61D); 0 if unknown (lens presets require 65535) */
    int32_t zero_black_level;         /* 1 = camera BlackLevel is zero; 0 = non-zero/unknown */
    int32_t cfa_id;                   /* 0=RGGB,1=GRBG,2=GBRG,3=BGGR; -1 to read cfa_pattern */
    const char* cfa_pattern;          /* optional "RGGB"/"GRBG"/"GBRG"/"BGGR" when cfa_id out of range */
    int32_t force_branch;             /* 0=auto (process_one rules), 1=force profile attempt, 2=force predictor=0 field, 3=force X7U */
    int32_t disable_hw_sin;           /* 0 (default) = allow adreno840 model; 1 = disable */
    int32_t num_threads;              /* 0 = global (default), 1 = serial, N>=2 = N threads (scoped to this call only) */
    int32_t skip_self_verify;         /* 0 (default) = verify restore(clean, payload) == orig before returning */
} rawjxl_oppo_denoise_options;

typedef struct rawjxl_oppo_denoise_info {
    int32_t mode;            /* 0 = lossless passthrough (clean == orig, params=0), 1 = profile predictor=1, 2 = field predictor=0 */
    int32_t predictor;       /* 0 or 1 (payload byte) */
    int32_t sin_id;          /* 0=ieee32, 1=adreno840, 2=mali, 3=x7u_750 */
    int32_t cfa_id;          /* 0=RGGB..3=BGGR */
    int32_t is_x7u;          /* 0 or 1 */
    int32_t codec;           /* 0 = sparse, 1 = dense */
    int32_t fallback_reason; /* 0 none, 1 size out of [2MP, 2^26], 2 gen unsupported, 3 X7U black level, 4 X7U phase check failed,
                                5 max correlation < 0.08, 6 profile not matched -> field fit, 7 self-check fallback */
    char gen[16];            /* "X7U"/"X8U"/"X9"/"X9U"/"OTHER" */
    char profile_tag[32];    /* matched preset name (e.g. "X9U_Tele2") or "frame_rgb", or "" */
    double shift;
    double correlation;
    double params[8];
    uint64_t payload_size;
    uint64_t diff_pixels;        /* count of pixels where clean != orig */
    uint64_t floor_touched;      /* pixels modified by floor restoration */
    double shift_ms, model_ms, profile_ms, inverse_ms, floor_ms, pack_ms, verify_ms, total_ms;
} rawjxl_oppo_denoise_info;

/* Denoise orig (width*height uint16 logical Bayer, width & height must be >=2 even) into out_clean and malloc payload.
 * out_clean and orig may be the same pointer (in-place denoise). Free *out_payload with rawjxl_free().
 * info may be NULL. Returns RAWJXL_OK (0) or negative RAWJXL_ERR_* code. */
RAWJXL_API int32_t rawjxl_oppo_denoise_u16(const uint16_t* orig, uint16_t* out_clean,
                                           uint32_t width, uint32_t height,
                                           const rawjxl_oppo_denoise_options* opt,
                                           uint8_t** out_payload, size_t* out_payload_size,
                                           rawjxl_oppo_denoise_info* info);

/* High-quality FP16 forward reversible denoise:
 * Runs cross-device auto noise-field & RGB fit; when profile denoise (mode==1) succeeds, computes sub-integer
 * shadowFloat refinement (< 32 DN, bounded within clean +/- 0.49 DN), converts to IEEE-754 binary16 normalized [0, 1]
 * into `out_pixels` (sets `*out_is_fp16 = 1`), and packs a compact two-stage RMAXFP16 recovery payload (exact bucket
 * refinement + RMAXBAY2, verified bit-exact by rawjxl_oppo_restore_fp16).
 * When mode==0 (passthrough) or mode==2 (field fallback), writes uint16 pixels into `out_pixels` (`*out_is_fp16 = 0`)
 * with a standard RMAXBAY2 payload so passthrough frames incur zero FP16 size overhead. */
RAWJXL_API int32_t rawjxl_oppo_denoise_fp16(const uint16_t* orig, uint16_t* out_pixels,
                                            uint32_t width, uint32_t height,
                                            const rawjxl_oppo_denoise_options* opt,
                                            int32_t* out_is_fp16,
                                            uint8_t** out_payload, size_t* out_payload_size,
                                            rawjxl_oppo_denoise_info* info);

typedef struct rawjxl_oppo_dng_options {
    uint32_t struct_size;
    int32_t jxl_effort;                  /* 1..4 -> used; 0, <0 or >4 (incl. memset(0)) -> default 2 (near-e10 ratio) */
    int32_t jxl_group_shift;             /* 1..3 -> used; 0 or out-of-range (incl. memset(0)) -> default 1 (256px groups) */
    int32_t row_interleave;              /* 2 or 0 = 2x2 (default, best JXL ratio); 1 = 1x1; -1 = inherit input RAW IFD */
    int32_t col_interleave;              /* 2 or 0 = 2x2 (default); 1 = 1x1; -1 = inherit input RAW IFD */
    int32_t keep_previews_in_dng;        /* set 1 to keep SubIFD preview(s) embedded when no external target; 0 (default from memset) omits them; always 0 if external target set */
    int32_t external_preview_fd;         /* fd >= 3 receives largest SubIFD preview JPEG bytes (never closed); <=0 disabled */
    const char* external_preview_path;   /* non-NULL: write largest SubIFD preview to this path, others to "<stem>_<i><ext>" */
    int32_t num_threads;                 /* 0 = global/auto */
    int32_t cfa_id_override;             /* -1 (or out of 0..3) = auto from CFAPattern; 0..3 overrides */
} rawjxl_oppo_dng_options;

typedef struct rawjxl_oppo_dng_info {
    rawjxl_oppo_denoise_info denoise;
    uint32_t raw_width, raw_height;
    uint32_t input_compression;
    uint32_t already_had_payload;        /* 1 if input already had RMAXBAY payload -> passthrough without re-denoising */
    uint32_t row_interleave, col_interleave;
    double decode_ms, write_ms, e2e_ms;
} rawjxl_oppo_dng_info;

/* End-to-end phone path on an original OPPO RAW MAX DNG (Compression=7 LJPEG or Compression=1):
 * decode original Bayer -> reversible forward denoise (+ RMAXBAY2 DNGPrivateData in IFD0) ->
 * -d 0 JXL DNG 1.7.1 with NewRawImageDigest (tile MD5) and optional preview separation.
 * Input already containing RMAXBAY payload is passed through without re-denoising:
 *   - already Compression=52546 (JXL) + payload: byte-for-byte file copy (all tags/codestreams identical);
 *   - Compression=1 or 7 + payload: repacked to JXL keeping tag 50740 payload verbatim.
 * Previews: keep_previews_in_dng=1 embeds SubIFD preview(s); 0 with external target writes largest
 * preview externally (if only an IFD0 preview exists, exports it and promotes RAW to IFD0); 0 without
 * external target drops extra SubIFD previews and keeps IFD0 thumbnail embedded.
 * Never closes in_fd, out_fd, or external_preview_fd (uses pread/pwrite). */
RAWJXL_API int32_t rawjxl_oppo_dng_denoise_fd(int in_fd, int out_fd,
                                              const rawjxl_oppo_dng_options* opt,
                                              rawjxl_oppo_dng_info* info);

#ifdef __cplusplus
} /* extern "C" */
#endif

#endif /* RAWJXL_H_ */
