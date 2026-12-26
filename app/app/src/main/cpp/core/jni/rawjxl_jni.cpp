// JNI bridge for io.rawjxl.RawJxl (thin wrapper over rawjxl/rawjxl.h C ABI).
// SPDX-License-Identifier: Apache-2.0
#include <jni.h>

#include <fcntl.h>
#include <unistd.h>

#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

#include "rawjxl/rawjxl.h"

namespace {

struct JniIds {
    jclass clsException = nullptr;
    jclass clsTag = nullptr;
    jclass clsImageBlob = nullptr;
    jclass clsWriteOptions = nullptr;
    jclass clsRepackOptions = nullptr;
    jclass clsDngInfo = nullptr;
    jclass clsOwnedPreview = nullptr;
    jclass clsRawImage = nullptr;
    jclass clsRawImageEx = nullptr;
    jclass clsRestoreResult = nullptr;
    jclass clsTagBundle = nullptr;
    jclass clsDenoiseOptions = nullptr;
    jclass clsDenoiseInfo = nullptr;
    jclass clsDenoiseResult = nullptr;
    jclass clsDenoiseFp16Result = nullptr;
    jclass clsOppoDngOptions = nullptr;
    jclass clsOppoDngInfo = nullptr;

    jmethodID ctorException = nullptr;      // (ILjava/lang/String;)V
    jmethodID ctorTag = nullptr;            // (II[B)V
    jmethodID ctorImageBlob = nullptr;      // (IIIII II[B)V — 7 ints + byte[]
    jmethodID ctorDngInfo = nullptr;        // (IIIIIIIIIZZZZI)V
    jmethodID ctorOwnedPreview = nullptr;   // (IIIIZ[B)V
    jmethodID ctorRawImage = nullptr;       // (II[S)V
    jmethodID ctorRawImageEx = nullptr;     // (III[S)V
    jmethodID ctorRestoreResult = nullptr;  // ([SLjava/lang/String;)V
    jmethodID ctorTagBundle = nullptr;      // ([Lio/rawjxl/RawJxl$Tag;...) -> ...
    jmethodID ctorDenoiseInfo = nullptr;    // (IIIIZIILjava/lang/String;Ljava/lang/String;DD[DJJJ[D)V
    jmethodID ctorDenoiseResult = nullptr;  // ([S[BLio/rawjxl/RawJxl$DenoiseInfo;)V
    jmethodID ctorDenoiseFp16Result = nullptr; // ([SZ[BLio/rawjxl/RawJxl$DenoiseInfo;)V
    jmethodID ctorOppoDngInfo = nullptr;    // (Lio/rawjxl/RawJxl$DenoiseInfo;IIIZII[D)V

