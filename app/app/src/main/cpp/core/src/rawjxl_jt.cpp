// SPDX-License-Identifier: Apache-2.0
// Self-contained JPEG Lossless Transcoding wrapper around libjxl's coefficient-level
// JPEG recompression core (statically linked with --gc-sections; zero CLI/shared-lib dependencies).
#include "rawjxl/rawjxl_jt.h"

#include <jxl/decode.h>
#include <jxl/encode.h>
#include <jxl/resizable_parallel_runner.h>

#include <algorithm>
#include <mutex>
#include <new>

namespace rawjxl {
namespace jt {

namespace {

constexpr size_t kMaxPoolSlots = 8;

// Thread count of each runner slot is fixed at creation time and NEVER resized afterwards.
// Rationale: libjxl's ResizableParallelRunner::SetThreads shrink/resize path across interleaved
// JxlEncoder/JxlDecoder lifetimes is unsafe on Android (observed abrupt process exit on 8->2 shrink).
// Fixed-thread slots also eliminate worker thread join/spawn churn between consecutive jobs.
struct RunnerSlot {
    std::mutex lock;
    void* handle = nullptr;
    int configured_threads = 0; // 0 = not created yet

    ~RunnerSlot() {
        if (handle) {
            JxlResizableParallelRunnerDestroy(handle);
            handle = nullptr;
        }
    }

    void* init_once(int threads) {
        if (!handle) {
            handle = JxlResizableParallelRunnerCreate(nullptr);
            if (handle) {
                JxlResizableParallelRunnerSetThreads(handle, static_cast<size_t>(threads));
                configured_threads = threads;
            }
        }
        return handle;
    }
};

RunnerSlot g_slots[kMaxPoolSlots];

class SlotGuard {
public:
    explicit SlotGuard(int threads) : threads_(threads) {
        if (threads <= 1) return;
        // Pass 1: try-lock a slot already configured for this exact thread count, or an empty slot.
        for (int pass = 0; pass < 2; ++pass) {
            for (size_t i = 0; i < kMaxPoolSlots; ++i) {
                RunnerSlot& s = g_slots[i];
                if (s.handle && s.configured_threads != threads) continue; // never resize an existing runner
                if (s.lock.try_lock()) {
                    slot_ = &s;
                    return;
                }
            }
        }
        // All suitable slots are busy right now: create a scoped temporary runner for this call only.
        tmp_handle_ = JxlResizableParallelRunnerCreate(nullptr);
        if (tmp_handle_) JxlResizableParallelRunnerSetThreads(tmp_handle_, static_cast<size_t>(threads));
    }

    void* runner() {
        if (threads_ <= 1) return nullptr;
        if (slot_) return slot_->init_once(threads_);
        return tmp_handle_;
    }

