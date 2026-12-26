// SPDX-License-Identifier: Apache-2.0
// Lossless JPEG XL FP16 grayscale bare-codestream encoder and 16-bit/FP16 tile decoder
// backed by statically linked libjxl (already bundled for JPEG Lossless Transcoding).
#ifndef RAWJXL_JXL_FP16_H_
#define RAWJXL_JXL_FP16_H_

#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

namespace rawjxl_detail {

// Encodes a single-channel IEEE-754 binary16 (FP16) image into a bare JXL codestream (FF 0A ...)
// with lossless modular coding (distance = 0.0, lossless = true).
bool encode_jxl_fp16_gray_bare(const uint16_t* fp16_bits, uint32_t width, uint32_t height,
                               int libjxl_effort, int threads,
                               std::vector<uint8_t>* out, std::string* err_out = nullptr);

// Decodes a single-channel JXL codestream or container (uint16 or IEEE-754 binary16) into
// width * height 16-bit units (little-endian uint16_t or binary16 bit patterns).
bool decode_jxl_gray_16(const uint8_t* jxl, size_t jxl_size, bool is_fp16,
                        uint32_t expected_w, uint32_t expected_h,
                        std::vector<uint16_t>* out, std::string* err_out = nullptr);

}  // namespace rawjxl_detail

#endif  // RAWJXL_JXL_FP16_H_