    jfieldID fTag_tag = nullptr, fTag_type = nullptr, fTag_data = nullptr;
    jfieldID fImg_width = nullptr, fImg_height = nullptr, fImg_bits = nullptr, fImg_comp = nullptr;
    jfieldID fImg_spp = nullptr, fImg_photo = nullptr, fImg_nst = nullptr, fImg_data = nullptr;
    jfieldID fWO_width = nullptr, fWO_height = nullptr, fWO_tw = nullptr, fWO_tl = nullptr;
    jfieldID fWO_rif = nullptr, fWO_cif = nullptr, fWO_bps = nullptr, fWO_photo = nullptr, fWO_rawIfd0 = nullptr;
    jfieldID fWO_effort = nullptr, fWO_maxLeaves = nullptr, fWO_gs = nullptr, fWO_edge = nullptr;
    jfieldID fWO_threads = nullptr, fWO_digest = nullptr, fWO_jxlMeta = nullptr;
    jfieldID fWO_ifd0Img = nullptr, fWO_extraPrev = nullptr;
    jfieldID fWO_ifd0Tags = nullptr, fWO_rawTags = nullptr, fWO_prevTags = nullptr, fWO_exifTags = nullptr;
    jfieldID fWO_incExif = nullptr, fWO_privData = nullptr, fWO_privOwner = nullptr;
    jfieldID fRO_write = nullptr, fRO_keepPrev = nullptr, fRO_keepPriv = nullptr;
    jfieldID fRO_extFd = nullptr, fRO_extPath = nullptr;
    jfieldID fDO_make = nullptr, fDO_model = nullptr, fDO_ucm = nullptr, fDO_forceGen = nullptr;
    jfieldID fDO_focal = nullptr, fDO_wl = nullptr, fDO_zbl = nullptr, fDO_cfaId = nullptr;
    jfieldID fDO_cfaPat = nullptr, fDO_branch = nullptr, fDO_hwSin = nullptr, fDO_threads = nullptr;
    jfieldID fDO_skipVer = nullptr;
    jfieldID fOD_effort = nullptr, fOD_gs = nullptr, fOD_rif = nullptr, fOD_cif = nullptr;
    jfieldID fOD_keepPrev = nullptr, fOD_extFd = nullptr, fOD_extPath = nullptr;
    jfieldID fOD_threads = nullptr, fOD_cfaOv = nullptr;
} g_ids;

struct FieldCacheInit {
    FieldCacheInit() { std::memset(&g_ids, 0, sizeof(g_ids)); }
};

inline jstring to_jstring(JNIEnv* env, const char* s) {
    return env->NewStringUTF(s ? s : "");
}

void throw_rawjxl(JNIEnv* env, int32_t code, const char* fallback_msg) {
    if (env->ExceptionCheck()) return;
    const char* err = rawjxl_last_error();
    const char* msg = (err && err[0]) ? err : (fallback_msg ? fallback_msg : "rawjxl error");
    jstring jmsg = to_jstring(env, msg);
    jobject exc = env->NewObject(g_ids.clsException, g_ids.ctorException, static_cast<jint>(code), jmsg);
    if (exc) env->Throw(static_cast<jthrowable>(exc));
    if (jmsg) env->DeleteLocalRef(jmsg);
    if (exc) env->DeleteLocalRef(exc);
}

void check_rc(JNIEnv* env, int32_t rc) {
    if (rc != RAWJXL_OK) throw_rawjxl(env, rc, "operation failed");
}

struct ShortPin {
    JNIEnv* env;
    jshortArray arr;
    jshort* p;
    ShortPin(JNIEnv* e, jshortArray a) : env(e), arr(a), p(a ? e->GetShortArrayElements(a, nullptr) : nullptr) {}
    ~ShortPin() { if (p) env->ReleaseShortArrayElements(arr, p, JNI_ABORT); }
    ShortPin(const ShortPin&) = delete;
    ShortPin& operator=(const ShortPin&) = delete;
};

struct BytePin {
    JNIEnv* env;
    jbyteArray arr;
    jbyte* p;
    BytePin(JNIEnv* e, jbyteArray a) : env(e), arr(a), p(a ? e->GetByteArrayElements(a, nullptr) : nullptr) {}
    ~BytePin() { if (p) env->ReleaseByteArrayElements(arr, p, JNI_ABORT); }
    BytePin(const BytePin&) = delete;
    BytePin& operator=(const BytePin&) = delete;
};

struct UtfChars {
    JNIEnv* env;
    jstring s;
    const char* p;
    UtfChars(JNIEnv* e, jstring str) : env(e), s(str), p(str ? e->GetStringUTFChars(str, nullptr) : nullptr) {}
    ~UtfChars() { if (p) env->ReleaseStringUTFChars(s, p); }
    UtfChars(const UtfChars&) = delete;
    UtfChars& operator=(const UtfChars&) = delete;
};

struct FdGuard {
    int fd;
    bool owned;
    explicit FdGuard(int f, bool own = true) : fd(f), owned(own) {}
    ~FdGuard() { if (owned && fd >= 0) ::close(fd); }
    FdGuard(const FdGuard&) = delete;
    FdGuard& operator=(const FdGuard&) = delete;
};

// Owns pinned ByteArrays for a single C call; releases pins in destructor on return.
struct PinArena {
    JNIEnv* env;
    std::vector<BytePin*> pins;
    explicit PinArena(JNIEnv* e) : env(e) {}
    ~PinArena() {
        for (auto it = pins.rbegin(); it != pins.rend(); ++it) delete *it;
    }
    const uint8_t* pin(jbyteArray arr) {
        if (!arr) return nullptr;
        BytePin* bp = new BytePin(env, arr);
        if (!bp->p && arr != nullptr && env->GetArrayLength(arr) > 0) {
            delete bp;
            return nullptr;
        }
        pins.push_back(bp);
        return reinterpret_cast<const uint8_t*>(bp->p);
    }
    PinArena(const PinArena&) = delete;
    PinArena& operator=(const PinArena&) = delete;
};

rawjxl_image_blob read_image_blob(JNIEnv* env, jobject obj, PinArena& arena, jbyteArray* out_keep) {
    rawjxl_image_blob b{};
    if (!obj) return b;
    jclass c = g_ids.clsImageBlob;
    b.width = static_cast<uint32_t>(env->GetIntField(obj, g_ids.fImg_width));
    b.height = static_cast<uint32_t>(env->GetIntField(obj, g_ids.fImg_height));
    b.bits_per_sample = static_cast<uint16_t>(env->GetIntField(obj, g_ids.fImg_bits));
    b.compression = static_cast<uint16_t>(env->GetIntField(obj, g_ids.fImg_comp));
    b.samples_per_pixel = static_cast<uint16_t>(env->GetIntField(obj, g_ids.fImg_spp));
    b.photometric = static_cast<uint16_t>(env->GetIntField(obj, g_ids.fImg_photo));
    b.new_subfile_type = static_cast<uint32_t>(env->GetIntField(obj, g_ids.fImg_nst));
    auto data = static_cast<jbyteArray>(env->GetObjectField(obj, g_ids.fImg_data));
    (void)c;
    if (data) {
        b.size = static_cast<size_t>(env->GetArrayLength(data));
        b.data = arena.pin(data);
        *out_keep = data;  // local ref stays alive until JNI return
    }
    return b;
}

std::vector<rawjxl_tag> read_tags(JNIEnv* env, jobjectArray arr, PinArena& arena,
                                  std::vector<jbyteArray>* keep_data, std::vector<jobject>* keep_objs) {
    std::vector<rawjxl_tag> out;
    if (!arr) return out;
    jsize n = env->GetArrayLength(arr);
    out.reserve(static_cast<size_t>(n));
    for (jsize i = 0; i < n; ++i) {
        jobject o = env->GetObjectArrayElement(arr, i);
        if (!o) {
            env->ThrowNew(env->FindClass("java/lang/NullPointerException"), "null element in Tag[]");
            return {};
        }
        rawjxl_tag t{};
        t.tag = static_cast<uint16_t>(env->GetIntField(o, g_ids.fTag_tag));
        t.type = static_cast<uint16_t>(env->GetIntField(o, g_ids.fTag_type));
        jbyteArray d = static_cast<jbyteArray>(env->GetObjectField(o, g_ids.fTag_data));
        if (d) {
            jsize len = env->GetArrayLength(d);
            uint32_t count = t.count;  // caller might not pass count field — compute count from bytes/type size below
            (void)count;
            uint32_t tsz = 1;
            switch (t.type) {
                case RAWJXL_TT_SHORT: case RAWJXL_TT_SSHORT: tsz = 2; break;
                case RAWJXL_TT_LONG: case RAWJXL_TT_SLONG: case RAWJXL_TT_FLOAT: case RAWJXL_TT_IFD: tsz = 4; break;
                case RAWJXL_TT_RATIONAL: case RAWJXL_TT_SRATIONAL: case RAWJXL_TT_DOUBLE: tsz = 8; break;
                default: tsz = 1; break;
            }
            t.count = (tsz > 0) ? static_cast<uint32_t>(len / tsz) : 0;
            t.data = arena.pin(d);
            keep_data->push_back(d);
        } else {
            t.count = 0;
        }
        keep_objs->push_back(o);
        out.push_back(t);
    }
    return out;
}

void fill_write_options(JNIEnv* env, jobject opts, rawjxl_dng_write_options* out, PinArena& arena,
                        std::vector<jbyteArray>* keep_arrays, std::vector<jobject>* keep_objs,
                        std::vector<std::vector<rawjxl_tag>>* tag_vecs, std::vector<rawjxl_image_blob>* blob_slots) {
    std::memset(out, 0, sizeof(*out));
    out->struct_size = sizeof(*out);
    out->width = static_cast<uint32_t>(env->GetIntField(opts, g_ids.fWO_width));
    out->height = static_cast<uint32_t>(env->GetIntField(opts, g_ids.fWO_height));
    out->tile_width = static_cast<uint32_t>(env->GetIntField(opts, g_ids.fWO_tw));
    out->tile_length = static_cast<uint32_t>(env->GetIntField(opts, g_ids.fWO_tl));
    out->row_interleave = static_cast<uint32_t>(env->GetIntField(opts, g_ids.fWO_rif));
    out->col_interleave = static_cast<uint32_t>(env->GetIntField(opts, g_ids.fWO_cif));
    out->bits_per_sample_tag = static_cast<uint16_t>(env->GetIntField(opts, g_ids.fWO_bps));
    out->photometric = static_cast<uint16_t>(env->GetIntField(opts, g_ids.fWO_photo));
    out->raw_in_ifd0 = env->GetBooleanField(opts, g_ids.fWO_rawIfd0) ? 1 : 0;
    out->effort = env->GetIntField(opts, g_ids.fWO_effort);
    out->max_leaves = env->GetIntField(opts, g_ids.fWO_maxLeaves);
    out->group_shift = env->GetIntField(opts, g_ids.fWO_gs);
    out->edge_mode = env->GetIntField(opts, g_ids.fWO_edge);
    out->num_threads = env->GetIntField(opts, g_ids.fWO_threads);
    out->digest_policy = env->GetIntField(opts, g_ids.fWO_digest);
    out->include_jxl_meta_tags = env->GetBooleanField(opts, g_ids.fWO_jxlMeta) ? 1 : 0;
    out->include_exif_subifd = env->GetBooleanField(opts, g_ids.fWO_incExif) ? 1 : 0;

    jobject ifd0_obj = env->GetObjectField(opts, g_ids.fWO_ifd0Img);
    jobject extra_obj = env->GetObjectField(opts, g_ids.fWO_extraPrev);
    keep_objs->push_back(ifd0_obj);
    keep_objs->push_back(extra_obj);

    blob_slots->resize(2);
    if (ifd0_obj) {
        jbyteArray keep_arr = nullptr;
        (*blob_slots)[0] = read_image_blob(env, ifd0_obj, arena, &keep_arr);
        if (keep_arr) keep_arrays->push_back(keep_arr);
        out->ifd0_image = &(*blob_slots)[0];
    }
    if (extra_obj) {
        jbyteArray keep_arr = nullptr;
        (*blob_slots)[1] = read_image_blob(env, extra_obj, arena, &keep_arr);
        if (keep_arr) keep_arrays->push_back(keep_arr);
        out->extra_preview = &(*blob_slots)[1];
    }

    tag_vecs->resize(4);
    jobjectArray a0 = static_cast<jobjectArray>(env->GetObjectField(opts, g_ids.fWO_ifd0Tags));
    jobjectArray a1 = static_cast<jobjectArray>(env->GetObjectField(opts, g_ids.fWO_rawTags));
    jobjectArray a2 = static_cast<jobjectArray>(env->GetObjectField(opts, g_ids.fWO_prevTags));
    jobjectArray a3 = static_cast<jobjectArray>(env->GetObjectField(opts, g_ids.fWO_exifTags));
    keep_objs->push_back(a0);
    keep_objs->push_back(a1);
    keep_objs->push_back(a2);
    keep_objs->push_back(a3);

    (*tag_vecs)[0] = read_tags(env, a0, arena, keep_arrays, keep_objs);
    (*tag_vecs)[1] = read_tags(env, a1, arena, keep_arrays, keep_objs);
    (*tag_vecs)[2] = read_tags(env, a2, arena, keep_arrays, keep_objs);
    (*tag_vecs)[3] = read_tags(env, a3, arena, keep_arrays, keep_objs);

    out->ifd0_extra_tags = (*tag_vecs)[0].empty() ? nullptr : (*tag_vecs)[0].data();
    out->ifd0_extra_count = static_cast<uint32_t>((*tag_vecs)[0].size());
    out->raw_extra_tags = (*tag_vecs)[1].empty() ? nullptr : (*tag_vecs)[1].data();
    out->raw_extra_count = static_cast<uint32_t>((*tag_vecs)[1].size());
    out->preview_extra_tags = (*tag_vecs)[2].empty() ? nullptr : (*tag_vecs)[2].data();
    out->preview_extra_count = static_cast<uint32_t>((*tag_vecs)[2].size());
    out->exif_ifd_tags = (*tag_vecs)[3].empty() ? nullptr : (*tag_vecs)[3].data();
    out->exif_ifd_count = static_cast<uint32_t>((*tag_vecs)[3].size());

    jbyteArray pd = static_cast<jbyteArray>(env->GetObjectField(opts, g_ids.fWO_privData));
    if (pd) {
        out->private_data_size = static_cast<size_t>(env->GetArrayLength(pd));
        out->private_data = arena.pin(pd);
        keep_arrays->push_back(pd);
    }
}

jobject make_dng_info(JNIEnv* env, const rawjxl_dng_info& d) {
    return env->NewObject(g_ids.clsDngInfo, g_ids.ctorDngInfo,
                          static_cast<jint>(d.width), static_cast<jint>(d.height),
                          static_cast<jint>(d.compression), static_cast<jint>(d.photometric),
                          static_cast<jint>(d.bits_per_sample), static_cast<jint>(d.tile_width),
                          static_cast<jint>(d.tile_length), static_cast<jint>(d.row_interleave),
                          static_cast<jint>(d.col_interleave), d.raw_is_ifd0 ? JNI_TRUE : JNI_FALSE,
                          d.has_private_data ? JNI_TRUE : JNI_FALSE,
                          d.has_new_raw_digest ? JNI_TRUE : JNI_FALSE,
                          d.has_linearization_table ? JNI_TRUE : JNI_FALSE,
                          static_cast<jint>(d.sample_format ? d.sample_format : 1));
}

jobjectArray tags_to_array(JNIEnv* env, const std::vector<rawjxl_tag>& tags, uint32_t count) {
    jclass tagCls = g_ids.clsTag;
    jobjectArray arr = env->NewObjectArray(static_cast<jsize>(count), tagCls, nullptr);
    for (uint32_t i = 0; i < count; ++i) {
        uint16_t ty = tags[i].type;
        uint32_t tsz = 1;
        switch (ty) {
            case RAWJXL_TT_SHORT: case RAWJXL_TT_SSHORT: tsz = 2; break;
            case RAWJXL_TT_LONG: case RAWJXL_TT_SLONG: case RAWJXL_TT_FLOAT: case RAWJXL_TT_IFD: tsz = 4; break;
            case RAWJXL_TT_RATIONAL: case RAWJXL_TT_SRATIONAL: case RAWJXL_TT_DOUBLE: tsz = 8; break;
            default: tsz = 1; break;
        }
        size_t nbytes = static_cast<size_t>(tags[i].count) * tsz;
        jbyteArray data = env->NewByteArray(static_cast<jsize>(nbytes));
        if (nbytes > 0 && tags[i].data) {
            env->SetByteArrayRegion(data, 0, static_cast<jsize>(nbytes), reinterpret_cast<const jbyte*>(tags[i].data));
        }
        jobject o = env->NewObject(tagCls, g_ids.ctorTag,
                                   static_cast<jint>(tags[i].tag), static_cast<jint>(ty), data);
        env->SetObjectArrayElement(arr, static_cast<jsize>(i), o);
        env->DeleteLocalRef(data);
        env->DeleteLocalRef(o);
    }
    return arr;
}

template <typename Fn>
jobject with_fd_path(JNIEnv* env, jstring path, int flags, Fn&& fn) {
    UtfChars p(env, path);
    if (!p.p) {
        throw_rawjxl(env, RAWJXL_ERR_INVALID_ARG, "path is null");
        return nullptr;
    }
    int fd = ::open(p.p, flags, 0644);
    if (fd < 0) {
        throw_rawjxl(env, RAWJXL_ERR_IO, "open failed");
        return nullptr;
    }
    FdGuard guard(fd, true);
    return fn(fd);
}

struct StrFieldArg {
    JNIEnv* env;
    jstring js;
    const char* p;
    StrFieldArg(JNIEnv* e, jobject obj, jfieldID fid) : env(e), js(nullptr), p(nullptr) {
        if (obj && fid) {
            js = static_cast<jstring>(env->GetObjectField(obj, fid));
            if (js) p = env->GetStringUTFChars(js, nullptr);
        }
    }
    ~StrFieldArg() {
        if (p && js) env->ReleaseStringUTFChars(js, p);
        if (js) env->DeleteLocalRef(js);
    }
    StrFieldArg(const StrFieldArg&) = delete;
    StrFieldArg& operator=(const StrFieldArg&) = delete;
};

jobject make_denoise_info_jobj(JNIEnv* env, const rawjxl_oppo_denoise_info& d) {
    jdoubleArray jparams = env->NewDoubleArray(8);
    if (!jparams) return nullptr;
    env->SetDoubleArrayRegion(jparams, 0, 8, d.params);
    jdouble stms[8] = {d.shift_ms, d.model_ms, d.profile_ms, d.inverse_ms, d.floor_ms, d.pack_ms, d.verify_ms, d.total_ms};
    jdoubleArray jstage = env->NewDoubleArray(8);
    jstring jgen = to_jstring(env, std::string(d.gen, strnlen(d.gen, sizeof(d.gen))).c_str());
    jstring jtag = to_jstring(env, std::string(d.profile_tag, strnlen(d.profile_tag, sizeof(d.profile_tag))).c_str());
    jobject out = nullptr;
    if (jstage && jgen && jtag && !env->ExceptionCheck()) {
        env->SetDoubleArrayRegion(jstage, 0, 8, stms);
        out = env->NewObject(g_ids.clsDenoiseInfo, g_ids.ctorDenoiseInfo,
            static_cast<jint>(d.mode), static_cast<jint>(d.predictor), static_cast<jint>(d.sin_id),
            static_cast<jint>(d.cfa_id), static_cast<jboolean>(d.is_x7u != 0),
            static_cast<jint>(d.codec), static_cast<jint>(d.fallback_reason),
            jgen, jtag, static_cast<jdouble>(d.shift), static_cast<jdouble>(d.correlation),
            jparams, static_cast<jlong>(d.payload_size), static_cast<jlong>(d.diff_pixels),
            static_cast<jlong>(d.floor_touched), jstage);
    }
    if (jparams) env->DeleteLocalRef(jparams);
    if (jstage) env->DeleteLocalRef(jstage);
    if (jgen) env->DeleteLocalRef(jgen);
    if (jtag) env->DeleteLocalRef(jtag);
    return out;
}

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* /*reserved*/) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK || !env) {
        return JNI_ERR;
    }
    auto find_gcls = [&](const char* name) -> jclass {
        jclass c = env->FindClass(name);
        if (!c) return nullptr;
        jclass g = static_cast<jclass>(env->NewGlobalRef(c));
        env->DeleteLocalRef(c);
        return g;
    };
    g_ids.clsException = find_gcls("io/rawjxl/RawJxlException");
    g_ids.clsTag = find_gcls("io/rawjxl/RawJxl$Tag");
    g_ids.clsImageBlob = find_gcls("io/rawjxl/RawJxl$ImageBlob");
    g_ids.clsWriteOptions = find_gcls("io/rawjxl/RawJxl$WriteOptions");
    g_ids.clsRepackOptions = find_gcls("io/rawjxl/RawJxl$RepackOptions");
    g_ids.clsDngInfo = find_gcls("io/rawjxl/RawJxl$DngInfo");
    g_ids.clsOwnedPreview = find_gcls("io/rawjxl/RawJxl$OwnedPreview");
    g_ids.clsRawImage = find_gcls("io/rawjxl/RawJxl$RawImage");
    g_ids.clsRawImageEx = find_gcls("io/rawjxl/RawJxl$RawImageEx");
    g_ids.clsRestoreResult = find_gcls("io/rawjxl/RawJxl$RestoreResult");
    g_ids.clsTagBundle = find_gcls("io/rawjxl/RawJxl$TagBundle");
    g_ids.clsDenoiseOptions = find_gcls("io/rawjxl/RawJxl$DenoiseOptions");
    g_ids.clsDenoiseInfo = find_gcls("io/rawjxl/RawJxl$DenoiseInfo");
    g_ids.clsDenoiseResult = find_gcls("io/rawjxl/RawJxl$DenoiseResult");
    g_ids.clsDenoiseFp16Result = find_gcls("io/rawjxl/RawJxl$DenoiseFp16Result");
    g_ids.clsOppoDngOptions = find_gcls("io/rawjxl/RawJxl$OppoDngOptions");
    g_ids.clsOppoDngInfo = find_gcls("io/rawjxl/RawJxl$OppoDngInfo");
    if (!g_ids.clsException || !g_ids.clsTag || !g_ids.clsImageBlob || !g_ids.clsWriteOptions ||
        !g_ids.clsRepackOptions || !g_ids.clsDngInfo || !g_ids.clsOwnedPreview || !g_ids.clsRawImage ||
        !g_ids.clsRawImageEx || !g_ids.clsRestoreResult || !g_ids.clsTagBundle ||
        !g_ids.clsDenoiseOptions || !g_ids.clsDenoiseInfo || !g_ids.clsDenoiseResult ||
        !g_ids.clsDenoiseFp16Result || !g_ids.clsOppoDngOptions || !g_ids.clsOppoDngInfo) {
        return JNI_ERR;
    }

    g_ids.ctorException = env->GetMethodID(g_ids.clsException, "<init>", "(ILjava/lang/String;)V");
    g_ids.ctorTag = env->GetMethodID(g_ids.clsTag, "<init>", "(II[B)V");
    g_ids.ctorDngInfo = env->GetMethodID(g_ids.clsDngInfo, "<init>", "(IIIIIIIIIZZZZI)V");
    g_ids.ctorOwnedPreview = env->GetMethodID(g_ids.clsOwnedPreview, "<init>", "(IIIIZ[B)V");
    g_ids.ctorRawImage = env->GetMethodID(g_ids.clsRawImage, "<init>", "(II[S)V");
    g_ids.ctorRawImageEx = env->GetMethodID(g_ids.clsRawImageEx, "<init>", "(III[S)V");
    g_ids.ctorRestoreResult = env->GetMethodID(g_ids.clsRestoreResult, "<init>", "([SLjava/lang/String;)V");
    g_ids.ctorTagBundle = env->GetMethodID(g_ids.clsTagBundle, "<init>",
        "([Lio/rawjxl/RawJxl$Tag;[Lio/rawjxl/RawJxl$Tag;[Lio/rawjxl/RawJxl$Tag;)V");
    g_ids.ctorDenoiseInfo = env->GetMethodID(g_ids.clsDenoiseInfo, "<init>",
        "(" "IIII" "Z" "II" "Ljava/lang/String;" "Ljava/lang/String;" "DD" "[D" "JJJ" "[D" ")V");
    g_ids.ctorDenoiseResult = env->GetMethodID(g_ids.clsDenoiseResult, "<init>",
        "(" "[S" "[B" "Lio/rawjxl/RawJxl$DenoiseInfo;" ")V");
    g_ids.ctorDenoiseFp16Result = env->GetMethodID(g_ids.clsDenoiseFp16Result, "<init>",
        "(" "[S" "Z" "[B" "Lio/rawjxl/RawJxl$DenoiseInfo;" ")V");
    g_ids.ctorOppoDngInfo = env->GetMethodID(g_ids.clsOppoDngInfo, "<init>",
        "(" "Lio/rawjxl/RawJxl$DenoiseInfo;" "III" "Z" "II" "[D" ")V");

