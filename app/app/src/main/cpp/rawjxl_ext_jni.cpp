// SPDX-License-Identifier: Apache-2.0
// JNI bridge for 8-bit RGB / Gray lossless JPEG XL preview & HDR gain-map encoding.
// Locks Android Bitmap pixels directly (zero 150 MB Java heap arrays) and calls the
// thin u8 wrappers appended to vendored jxl_max_enc.cpp (core math untouched).

#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <new>
#include <vector>

extern "C" {
int jxl_max_encode_u8_gray_ex(
    const uint8_t* pixels, int width, int height,
    int max_leaves, int group_shift, int use_metal,
    int effort, int use_squeeze,
    uint8_t** out_data, size_t* out_size);
int jxl_max_encode_u8_rgb_ex(
    const uint8_t* pixels_interleaved_rgb, int width, int height,
    int max_leaves, int group_shift, int use_metal,
    int effort, int forced_rct, int colorspace,
    uint8_t** out_data, size_t* out_size);
void jxl_max_free(uint8_t* ptr);
}

namespace {

void throw_rawjxl_exception(JNIEnv* env, int code, const char* msg) {
    jclass cls = env->FindClass("io/rawjxl/RawJxlException");
    if (!cls) {
        env->ExceptionClear();
        jclass re = env->FindClass("java/lang/RuntimeException");
        if (re) env->ThrowNew(re, msg);
        return;
    }
    jmethodID ctor = env->GetMethodID(cls, "<init>", "(ILjava/lang/String;)V");
    jstring jmsg = env->NewStringUTF(msg);
    jobject obj = ctor ? env->NewObject(cls, ctor, code, jmsg) : nullptr;
    env->DeleteLocalRef(jmsg);
    if (obj) env->Throw(static_cast<jthrowable>(obj));
    env->DeleteLocalRef(cls);
}

struct BitmapLockGuard {
    AndroidBitmapInfo info{};
    void* pixels = nullptr;
    bool locked = false;
    JNIEnv* env = nullptr;
    jobject bmp = nullptr;

    BitmapLockGuard(JNIEnv* e, jobject b) : env(e), bmp(b) {
        if (!bmp) {
            throw_rawjxl_exception(env, -1, "bitmap is null");
            return;
        }
        int rc = AndroidBitmap_getInfo(env, bmp, &info);
        if (rc != ANDROID_BITMAP_RESULT_SUCCESS) {
            throw_rawjxl_exception(env, -1, "AndroidBitmap_getInfo failed");
            return;
        }
        if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
            throw_rawjxl_exception(env, -1, "Bitmap must be ARGB_8888 (RGBA_8888 native format)");
            return;
        }
        rc = AndroidBitmap_lockPixels(env, bmp, &pixels);
        if (rc != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) {
            throw_rawjxl_exception(env, -4, "AndroidBitmap_lockPixels failed");
            return;
        }
        locked = true;
    }

    ~BitmapLockGuard() {
        if (locked && bmp) AndroidBitmap_unlockPixels(env, bmp);
    }
};

jbyteArray to_byte_array(JNIEnv* env, uint8_t* data, size_t size) {
    if (!data || size == 0 || size > 0x7FFFFFFFu) {
        if (data) jxl_max_free(data);
        throw_rawjxl_exception(env, -9, "Encoded JPEG XL output too large");
        return nullptr;
    }
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(size));
    if (!arr) {
        jxl_max_free(data);
        return nullptr;
    }
    env->SetByteArrayRegion(arr, 0, static_cast<jsize>(size), reinterpret_cast<const jbyte*>(data));
    jxl_max_free(data);
    return arr;
}

} // namespace

extern "C" JNIEXPORT jbyteArray JNICALL
Java_io_rawjxl_RawJxlExt_encodeBitmapJxl(
    JNIEnv* env, jclass /*clazz*/,
    jobject bitmap, jint channels,
    jint effort, jint groupShift, jint maxLeaves,
    jint forcedRct, jint colorspace, jboolean useSqueeze) {
    BitmapLockGuard guard(env, bitmap);
    if (!guard.locked) return nullptr;
    const int width = static_cast<int>(guard.info.width);
    const int height = static_cast<int>(guard.info.height);
    const uint32_t stride = guard.info.stride;
    const uint8_t* base = static_cast<const uint8_t*>(guard.pixels);

    uint8_t* out_data = nullptr;
    size_t out_size = 0;
    int rc = 0;
    if (channels == 1) {
        // Monochrome HDR gain map (ISO 21496-1 is_multichannel=0): compute Rec.601 luma per pixel.
        // Note: identity for neutral pixels (299+587+114 = 1000 -> luma == R == G == B).
        std::vector<uint8_t> luma;
        try {
            luma.resize(static_cast<size_t>(width) * static_cast<size_t>(height));
        } catch (...) {
            throw_rawjxl_exception(env, -2, "out of memory allocating gray plane");
            return nullptr;
        }
        for (int y = 0; y < height; ++y) {
            const uint8_t* row = base + static_cast<size_t>(y) * stride;
            uint8_t* dst = luma.data() + static_cast<size_t>(y) * width;
            for (int x = 0; x < width; ++x) {
                uint32_t r = row[x * 4 + 0];
                uint32_t g = row[x * 4 + 1];
                uint32_t b = row[x * 4 + 2];
                dst[x] = static_cast<uint8_t>((299u * r + 587u * g + 114u * b + 500u) / 1000u);
            }
        }
        // Unlock before long encode to keep bitmap pixel memory free to GC
        AndroidBitmap_unlockPixels(env, bitmap);
        guard.locked = false;
        rc = jxl_max_encode_u8_gray_ex(luma.data(), width, height, maxLeaves, groupShift, 0, effort, useSqueeze ? 1 : 0, &out_data, &out_size);
    } else {
        std::vector<uint8_t> rgb;
        try {
            rgb.resize(static_cast<size_t>(width) * static_cast<size_t>(height) * 3u);
        } catch (...) {
            throw_rawjxl_exception(env, -2, "out of memory allocating rgb buffer");
            return nullptr;
        }
        for (int y = 0; y < height; ++y) {
            const uint8_t* row = base + static_cast<size_t>(y) * stride;
            uint8_t* dst = rgb.data() + static_cast<size_t>(y) * width * 3u;
            for (int x = 0; x < width; ++x) {
                dst[x * 3 + 0] = row[x * 4 + 0]; // R
                dst[x * 3 + 1] = row[x * 4 + 1]; // G
                dst[x * 3 + 2] = row[x * 4 + 2]; // B
            }
        }
        AndroidBitmap_unlockPixels(env, bitmap);
        guard.locked = false;
        rc = jxl_max_encode_u8_rgb_ex(rgb.data(), width, height, maxLeaves, groupShift, 0, effort, forcedRct, colorspace, &out_data, &out_size);
    }

    if (rc != 0) {
        throw_rawjxl_exception(env, rc == -2 ? -2 : -3, "u8 lossless JPEG XL encode failed");
        return nullptr;
    }
    return to_byte_array(env, out_data, out_size);
}
