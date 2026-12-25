// SPDX-License-Identifier: Apache-2.0
// JPEG Lossless Transcoding (JPEG Recompression) module for the rawjxl / jxl_max core.
// Encodes an existing JPEG-1 byte stream into a standalone JPEG XL container using
// VarDCT quantized-DCT recompression + jbrd (JPEG bitstream reconstruction data) + brob
// (Exif/XMP/ICC) boxes, and restores byte-identical original JPEG bytes on demand.
#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

namespace rawjxl {
namespace jt {

enum class Status : int {
    Ok = 0,
    ErrInvalidJpeg = -1,     // Not a supported 8-bit Huffman JPEG-1 (baseline/progressive)
    ErrEncodeFailed = -2,    // Encoder rejected the JPEG or failed encoding
    ErrOutOfMemory = -3,     // Allocation failure
    ErrJxlDecode = -4,       // Invalid JXL or JPEG reconstruction (jbrd) unavailable/failed
    ErrPixelDecode = -5,     // Pixel decoding failed
};

struct EncodeOptions {
    int effort = 3;        // 1..7 (clamped to <=7: e8/e9 cost 20x+ time for ~0.2% size gain)
    int threads = 4;       // Worker threads for this lane (<=1 disables internal threading)
    int compress_boxes_effort = -1;  // -1 = default effort-derived Brotli effort for jbrd/brob boxes
};

// Fast pre-check (~microseconds, scans JPEG markers up to first SOS) verifying this is an
// 8-bit Huffman JPEG-1 stream that JPEG Lossless Transcoding supports (SOF0/SOF1/SOF2, 1 or 3
// components). Excludes LJPEG SOF3 (0xC3), arithmetic coding (0xC9..0xCB), 12/16-bit DCT, etc.
bool is_supported_jpeg(const uint8_t* jpg, size_t jpg_size);

// Encodes a complete JPEG file/buffer into a standalone JXL container (ISO/IEC 18181-2 BMFF)
// with jbrd reconstruction data. Thread-safe: concurrent calls use independent runner lanes.
Status encode_jpeg_to_jxl(const uint8_t* jpg, size_t jpg_size,
                          const EncodeOptions& opts,
                          std::vector<uint8_t>& out);

// Restores the byte-identical original JPEG from a JXL container carrying jbrd data.
// Uses pre-set JxlDecoderSetJPEGBuffer before ProcessInput (verified byte-exact).
Status restore_jpeg_from_jxl(const uint8_t* jxl, size_t jxl_size,
                             int threads,
                             std::vector<uint8_t>& out);

// Decodes JXL pixel content directly to RGB8 (channels=3) or RGBA8 (channels=4).
// If keep_orientation is false (default), JXL internal orientation is applied (display-ready).
// If keep_orientation is true, codestream raw orientation is kept (DNG ReadImage convention).
Status decode_jxl_to_pixels(const uint8_t* jxl, size_t jxl_size,
                            int channels, bool keep_orientation, int threads,
                            std::vector<uint8_t>& out, int* out_width, int* out_height);

} // namespace jt
} // namespace rawjxl