#define FIELD_FID(target, cls, name, sig) target = env->GetFieldID(cls, name, sig)
    FIELD_FID(g_ids.fTag_tag, g_ids.clsTag, "tag", "I");
    FIELD_FID(g_ids.fTag_type, g_ids.clsTag, "type", "I");
    FIELD_FID(g_ids.fTag_data, g_ids.clsTag, "data", "[B");

    FIELD_FID(g_ids.fImg_width, g_ids.clsImageBlob, "width", "I");
    FIELD_FID(g_ids.fImg_height, g_ids.clsImageBlob, "height", "I");
    FIELD_FID(g_ids.fImg_bits, g_ids.clsImageBlob, "bitsPerSample", "I");
    FIELD_FID(g_ids.fImg_comp, g_ids.clsImageBlob, "compression", "I");
    FIELD_FID(g_ids.fImg_spp, g_ids.clsImageBlob, "samplesPerPixel", "I");
    FIELD_FID(g_ids.fImg_photo, g_ids.clsImageBlob, "photometric", "I");
    FIELD_FID(g_ids.fImg_nst, g_ids.clsImageBlob, "newSubFileType", "I");
    FIELD_FID(g_ids.fImg_data, g_ids.clsImageBlob, "data", "[B");

    FIELD_FID(g_ids.fWO_width, g_ids.clsWriteOptions, "width", "I");
    FIELD_FID(g_ids.fWO_height, g_ids.clsWriteOptions, "height", "I");
    FIELD_FID(g_ids.fWO_tw, g_ids.clsWriteOptions, "tileWidth", "I");
    FIELD_FID(g_ids.fWO_tl, g_ids.clsWriteOptions, "tileLength", "I");
    FIELD_FID(g_ids.fWO_rif, g_ids.clsWriteOptions, "rowInterleave", "I");
    FIELD_FID(g_ids.fWO_cif, g_ids.clsWriteOptions, "colInterleave", "I");
    FIELD_FID(g_ids.fWO_bps, g_ids.clsWriteOptions, "bitsPerSampleTag", "I");
    FIELD_FID(g_ids.fWO_photo, g_ids.clsWriteOptions, "photometric", "I");
    FIELD_FID(g_ids.fWO_rawIfd0, g_ids.clsWriteOptions, "rawInIfd0", "Z");
    FIELD_FID(g_ids.fWO_effort, g_ids.clsWriteOptions, "effort", "I");
    FIELD_FID(g_ids.fWO_maxLeaves, g_ids.clsWriteOptions, "maxLeaves", "I");
    FIELD_FID(g_ids.fWO_gs, g_ids.clsWriteOptions, "groupShift", "I");
    FIELD_FID(g_ids.fWO_edge, g_ids.clsWriteOptions, "edgeMode", "I");
    FIELD_FID(g_ids.fWO_threads, g_ids.clsWriteOptions, "numThreads", "I");
    FIELD_FID(g_ids.fWO_digest, g_ids.clsWriteOptions, "digestPolicy", "I");
    FIELD_FID(g_ids.fWO_jxlMeta, g_ids.clsWriteOptions, "includeJxlMetaTags", "Z");
    FIELD_FID(g_ids.fWO_ifd0Img, g_ids.clsWriteOptions, "ifd0Image", "Lio/rawjxl/RawJxl$ImageBlob;");
    FIELD_FID(g_ids.fWO_extraPrev, g_ids.clsWriteOptions, "extraPreview", "Lio/rawjxl/RawJxl$ImageBlob;");
    FIELD_FID(g_ids.fWO_ifd0Tags, g_ids.clsWriteOptions, "ifd0ExtraTags", "[Lio/rawjxl/RawJxl$Tag;");
    FIELD_FID(g_ids.fWO_rawTags, g_ids.clsWriteOptions, "rawExtraTags", "[Lio/rawjxl/RawJxl$Tag;");
    FIELD_FID(g_ids.fWO_prevTags, g_ids.clsWriteOptions, "previewExtraTags", "[Lio/rawjxl/RawJxl$Tag;");
    FIELD_FID(g_ids.fWO_exifTags, g_ids.clsWriteOptions, "exifIfdTags", "[Lio/rawjxl/RawJxl$Tag;");
    FIELD_FID(g_ids.fWO_incExif, g_ids.clsWriteOptions, "includeExifSubifd", "Z");
    FIELD_FID(g_ids.fWO_privData, g_ids.clsWriteOptions, "privateData", "[B");
    FIELD_FID(g_ids.fWO_privOwner, g_ids.clsWriteOptions, "privateOwner", "Ljava/lang/String;");

    FIELD_FID(g_ids.fRO_write, g_ids.clsRepackOptions, "write", "Lio/rawjxl/RawJxl$WriteOptions;");
    FIELD_FID(g_ids.fRO_keepPrev, g_ids.clsRepackOptions, "keepPreviewsInDng", "Z");
    FIELD_FID(g_ids.fRO_keepPriv, g_ids.clsRepackOptions, "keepPrivateData", "Z");
    FIELD_FID(g_ids.fRO_extFd, g_ids.clsRepackOptions, "externalPreviewFd", "I");
    FIELD_FID(g_ids.fRO_extPath, g_ids.clsRepackOptions, "externalPreviewPath", "Ljava/lang/String;");

    FIELD_FID(g_ids.fDO_make, g_ids.clsDenoiseOptions, "make", "Ljava/lang/String;");
    FIELD_FID(g_ids.fDO_model, g_ids.clsDenoiseOptions, "model", "Ljava/lang/String;");
    FIELD_FID(g_ids.fDO_ucm, g_ids.clsDenoiseOptions, "uniqueCameraModel", "Ljava/lang/String;");
    FIELD_FID(g_ids.fDO_forceGen, g_ids.clsDenoiseOptions, "forceGen", "Ljava/lang/String;");
    FIELD_FID(g_ids.fDO_focal, g_ids.clsDenoiseOptions, "focalMm", "D");
    FIELD_FID(g_ids.fDO_wl, g_ids.clsDenoiseOptions, "whiteLevel", "I");
    FIELD_FID(g_ids.fDO_zbl, g_ids.clsDenoiseOptions, "zeroBlackLevel", "Z");
    FIELD_FID(g_ids.fDO_cfaId, g_ids.clsDenoiseOptions, "cfaId", "I");
    FIELD_FID(g_ids.fDO_cfaPat, g_ids.clsDenoiseOptions, "cfaPattern", "Ljava/lang/String;");
    FIELD_FID(g_ids.fDO_branch, g_ids.clsDenoiseOptions, "forceBranch", "I");
    FIELD_FID(g_ids.fDO_hwSin, g_ids.clsDenoiseOptions, "disableHwSin", "Z");
    FIELD_FID(g_ids.fDO_threads, g_ids.clsDenoiseOptions, "numThreads", "I");
    FIELD_FID(g_ids.fDO_skipVer, g_ids.clsDenoiseOptions, "skipSelfVerify", "Z");

    FIELD_FID(g_ids.fOD_effort, g_ids.clsOppoDngOptions, "jxlEffort", "I");
    FIELD_FID(g_ids.fOD_gs, g_ids.clsOppoDngOptions, "jxlGroupShift", "I");
    FIELD_FID(g_ids.fOD_rif, g_ids.clsOppoDngOptions, "rowInterleave", "I");
    FIELD_FID(g_ids.fOD_cif, g_ids.clsOppoDngOptions, "colInterleave", "I");
    FIELD_FID(g_ids.fOD_keepPrev, g_ids.clsOppoDngOptions, "keepPreviewsInDng", "Z");
    FIELD_FID(g_ids.fOD_extFd, g_ids.clsOppoDngOptions, "externalPreviewFd", "I");
    FIELD_FID(g_ids.fOD_extPath, g_ids.clsOppoDngOptions, "externalPreviewPath", "Ljava/lang/String;");
    FIELD_FID(g_ids.fOD_threads, g_ids.clsOppoDngOptions, "numThreads", "I");
    FIELD_FID(g_ids.fOD_cfaOv, g_ids.clsOppoDngOptions, "cfaIdOverride", "I");