    ~SlotGuard() {
        if (tmp_handle_) JxlResizableParallelRunnerDestroy(tmp_handle_);
        if (slot_) slot_->lock.unlock();
    }

private:
    int threads_;
    RunnerSlot* slot_ = nullptr;
    void* tmp_handle_ = nullptr;
};

} // namespace

bool is_supported_jpeg(const uint8_t* jpg, size_t n) {
    if (!jpg || n < 64 || jpg[0] != 0xFF || jpg[1] != 0xD8) return false;
    size_t pos = 2;
    while (pos + 4 <= n) {
        if (jpg[pos] != 0xFF) { ++pos; continue; }
        while (pos < n && jpg[pos] == 0xFF) ++pos;
        if (pos >= n) return false;
        uint8_t marker = jpg[pos++];
        if (marker == 0x00) continue; // stuffed byte outside entropy data (tolerate)
        if (marker == 0xD8 || (marker >= 0xD0 && marker <= 0xD7) || marker == 0x01) continue;
        if (marker == 0xD9) return false; // EOI before SOS
        if (pos + 2 > n) return false;
        uint16_t seg_len = static_cast<uint16_t>((jpg[pos] << 8) | jpg[pos + 1]);
        if (seg_len < 2 || pos + seg_len > n) return false;
        if (marker == 0xDA) {
            // Reached first SOS: a SOF marker must have been seen already.
            // SOF0/1/2 validity was checked when we passed it.
            return true;
        }
        // SOF markers (excluding DHT 0xC4 and JPG 0xC8 / DAC 0xCC)
        if (marker >= 0xC0 && marker <= 0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
            if (seg_len < 8) return false;
            uint8_t precision = jpg[pos + 2];
            uint16_t h = static_cast<uint16_t>((jpg[pos + 3] << 8) | jpg[pos + 4]);
            uint16_t w = static_cast<uint16_t>((jpg[pos + 5] << 8) | jpg[pos + 6]);
            uint8_t num_comp = jpg[pos + 7];
            if (precision != 8 || w == 0 || h == 0) return false;
            if (num_comp != 1 && num_comp != 3) return false;
            // Only baseline (0xC0), extended sequential Huffman (0xC1), progressive Huffman (0xC2)
            if (marker != 0xC0 && marker != 0xC1 && marker != 0xC2) return false;
        }
        pos += seg_len;
    }
    return false;
}

Status encode_jpeg_to_jxl(const uint8_t* jpg, size_t jpg_size,
                          const EncodeOptions& opts,
                          std::vector<uint8_t>& out) {
    out.clear();
    if (!is_supported_jpeg(jpg, jpg_size)) return Status::ErrInvalidJpeg;

    try {
        const int effort = std::clamp(opts.effort, 1, 7);
        const int threads = std::clamp(opts.threads, 1, 16);
        SlotGuard guard(threads);
        void* runner = guard.runner();

        JxlEncoder* enc = JxlEncoderCreate(nullptr);
        if (!enc) return Status::ErrOutOfMemory;

        if (runner) {
            JxlEncoderSetParallelRunner(enc, JxlResizableParallelRunner, runner);
        }
        JxlEncoderUseBoxes(enc);
        JxlEncoderStoreJPEGMetadata(enc, JXL_TRUE);

        JxlEncoderFrameSettings* fs = JxlEncoderFrameSettingsCreate(enc, nullptr);
        JxlEncoderSetFrameDistance(fs, 0.0f);
        JxlEncoderFrameSettingsSetOption(fs, JXL_ENC_FRAME_SETTING_EFFORT, effort);
        if (opts.compress_boxes_effort >= 0) {
            JxlEncoderFrameSettingsSetOption(fs, JXL_ENC_FRAME_SETTING_JPEG_COMPRESS_BOXES,
                                             std::clamp(opts.compress_boxes_effort, 0, 11));
        }

        if (JxlEncoderAddJPEGFrame(fs, jpg, jpg_size) != JXL_ENC_SUCCESS) {
            JxlEncoderDestroy(enc);
            return Status::ErrInvalidJpeg;
        }
        JxlEncoderCloseInput(enc);

        // Preallocate generously to avoid mid-stream vector reallocation.
        size_t cap = jpg_size;
        if (cap < 64 * 1024) cap = 64 * 1024;
        out.resize(cap);
        size_t pos = 0;
        for (;;) {
            if (pos == out.size()) {
                if (out.size() > (size_t(1) << 31)) { JxlEncoderDestroy(enc); return Status::ErrOutOfMemory; }
                out.resize(out.size() * 2);
            }
            uint8_t* next_out = out.data() + pos;
            size_t avail_out = out.size() - pos;
            JxlEncoderStatus st = JxlEncoderProcessOutput(enc, &next_out, &avail_out);
            pos = static_cast<size_t>(next_out - out.data());
            if (st == JXL_ENC_NEED_MORE_OUTPUT) {
                if (pos == out.size()) {
                    out.resize(out.size() * 2);
                }
                continue;
            }
            if (st != JXL_ENC_SUCCESS || pos < 12) {
                JxlEncoderDestroy(enc);
                out.clear();
                return Status::ErrEncodeFailed;
            }
            break;
        }
        JxlEncoderDestroy(enc);
        out.resize(pos);

        // Verify container signature box: 00 00 00 0C 4A 58 4C 20 0D 0A 87 0A or size==20 ftyp first
        static const uint8_t kSig[12] = {0x00, 0x00, 0x00, 0x0C, 0x4A, 0x58, 0x4C, 0x20, 0x0D, 0x0A, 0x87, 0x0A};
        if (out.size() < 12 || !std::equal(std::begin(kSig), std::end(kSig), out.begin())) {
            out.clear();
            return Status::ErrEncodeFailed;
        }
        return Status::Ok;
    } catch (const std::bad_alloc&) {
        out.clear();
        return Status::ErrOutOfMemory;
    } catch (...) {
        out.clear();
        return Status::ErrEncodeFailed;
    }
}

Status restore_jpeg_from_jxl(const uint8_t* jxl, size_t jxl_size,
                             int threads,
                             std::vector<uint8_t>& out) {
    out.clear();
    if (!jxl || jxl_size < 16) return Status::ErrJxlDecode;
    try {
        threads = std::clamp(threads, 1, 16);
        SlotGuard guard(threads);
        void* runner = guard.runner();

        JxlDecoder* dec = JxlDecoderCreate(nullptr);
        if (!dec) return Status::ErrOutOfMemory;
        if (runner) JxlDecoderSetParallelRunner(dec, JxlResizableParallelRunner, runner);

        JxlDecoderSubscribeEvents(dec, JXL_DEC_JPEG_RECONSTRUCTION | JXL_DEC_FULL_IMAGE);

        // Initial capacity estimate (original JPEG is usually larger than JXL container).
        size_t cap = std::max<size_t>(jxl_size * 2 + (256 * 1024), 1024 * 1024);
        cap = std::min<size_t>(cap, 128 * 1024 * 1024);
        out.resize(cap);

        if (JxlDecoderSetJPEGBuffer(dec, out.data(), out.size()) != JXL_DEC_SUCCESS) {
            JxlDecoderDestroy(dec);
            out.clear();
            return Status::ErrJxlDecode;
        }
        JxlDecoderSetInput(dec, jxl, jxl_size);
        JxlDecoderCloseInput(dec);

        size_t out_pos = 0;
        bool ok = false;
        for (int step = 0; step < 64; ++step) {
            JxlDecoderStatus st = JxlDecoderProcessInput(dec);
            if (st == JXL_DEC_JPEG_RECONSTRUCTION || st == JXL_DEC_FULL_IMAGE) {
                continue;
            }
            if (st == JXL_DEC_JPEG_NEED_MORE_OUTPUT) {
                size_t avail_now = out.size() - out_pos;
                size_t rem = JxlDecoderReleaseJPEGBuffer(dec);
                out_pos += (avail_now - rem);
                size_t new_cap = out.size() * 2;
                if (new_cap > (size_t(1) << 30)) { JxlDecoderDestroy(dec); out.clear(); return Status::ErrOutOfMemory; }
                out.resize(new_cap);
                if (JxlDecoderSetJPEGBuffer(dec, out.data() + out_pos, out.size() - out_pos) != JXL_DEC_SUCCESS) {
                    JxlDecoderDestroy(dec);
                    out.clear();
                    return Status::ErrJxlDecode;
                }
                continue;
            }
            if (st == JXL_DEC_SUCCESS) {
                size_t avail_now = out.size() - out_pos;
                size_t rem = JxlDecoderReleaseJPEGBuffer(dec);
                out_pos += (avail_now - rem);
                out.resize(out_pos);
                ok = out_pos >= 4 && out[0] == 0xFF && out[1] == 0xD8 &&
                     out[out_pos - 2] == 0xFF && out[out_pos - 1] == 0xD9;
                break;
            }
            break;
        }

        JxlDecoderDestroy(dec);
        if (!ok) {
            out.clear();
            return Status::ErrJxlDecode;
        }
        return Status::Ok;
    } catch (const std::bad_alloc&) {
        out.clear();
        return Status::ErrOutOfMemory;
    } catch (...) {
        out.clear();
        return Status::ErrJxlDecode;
    }
}

Status decode_jxl_to_pixels(const uint8_t* jxl, size_t jxl_size,
                            int channels, bool keep_orientation, int threads,
                            std::vector<uint8_t>& out, int* out_width, int* out_height) {
    out.clear();
    if (!jxl || jxl_size < 16 || (channels != 3 && channels != 4)) return Status::ErrPixelDecode;
    try {
        threads = std::clamp(threads, 1, 16);
        SlotGuard guard(threads);
        void* runner = guard.runner();

        JxlDecoder* dec = JxlDecoderCreate(nullptr);
        if (!dec) return Status::ErrOutOfMemory;
        if (runner) JxlDecoderSetParallelRunner(dec, JxlResizableParallelRunner, runner);

        JxlDecoderSetKeepOrientation(dec, keep_orientation ? JXL_TRUE : JXL_FALSE);
        JxlDecoderSubscribeEvents(dec, JXL_DEC_BASIC_INFO | JXL_DEC_FULL_IMAGE);
        JxlDecoderSetInput(dec, jxl, jxl_size);
        JxlDecoderCloseInput(dec);

        JxlPixelFormat fmt = {static_cast<uint32_t>(channels), JXL_TYPE_UINT8, JXL_LITTLE_ENDIAN, 0};
        std::vector<uint8_t> pixels;
        bool ok = false;
        int w = 0, h = 0;

        for (int step = 0; step < 32; ++step) {
            JxlDecoderStatus st = JxlDecoderProcessInput(dec);
            if (st == JXL_DEC_BASIC_INFO) {
                JxlBasicInfo info;
                if (JxlDecoderGetBasicInfo(dec, &info) != JXL_DEC_SUCCESS) break;
                uint32_t dw = info.xsize, dh = info.ysize;
                if (!keep_orientation) {
                    // When libjxl auto-orients, basic_info dimensions are codestream dims (xsize, ysize);
                    // orientation 5..8 swaps display dimensions.
                    if (info.orientation >= 5 && info.orientation <= 8) std::swap(dw, dh);
                }
                w = static_cast<int>(dw);
                h = static_cast<int>(dh);
                size_t psz = 0;
                if (JxlDecoderImageOutBufferSize(dec, &fmt, &psz) != JXL_DEC_SUCCESS || psz == 0) break;
                pixels.resize(psz);
                if (JxlDecoderSetImageOutBuffer(dec, &fmt, pixels.data(), psz) != JXL_DEC_SUCCESS) break;
            } else if (st == JXL_DEC_FULL_IMAGE) {
                continue;
            } else if (st == JXL_DEC_SUCCESS) {
                ok = !pixels.empty();
                break;
            } else {
                break;
            }
        }

        JxlDecoderDestroy(dec);
        if (!ok) return Status::ErrPixelDecode;
        out.swap(pixels);
        if (out_width) *out_width = w;
        if (out_height) *out_height = h;
        return Status::Ok;
    } catch (const std::bad_alloc&) {
        out.clear();
        return Status::ErrOutOfMemory;
    } catch (...) {
        out.clear();
        return Status::ErrPixelDecode;
    }
}

} // namespace jt
} // namespace rawjxl
