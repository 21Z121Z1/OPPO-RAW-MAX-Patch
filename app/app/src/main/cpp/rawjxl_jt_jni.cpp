// JNI bridge for io.rawjxl.RawJxlJt -> rawjxl::jt core (JPEG Lossless Transcoding).
#include <jni.h>

#include <algorithm>
#include <new>
#include <thread>
#include <vector>

#include "rawjxl/rawjxl_jt.h"

namespace {

class ByteArrayRef {
public:
    ByteArrayRef(JNIEnv* env, jbyteArray arr) : env_(env), arr_(arr) {
        if (arr_) {
            data_ = reinterpret_cast<uint8_t*>(env_->GetByteArrayElements(arr_, nullptr));
            len_ = static_cast<size_t>(env_->GetArrayLength(arr_));
        }
    }
    ~ByteArrayRef() {
        if (data_) env_->ReleaseByteArrayElements(arr_, reinterpret_cast<jbyte*>(data_), JNI_ABORT);
    }
    const uint8_t* data() const { return data_; }
    size_t size() const { return len_; }
    bool valid() const { return data_ != nullptr; }

private:
    JNIEnv* env_;
    jbyteArray arr_;
    uint8_t* data_ = nullptr;
    size_t len_ = 0;
};

jbyteArray toJavaBytes(JNIEnv* env, const std::vector<uint8_t>& v) {
    if (v.empty() || v.size() > static_cast<size_t>(INT32_MAX)) return nullptr;
    jbyteArray out = env->NewByteArray(static_cast<jsize>(v.size()));
    if (!out) return nullptr;
    env->SetByteArrayRegion(out, 0, static_cast<jsize>(v.size()), reinterpret_cast<const jbyte*>(v.data()));
    return out;
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_io_rawjxl_RawJxlJt_isJpegTranscodable(JNIEnv* env, jclass, jbyteArray jpg) {
    if (!jpg) return JNI_FALSE;
    ByteArrayRef ref(env, jpg);
    if (!ref.valid()) return JNI_FALSE;
    return rawjxl::jt::is_supported_jpeg(ref.data(), ref.size()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jbyteArray JNICALL
Java_io_rawjxl_RawJxlJt_encodeJpegTranscode(JNIEnv* env, jclass, jbyteArray jpg, jint effort, jint threads) {
    if (!jpg) return nullptr;
    try {
        std::vector<uint8_t> in;
        {
            ByteArrayRef ref(env, jpg);
            if (!ref.valid()) return nullptr;
            // Copy to native buffer so JVM array is not pinned during worker-thread execution.
            in.assign(ref.data(), ref.data() + ref.size());
        } // JNI pin released here before any multi-threaded encode

        rawjxl::jt::EncodeOptions opt;
        opt.effort = std::clamp(static_cast<int>(effort), 1, 7);
        opt.threads = std::clamp(static_cast<int>(threads), 1, 16);
        std::vector<uint8_t> out;
        rawjxl::jt::Status st = rawjxl::jt::encode_jpeg_to_jxl(in.data(), in.size(), opt, out);
        if (st == rawjxl::jt::Status::ErrOutOfMemory) {
            jclass oom = env->FindClass("java/lang/OutOfMemoryError");
            if (oom) { env->ThrowNew(oom, "JPEG Lossless Transcoding out of memory"); env->DeleteLocalRef(oom); }
            return nullptr;
        }
        if (st != rawjxl::jt::Status::Ok) return nullptr;
        return toJavaBytes(env, out);
    } catch (const std::bad_alloc&) {
        jclass oom = env->FindClass("java/lang/OutOfMemoryError");
        if (oom) { env->ThrowNew(oom, "JPEG Lossless Transcoding allocation failed"); env->DeleteLocalRef(oom); }
        return nullptr;
    } catch (...) {
        return nullptr;
    }
}

JNIEXPORT jobjectArray JNICALL
Java_io_rawjxl_RawJxlJt_encodeJpegPairTranscode(JNIEnv* env, jclass, jbyteArray baseJpg, jbyteArray gmJpg, jint effort) {
    if (!baseJpg) return nullptr;
    try {
        const int eff = std::clamp(static_cast<int>(effort), 1, 7);
        std::vector<uint8_t> baseIn, gmIn;
        {
            ByteArrayRef bref(env, baseJpg);
            if (!bref.valid()) return nullptr;
            baseIn.assign(bref.data(), bref.data() + bref.size());
        } // Base pin released here
        const bool hasGm = (gmJpg != nullptr);
        if (hasGm) {
            ByteArrayRef gref(env, gmJpg);
            if (!gref.valid()) return nullptr;
            gmIn.assign(gref.data(), gref.data() + gref.size());
        } // GM pin released here

        rawjxl::jt::EncodeOptions bOpt, gOpt;
        bOpt.effort = eff;
        bOpt.threads = hasGm ? 4 : 6;
        gOpt.effort = eff;
        gOpt.threads = 2;

        std::vector<uint8_t> baseOut, gmOut;
        rawjxl::jt::Status bSt = rawjxl::jt::Status::ErrEncodeFailed;
        rawjxl::jt::Status gSt = rawjxl::jt::Status::ErrInvalidJpeg;

        if (hasGm) {
            std::thread gmThread([&]() {
                gSt = rawjxl::jt::encode_jpeg_to_jxl(gmIn.data(), gmIn.size(), gOpt, gmOut);
            });
            bSt = rawjxl::jt::encode_jpeg_to_jxl(baseIn.data(), baseIn.size(), bOpt, baseOut);
            gmThread.join();
        } else {
            bSt = rawjxl::jt::encode_jpeg_to_jxl(baseIn.data(), baseIn.size(), bOpt, baseOut);
        }

        if (bSt == rawjxl::jt::Status::ErrOutOfMemory || gSt == rawjxl::jt::Status::ErrOutOfMemory) {
            jclass oom = env->FindClass("java/lang/OutOfMemoryError");
            if (oom) { env->ThrowNew(oom, "JPEG Lossless Transcoding pair out of memory"); env->DeleteLocalRef(oom); }
            return nullptr;
        }
        if (bSt != rawjxl::jt::Status::Ok) return nullptr;

        jclass byteArrClass = env->FindClass("[B");
        if (!byteArrClass) return nullptr;
        jobjectArray arr = env->NewObjectArray(2, byteArrClass, nullptr);
        env->DeleteLocalRef(byteArrClass);
        if (!arr) return nullptr;

        jbyteArray bArr = toJavaBytes(env, baseOut);
        if (!bArr) return nullptr;
        env->SetObjectArrayElement(arr, 0, bArr);
        env->DeleteLocalRef(bArr);

        if (hasGm && gSt == rawjxl::jt::Status::Ok && !gmOut.empty()) {
            jbyteArray gArr = toJavaBytes(env, gmOut);
            if (gArr) {
                env->SetObjectArrayElement(arr, 1, gArr);
                env->DeleteLocalRef(gArr);
            }
        }
        return arr;
    } catch (const std::bad_alloc&) {
        jclass oom = env->FindClass("java/lang/OutOfMemoryError");
        if (oom) { env->ThrowNew(oom, "JPEG Lossless Transcoding pair allocation failed"); env->DeleteLocalRef(oom); }
        return nullptr;
    } catch (...) {
        return nullptr;
    }
}

JNIEXPORT jbyteArray JNICALL
Java_io_rawjxl_RawJxlJt_restoreJpegFromJxl(JNIEnv* env, jclass, jbyteArray jxl, jint threads) {
    if (!jxl) return nullptr;
    try {
        std::vector<uint8_t> in;
        {
            ByteArrayRef ref(env, jxl);
            if (!ref.valid()) return nullptr;
            in.assign(ref.data(), ref.data() + ref.size());
        }
        std::vector<uint8_t> out;
        rawjxl::jt::Status st = rawjxl::jt::restore_jpeg_from_jxl(
            in.data(), in.size(), std::clamp(static_cast<int>(threads), 1, 16), out);
        if (st == rawjxl::jt::Status::ErrOutOfMemory) {
            jclass oom = env->FindClass("java/lang/OutOfMemoryError");
            if (oom) { env->ThrowNew(oom, "JPEG restore out of memory"); env->DeleteLocalRef(oom); }
            return nullptr;
        }
        if (st != rawjxl::jt::Status::Ok) return nullptr;
        return toJavaBytes(env, out);
    } catch (const std::bad_alloc&) {
        jclass oom = env->FindClass("java/lang/OutOfMemoryError");
        if (oom) { env->ThrowNew(oom, "JPEG restore allocation failed"); env->DeleteLocalRef(oom); }
        return nullptr;
    } catch (...) {
        return nullptr;
    }
}

} // extern "C"