#undef FIELD_FID

    if (env->ExceptionCheck()) return JNI_ERR;
    return JNI_VERSION_1_6;
}

JNIEXPORT jstring JNICALL Java_io_rawjxl_RawJxl_version(JNIEnv* env, jclass) {
    return to_jstring(env, rawjxl_version_string());
}

JNIEXPORT jstring JNICALL Java_io_rawjxl_RawJxl_lastError(JNIEnv* env, jclass) {
    return to_jstring(env, rawjxl_last_error());
}

JNIEXPORT void JNICALL Java_io_rawjxl_RawJxl_setNumThreads(JNIEnv*, jclass, jint n) {
    rawjxl_set_num_threads(static_cast<int>(n));
}

JNIEXPORT jint JNICALL Java_io_rawjxl_RawJxl_getNumThreads(JNIEnv*, jclass) {
    return static_cast<jint>(rawjxl_get_num_threads());
}

JNIEXPORT void JNICALL Java_io_rawjxl_RawJxl_closeFd(JNIEnv*, jclass, jint fd) {
    if (fd >= 0) ::close(static_cast<int>(fd));
}

JNIEXPORT jbyteArray JNICALL Java_io_rawjxl_RawJxl_encodeU16(
    JNIEnv* env, jclass, jshortArray src, jint srcStride, jint srcW, jint srcH,
    jint outW, jint outH, jint effort, jint maxLeaves, jint groupShift, jint edgeMode) {
    if (!src) {
        throw_rawjxl(env, RAWJXL_ERR_INVALID_ARG, "src is null");
        return nullptr;
    }
    ShortPin pin(env, src);
    rawjxl_encode_options eo{};
    eo.struct_size = sizeof(eo);
    eo.effort = effort;
    eo.max_leaves = maxLeaves;
    eo.group_shift = groupShift;
    eo.edge_mode = edgeMode;
    uint8_t* out_data = nullptr;
    size_t out_size = 0;
    int32_t rc = rawjxl_encode_u16_pad(
        reinterpret_cast<const uint16_t*>(pin.p), static_cast<size_t>(srcStride),
        static_cast<uint32_t>(srcW), static_cast<uint32_t>(srcH),
        static_cast<uint32_t>(outW), static_cast<uint32_t>(outH),
        &eo, &out_data, &out_size);
    if (rc != RAWJXL_OK) {
        if (out_data) rawjxl_free(out_data);
        throw_rawjxl(env, rc, "encodeU16 failed");
        return nullptr;
    }
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(out_size));
    if (arr && out_size > 0) {
        env->SetByteArrayRegion(arr, 0, static_cast<jsize>(out_size), reinterpret_cast<const jbyte*>(out_data));
    }
    rawjxl_free(out_data);
    return arr;
}

