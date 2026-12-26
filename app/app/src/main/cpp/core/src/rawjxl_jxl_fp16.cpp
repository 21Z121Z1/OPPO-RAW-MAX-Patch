// SPDX-License-Identifier: Apache-2.0
#include "rawjxl_jxl_fp16.h"

#include <jxl/color_encoding.h>
#include <jxl/decode.h>
#include <jxl/encode.h>
#include <jxl/resizable_parallel_runner.h>

#include <algorithm>
#include <cstring>

namespace rawjxl_detail {

namespace {

struct TempRunner {
    void* handle = nullptr;
    explicit TempRunner(int threads) {
        if (threads > 1) {
            handle = JxlResizableParallelRunnerCreate(nullptr);
            if (handle) {
                JxlResizableParallelRunnerSetThreads(handle, static_cast<size_t>(threads));
            }
        }
    }
    ~TempRunner() {
        if (handle) JxlResizableParallelRunnerDestroy(handle);
    }
    TempRunner(const TempRunner&) = delete;
    TempRunner& operator=(const TempRunner&) = delete;
};

}  // namespace

bool encode_jxl_fp16_gray_bare(const uint16_t* fp16_bits, uint32_t width, uint32_t height,
                               int libjxl_effort, int threads,
                               std::vector<uint8_t>* out, std::string* err_out) {
    if (!out) return false;
    out->clear();
    if (!fp16_bits || width == 0 || height == 0) {
        if (err_out) *err_out = "encode_jxl_fp16_gray_bare: invalid arguments";
        return false;
    }

    JxlEncoder* enc = JxlEncoderCreate(nullptr);
    if (!enc) {
        if (err_out) *err_out = "JxlEncoderCreate failed";
        return false;
    }

    TempRunner runner(std::clamp(threads, 1, 16));
    if (runner.handle) {
        if (JxlEncoderSetParallelRunner(enc, JxlResizableParallelRunner, runner.handle) != JXL_ENC_SUCCESS) {
            JxlEncoderDestroy(enc);
            if (err_out) *err_out = "JxlEncoderSetParallelRunner failed";
            return false;
        }
    }

    // FP16 lossless requires codestream level 10 (libjxl automatically wraps level 10 in a JXL container;
    // we unwrap the jxlc / jxlp box(es) below to yield the bare FF 0A codestream required by DNG 1.7.1).
    JxlEncoderSetCodestreamLevel(enc, 10);
    JxlEncoderUseContainer(enc, JXL_FALSE);

    JxlBasicInfo bi;
    JxlEncoderInitBasicInfo(&bi);
    bi.xsize = width;
    bi.ysize = height;
    bi.bits_per_sample = 16;
    bi.exponent_bits_per_sample = 5;
    bi.uses_original_profile = JXL_TRUE;
    bi.num_color_channels = 1;
    bi.num_extra_channels = 0;

    if (JxlEncoderSetBasicInfo(enc, &bi) != JXL_ENC_SUCCESS) {
        JxlEncoderDestroy(enc);
        if (err_out) *err_out = "JxlEncoderSetBasicInfo(FP16) failed";
        return false;
    }

    JxlColorEncoding ce{};
    JxlColorEncodingSetToLinearSRGB(&ce, JXL_TRUE);
    if (JxlEncoderSetColorEncoding(enc, &ce) != JXL_ENC_SUCCESS) {
        JxlEncoderDestroy(enc);
        if (err_out) *err_out = "JxlEncoderSetColorEncoding(LinearGray) failed";
        return false;
    }

    JxlEncoderFrameSettings* fs = JxlEncoderFrameSettingsCreate(enc, nullptr);
    if (!fs) {
        JxlEncoderDestroy(enc);
        if (err_out) *err_out = "JxlEncoderFrameSettingsCreate failed";
        return false;
    }

    if (JxlEncoderSetFrameLossless(fs, JXL_TRUE) != JXL_ENC_SUCCESS ||
        JxlEncoderSetFrameDistance(fs, 0.0f) != JXL_ENC_SUCCESS) {
        JxlEncoderDestroy(enc);
        if (err_out) *err_out = "JxlEncoderSetFrameLossless failed";
        return false;
    }

    int eff = std::clamp(libjxl_effort, 1, 9);
    // Avoid libjxl effort=3 quirk on FP16 modular streams (empirically inflates size > effort=2).
    if (eff == 3) eff = 5;
    JxlEncoderFrameSettingsSetOption(fs, JXL_ENC_FRAME_SETTING_EFFORT, eff);

    JxlPixelFormat fmt = {1, JXL_TYPE_FLOAT16, JXL_LITTLE_ENDIAN, 0};
    const size_t nbytes = static_cast<size_t>(width) * static_cast<size_t>(height) * sizeof(uint16_t);
    if (JxlEncoderAddImageFrame(fs, &fmt, fp16_bits, nbytes) != JXL_ENC_SUCCESS) {
        JxlEncoderDestroy(enc);
        if (err_out) *err_out = "JxlEncoderAddImageFrame(FP16) failed";
        return false;
    }
    JxlEncoderCloseInput(enc);

    size_t cap = std::max<size_t>(nbytes / 2u + 65536u, 65536u);
    out->resize(cap);
    size_t pos = 0;
    for (;;) {
        if (pos == out->size()) {
            if (out->size() > (size_t(1) << 30)) {
                JxlEncoderDestroy(enc);
                out->clear();
                if (err_out) *err_out = "JXL FP16 output too large";
                return false;
            }
            out->resize(out->size() * 2u);
        }
        uint8_t* next_out = out->data() + pos;
        size_t avail = out->size() - pos;
        JxlEncoderStatus st = JxlEncoderProcessOutput(enc, &next_out, &avail);
        pos = static_cast<size_t>(next_out - out->data());
        if (st == JXL_ENC_NEED_MORE_OUTPUT) {
            if (pos == out->size()) out->resize(out->size() * 2u);
            continue;
        }
        if (st != JXL_ENC_SUCCESS || pos < 2) {
            JxlEncoderDestroy(enc);
            out->clear();
            if (err_out) *err_out = "JxlEncoderProcessOutput(FP16) failed";
            return false;
        }
        break;
    }

    JxlEncoderDestroy(enc);
    out->resize(pos);

    // If libjxl emitted a JXL ISOBMFF container (00 00 00 0C 'JXL '), extract the bare FF 0A codestream
    // from jxlc (single box) or concatenated jxlp (partial codestream) boxes.
    if (out->size() >= 12 && std::memcmp(out->data() + 4, "JXL ", 4) == 0) {
        std::vector<uint8_t> bare;
        size_t cur = 0;
        const uint8_t* p = out->data();
        const size_t total = out->size();
        while (cur + 8 <= total) {
            uint64_t box_sz = (uint64_t(p[cur]) << 24) | (uint64_t(p[cur + 1]) << 16) |
                              (uint64_t(p[cur + 2]) << 8) | uint64_t(p[cur + 3]);
            const uint8_t* tag = p + cur + 4;
            size_t hdr_len = 8;
            if (box_sz == 1) {
                if (cur + 16 > total) break;
                box_sz = 0;
                for (int i = 0; i < 8; ++i) box_sz = (box_sz << 8) | p[cur + 8 + i];
                hdr_len = 16;
            } else if (box_sz == 0) {
                box_sz = total - cur;
            }
            if (box_sz < hdr_len || cur + box_sz > total) break;
            if (std::memcmp(tag, "jxlc", 4) == 0) {
                bare.assign(p + cur + hdr_len, p + cur + box_sz);
                break;
            }
            if (std::memcmp(tag, "jxlp", 4) == 0 && box_sz >= hdr_len + 4) {
                bare.insert(bare.end(), p + cur + hdr_len + 4, p + cur + box_sz);
            }
            cur += static_cast<size_t>(box_sz);
        }
        if (bare.size() < 2 || bare[0] != 0xFF || bare[1] != 0x0A) {
            out->clear();
            if (err_out) *err_out = "failed to unwrap bare FF 0A codestream from JXL container";
            return false;
        }
        out->swap(bare);
    }

    if (out->size() < 2 || (*out)[0] != 0xFF || (*out)[1] != 0x0A) {
        out->clear();
        if (err_out) *err_out = "JXL FP16 output does not start with FF 0A";
        return false;
    }
    return true;
}

bool decode_jxl_gray_16(const uint8_t* jxl, size_t jxl_size, bool is_fp16,
                        uint32_t expected_w, uint32_t expected_h,
                        std::vector<uint16_t>* out, std::string* err_out) {
    if (!out) return false;
    out->clear();
    if (!jxl || jxl_size < 4 || expected_w == 0 || expected_h == 0) {
        if (err_out) *err_out = "decode_jxl_gray_16: invalid arguments";
        return false;
    }

    JxlDecoder* dec = JxlDecoderCreate(nullptr);
    if (!dec) {
        if (err_out) *err_out = "JxlDecoderCreate failed";
        return false;
    }

    if (JxlDecoderSubscribeEvents(dec, JXL_DEC_BASIC_INFO | JXL_DEC_FULL_IMAGE) != JXL_DEC_SUCCESS) {
        JxlDecoderDestroy(dec);
        if (err_out) *err_out = "JxlDecoderSubscribeEvents failed";
        return false;
    }

    JxlDecoderSetInput(dec, jxl, jxl_size);
    JxlDecoderCloseInput(dec);

    JxlPixelFormat fmt = {1, is_fp16 ? JXL_TYPE_FLOAT16 : JXL_TYPE_UINT16, JXL_LITTLE_ENDIAN, 0};
    std::vector<uint16_t> pixels;
    bool got_full = false;
    bool ok = false;

    for (int step = 0; step < 64; ++step) {
        JxlDecoderStatus st = JxlDecoderProcessInput(dec);
        if (st == JXL_DEC_BASIC_INFO) {
            JxlBasicInfo info;
            if (JxlDecoderGetBasicInfo(dec, &info) != JXL_DEC_SUCCESS) {
                if (err_out) *err_out = "JxlDecoderGetBasicInfo failed";
                break;
            }
            if (info.xsize != expected_w || info.ysize != expected_h) {
                if (err_out) *err_out = "JXL tile dimension mismatch";
                break;
            }
            size_t need_bytes = 0;
            if (JxlDecoderImageOutBufferSize(dec, &fmt, &need_bytes) != JXL_DEC_SUCCESS ||
                need_bytes != static_cast<size_t>(expected_w) * expected_h * sizeof(uint16_t)) {
                if (err_out) *err_out = "JxlDecoderImageOutBufferSize mismatch";
                break;
            }
            pixels.resize(static_cast<size_t>(expected_w) * expected_h);
            if (JxlDecoderSetImageOutBuffer(dec, &fmt, pixels.data(), need_bytes) != JXL_DEC_SUCCESS) {
                if (err_out) *err_out = "JxlDecoderSetImageOutBuffer failed";
                break;
            }
        } else if (st == JXL_DEC_FULL_IMAGE) {
            got_full = true;
        } else if (st == JXL_DEC_SUCCESS) {
            ok = got_full && !pixels.empty();
            break;
        } else {
            if (err_out) *err_out = "JxlDecoderProcessInput error";
            break;
        }
    }

    JxlDecoderDestroy(dec);
    if (!ok) {
        out->clear();
        return false;
    }
    out->swap(pixels);
    return true;
}

}  // namespace rawjxl_detail