static void write_samples(JNIEnv* env, jobject opts, jshortArray pixels, jint stridePixels,
                          jint outFd, bool ljpeg) {
    if (!opts) {
        throw_rawjxl(env, RAWJXL_ERR_INVALID_ARG, "opts is null");
        return;
    }
    PinArena arena(env);
    std::vector<jbyteArray> keepArrays;
    std::vector<jobject> keepObjs;
    std::vector<std::vector<rawjxl_tag>> tagVecs;
    std::vector<rawjxl_image_blob> blobSlots;
    rawjxl_dng_write_options copt{};
    fill_write_options(env, opts, &copt, arena, &keepArrays, &keepObjs, &tagVecs, &blobSlots);
    if (env->ExceptionCheck()) return;

    // Resolve private_owner (UTF) here so string stays valid for the duration of the C call.
    jstring privOwnerStr = static_cast<jstring>(env->GetObjectField(opts, g_ids.fWO_privOwner));
    UtfChars privOwner(env, privOwnerStr);
    copt.private_owner = privOwner.p;

    if (!pixels || stridePixels < 0 || static_cast<uint32_t>(stridePixels) < copt.width ||
        uint64_t(stridePixels) * copt.height > static_cast<uint64_t>(env->GetArrayLength(pixels))) {
        throw_rawjxl(env, RAWJXL_ERR_INVALID_ARG, "invalid RAW buffer length");
        return;
    }
    ShortPin px(env, pixels);
    if (env->ExceptionCheck() || !px.p) return;
    const auto* src = reinterpret_cast<const uint16_t*>(px.p);
    int32_t rc = ljpeg ? rawjxl_dng_write_ljpeg_fd(&copt, src, stridePixels, outFd)
                        : rawjxl_dng_write_fd(&copt, src, stridePixels, outFd);
    check_rc(env, rc);
}

JNIEXPORT void JNICALL Java_io_rawjxl_RawJxl_writeDngFd(
    JNIEnv* env, jclass, jobject opts, jshortArray pixels, jint stridePixels, jint outFd) {
    write_samples(env, opts, pixels, stridePixels, outFd, false);
}

JNIEXPORT void JNICALL Java_io_rawjxl_RawJxl_writeLjpegFd(
    JNIEnv* env, jclass, jobject opts, jshortArray pixels, jint stridePixels, jint outFd) {
    write_samples(env, opts, pixels, stridePixels, outFd, true);
}

JNIEXPORT void JNICALL Java_io_rawjxl_RawJxl_writeDngPath(
    JNIEnv* env, jclass, jobject opts, jshortArray pixels, jint stridePixels, jstring path) {
    UtfChars p(env, path);
    if (!p.p) {
        throw_rawjxl(env, RAWJXL_ERR_INVALID_ARG, "path is null");
        return;
    }
    int fd = ::open(p.p, O_RDWR | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd < 0) {
        throw_rawjxl(env, RAWJXL_ERR_IO, "open output path failed");
        return;
    }
    FdGuard guard(fd, true);
    Java_io_rawjxl_RawJxl_writeDngFd(env, nullptr, opts, pixels, stridePixels, static_cast<jint>(fd));
}

JNIEXPORT void JNICALL Java_io_rawjxl_RawJxl_writeDngFp16Fd(
    JNIEnv* env, jclass, jobject opts, jshortArray fp16Bits, jint stridePixels, jint outFd) {
    if (!opts) {
        throw_rawjxl(env, RAWJXL_ERR_INVALID_ARG, "opts is null");
        return;
    }
    PinArena arena(env);
    std::vector<jbyteArray> keepArrays;
    std::vector<jobject> keepObjs;
    std::vector<std::vector<rawjxl_tag>> tagVecs;
    std::vector<rawjxl_image_blob> blobSlots;
    rawjxl_dng_write_options copt{};
    fill_write_options(env, opts, &copt, arena, &keepArrays, &keepObjs, &tagVecs, &blobSlots);
    if (env->ExceptionCheck()) return;

    jstring privOwnerStr = static_cast<jstring>(env->GetObjectField(opts, g_ids.fWO_privOwner));
    UtfChars privOwner(env, privOwnerStr);
    copt.private_owner = privOwner.p;

    ShortPin px(env, fp16Bits);
    if (!fp16Bits && !env->ExceptionCheck()) {
        throw_rawjxl(env, RAWJXL_ERR_INVALID_ARG, "fp16Bits is null");
        return;
    }
    if (env->ExceptionCheck()) return;
    int32_t rc = rawjxl_dng_write_fp16_fd(&copt, reinterpret_cast<const uint16_t*>(px.p),
                                          static_cast<size_t>(stridePixels), static_cast<int>(outFd));
    check_rc(env, rc);
}

JNIEXPORT void JNICALL Java_io_rawjxl_RawJxl_writeDngFp16Path(
    JNIEnv* env, jclass, jobject opts, jshortArray fp16Bits, jint stridePixels, jstring path) {
    UtfChars p(env, path);
    if (!p.p) {
        throw_rawjxl(env, RAWJXL_ERR_INVALID_ARG, "path is null");
        return;
    }
    int fd = ::open(p.p, O_RDWR | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd < 0) {
        throw_rawjxl(env, RAWJXL_ERR_IO, "open output path failed");
        return;
    }
    FdGuard guard(fd, true);
    Java_io_rawjxl_RawJxl_writeDngFp16Fd(env, nullptr, opts, fp16Bits, stridePixels, static_cast<jint>(fd));
}

static void repack_common(JNIEnv* env, int in_fd, int out_fd, jobject ropts) {
    if (!ropts) {
        throw_rawjxl(env, RAWJXL_ERR_INVALID_ARG, "repack opts is null");
        return;
    }
    jobject wobj = env->GetObjectField(ropts, g_ids.fRO_write);
    if (!wobj) {
        throw_rawjxl(env, RAWJXL_ERR_INVALID_ARG, "repack opts.write is null");
        return;
    }
    PinArena arena(env);
    std::vector<jbyteArray> keepArrays;
    std::vector<jobject> keepObjs;
    std::vector<std::vector<rawjxl_tag>> tagVecs;
    std::vector<rawjxl_image_blob> blobSlots;
    rawjxl_repack_options ro{};
    std::memset(&ro, 0, sizeof(ro));
    ro.struct_size = sizeof(ro);
    fill_write_options(env, wobj, &ro.write, arena, &keepArrays, &keepObjs, &tagVecs, &blobSlots);
    if (env->ExceptionCheck()) return;

    jstring privOwnerStr = static_cast<jstring>(env->GetObjectField(wobj, g_ids.fWO_privOwner));
    UtfChars privOwner(env, privOwnerStr);
    ro.write.private_owner = privOwner.p;

    ro.keep_previews_in_dng = env->GetBooleanField(ropts, g_ids.fRO_keepPrev) ? 1 : 0;
    ro.keep_private_data = env->GetBooleanField(ropts, g_ids.fRO_keepPriv) ? 1 : 0;
    ro.external_preview_fd = env->GetIntField(ropts, g_ids.fRO_extFd);
    jstring extPathStr = static_cast<jstring>(env->GetObjectField(ropts, g_ids.fRO_extPath));
    UtfChars extPath(env, extPathStr);
    ro.external_preview_path = extPath.p;

    int32_t rc = rawjxl_dng_repack_fd(in_fd, out_fd, &ro);
    check_rc(env, rc);
}

JNIEXPORT void JNICALL Java_io_rawjxl_RawJxl_repackFd(
    JNIEnv* env, jclass, jint inFd, jint outFd, jobject opts) {
    repack_common(env, static_cast<int>(inFd), static_cast<int>(outFd), opts);
}

JNIEXPORT void JNICALL Java_io_rawjxl_RawJxl_repackPath(
    JNIEnv* env, jclass, jstring inPath, jstring outPath, jobject opts) {
    UtfChars ip(env, inPath), op(env, outPath);
    if (!ip.p || !op.p) {
        throw_rawjxl(env, RAWJXL_ERR_INVALID_ARG, "null path");
        return;
    }
    if (std::strcmp(ip.p, op.p) == 0) {
        throw_rawjxl(env, RAWJXL_ERR_INVALID_ARG, "inPath and outPath must differ (repack never overwrites input in-place)");
        return;
    }
    int in_fd = ::open(ip.p, O_RDONLY | O_CLOEXEC);
    if (in_fd < 0) {
        throw_rawjxl(env, RAWJXL_ERR_IO, "open input path failed");
        return;
    }
    FdGuard in_guard(in_fd, true);
    int out_fd = ::open(op.p, O_RDWR | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (out_fd < 0) {
        throw_rawjxl(env, RAWJXL_ERR_IO, "open output path failed");
        return;
    }
    FdGuard out_guard(out_fd, true);
    repack_common(env, in_fd, out_fd, opts);
}

JNIEXPORT jobject JNICALL Java_io_rawjxl_RawJxl_inspectFd(JNIEnv* env, jclass, jint fd) {
    rawjxl_dng_info d{};
    int32_t rc = rawjxl_dng_inspect_fd(static_cast<int>(fd), &d);
    if (rc != RAWJXL_OK) {
        throw_rawjxl(env, rc, "inspectFd failed");
        return nullptr;
    }
    return make_dng_info(env, d);
}

JNIEXPORT jobject JNICALL Java_io_rawjxl_RawJxl_inspectPath(JNIEnv* env, jclass, jstring path) {
    return with_fd_path(env, path, O_RDONLY | O_CLOEXEC, [env](int fd) -> jobject {
        rawjxl_dng_info d{};
        int32_t rc = rawjxl_dng_inspect_fd(fd, &d);
        if (rc != RAWJXL_OK) {
            throw_rawjxl(env, rc, "inspectPath failed");
            return nullptr;
        }
        return make_dng_info(env, d);
    });
}

static jbyteArray read_private_on_fd(JNIEnv* env, int fd) {
    uint8_t* p = nullptr;
    size_t n = 0;
    int32_t rc = rawjxl_dng_read_private_fd(fd, &p, &n);
    if (rc != RAWJXL_OK) {
        throw_rawjxl(env, rc, "DNGPrivateData not found");
        return nullptr;
    }
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(n));
    if (arr && n > 0) env->SetByteArrayRegion(arr, 0, static_cast<jsize>(n), reinterpret_cast<const jbyte*>(p));
    rawjxl_free(p);
    return arr;
}

JNIEXPORT jbyteArray JNICALL Java_io_rawjxl_RawJxl_readPrivateFd(JNIEnv* env, jclass, jint fd) {
    return read_private_on_fd(env, static_cast<int>(fd));
}

JNIEXPORT jbyteArray JNICALL Java_io_rawjxl_RawJxl_readPrivatePath(JNIEnv* env, jclass, jstring path) {
    return static_cast<jbyteArray>(with_fd_path(env, path, O_RDONLY | O_CLOEXEC, [env](int fd) -> jobject {
        return read_private_on_fd(env, fd);
    }));
}

JNIEXPORT jobject JNICALL Java_io_rawjxl_RawJxl_readRawU16Fd(JNIEnv* env, jclass, jint fd) {
    uint16_t* px = nullptr;
    uint32_t w = 0, h = 0;
    int32_t rc = rawjxl_dng_read_raw_u16_fd(static_cast<int>(fd), &px, &w, &h);
    if (rc != RAWJXL_OK) {
        throw_rawjxl(env, rc, "readRawU16Fd failed");
        return nullptr;
    }
    jsize count = static_cast<jsize>(static_cast<uint64_t>(w) * h);
    jshortArray arr = env->NewShortArray(count);
    if (arr && count > 0) {
        env->SetShortArrayRegion(arr, 0, count, reinterpret_cast<const jshort*>(px));
    }
    rawjxl_free(px);
    if (!arr) return nullptr;
    return env->NewObject(g_ids.clsRawImage, g_ids.ctorRawImage, static_cast<jint>(w), static_cast<jint>(h), arr);
}

JNIEXPORT jobject JNICALL Java_io_rawjxl_RawJxl_readRawAnyFd(JNIEnv* env, jclass, jint fd) {
    uint16_t* px = nullptr;
    uint32_t w = 0, h = 0, sf = 1;
    int32_t rc = rawjxl_dng_read_raw_any_fd(static_cast<int>(fd), &px, &w, &h, &sf);
    if (rc != RAWJXL_OK) {
        throw_rawjxl(env, rc, "readRawAnyFd failed");
        return nullptr;
    }
    jsize count = static_cast<jsize>(static_cast<uint64_t>(w) * h);
    jshortArray arr = env->NewShortArray(count);
    if (arr && count > 0) {
        env->SetShortArrayRegion(arr, 0, count, reinterpret_cast<const jshort*>(px));
    }
    rawjxl_free(px);
    if (!arr) return nullptr;
    return env->NewObject(g_ids.clsRawImageEx, g_ids.ctorRawImageEx,
                          static_cast<jint>(w), static_cast<jint>(h), static_cast<jint>(sf), arr);
}

static jobjectArray extract_previews_on_fd(JNIEnv* env, int fd) {
    rawjxl_owned_blob* blobs = nullptr;
    uint32_t count = 0;
    int32_t rc = rawjxl_dng_extract_previews_fd(fd, &blobs, &count);
    if (rc != RAWJXL_OK) {
        throw_rawjxl(env, rc, "extractPreviews failed");
        return nullptr;
    }
    jobjectArray arr = env->NewObjectArray(static_cast<jsize>(count), g_ids.clsOwnedPreview, nullptr);
    for (uint32_t i = 0; i < count; ++i) {
        const auto& b = blobs[i];
        jbyteArray data = env->NewByteArray(static_cast<jsize>(b.view.size));
        if (b.view.size > 0 && data) {
            env->SetByteArrayRegion(data, 0, static_cast<jsize>(b.view.size), reinterpret_cast<const jbyte*>(b.view.data));
        }
        jobject o = env->NewObject(g_ids.clsOwnedPreview, g_ids.ctorOwnedPreview,
                                   static_cast<jint>(b.view.width), static_cast<jint>(b.view.height),
                                   static_cast<jint>(b.view.compression), static_cast<jint>(b.source_kind),
                                   b.is_jpeg ? JNI_TRUE : JNI_FALSE, data);
        env->SetObjectArrayElement(arr, static_cast<jsize>(i), o);
        env->DeleteLocalRef(data);
        env->DeleteLocalRef(o);
    }
    rawjxl_free_preview_blobs(blobs, count);
    return arr;
}

JNIEXPORT jobjectArray JNICALL Java_io_rawjxl_RawJxl_extractPreviewsFd(JNIEnv* env, jclass, jint fd) {
    return extract_previews_on_fd(env, static_cast<int>(fd));
}

JNIEXPORT jobjectArray JNICALL Java_io_rawjxl_RawJxl_extractPreviewsPath(JNIEnv* env, jclass, jstring path) {
    return static_cast<jobjectArray>(with_fd_path(env, path, O_RDONLY | O_CLOEXEC, [env](int fd) -> jobject {
        return extract_previews_on_fd(env, fd);
    }));
}

static jobject collect_tags_on_fd(JNIEnv* env, int fd) {
    rawjxl_tag *t0 = nullptr, *tr = nullptr, *te = nullptr;
    uint32_t n0 = 0, nr = 0, ne = 0;
    int32_t rc = rawjxl_dng_collect_tags_fd(fd, &t0, &n0, &tr, &nr, &te, &ne);
    if (rc != RAWJXL_OK) {
        throw_rawjxl(env, rc, "collectTags failed");
        return nullptr;
    }
    std::vector<rawjxl_tag> v0(t0, t0 + n0), vr(tr, tr + nr), ve(te, te + ne);
    jobject a0 = tags_to_array(env, v0, n0);
    jobject a1 = tags_to_array(env, vr, nr);
    jobject a2 = tags_to_array(env, ve, ne);
    jobject out = env->NewObject(g_ids.clsTagBundle, g_ids.ctorTagBundle, a0, a1, a2);
    rawjxl_free_tags(t0, n0);
    rawjxl_free_tags(tr, nr);
    rawjxl_free_tags(te, ne);
    env->DeleteLocalRef(a0);
    env->DeleteLocalRef(a1);
    env->DeleteLocalRef(a2);
    return out;
}

JNIEXPORT jobject JNICALL Java_io_rawjxl_RawJxl_collectTagsFd(JNIEnv* env, jclass, jint fd) {
    return collect_tags_on_fd(env, static_cast<int>(fd));
}

JNIEXPORT jobject JNICALL Java_io_rawjxl_RawJxl_collectTagsPath(JNIEnv* env, jclass, jstring path) {
    return with_fd_path(env, path, O_RDONLY | O_CLOEXEC, [env](int fd) -> jobject {
        return collect_tags_on_fd(env, fd);
    });
}

JNIEXPORT jobject JNICALL Java_io_rawjxl_RawJxl_oppoRestore(
    JNIEnv* env, jclass, jshortArray clean, jint width, jint height, jbyteArray payload) {
    if (!clean || !payload || width <= 0 || height <= 0) {
        throw_rawjxl(env, RAWJXL_ERR_INVALID_ARG, "invalid arguments to oppoRestore");
        return nullptr;
    }
    jsize expected = static_cast<jsize>(width) * static_cast<jsize>(height);
    if (env->GetArrayLength(clean) != expected) {
        throw_rawjxl(env, RAWJXL_ERR_INVALID_ARG, "clean.length != width*height");
        return nullptr;
    }
    ShortPin in_pin(env, clean);
    if (!in_pin.p) {
        if (!env->ExceptionCheck()) throw_rawjxl(env, RAWJXL_ERR_INVALID_ARG, "failed to pin clean");
        return nullptr;
    }
    jshortArray out_short = env->NewShortArray(expected);
    if (!out_short) return nullptr;
    jshort* out_p = env->GetShortArrayElements(out_short, nullptr);
    if (!out_p) return nullptr;

    jsize pn = env->GetArrayLength(payload);
    jbyte* pp = env->GetByteArrayElements(payload, nullptr);
    if (!pp) {
        env->ReleaseShortArrayElements(out_short, out_p, JNI_ABORT);
        return nullptr;
    }
    char sha_hex[65] = {0};
    int32_t rc = rawjxl_oppo_restore_u16(
        reinterpret_cast<const uint16_t*>(in_pin.p), reinterpret_cast<uint16_t*>(out_p),
        static_cast<uint32_t>(width), static_cast<uint32_t>(height),
        reinterpret_cast<const uint8_t*>(pp), static_cast<size_t>(pn), sha_hex);
    env->ReleaseByteArrayElements(payload, pp, JNI_ABORT);
    if (rc == RAWJXL_OK) {
        env->ReleaseShortArrayElements(out_short, out_p, 0);  // copy back to JVM array
        out_p = nullptr;
    } else {
        env->ReleaseShortArrayElements(out_short, out_p, JNI_ABORT);
        out_p = nullptr;
        throw_rawjxl(env, rc, "oppoRestore failed");
        return nullptr;
    }
    jstring sha_str = to_jstring(env, sha_hex);
    jobject res = env->NewObject(g_ids.clsRestoreResult, g_ids.ctorRestoreResult, out_short, sha_str);
    env->DeleteLocalRef(sha_str);
    return res;
}

JNIEXPORT jobject JNICALL Java_io_rawjxl_RawJxl_oppoRestoreFp16(
    JNIEnv* env, jclass, jshortArray fp16Bits, jint width, jint height, jbyteArray payload) {
    if (!fp16Bits || !payload || width <= 0 || height <= 0) {
        throw_rawjxl(env, RAWJXL_ERR_INVALID_ARG, "invalid arguments to oppoRestoreFp16");
        return nullptr;
    }
    jsize expected = static_cast<jsize>(width) * static_cast<jsize>(height);
    if (env->GetArrayLength(fp16Bits) != expected) {
        throw_rawjxl(env, RAWJXL_ERR_INVALID_ARG, "fp16Bits.length != width*height");
        return nullptr;
    }
    ShortPin in_pin(env, fp16Bits);
    if (!in_pin.p) {
        if (!env->ExceptionCheck()) throw_rawjxl(env, RAWJXL_ERR_INVALID_ARG, "failed to pin fp16Bits");
        return nullptr;
    }
    jshortArray out_short = env->NewShortArray(expected);
    if (!out_short) return nullptr;
    jshort* out_p = env->GetShortArrayElements(out_short, nullptr);
    if (!out_p) return nullptr;

    jsize pn = env->GetArrayLength(payload);
    jbyte* pp = env->GetByteArrayElements(payload, nullptr);
    if (!pp) {
        env->ReleaseShortArrayElements(out_short, out_p, JNI_ABORT);
        return nullptr;
    }
    char sha_hex[65] = {0};
    int32_t rc = rawjxl_oppo_restore_fp16(
        reinterpret_cast<const uint16_t*>(in_pin.p), reinterpret_cast<uint16_t*>(out_p),
        static_cast<uint32_t>(width), static_cast<uint32_t>(height),
        reinterpret_cast<const uint8_t*>(pp), static_cast<size_t>(pn), sha_hex);
    env->ReleaseByteArrayElements(payload, pp, JNI_ABORT);
    if (rc == RAWJXL_OK) {
        env->ReleaseShortArrayElements(out_short, out_p, 0);
        out_p = nullptr;
    } else {
        env->ReleaseShortArrayElements(out_short, out_p, JNI_ABORT);
        out_p = nullptr;
        throw_rawjxl(env, rc, "oppoRestoreFp16 failed");
        return nullptr;
    }
    jstring sha_str = to_jstring(env, sha_hex);
    jobject res = env->NewObject(g_ids.clsRestoreResult, g_ids.ctorRestoreResult, out_short, sha_str);
    env->DeleteLocalRef(sha_str);
    return res;
}

JNIEXPORT jobject JNICALL Java_io_rawjxl_RawJxl_oppoDenoise(
    JNIEnv* env, jclass, jshortArray orig, jint width, jint height, jobject opts) {
    if (!orig || width <= 0 || height <= 0) {
        throw_rawjxl(env, RAWJXL_ERR_INVALID_ARG, "invalid arguments to oppoDenoise");
        return nullptr;
    }
    const int64_t expected64 = static_cast<int64_t>(width) * height;
    if (expected64 > 0x7fffffffLL || env->GetArrayLength(orig) != static_cast<jsize>(expected64)) {
        throw_rawjxl(env, RAWJXL_ERR_INVALID_ARG, "orig.length != width*height");
        return nullptr;
    }
    const jsize expected = static_cast<jsize>(expected64);

    StrFieldArg s_make(env, opts, opts ? g_ids.fDO_make : nullptr);
    StrFieldArg s_model(env, opts, opts ? g_ids.fDO_model : nullptr);
    StrFieldArg s_ucm(env, opts, opts ? g_ids.fDO_ucm : nullptr);
    StrFieldArg s_forceGen(env, opts, opts ? g_ids.fDO_forceGen : nullptr);
    StrFieldArg s_cfaPat(env, opts, opts ? g_ids.fDO_cfaPat : nullptr);

    rawjxl_oppo_denoise_options opt{};
    rawjxl_oppo_denoise_options* opt_p = nullptr;
    if (opts) {
        opt.struct_size = sizeof(opt);
        opt.make = s_make.p;
        opt.model = s_model.p;
        opt.unique_camera_model = s_ucm.p;
        opt.force_gen = s_forceGen.p;
        opt.focal_mm = env->GetDoubleField(opts, g_ids.fDO_focal);
        opt.white_level = static_cast<uint32_t>(env->GetIntField(opts, g_ids.fDO_wl));
        opt.zero_black_level = env->GetBooleanField(opts, g_ids.fDO_zbl) ? 1 : 0;
        opt.cfa_id = env->GetIntField(opts, g_ids.fDO_cfaId);
        opt.cfa_pattern = s_cfaPat.p;
        opt.force_branch = env->GetIntField(opts, g_ids.fDO_branch);
        opt.disable_hw_sin = env->GetBooleanField(opts, g_ids.fDO_hwSin) ? 1 : 0;
        opt.num_threads = env->GetIntField(opts, g_ids.fDO_threads);
        opt.skip_self_verify = env->GetBooleanField(opts, g_ids.fDO_skipVer) ? 1 : 0;
        opt_p = &opt;
    }

    ShortPin in_pin(env, orig);
    if (!in_pin.p) {
        if (!env->ExceptionCheck()) throw_rawjxl(env, RAWJXL_ERR_INVALID_ARG, "failed to pin orig");
        return nullptr;
    }
    jshortArray out_short = env->NewShortArray(expected);
    if (!out_short) return nullptr;
    jshort* out_p = env->GetShortArrayElements(out_short, nullptr);
    if (!out_p) return nullptr;

    uint8_t* payload = nullptr;
    size_t payload_size = 0;
    rawjxl_oppo_denoise_info info{};
    int32_t rc = rawjxl_oppo_denoise_u16(
        reinterpret_cast<const uint16_t*>(in_pin.p), reinterpret_cast<uint16_t*>(out_p),
        static_cast<uint32_t>(width), static_cast<uint32_t>(height),
        opt_p, &payload, &payload_size, &info);

    if (rc != RAWJXL_OK || payload_size > 0x7fffffffULL) {
        if (payload) rawjxl_free(payload);
        env->ReleaseShortArrayElements(out_short, out_p, JNI_ABORT);
        throw_rawjxl(env, rc == RAWJXL_OK ? RAWJXL_ERR_TOO_LARGE : rc, "oppoDenoise failed");
        return nullptr;
    }
    env->ReleaseShortArrayElements(out_short, out_p, 0);

    jbyteArray out_pay = env->NewByteArray(static_cast<jsize>(payload_size));
    if (!out_pay) {
        rawjxl_free(payload);
        return nullptr;
    }
    if (payload_size > 0) {
        env->SetByteArrayRegion(out_pay, 0, static_cast<jsize>(payload_size), reinterpret_cast<const jbyte*>(payload));
    }
    rawjxl_free(payload);
    if (env->ExceptionCheck()) return nullptr;

    jobject jinfo = make_denoise_info_jobj(env, info);
    if (!jinfo || env->ExceptionCheck()) return nullptr;
    jobject res = env->NewObject(g_ids.clsDenoiseResult, g_ids.ctorDenoiseResult, out_short, out_pay, jinfo);
    env->DeleteLocalRef(jinfo);
    return res;
}

JNIEXPORT jobject JNICALL Java_io_rawjxl_RawJxl_oppoDenoiseFp16(
    JNIEnv* env, jclass, jshortArray orig, jint width, jint height, jobject opts) {
    if (!orig || width <= 0 || height <= 0) {
        throw_rawjxl(env, RAWJXL_ERR_INVALID_ARG, "invalid arguments to oppoDenoiseFp16");
        return nullptr;
    }
    const int64_t expected64 = static_cast<int64_t>(width) * height;
    if (expected64 > 0x7fffffffLL || env->GetArrayLength(orig) != static_cast<jsize>(expected64)) {
        throw_rawjxl(env, RAWJXL_ERR_INVALID_ARG, "orig.length != width*height");
        return nullptr;
    }
    const jsize expected = static_cast<jsize>(expected64);

    StrFieldArg s_make(env, opts, opts ? g_ids.fDO_make : nullptr);
    StrFieldArg s_model(env, opts, opts ? g_ids.fDO_model : nullptr);
    StrFieldArg s_ucm(env, opts, opts ? g_ids.fDO_ucm : nullptr);
    StrFieldArg s_forceGen(env, opts, opts ? g_ids.fDO_forceGen : nullptr);
    StrFieldArg s_cfaPat(env, opts, opts ? g_ids.fDO_cfaPat : nullptr);

    rawjxl_oppo_denoise_options opt{};
    rawjxl_oppo_denoise_options* opt_p = nullptr;
    if (opts) {
        opt.struct_size = sizeof(opt);
        opt.make = s_make.p;
        opt.model = s_model.p;
        opt.unique_camera_model = s_ucm.p;
        opt.force_gen = s_forceGen.p;
        opt.focal_mm = env->GetDoubleField(opts, g_ids.fDO_focal);
        opt.white_level = static_cast<uint32_t>(env->GetIntField(opts, g_ids.fDO_wl));
        opt.zero_black_level = env->GetBooleanField(opts, g_ids.fDO_zbl) ? 1 : 0;
        opt.cfa_id = env->GetIntField(opts, g_ids.fDO_cfaId);
        opt.cfa_pattern = s_cfaPat.p;
        opt.force_branch = env->GetIntField(opts, g_ids.fDO_branch);
        opt.disable_hw_sin = env->GetBooleanField(opts, g_ids.fDO_hwSin) ? 1 : 0;
        opt.num_threads = env->GetIntField(opts, g_ids.fDO_threads);
        opt.skip_self_verify = env->GetBooleanField(opts, g_ids.fDO_skipVer) ? 1 : 0;
        opt_p = &opt;
    }

    ShortPin in_pin(env, orig);
    if (!in_pin.p) {
        if (!env->ExceptionCheck()) throw_rawjxl(env, RAWJXL_ERR_INVALID_ARG, "failed to pin orig");
        return nullptr;
    }
    jshortArray out_short = env->NewShortArray(expected);
    if (!out_short) return nullptr;
    jshort* out_p = env->GetShortArrayElements(out_short, nullptr);
    if (!out_p) return nullptr;

    uint8_t* payload = nullptr;
    size_t payload_size = 0;
    int32_t is_fp16 = 0;
    rawjxl_oppo_denoise_info info{};
    int32_t rc = rawjxl_oppo_denoise_fp16(
        reinterpret_cast<const uint16_t*>(in_pin.p), reinterpret_cast<uint16_t*>(out_p),
        static_cast<uint32_t>(width), static_cast<uint32_t>(height),
        opt_p, &is_fp16, &payload, &payload_size, &info);

    if (rc != RAWJXL_OK || payload_size > 0x7fffffffULL) {
        if (payload) rawjxl_free(payload);
        env->ReleaseShortArrayElements(out_short, out_p, JNI_ABORT);
        throw_rawjxl(env, rc == RAWJXL_OK ? RAWJXL_ERR_TOO_LARGE : rc, "oppoDenoiseFp16 failed");
        return nullptr;
    }
    env->ReleaseShortArrayElements(out_short, out_p, 0);

    jbyteArray out_pay = env->NewByteArray(static_cast<jsize>(payload_size));
    if (!out_pay) {
        rawjxl_free(payload);
        return nullptr;
    }
    if (payload_size > 0) {
        env->SetByteArrayRegion(out_pay, 0, static_cast<jsize>(payload_size), reinterpret_cast<const jbyte*>(payload));
    }
    rawjxl_free(payload);
    if (env->ExceptionCheck()) return nullptr;

    jobject jinfo = make_denoise_info_jobj(env, info);
    if (!jinfo || env->ExceptionCheck()) return nullptr;
    jobject res = env->NewObject(g_ids.clsDenoiseFp16Result, g_ids.ctorDenoiseFp16Result,
                                 out_short, is_fp16 ? JNI_TRUE : JNI_FALSE, out_pay, jinfo);
    env->DeleteLocalRef(jinfo);
    return res;
}

JNIEXPORT jobject JNICALL Java_io_rawjxl_RawJxl_oppoDenoiseDngFd(
    JNIEnv* env, jclass, jint in_fd, jint out_fd, jobject opts) {
    StrFieldArg s_extPath(env, opts, opts ? g_ids.fOD_extPath : nullptr);
    rawjxl_oppo_dng_options opt{};
    rawjxl_oppo_dng_options* opt_p = nullptr;
    if (opts) {
        opt.struct_size = sizeof(opt);
        opt.jxl_effort = env->GetIntField(opts, g_ids.fOD_effort);
        opt.jxl_group_shift = env->GetIntField(opts, g_ids.fOD_gs);
        opt.row_interleave = env->GetIntField(opts, g_ids.fOD_rif);
        opt.col_interleave = env->GetIntField(opts, g_ids.fOD_cif);
        opt.keep_previews_in_dng = env->GetBooleanField(opts, g_ids.fOD_keepPrev) ? 1 : 0;
        opt.external_preview_fd = env->GetIntField(opts, g_ids.fOD_extFd);
        opt.external_preview_path = s_extPath.p;
        opt.num_threads = env->GetIntField(opts, g_ids.fOD_threads);
        opt.cfa_id_override = env->GetIntField(opts, g_ids.fOD_cfaOv);
        opt_p = &opt;
    }

    rawjxl_oppo_dng_info info{};
    int32_t rc = rawjxl_oppo_dng_denoise_fd(static_cast<int>(in_fd), static_cast<int>(out_fd), opt_p, &info);
    if (rc != RAWJXL_OK) {
        throw_rawjxl(env, rc, "oppoDenoiseDngFd failed");
        return nullptr;
    }
    jobject jden = make_denoise_info_jobj(env, info.denoise);
    if (!jden || env->ExceptionCheck()) return nullptr;
    jdouble tms[3] = {info.decode_ms, info.write_ms, info.e2e_ms};
    jdoubleArray jt = env->NewDoubleArray(3);
    if (!jt) { env->DeleteLocalRef(jden); return nullptr; }
    env->SetDoubleArrayRegion(jt, 0, 3, tms);
    jobject res = env->NewObject(g_ids.clsOppoDngInfo, g_ids.ctorOppoDngInfo,
        jden, static_cast<jint>(info.raw_width), static_cast<jint>(info.raw_height),
        static_cast<jint>(info.input_compression), static_cast<jboolean>(info.already_had_payload != 0),
        static_cast<jint>(info.row_interleave), static_cast<jint>(info.col_interleave), jt);
    env->DeleteLocalRef(jden);
    env->DeleteLocalRef(jt);
    return res;
}

}  // extern "C"
