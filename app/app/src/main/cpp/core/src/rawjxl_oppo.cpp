// OPPO RAW Max deterministic inverse (restore original Bayer from clean Bayer + recovery payload).
// Bit-exact port of rawmax_inverse_all.py --restore math:
//   - v1 (RMAXBAY1): _predicted_cfa (Adreno classic / IEEE float32)
//   - v2 (RMAXBAY2): _predicted_v2_cfa predictor 0 (Y_lum) & predictor 1 (RGB CFA Hamilton-Adams)
//                    sin_mode in {adreno840, mali, x7u_750} are pure integer/IEEE arithmetic and bit-exact across CPUs;
//                    sin_mode == ieee32 uses libm sinf/logf/cosf (platform libm may differ by last ulp).
//
// IMPORTANT: compile this translation unit with -ffp-contract=off -fno-fast-math so that none of the
// double intermediate roundings in _fma32 / Box-Muller polynomials get contracted into FMA.
//
// SPDX-License-Identifier: Apache-2.0
#include "rawjxl/rawjxl.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <mutex>
#include <array>
#include <climits>
#include <cmath>
#include <cstdint>
#include <limits>
#include <cstring>
#include <new>
#include <string>
#include <vector>

#include <zlib.h>
#if defined(__aarch64__) || defined(__ARM_NEON)
#include <arm_neon.h>
#endif

#include "rawjxl_hash.h"
#include "vendor/rawjxl_parallel.h"

namespace rawjxl_detail {

void set_core_error(const std::string& msg);

#include "oppo_tables.inc"

namespace {


namespace mxp {
struct F2 { float x, y; };
struct F3 { float x, y, z; };
inline uint32_t u32f(float f) { uint32_t u; std::memcpy(&u, &f, 4); return u; }
inline float f32u(uint32_t u) { float f; std::memcpy(&f, &u, 4); return f; }
inline F2 mk2(float x, float y) { return F2{x, y}; }
inline F3 mk3(float x, float y, float z) { return F3{x, y, z}; }

inline F2 df_q2s(float a, float b) { float s = a + b; float e = b - (s - a); return mk2(s, e); }
inline F2 df_2s(float a, float b) { float s = a + b; float bb = s - a; float e = (a - (s - bb)) + (b - bb); return mk2(s, e); }
inline F2 df_2p(float a, float b) { float p = a * b; return mk2(p, std::fma(a, b, -p)); }
inline F2 df_add(F2 a, F2 b) { F2 s = df_2s(a.x, b.x); float e = s.y + (a.y + b.y); return df_q2s(s.x, e); }
inline F2 df_sub(F2 a, F2 b) { return df_add(a, mk2(-b.x, -b.y)); }
inline F2 df_mul(F2 a, F2 b) { F2 p = df_2p(a.x, b.x); float e = p.y + ((a.x * b.y) + (a.y * b.x)); return df_q2s(p.x, e); }
inline F2 df_mul_f32(F2 a, float b) { F2 p = df_2p(a.x, b); float e = p.y + a.y * b; return df_q2s(p.x, e); }
inline F2 df_div(F2 a, F2 b) { float q1 = a.x / b.x; F2 r = df_sub(a, df_mul_f32(b, q1)); float q2 = r.x / b.x; return df_q2s(q1, q2); }
inline F2 df_sqrt(F2 a) {
    if (a.x <= 0.0f) return mk2(0.0f, 0.0f);
    float x0 = std::sqrt(a.x);
    F2 x = mk2(x0, 0.0f);
    F2 s = df_add(x, df_div(a, x));
    return mk2(s.x * 0.5f, s.y * 0.5f);
}
inline float df_to_f32(F2 a) { return a.x + a.y; }
inline float df_rint(F2 a) {
    F2 n = df_q2s(a.x, a.y);
    float r = std::rint(n.x);
    float rem = n.x - r;
    if (rem == 0.5f && n.y > 0.0f) return r + 1.0f;
    if (rem == -0.5f && n.y < 0.0f) return r - 1.0f;
    return r;
}
inline F2 df_clamp(F2 a, float lo, float hi) {
    if (a.x < lo || (a.x == lo && a.y < 0.0f)) return mk2(lo, 0.0f);
    if (a.x > hi || (a.x == hi && a.y > 0.0f)) return mk2(hi, 0.0f);
    return a;
}

inline F3 tf_renorm3(float a0, float a1, float a2) {
    F2 s = df_2s(a1, a2); F2 t = df_2s(a0, s.x); F2 u = df_2s(t.y, s.y);
    F2 v = df_q2s(t.x, u.x); F2 w = df_q2s(v.y, u.y);
    return mk3(v.x, w.x, w.y);
}
inline F3 tf_add(F3 a, F3 b) {
    F2 s0 = df_2s(a.x, b.x), s1 = df_2s(a.y, b.y), s2 = df_2s(a.z, b.z);
    F2 t1 = df_2s(s0.y, s1.x);
    float t2 = ((s1.y + s2.x) + t1.y) + s2.y;
    return tf_renorm3(s0.x, t1.x, t2);
}
inline F3 tf_sub(F3 a, F3 b) { return tf_add(a, mk3(-b.x, -b.y, -b.z)); }
inline F3 tf_mul(F3 a, F3 b) {
    F2 p00 = df_2p(a.x, b.x), p01 = df_2p(a.x, b.y), p10 = df_2p(a.y, b.x);
    F2 s1 = df_2s(p00.y, p01.x), s2 = df_2s(s1.x, p10.x);
    float t2 = (((s1.y + s2.y) + p01.y) + p10.y) + ((a.x * b.z + a.z * b.x) + a.y * b.y);
    return tf_renorm3(p00.x, s2.x, t2);
}
inline F3 tf_mul_f32(F3 a, float b) {
    F2 p0 = df_2p(a.x, b), p1 = df_2p(a.y, b);
    F2 s1 = df_2s(p0.y, p1.x);
    float t2 = (s1.y + p1.y) + a.z * b;
    return tf_renorm3(p0.x, s1.x, t2);
}
inline F3 tf_div(F3 a, F3 b) {
    float q0 = a.x / b.x;
    F3 r = tf_sub(a, tf_mul_f32(b, q0));
    float q1 = r.x / b.x;
    r = tf_sub(r, tf_mul_f32(b, q1));
    float q2 = r.x / b.x;
    return tf_renorm3(q0, q1, q2);
}
inline F3 tf_sqrt(F3 a) {
    if (a.x <= 0.0f) return mk3(0.0f, 0.0f, 0.0f);
    F3 r = mk3(1.0f / std::sqrt(a.x), 0.0f, 0.0f);
    const F3 one = mk3(1.0f, 0.0f, 0.0f);
    F3 e = tf_sub(one, tf_mul(a, tf_mul(r, r)));
    F3 dr = tf_mul(r, e);
    r = tf_add(r, mk3(dr.x * 0.5f, dr.y * 0.5f, dr.z * 0.5f));
    e = tf_sub(one, tf_mul(a, tf_mul(r, r)));
    dr = tf_mul(r, e);
    r = tf_add(r, mk3(dr.x * 0.5f, dr.y * 0.5f, dr.z * 0.5f));
    return tf_mul(a, r);
}
inline float tf_to_f32(F3 a) {
    float y2 = a.y + a.z;
    if (y2 == a.y && a.z != 0.0f && ((u32f(a.y) & 0x7fffffu) == 0u)) {
        y2 = std::nextafter(a.y, (a.z > 0.0f) ? f32u(0x7f800000u) : f32u(0xff800000u));
    }
    return a.x + y2;
}

static const F3 kTF_LN2    = mk3(f32u(0x3f317218u), f32u(0xb102e308u), f32u(0xa5000000u));
static const F3 kTF_TWO_PI = mk3(f32u(0x40c90fdbu), f32u(0xb43bbd2eu), f32u(0xa8000000u));
static const F3 kTF_THIRD  = mk3(f32u(0x3eaaaaabu), f32u(0xb22aaaabu), f32u(0x25a00000u));
static const F3 kTF_LOG_0  = mk3(f32u(0x3dba2e8cu), f32u(0xb13a2e8cu), f32u(0x24c00000u));
static const F3 kTF_LOG_1  = mk3(f32u(0x3de38e39u), f32u(0xb0638e39u), f32u(0x00000000u));
static const F3 kTF_LOG_2  = mk3(f32u(0x3e124925u), f32u(0xb1db6db7u), f32u(0x24800000u));
static const F3 kTF_LOG_3  = mk3(f32u(0x3e4ccccdu), f32u(0xb14ccccdu), f32u(0x24800000u));
static const F3 kTF_LOG_4  = mk3(f32u(0x3eaaaaabu), f32u(0xb22aaaabu), f32u(0x25a00000u));
static const F3 kTF_LOG_5  = mk3(f32u(0x3f800000u), f32u(0x00000000u), f32u(0x00000000u));
static const F3 kTF_COS_0  = mk3(f32u(0x2d49cba5u), f32u(0x208c07cau), f32u(0x93c00000u));
static const F3 kTF_COS_1  = mk3(f32u(0xb10f76c7u), f32u(0xa4ff8d8au), f32u(0x18800000u));
static const F3 kTF_COS_2  = mk3(f32u(0x3493f27eu), f32u(0xa808760au), f32u(0x9b800000u));
static const F3 kTF_COS_3  = mk3(f32u(0xb7d00d01u), f32u(0x2abfcbfdu), f32u(0x9e000000u));
static const F3 kTF_COS_4  = mk3(f32u(0x3ab60b61u), f32u(0xae13e93fu), f32u(0x21e00000u));
static const F3 kTF_COS_5  = mk3(f32u(0xbd2aaaabu), f32u(0x30aaaaabu), f32u(0xa4200000u));
static const F3 kTF_COS_6  = mk3(f32u(0x3f000000u), f32u(0x00000000u), f32u(0x00000000u));

inline F2 df_det_log(float u_f32) {
    uint32_t bits = u32f(u_f32);
    uint32_t adj = bits + (0x3F800000u - 0x3F3504F3u);
    uint32_t exp_u = adj >> 23;
    int exp_i = int(exp_u) - 127;
    uint32_t m_bits = (bits - (exp_u << 23)) + 0x3F800000u;
    float m = f32u(m_bits);
    F2 m_df = mk2(m, 0.0f);
    F2 z = df_div(df_sub(m_df, mk2(1.0f, 0.0f)), df_add(m_df, mk2(1.0f, 0.0f)));
    F2 z2 = df_mul(z, z);
    F2 p = df_add(df_mul(mk2(kTF_LOG_0.x, kTF_LOG_0.y), z2), mk2(kTF_LOG_1.x, kTF_LOG_1.y));
    p = df_add(df_mul(p, z2), mk2(kTF_LOG_2.x, kTF_LOG_2.y));
    p = df_add(df_mul(p, z2), mk2(kTF_LOG_3.x, kTF_LOG_3.y));
    p = df_add(df_mul(p, z2), mk2(kTF_LOG_4.x, kTF_LOG_4.y));
    p = df_add(df_mul(p, z2), mk2(kTF_LOG_5.x, kTF_LOG_5.y));
    F2 term = df_mul(mk2(2.0f * z.x, 2.0f * z.y), p);
    return df_add(df_mul_f32(mk2(kTF_LN2.x, kTF_LN2.y), float(exp_i)), term);
}
inline F3 tf_det_log(float u_f32) {
    uint32_t bits = u32f(u_f32);
    uint32_t adj = bits + (0x3F800000u - 0x3F3504F3u);
    uint32_t exp_u = adj >> 23;
    int exp_i = int(exp_u) - 127;
    uint32_t m_bits = (bits - (exp_u << 23)) + 0x3F800000u;
    float m = f32u(m_bits);
    F3 m_tf = mk3(m, 0.0f, 0.0f);
    F3 z = tf_div(tf_sub(m_tf, mk3(1.0f, 0.0f, 0.0f)), tf_add(m_tf, mk3(1.0f, 0.0f, 0.0f)));
    F3 z2 = tf_mul(z, z);
    F3 p = tf_add(tf_mul(kTF_LOG_0, z2), kTF_LOG_1);
    p = tf_add(tf_mul(p, z2), kTF_LOG_2);
    p = tf_add(tf_mul(p, z2), kTF_LOG_3);
    p = tf_add(tf_mul(p, z2), kTF_LOG_4);
    p = tf_add(tf_mul(p, z2), kTF_LOG_5);
    F3 term = tf_mul(mk3(2.0f * z.x, 2.0f * z.y, 2.0f * z.z), p);
    return tf_add(tf_mul_f32(kTF_LN2, float(exp_i)), term);
}
inline F2 df_det_cos_2pi(float v_f32) {
    F2 v_df = (v_f32 > 0.5f) ? df_sub(mk2(1.0f, 0.0f), mk2(v_f32, 0.0f)) : mk2(v_f32, 0.0f);
    bool neg = (v_df.x > 0.25f) || (v_df.x == 0.25f && v_df.y > 0.0f);
    F2 t_df = neg ? df_sub(mk2(0.5f, 0.0f), v_df) : v_df;
    F2 x = df_mul(t_df, mk2(kTF_TWO_PI.x, kTF_TWO_PI.y));
    F2 x2 = df_mul(x, x);
    F2 c = df_add(df_mul(mk2(kTF_COS_0.x, kTF_COS_0.y), x2), mk2(kTF_COS_1.x, kTF_COS_1.y));
    c = df_add(df_mul(c, x2), mk2(kTF_COS_2.x, kTF_COS_2.y));
    c = df_add(df_mul(c, x2), mk2(kTF_COS_3.x, kTF_COS_3.y));
    c = df_add(df_mul(c, x2), mk2(kTF_COS_4.x, kTF_COS_4.y));
    c = df_add(df_mul(c, x2), mk2(kTF_COS_5.x, kTF_COS_5.y));
    c = df_add(df_mul(c, x2), mk2(kTF_COS_6.x, kTF_COS_6.y));
    F2 res = df_sub(mk2(1.0f, 0.0f), df_mul(x2, c));
    return neg ? mk2(-res.x, -res.y) : res;
}
inline F3 tf_det_cos_2pi(float v_f32) {
    if (v_f32 == 0.25f || v_f32 == 0.75f) return mk3(-0x1.1e76p-34f, 0.0f, 0.0f);
    F3 v_tf = (v_f32 > 0.5f) ? tf_sub(mk3(1.0f, 0.0f, 0.0f), mk3(v_f32, 0.0f, 0.0f)) : mk3(v_f32, 0.0f, 0.0f);
    bool neg = (v_tf.x > 0.25f) || (v_tf.x == 0.25f && (v_tf.y > 0.0f || (v_tf.y == 0.0f && v_tf.z > 0.0f)));
    F3 t_tf = neg ? tf_sub(mk3(0.5f, 0.0f, 0.0f), v_tf) : v_tf;
    F3 x = tf_mul(t_tf, kTF_TWO_PI);
    F3 x2 = tf_mul(x, x);
    F3 c = tf_add(tf_mul(kTF_COS_0, x2), kTF_COS_1);
    c = tf_add(tf_mul(c, x2), kTF_COS_2);
    c = tf_add(tf_mul(c, x2), kTF_COS_3);
    c = tf_add(tf_mul(c, x2), kTF_COS_4);
    c = tf_add(tf_mul(c, x2), kTF_COS_5);
    c = tf_add(tf_mul(c, x2), kTF_COS_6);
    F3 res = tf_sub(mk3(1.0f, 0.0f, 0.0f), tf_mul(x2, c));
    return neg ? mk3(-res.x, -res.y, -res.z) : res;
}
inline F2 df_det_gauss(float u, float v) {
    F2 lg = df_det_log(u);
    F2 neg2lg = mk2(-2.0f * lg.x, -2.0f * lg.y);
    if (neg2lg.x <= 0.0f) return mk2(0.0f, 0.0f);
    return df_mul(df_sqrt(neg2lg), df_det_cos_2pi(v));
}
inline F3 tf_det_gauss(float u, float v) {
    F3 lg = tf_det_log(u);
    F3 neg2lg = mk3(-2.0f * lg.x, -2.0f * lg.y, -2.0f * lg.z);
    if (neg2lg.x <= 0.0f) return mk3(0.0f, 0.0f, 0.0f);
    return tf_mul(tf_sqrt(neg2lg), tf_det_cos_2pi(v));
}
inline bool df_near_half_ulp(F2 a) {
    uint32_t ax = u32f(a.x) & 0x7fffffffu;
    uint32_t ex = ax >> 23;
    if (ex < 114u) return true;
    float half_ulp = f32u((ex - 24u) << 23);
    if ((ax & 0x7fffffu) == 0u && ((a.x > 0.0f) != (a.y > 0.0f)) && a.y != 0.0f) half_ulp *= 0.5f;
    return std::fabs(std::fabs(a.y) - half_ulp) <= (half_ulp * 6.103515625e-5f);
}

typedef double (*log_fn)(float);
typedef double (*cos_fn)(float);
inline const std::array<float, 4 * 16384>& factors(log_fn lf, cos_fn cf) {
    static std::array<float, 4 * 16384> tbl = ([lf, cf]() {
        std::array<float, 4 * 16384> t{};
        for (int i = 0; i < 16384; ++i) {
            float x = (i == 0) ? 0.01f : float(i) * 0x1p-14f;
            double r = std::sqrt(std::max(0.0, -2.0 * lf(x)));
            double v = cf(x) / 3.0;
            t[4*i] = float(r); t[4*i + 1] = float(r - t[4*i]);
            t[4*i + 2] = float(v); t[4*i + 3] = float(v - t[4*i + 2]);
        }
        return t;
    })();
    return tbl;
}
inline int factor_index(float x) {
    if (x == 0.01f) return 0;
    float scaled = x * 16384.0f;
    int i = int(scaled);
    return (float(i) == scaled && i < 16384) ? i : -1;
}
inline F2 cached_g3(float u, float v, const std::array<float, 4 * 16384>& fac) {
    int i = factor_index(u), j = factor_index(v);
    if ((i | j) < 0) {
        if (v == 0.25f || v == 0.75f)
            return df_mul(df_sqrt(df_mul_f32(df_det_log(u), -2.0f)),
                          mk2(fac[4*j+2], fac[4*j+3]));
        return df_mul(df_det_gauss(u, v), mk2(kTF_THIRD.x, kTF_THIRD.y));
    }
    return df_mul(mk2(fac[4*i], fac[4*i+1]), mk2(fac[4*j+2], fac[4*j+3]));
}
inline float cached_rgb(float u, float v, const std::array<float, 4 * 16384>& fac) {
    F2 a = cached_g3(u, v, fac);
    if (df_near_half_ulp(a)) return tf_to_f32(tf_mul(tf_det_gauss(u, v), kTF_THIRD));
    return df_to_f32(a);
}

inline float fract840(float x) { float f = x - std::floor(x); return std::min(f, f32u(0x3f7fffffu)); }
inline float adreno840_sin_metal(float x) {
    float ax = std::fabs(x);
    uint32_t bits = u32f(ax);
    int exp_i = std::clamp(int(bits >> 23) - 127, 0, 25);
    uint64_t exponent = uint64_t(exp_i);
    uint64_t mantissa = uint64_t((bits & 0x7fffffu) | 0x800000u);
    uint64_t hi = mantissa * 0x517cc1b727ull;
    uint64_t lo = mantissa * (0x441529fc27ull >> (27ull - exponent));
    uint64_t t = (hi << exponent) + (lo >> 14);
    uint64_t q = t >> 62;
    uint64_t mask = (q & 1ull) ? 0xffffffffffffffffull : 0ull;
    uint64_t f = (t ^ mask) & 0x3fffffffffffffffull;
    int bitlen = (f == 0ull) ? 0 : (64 - __builtin_clzll(f));
    int sh = std::max(0, bitlen - 32);
    float u = std::ldexp(float(f >> uint64_t(sh)), sh - 62);
    const float half_pi = f32u(0x3fc90fdbu);
    const float two_over_pi = 0.6366197723675814f;
    if (ax <= half_pi) u = ax * two_over_pi;
    float r = u * half_pi;
    float y = r * 0.5f;
    float y2 = y * y;
    float p = f32u(0x3a2e9c5bu) * y2 + f32u(0xbc4fb223u);
    p = p * y2 + f32u(0x3e08873eu);
    p = p * y2 + f32u(0xbf2aaaa4u);
    float out = (p * y2) * r + r;
    bool neg = ((q & 2ull) != 0ull) ^ ((u32f(x) >> 31) != 0u);
    return neg ? -out : out;
}
inline float pro_random_840_metal(float x) {
    float s = adreno840_sin_metal(x);
    float y = fract840(10000.0f * s);
    y = fract840(100.0f * y);
    return std::min(std::max(y, 0.01f), f32u(0x3f7fffffu));
}

inline int reflect_idx(int i, int n) {
    if (i < 0) return -i;
    if (i >= n) return 2 * n - 2 - i;
    return i;
}
static const int kCfaLutM[4][4] = {{0,1,1,2},{1,0,2,1},{1,2,0,1},{2,1,1,0}};
inline int cfa_color_m(int y, int x, int cfa_id) { return kCfaLutM[cfa_id][((y & 1) << 1) | (x & 1)]; }
inline int cfa_ry_m(int cfa_id) { return (cfa_id == 0 || cfa_id == 1) ? 0 : 1; }

// Exact CPU port of Metal rm_predict_v2_mode (Adreno 840 field, mode==0).
// parallel_for_fn(y0, y1, fn) parallelizes row bands [y0, y1).
template <typename ParallelForN>
void predict_v2_metal_840(const uint16_t* clean, int w, int h, int cfa_id, float shift_f32,
                          const double* params6, uint16_t* out_guess, ParallelForN parallel_for_n,
                          log_fn lf, cos_fn cf) {
    const auto& fac = factors(lf, cf);
    std::vector<float> G(size_t(w) * h);
    auto pband = [&](auto body) {
        const int step = 64;
        int nb = (h + step - 1) / step;
        parallel_for_n(nb, [&](int bi) {
            int y0 = bi * step, y1 = std::min(h, y0 + step);
            body(y0, y1);
        });
    };
    pband([&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            for (int x = 0; x < w; ++x) {
                int col = cfa_color_m(y, x, cfa_id);
                float c = float(clean[size_t(y) * w + x]);
                if (col == 1) { G[size_t(y) * w + x] = c; continue; }
                int xm1 = reflect_idx(x - 1, w), xp1 = reflect_idx(x + 1, w);
                int xm2 = reflect_idx(x - 2, w), xp2 = reflect_idx(x + 2, w);
                int ym1 = reflect_idx(y - 1, h), yp1 = reflect_idx(y + 1, h);
                int ym2 = reflect_idx(y - 2, h), yp2 = reflect_idx(y + 2, h);
                float l1 = float(clean[size_t(y) * w + xm1]), r1 = float(clean[size_t(y) * w + xp1]);
                float u1 = float(clean[size_t(ym1) * w + x]), d1 = float(clean[size_t(yp1) * w + x]);
                float l2 = float(clean[size_t(y) * w + xm2]), r2 = float(clean[size_t(y) * w + xp2]);
                float u2 = float(clean[size_t(ym2) * w + x]), d2 = float(clean[size_t(yp2) * w + x]);
                float gh = (l1 + r1) * 0.5f, gv = (u1 + d1) * 0.5f;
                float dh = std::fabs(l1 - r1) + std::fabs(2.0f * c - l2 - r2);
                float dv = std::fabs(u1 - d1) + std::fabs(2.0f * c - u2 - d2);
                float wh = 1.0f / (dh * dh + 16.0f), wv = 1.0f / (dv * dv + 16.0f);
                G[size_t(y) * w + x] = (wh * gh + wv * gv) / (wh + wv);
            }
        }
    });

    float a0h, a0l, a1h, a1l, a2h, a2l, b0h, b0l, b1h, b1l, b2h, b2l;
    auto split = [](double v, float& hi, float& lo) { hi = float(v); lo = float(v - double(hi)); };
    split(params6[0] / 256.0, a0h, a0l); split(params6[1] / 256.0, a1h, a1l); split(params6[2] / 256.0, a2h, a2l);
    split(params6[3], b0h, b0l); split(params6[4], b1h, b1l); split(params6[5], b2h, b2l);

    pband([&](int y0, int y1) {
        std::vector<float> fld(size_t(w) * 3);
        for (int y = y0; y < y1; ++y) {
            for (int x = 0; x < w; ++x) {
                uint64_t n_idx = uint64_t(y) * uint64_t(w) + uint64_t(x);
                float s = float(n_idx) + shift_f32;
                fld[3*x + 0] = cached_rgb(pro_random_840_metal(s + 1.0f), pro_random_840_metal(s + 100.0f), fac);
                fld[3*x + 1] = cached_rgb(pro_random_840_metal(s + 2.0f), pro_random_840_metal(s + 200.0f), fac);
                fld[3*x + 2] = cached_rgb(pro_random_840_metal(s + 3.0f), pro_random_840_metal(s + 300.0f), fac);
            }
            for (int x = 0; x < w; ++x) {
                int col = cfa_color_m(y, x, cfa_id);
                float c = float(clean[size_t(y) * w + x]);
                float g = G[size_t(y) * w + x];
                int xm1 = reflect_idx(x - 1, w), xp1 = reflect_idx(x + 1, w);
                int ym1 = reflect_idx(y - 1, h), yp1 = reflect_idx(y + 1, h);
                float r_val, b_val;
                if (col == 0 || col == 2) {
                    float tl = float(clean[size_t(ym1) * w + xm1]);
                    float tr = float(clean[size_t(ym1) * w + xp1]);
                    float bl = float(clean[size_t(yp1) * w + xm1]);
                    float br = float(clean[size_t(yp1) * w + xp1]);
                    float gtl = G[size_t(ym1) * w + xm1] - g;
                    float gtr = G[size_t(ym1) * w + xp1] - g;
                    float gbl = G[size_t(yp1) * w + xm1] - g;
                    float gbr = G[size_t(yp1) * w + xp1] - g;
                    float wtl = 1.0f / (gtl * gtl + 16.0f);
                    float wtr = 1.0f / (gtr * gtr + 16.0f);
                    float wbl = 1.0f / (gbl * gbl + 16.0f);
                    float wbr = 1.0f / (gbr * gbr + 16.0f);
                    float diag = (wtl * tl + wtr * tr + wbl * bl + wbr * br) / (wtl + wtr + wbl + wbr);
                    if (col == 0) { r_val = c; b_val = diag; } else { r_val = diag; b_val = c; }
                } else {
                    float l1 = float(clean[size_t(y) * w + xm1]);
                    float r1 = float(clean[size_t(y) * w + xp1]);
                    float u1 = float(clean[size_t(ym1) * w + x]);
                    float d1 = float(clean[size_t(yp1) * w + x]);
                    float gl = G[size_t(y) * w + xm1] - g;
                    float gr = G[size_t(y) * w + xp1] - g;
                    float gu = G[size_t(ym1) * w + x] - g;
                    float gd = G[size_t(yp1) * w + x] - g;
                    float wl = 1.0f / (gl * gl + 16.0f), wr = 1.0f / (gr * gr + 16.0f);
                    float h_i = (wl * l1 + wr * r1) / (wl + wr);
                    float wu = 1.0f / (gu * gu + 16.0f), wd = 1.0f / (gd * gd + 16.0f);
                    float v_i = (wu * u1 + wd * d1) / (wu + wd);
                    if ((y & 1) == cfa_ry_m(cfa_id)) { r_val = h_i; b_val = v_i; } else { r_val = v_i; b_val = h_i; }
                }
                float rx = std::min(std::max(r_val, 0.0f), 65535.0f);
                float gx = std::min(std::max(g, 0.0f), 65535.0f);
                float bx = std::min(std::max(b_val, 0.0f), 65535.0f);
                F2 d0 = df_mul_f32(df_sqrt(df_add(df_mul(mk2(rx, 0.0f), mk2(a0h, a0l)), mk2(b0h, b0l))), fld[3*x+0]);
                F2 d1 = df_mul_f32(df_sqrt(df_add(df_mul(mk2(gx, 0.0f), mk2(a1h, a1l)), mk2(b1h, b1l))), fld[3*x+1]);
                F2 d2 = df_mul_f32(df_sqrt(df_add(df_mul(mk2(bx, 0.0f), mk2(a2h, a2l)), mk2(b2h, b2l))), fld[3*x+2]);
                F2 delta = df_add(df_add(d0, d1), d2);
                F2 pred = df_add(mk2(c, 0.0f), delta);
                out_guess[size_t(y) * w + x] = uint16_t(df_rint(df_clamp(pred, 0.0f, 65535.0f)));
            }
        }
    });
}
}  // namespace mxp


inline float f32u(uint32_t u) { float f; std::memcpy(&f, &u, 4); return f; }
inline uint32_t u32f(float f) { uint32_t u; std::memcpy(&u, &f, 4); return u; }
inline double f64u(uint64_t u) { double d; std::memcpy(&d, &u, 8); return d; }

inline float addf(float a, float b) { return a + b; }
inline float subf(float a, float b) { return a - b; }
inline float mulf(float a, float b) { return a * b; }
inline float divf(float a, float b) { return a / b; }

// Python _fma32: (a.astype(float64) * b.astype(float64) + c.astype(float64)).astype(float32)
inline float fma32_py(float a, float b, float c) {
    double prod = static_cast<double>(a) * static_cast<double>(b);
    double sum = prod + static_cast<double>(c);
    return static_cast<float>(sum);
}

inline float fract_f32(float x) {
    float f = subf(x, std::floor(x));
    float mx = f32u(kFracMaxU);
    return (f > mx) ? mx : f;
}

inline float clipf(float x, float lo, float hi) {
    if (x < lo) return lo;
    if (x > hi) return hi;
    return x;
}

inline uint16_t rd_u16(const uint8_t* p) { return uint16_t(p[0] | (uint16_t(p[1]) << 8)); }
inline uint32_t rd_u32(const uint8_t* p) {
    return uint32_t(p[0]) | (uint32_t(p[1]) << 8) | (uint32_t(p[2]) << 16) | (uint32_t(p[3]) << 24);
}
inline float rd_f32(const uint8_t* p) { uint32_t u = rd_u32(p); return f32u(u); }
inline double rd_f64(const uint8_t* p) {
    uint64_t u = uint64_t(rd_u32(p)) | (uint64_t(rd_u32(p + 4)) << 32);
    return f64u(u);
}

// ---------------- PRNGs and sin approximations ----------------

float pro_random_840_one(float x);
float pro_random_mali_one(float x);
float pro_random_x7u_one(float x);
float pro_random_adreno_one(float x);
float pro_random_std_one(float x);

float adreno_sin_f32_one(float x) {
    const float W0_scale = 0.0f; (void)W0_scale;
    double xd = static_cast<double>(std::fabs(x));
    double p0 = xd * f64u(kADR_W0Bits); p0 -= std::floor(p0 * 0.25) * 4.0;
    double p1 = xd * f64u(kADR_W1Bits); p1 -= std::floor(p1 * 0.25) * 4.0;
    double p2 = xd * f64u(kADR_W2Bits); p2 -= std::floor(p2 * 0.25) * 4.0;
    double t = ((p0 + p1) + p2) + xd * f64u(kADR_W3Bits);
    double ti = std::floor(t);
    int q = int32_t(ti) & 3;
    double f = t - ti;
    if ((q & 1) != 0) f = 1.0 - f;
    float r = mulf(static_cast<float>(f), f32u(0x3fc90fdbu));
    float y = mulf(0.5f, r);
    float y2 = mulf(y, y);
    float p = addf(mulf(f32u(kADR_C4U), y2), f32u(kADR_C3U));
    p = addf(mulf(p, y2), f32u(kADR_C2U));
    p = addf(mulf(p, y2), f32u(kADR_C1U));
    float out = addf(mulf(mulf(p, y2), r), r);
    bool neg = ((q & 2) != 0) != std::signbit(x);
    return neg ? -out : out;
}

float pro_random_adreno_one(float x) {
    float s = adreno_sin_f32_one(x);
    float y = fract_f32(mulf(10000.0f, s));
    y = fract_f32(mulf(100.0f, y));
    return clipf(y, f32u(kClipLoU), f32u(kFracMaxU));
}

float adreno840_sin_f32_one(float x) {
    float ax = std::fabs(x);
    uint32_t bits = u32f(ax);
    int32_t exponent_i = std::max<int32_t>(0, std::min<int32_t>(25, int32_t(bits >> 23) - 127));
    uint64_t exponent = uint64_t(exponent_i);
    uint64_t mantissa = uint64_t((bits & 0x7fffffu) | 0x800000u);
    uint64_t hi = mantissa * uint64_t(uint64_t(0xa2f9836e4eULL) >> 1);
    uint64_t lo = mantissa * (uint64_t(0x441529fc27ULL) >> uint64_t(27 - exponent_i));
    uint64_t t = (hi << exponent) + (lo >> 14);
    uint64_t q = t >> 62;
    uint64_t f = (t ^ ((q & 1) * uint64_t(0xffffffffffffffffULL))) & uint64_t(0x3fffffffffffffffULL);
    int e_frexp = 0;
    if (f != 0) {
        double df = static_cast<double>(f);
        uint64_t dbits = 0;
        std::memcpy(&dbits, &df, sizeof(dbits));
        e_frexp = static_cast<int>((dbits >> 52) & 0x7FFu) - 1022;
    }
    int64_t sh = std::max<int64_t>(0, static_cast<int64_t>(e_frexp) - 32);
    float val = static_cast<float>(static_cast<uint32_t>(f >> static_cast<uint64_t>(sh)));
    float p2 = f32u(static_cast<uint32_t>(127 + static_cast<int>(sh - 62)) << 23);
    float u = mulf(val, p2);
    float half_pi = f32u(0x3fc90fdbu);
    if (ax <= half_pi) u = mulf(ax, f32u(kOneOverPiU));
    float r = mulf(u, half_pi);
    float y = mulf(r, 0.5f);
    float y2 = mulf(y, y);
    float p = addf(mulf(f32u(0x3a2e9c5bu), y2), f32u(0xbc4fb223u));
    p = addf(mulf(p, y2), f32u(0x3e08873eu));
    p = addf(mulf(p, y2), f32u(0xbf2aaaa4u));
    float out = addf(mulf(mulf(p, y2), r), r);
    bool neg = ((q & 2) != 0) != std::signbit(x);
    return neg ? -out : out;
}

float pro_random_840_one(float x) {
    if (x < 8388608.0f * 8.0f /*2**26*/) {
        float s = adreno840_sin_f32_one(x);
        float y = fract_f32(mulf(10000.0f, s));
        y = fract_f32(mulf(100.0f, y));
        return clipf(y, f32u(kClipLoU), f32u(kFracMaxU));
    }
    return pro_random_adreno_one(x);
}

float mali_sin_f32_one(float x) {
    bool large = std::fabs(x) >= f32u(kMaliLargeLimitU);
    int k = 0;
    float e_hi = 0.0f, e_lo = 0.0f;
    if (large) {
        double xl = static_cast<double>(x);
        double p0 = xl * f64u(kADR_W0Bits); p0 -= std::floor(p0 * 0.25) * 4.0;
        double p1 = xl * f64u(kADR_W1Bits); p1 -= std::floor(p1 * 0.25) * 4.0;
        double p2 = xl * f64u(kADR_W2Bits); p2 -= std::floor(p2 * 0.25) * 4.0;
        double t32 = (((p0 + p1) + p2) + xl * f64u(kADR_W3Bits)) * 16.0;
        double k_int = std::nearbyint(t32);
        k = static_cast<int>(static_cast<uint64_t>(static_cast<int64_t>(k_int)) & 63u);
        double d_full = (t32 - k_int) * (1.0 / 32.0);
        double d_hi = static_cast<double>(static_cast<float>(d_full));
        double d_lo = d_full - d_hi;
        double mali_pi = static_cast<double>(f32u(kMaliPiF32U));
        double prod = d_hi * mali_pi;
        float eh = static_cast<float>(prod);
        float ecc = static_cast<float>(prod - static_cast<double>(eh));
        e_hi = eh;
        e_lo = static_cast<float>(d_lo * mali_pi + static_cast<double>(ecc));
    } else {
        float x_u6 = fma32_py(x, f32u(kMaliC2OPIU), f32u(kMaliBiasU));
        float kf = subf(x_u6, f32u(kMaliBiasU));
        k = static_cast<int>(u32f(x_u6) & 63u);
        float t0 = fma32_py(kf, f32u(kMaliP0U), x);
        e_hi = fma32_py(kf, f32u(kMaliP1U), t0);
        e_lo = mulf(kf, f32u(kMaliP2U));
    }

    float sp420 = addf(e_lo, f32u(kMaliOffTabU[k]));
    float sp41c = addf(e_hi, sp420);
    float sp418 = mulf(sp41c, sp41c);
    float sp414 = subf(sp41c, e_hi);
    float sp410 = mulf(sp418, f32u(kMaliC12U));
    float sp40c = mulf(subf(sp414, sp420), 0.5f);
    float sp408 = mulf(fma32_py(sp41c, sp410, sp40c), 2.0f);
    float sp404 = subf(sp41c, sp408);
    float sp400 = mulf(fma32_py(sp418, sp410, -sp418), 0.5f);
    float sk = f32u(kMaliSinTabU[k]);
    float ck = f32u(kMaliCosTabU[k]);
    float out = addf(fma32_py(sp404, ck, mulf(sp400, sk)), sk);
    return (x == 0.0f) ? x : out;
}

float pro_random_mali_one(float x) {
    float s = mali_sin_f32_one(x);
    float y = fract_f32(mulf(10000.0f, s));
    y = fract_f32(mulf(100.0f, y));
    return clipf(y, f32u(kClipLoU), f32u(kFracMaxU));
}

inline int64_t sar64(int64_t v, unsigned n) {
    if (n == 0) return v;
    if (v >= 0) return v >> n;
    return static_cast<int64_t>(static_cast<uint64_t>(v) >> n) | (~int64_t(0) << (64 - n));
}

float adreno750_sin_f32_one(float x) {
    uint32_t bits = u32f(x);
    uint32_t sgn = bits >> 31;
    int64_t exp = int64_t((bits >> 23) & 0xFFu) - 127;
    uint64_t man = uint64_t((bits & 0x7fffffu) | 0x800000u);

    uint64_t p_lo = man * uint64_t(0x6E4E44ULL);
    uint64_t p_hi = man * uint64_t(0xA2F983ULL) + (p_lo >> 24);
    uint64_t lo24 = p_lo & uint64_t(0xFFFFFFULL);
    bool is71 = (p_hi >> 47) != 0;
    uint64_t p52 = is71 ? ((p_hi << 4) | (lo24 >> 20)) : ((p_hi << 5) | (lo24 >> 19));
    int64_t frac_bits = (is71 ? 51 : 52) - exp;

    uint8_t q = 0;
    uint32_t fc_u = 0;
    bool valid = (exp >= -126) && (exp < 128);

    if (valid && frac_bits >= 52) {
        int64_t e32 = 51 - frac_bits;
        if (e32 >= -126) {
            uint32_t m24 = uint32_t(p52 >> 28) & uint32_t(0x7FFFFF);
            fc_u = (uint32_t((e32 + 127) << 23) | m24);
        }
    }
    if (valid && frac_bits > 0 && frac_bits < 52) {
        unsigned fb = static_cast<unsigned>(frac_bits);
        q = static_cast<uint8_t>((p52 >> fb) & uint64_t(3));
        uint64_t frac_m = p52 & ((uint64_t(1) << fb) - uint64_t(1));
        bool odd = (q & 1) != 0;
        uint64_t f_int = odd ? ((uint64_t(1) << fb) - frac_m) : frac_m;
        if (f_int != 0) {
            int64_t bl = int64_t(64 - __builtin_clzll(static_cast<unsigned long long>(f_int)));
            int64_t e32 = (bl - 1) - frac_bits;
            if (e32 >= -126) {
                bool gt24 = bl > 24;
                unsigned sh_r = gt24 ? static_cast<unsigned>(bl - 24) : 0u;
                unsigned sh_l = gt24 ? 0u : static_cast<unsigned>(24 - bl);
                uint64_t m24 = gt24 ? (f_int >> sh_r) : (f_int << sh_l);
                bool lo_zero = gt24 ? ((f_int & ((uint64_t(1) << sh_r) - uint64_t(1))) == 0) : true;
                uint32_t fb_u = uint32_t((e32 + 127) << 23) | (uint32_t(m24) & uint32_t(0x7FFFFF));
                fc_u = (odd && lo_zero) ? (fb_u - uint32_t(1)) : fb_u;
            }
        }
    }
    if (valid && frac_bits <= 0) {
        uint64_t sh_h = static_cast<uint64_t>(-frac_bits);
        q = (sh_h < 2) ? static_cast<uint8_t>((p52 << sh_h) & uint64_t(3)) : uint8_t(0);
    }

    uint32_t out_u = 0;
    int32_t e_fc = int32_t((fc_u >> 23) & 0xFFu) - 127;

    if (fc_u != 0 && e_fc < -11) {
        uint64_t m_fc = uint64_t((fc_u & 0x7fffffu) | 0x800000u);
        uint64_t prod = (m_fc * uint64_t(0xC90FDAULL)) & ~uint64_t(0xFFFFULL);
        bool hi = (prod >> 47) != 0;
        unsigned sh = hi ? 24u : 23u;
        uint64_t m_out = prod >> sh;
        uint64_t rem = prod & ((uint64_t(1) << sh) - uint64_t(1));
        uint64_t half = uint64_t(1) << (sh - 1);
        m_out = m_out + ((rem > half || (rem == half && (m_out & uint64_t(1)) != 0)) ? uint64_t(1) : uint64_t(0));
        bool carry = m_out >= (uint64_t(1) << 24);
        if (carry) m_out >>= 1;
        int64_t e_out = int64_t(e_fc) + (hi ? 1 : 0) + (carry ? 1 : 0);
        out_u = (uint32_t(e_out + 127) << 23) | (uint32_t(m_out) & uint32_t(0x7fffffu));
    }

    const size_t num_meta = sizeof(kSfuMeta) / sizeof(kSfuMeta[0]);
    for (size_t m = 0; m < num_meta; ++m) {
        int e_oct = kSfuMeta[m].e_oct;
        int nseg = kSfuMeta[m].nseg;
        int seg_bits = kSfuMeta[m].seg_bits;
        if (e_fc != e_oct) continue;
        unsigned u_bits = static_cast<unsigned>(23 - seg_bits);
        unsigned sh1 = static_cast<unsigned>(u_bits - 3);
        int scale_exp = e_oct - 30;
        uint32_t f_sub = fc_u;
        uint32_t s_idx = (f_sub >> u_bits) & uint32_t(nseg - 1);
        int64_t u_int = static_cast<int64_t>(f_sub & uint32_t((1u << u_bits) - 1u));
        int64_t u15 = u_int >> (u_bits - 15);
        int64_t sq = (u15 * u15) >> 11;
        int idx = kSfuMeta[m].start_idx + int(s_idx);
        int64_t c0 = kSfuCoeffs[idx][0];
        int64_t c1 = kSfuCoeffs[idx][1];
        int64_t c2 = kSfuCoeffs[idx][2];
        int64_t t_c0 = static_cast<int64_t>(static_cast<uint64_t>(c0) << 5);
        int64_t t_c1 = sar64(c1 * u_int, sh1);
        int64_t t_c2 = ~sar64(c2 * sq, 13);
        int64_t acc = (t_c0 + t_c1) + t_c2;
        if (e_oct == -1) {
            bool m_one = (s_idx == 31) && (acc >= int64_t(0x7FFFFFFF));
            int64_t m24 = std::min<int64_t>(sar64(acc + 0x40, 7), int64_t(0xFFFFFF));
            out_u = m_one ? uint32_t(0x3F800000u)
                          : (uint32_t(0x3F000000u) | (uint32_t(m24) & uint32_t(0x7FFFFF)));
        } else {
            bool m31 = acc >= (int64_t(1) << 31);
            unsigned sh = m31 ? 8u : 7u;
            int64_t m24 = sar64(acc + (int64_t(1) << (sh - 1)), sh);
            bool carry = m24 >= (int64_t(1) << 24);
            if (carry) m24 >>= 1;
            int64_t e32 = int64_t((m31 ? 31 : 30) + scale_exp) + (carry ? 1 : 0);
            out_u = (uint32_t(e32 + 127) << 23) | (uint32_t(m24) & uint32_t(0x7fffffu));
        }
        break;  // e_oct unique per octave
    }

    if (e_fc >= 0) out_u = uint32_t(0x3F800000u);
    uint32_t sign_out = sgn ^ uint32_t((q >> 1) & 1);
    if ((bits & uint32_t(0x7FFFFFFF)) == 0) {
        out_u = bits;
    } else {
        out_u = out_u | (sign_out << 31);
    }
    if (exp == 128) out_u = uint32_t(0x7FC00000u);
    return f32u(out_u);
}

float pro_random_x7u_one(float x) {
    float s = adreno750_sin_f32_one(x);
    float y = fract_f32(mulf(1000000.0f, s));
    return clipf(y, f32u(kClipLoU), 1.0f);
}

float pro_random_std_one(float x) {
    float s = static_cast<float>(std::sin(static_cast<double>(x)));
    float y = fract_f32(mulf(10000.0f, s));
    y = fract_f32(mulf(100.0f, y));
    return clipf(y, f32u(kClipLoU), f32u(kFracMaxU));
}

// Pure double sin(x) * 10000 fract (for ieee32 _pro_random where s is float32).

double det_log_f64(float u_f32) {
    uint32_t bits = u32f(u_f32);
    uint32_t adj = bits + uint32_t(0x3F800000u - 0x3F3504F3u);
    uint32_t exp_u = adj >> 23;
    int32_t exp = int32_t(exp_u) - 127;
    uint32_t m_bits = (bits - (exp_u << 23)) + uint32_t(0x3F800000u);
    double m = static_cast<double>(f32u(m_bits));
    double z = (m - 1.0) / (m + 1.0);
    double z2 = z * z;
    double poly = (((((1.0 / 11.0) * z2 + (1.0 / 9.0)) * z2 + (1.0 / 7.0)) * z2 + (1.0 / 5.0)) * z2 + (1.0 / 3.0)) * z2 + 1.0;
    return static_cast<double>(exp) * 0.69314718055994530942 + (2.0 * z) * poly;
}

double det_cos_2pi_f64(float v_f32) {
    double v = static_cast<double>(v_f32);
    v = (v > 0.5) ? (1.0 - v) : v;
    bool neg = v > 0.25;
    double t = neg ? (0.5 - v) : v;
    double x = t * 6.2831853071795864769;
    double x2 = x * x;
    double c = ((((((1.0 / 87178291200.0) * x2 - (1.0 / 479001600.0)) * x2
                   + (1.0 / 3628800.0)) * x2 - (1.0 / 40320.0)) * x2
                + (1.0 / 720.0)) * x2 - (1.0 / 24.0)) * x2 + 0.5;
    double res = 1.0 - x2 * c;
    return neg ? -res : res;
}

double det_gauss_f64(float x_u, float y_u) {
    double lg = det_log_f64(x_u);
    double rad_arg = (-2.0) * lg;
    if (rad_arg < 0.0) rad_arg = 0.0;
    return std::sqrt(rad_arg) * det_cos_2pi_f64(y_u);
}

float pro_gauss_f32(float x, float y) {
    // np.sqrt(np.float32(-2.0) * np.log(x)) * np.cos(TWO_PI * y) — float32 libm
    float lg = std::log(x);
    float prod = mulf(-2.0f, lg);
    if (prod < 0.0f) prod = 0.0f;  // guard tiny rounding noise (np.sqrt on negative gives nan, inputs >=0.01 so prod>0 anyway)
    float sq = std::sqrt(prod);
    float two_pi = 6.2831853071795864769f;  // np.float32(2*pi)
    float ang = mulf(two_pi, y);
    float cs = std::cos(ang);  // cosf on float
    return mulf(sq, cs);
}

// ---------------- Gaussian field generators ----------------

enum class PrngKind { Adreno840, Mali, X7u750, Ieee32, AdrenoV1, StdV1 };


float eval_prng(PrngKind k, float x) {
    switch (k) {
        case PrngKind::Adreno840: return pro_random_840_one(x);
        case PrngKind::Mali: return pro_random_mali_one(x);
        case PrngKind::X7u750: return pro_random_x7u_one(x);
        case PrngKind::AdrenoV1: return pro_random_adreno_one(x);
        case PrngKind::StdV1:
        case PrngKind::Ieee32:
        default: return pro_random_std_one(x);
    }
}


// Exact port of _contiguous_gauss_gen(first, size, shift_f32, sin_mode, deterministic=True)[idx][ch]
// for a single output element, respecting strip-window semantics.
struct ContigCtx {
    size_t first = 0;
    size_t size = 0;
    float shift_f32 = 0.0f;
    int sin_mode = 0;  // 0=ieee32, 1=adreno840, 2=mali, 3=x7u_750
    bool table_window = false;
    int32_t origin = 0;
};

ContigCtx make_contig_ctx(size_t first, size_t size, float shift_f32, int sin_mode) {
    ContigCtx c;
    c.first = first; c.size = size; c.shift_f32 = shift_f32; c.sin_mode = sin_mode;
    if (sin_mode != 3) {
        float s0 = addf(static_cast<float>(static_cast<int64_t>(first)), shift_f32);
        float sl = addf(static_cast<float>(static_cast<int64_t>(first + size - 1)), shift_f32);
        if (sl < float(std::ldexp(1.0, 26) - 512.0) && s0 >= float(std::ldexp(1.0, 23))) {
            c.table_window = true;
            c.origin = static_cast<int32_t>(s0);
        }
    }
    return c;
}

// Fills out[(k*3 + ch)] for all k in [0, size) and ch in 0..2.
// Defined after namespace vec840 so SIMD table construction is available; forward declaration here
// keeps predict_v2 (which appears earlier in the file) able to call it.
void contig_fill(const ContigCtx& c, std::vector<double>* out);

// X7U shared-table strip model (_strip_gauss_x7u with deterministic=True).
// Writes out[(row*width + col)*3 + ch] for rows y in [y0, y1).
void strip_gauss_x7u(int y0, int y1, int w, std::vector<double>* out) {
    static const struct { int w; int stride, left, top; } layouts[] = {
        {8192, 8358, 82, 60}, {6144, 8378, 1046, 60}, {4096, 4180, 40, 28},
    };
    int stride = 0, left = 0, top = 0;
    for (const auto& l : layouts) if (l.w == w) { stride = l.stride; left = l.left; top = l.top; }
    int rows = y1 - y0;
    out->assign(size_t(rows) * w * 3, 0.0);
    if (stride == 0) return;

    auto index_at = [&](int yy, int xx) -> float {
        float row = static_cast<float>((yy + top) * stride);
        return addf(row, static_cast<float>(xx + left));
    };
    float s_first = index_at(y0, 0);
    float s_last_corner = index_at(y1 - 1, w - 1);
    int origin = static_cast<int>(s_first);
    int last = static_cast<int>(addf(s_last_corner, 300.0f));
    if (last < origin) last = origin;
    size_t tab_n = size_t(last - origin) + 1;
    std::vector<double> rad(tab_n), cosv(tab_n);
    for (size_t i = 0; i < tab_n; ++i) {
        float tabx = static_cast<float>(origin + static_cast<int>(i));
        float u = pro_random_x7u_one(tabx);
        rad[i] = std::sqrt(std::max(0.0, -2.0 * det_log_f64(u)));
        cosv[i] = det_cos_2pi_f64(u);
    }
    for (int r = 0; r < rows; ++r) {
        for (int x = 0; x < w; ++x) {
            float s = index_at(y0 + r, x);
            for (int i = 1; i <= 3; ++i) {
                int32_t a = static_cast<int32_t>(addf(s, static_cast<float>(i))) - origin;
                int32_t b = static_cast<int32_t>(addf(s, static_cast<float>(100 * i))) - origin;
                if (a < 0 || a >= int32_t(tab_n) || b < 0 || b >= int32_t(tab_n)) {
                    (*out)[(size_t(r) * w + x) * 3 + (i - 1)] = 0.0;
                } else {
                    (*out)[(size_t(r) * w + x) * 3 + (i - 1)] = rad[a] * cosv[b] / 3.0;
                }
            }
        }
    }
}

// ---------------- Hamilton-Adams camera RGB proxy (_camera_rgb_cfa) ----------------

int refl_index(int i, int n) {
    // np.pad(..., mode="reflect") about pixel boundary: [-2 -> 2, -1 -> 1, n -> n-2, n+1 -> n-3]
    if (i < 0) i = -i;
    if (i >= n) i = 2 * (n - 1) - i;
    if (i < 0) i = 0;
    if (i >= n) i = n - 1;
    return i;
}

// Computes RGB (float32, interleaved 3 per pixel) for window [y0, y1) x [0, w) from full clean image.
void camera_rgb_cfa(const uint16_t* clean, int full_h, int full_w, int y0, int y1, const char cfa[4],
                    std::vector<float>* out_rgb, std::vector<float>* out_g) {
    (void)full_h;
    int wh = y1 - y0;
    out_rgb->assign(size_t(wh) * full_w * 3, 0.0f);
    out_g->assign(size_t(wh) * full_w, 0.0f);
    float* G = out_g->data();

    // P takes local row yl within strip [0, wh), using reflect-pad inside the strip slice (same as np.pad(plane, 2, "reflect"))
    auto P = [&](int yl, int xx) -> float {
        int ry = refl_index(yl, wh);
        int rx = refl_index(xx, full_w);
        return static_cast<float>(clean[(size_t(ry) + y0) * full_w + rx]);
    };

    auto is_rb_local = [&](int yl, int xx) -> bool {
        int idx = (yl & 1) * 2 + (xx & 1);
        return cfa[idx] != 'G';
    };

    for (int yy = 0; yy < wh; ++yy) {
        for (int xx = 0; xx < full_w; ++xx) {
            float c = P(yy, xx);
            float l1 = P(yy, xx - 1), r1 = P(yy, xx + 1);
            float u1 = P(yy - 1, xx), d1 = P(yy + 1, xx);
            float l2 = P(yy, xx - 2), r2 = P(yy, xx + 2);
            float u2 = P(yy - 2, xx), d2 = P(yy + 2, xx);

            float gval = c;
            if (is_rb_local(yy, xx)) {
                float gh = mulf(addf(l1, r1), 0.5f);
                float gv = mulf(addf(u1, d1), 0.5f);
                float dh = addf(std::fabs(subf(l1, r1)), std::fabs(subf(subf(mulf(2.0f, c), l2), r2)));
                float dv = addf(std::fabs(subf(u1, d1)), std::fabs(subf(subf(mulf(2.0f, c), u2), d2)));
                float wh_v = divf(1.0f, addf(mulf(dh, dh), 16.0f));
                float wv_v = divf(1.0f, addf(mulf(dv, dv), 16.0f));
                gval = divf(addf(mulf(wh_v, gh), mulf(wv_v, gv)), addf(wh_v, wv_v));
            }
            G[size_t(yy) * full_w + xx] = gval;
        }
    }

    auto Gp = [&](int yy, int xx) -> float {
        int ry = refl_index(yy, wh);
        int rx = refl_index(xx, full_w);
        return G[size_t(ry) * full_w + rx];
    };

    int r_idx = (cfa[0] == 'R') ? 0 : (cfa[1] == 'R' ? 1 : (cfa[2] == 'R' ? 2 : 3));
    int b_idx = (cfa[0] == 'B') ? 0 : (cfa[1] == 'B' ? 1 : (cfa[2] == 'B' ? 2 : 3));

    for (int yy = 0; yy < wh; ++yy) {
        for (int xx = 0; xx < full_w; ++xx) {
            int gidx = (yy & 1) * 2 + (xx & 1);
            size_t o = (size_t(yy) * full_w + xx) * 3;
            float Gc = G[size_t(yy) * full_w + xx];
            if (gidx == r_idx || gidx == b_idx) {
                float gtl = Gp(yy - 1, xx - 1), gtr = Gp(yy - 1, xx + 1);
                float gbl = Gp(yy + 1, xx - 1), gbr = Gp(yy + 1, xx + 1);
                float dgtl = subf(gtl, Gc), dgtr = subf(gtr, Gc), dgbl = subf(gbl, Gc), dgbr = subf(gbr, Gc);
                float wtl = divf(1.0f, addf(mulf(dgtl, dgtl), 16.0f));
                float wtr = divf(1.0f, addf(mulf(dgtr, dgtr), 16.0f));
                float wbl = divf(1.0f, addf(mulf(dgbl, dgbl), 16.0f));
                float wbr = divf(1.0f, addf(mulf(dgbr, dgbr), 16.0f));
                float diag_num = addf(addf(addf(mulf(wtl, P(yy - 1, xx - 1)), mulf(wtr, P(yy - 1, xx + 1))),
                                           mulf(wbl, P(yy + 1, xx - 1))),
                                      mulf(wbr, P(yy + 1, xx + 1)));
                float diag_den = addf(addf(addf(wtl, wtr), wbl), wbr);
                float diag_interp = divf(diag_num, diag_den);
                if (gidx == r_idx) {
                    (*out_rgb)[o + 0] = P(yy, xx);
                    (*out_rgb)[o + 2] = diag_interp;
                } else {
                    (*out_rgb)[o + 2] = P(yy, xx);
                    (*out_rgb)[o + 0] = diag_interp;
                }
                (*out_rgb)[o + 1] = Gc;
            } else {
                // G site
                float gl = Gp(yy, xx - 1), gr = Gp(yy, xx + 1), gu = Gp(yy - 1, xx), gd = Gp(yy + 1, xx);
                float dl = subf(gl, Gc), dr = subf(gr, Gc), du = subf(gu, Gc), dd = subf(gd, Gc);
                float wl = divf(1.0f, addf(mulf(dl, dl), 16.0f));
                float wr = divf(1.0f, addf(mulf(dr, dr), 16.0f));
                float wu = divf(1.0f, addf(mulf(du, du), 16.0f));
                float wd = divf(1.0f, addf(mulf(dd, dd), 16.0f));
                float h_interp = divf(addf(mulf(wl, P(yy, xx - 1)), mulf(wr, P(yy, xx + 1))), addf(wl, wr));
                float v_interp = divf(addf(mulf(wu, P(yy - 1, xx)), mulf(wd, P(yy + 1, xx))), addf(wu, wd));
                (*out_rgb)[o + 1] = Gc;
                int ry = r_idx / 2, by = b_idx / 2;
                (void)by;
                if (gidx / 2 == ry) {  // if gy == ry in cfa 2x2 parity
                    (*out_rgb)[o + 0] = h_interp;
                    (*out_rgb)[o + 2] = v_interp;
                } else {
                    (*out_rgb)[o + 2] = h_interp;
                    (*out_rgb)[o + 0] = v_interp;
                }
            }
            for (int c = 0; c < 3; ++c) {
                float v = (*out_rgb)[o + c];
                (*out_rgb)[o + c] = clipf(v, 0.0f, 65535.0f);
            }
        }
    }
}

// Check parity of G sites relative to cfa: Python uses gy in 0..1 of full image, and clean slice is clean[lo:hi]
// so global row index is (lo + yy). Our gidx above uses (gy&1) which is global parity — correct!

// ---------------- v1 & v2 predictors ----------------

void compute_yl_f32_block(const uint16_t* c, int w, int x_even, int y_even, float* out_q) {
    float c00 = static_cast<float>(c[size_t(y_even) * w + x_even]);
    float c01 = static_cast<float>(c[size_t(y_even) * w + x_even + 1]);
    float c10 = static_cast<float>(c[size_t(y_even + 1) * w + x_even]);
    float c11 = static_cast<float>(c[size_t(y_even + 1) * w + x_even + 1]);
    float sum1 = addf(c01, c10);
    float half_sum = mulf(0.5f, sum1);
    float s2 = addf(c00, half_sum);
    float s3 = addf(s2, c11);
    *out_q = divf(s3, 3.0f);
}

void compute_yl_f64_block(const uint16_t* c, int w, int x_even, int y_even, double* out_q) {
    double c00 = static_cast<double>(c[size_t(y_even) * w + x_even]);
    double c01 = static_cast<double>(c[size_t(y_even) * w + x_even + 1]);
    double c10 = static_cast<double>(c[size_t(y_even + 1) * w + x_even]);
    double c11 = static_cast<double>(c[size_t(y_even + 1) * w + x_even + 1]);
    double s1 = (c01 + c10) * 0.5;
    double s2 = (c00 + s1 + c11) / 3.0;
    *out_q = s2;
}

void predict_v1(const uint16_t* clean, int w, int h, float shift, bool adreno,
                const double shot[4], const double read[4], uint16_t* out_guess) {
    if (shot[0] == 0 && shot[1] == 0 && shot[2] == 0 && shot[3] == 0 &&
        read[0] == 0 && read[1] == 0 && read[2] == 0 && read[3] == 0) {
        std::memcpy(out_guess, clean, size_t(w) * h * sizeof(uint16_t));
        return;
    }
    // Replicate _predicted_cfa 256-row strips (eval_field_chunk itself has no strip state, but keep identical).
    PrngKind rk = adreno ? PrngKind::AdrenoV1 : PrngKind::StdV1;
    int nstrips = (h + 255) / 256;
    parallel_for(nstrips, [&](int si) {
        int y0 = si * 256;
        int y1 = std::min(h, y0 + 256);
        size_t first = size_t(y0) * w;
        size_t count = size_t(y1 - y0) * w;
        std::vector<double> field(count);
        for (size_t i = 0; i < count; ++i) {
            float t = addf(static_cast<float>(static_cast<int64_t>(first + i)), shift);
            float g0 = pro_gauss_f32(eval_prng(rk, addf(t, 1.0f)), eval_prng(rk, addf(t, 100.0f)));
            float g1 = pro_gauss_f32(eval_prng(rk, addf(t, 2.0f)), eval_prng(rk, addf(t, 200.0f)));
            float g2 = pro_gauss_f32(eval_prng(rk, addf(t, 3.0f)), eval_prng(rk, addf(t, 300.0f)));
            float sum = addf(addf(g0, g1), g2);
            field[i] = static_cast<double>(divf(sum, 3.0f));  // g is float32 numpy array -> promoted in amp*g (float32!)
        }
        // Note: eval_field_chunk returns float32 numpy array (all inputs float32).
        // In _predicted_cfa: amp (float32) * g (float32) -> float32; c (float32) + ... -> float32; np.clip(float32) -> float32; np.rint -> float32.
        for (int y = y0; y < y1; ++y) {
            int ye = (y & ~1);
            for (int x = 0; x < w; ++x) {
                float c = static_cast<float>(clean[size_t(y) * w + x]);
                float yl32;
                compute_yl_f32_block(clean, w, x & ~1, ye, &yl32);
                double yl64 = static_cast<double>(yl32);
                double sh = shot[(y & 1) * 2 + (x & 1)];
                double rd = read[(y & 1) * 2 + (x & 1)];
                float amp = static_cast<float>(std::sqrt(sh * yl64 + rd));
                float g32 = static_cast<float>(field[size_t(y - y0) * w + x]);
                float val = addf(c, mulf(amp, g32));
                val = clipf(val, 0.0f, 65535.0f);
                out_guess[size_t(y) * w + x] = static_cast<uint16_t>(std::nearbyint(val));
            }
        }
    });
}

void predict_v2(const uint16_t* clean, int w, int h, int predictor, int sin_id, int cfa_id, bool is_x7u,
                float shift_f32, const double params[8], uint16_t* out_guess) {
    bool any_p = false;
    for (int i = 0; i < 8; ++i) if (params[i] != 0.0) any_p = true;
    if (!any_p) {
        std::memcpy(out_guess, clean, size_t(w) * h * sizeof(uint16_t));
        return;
    }
    static const char* cfa_names[4] = {"RGGB", "GRBG", "GBRG", "BGGR"};
    if (predictor == 0) {
        const double* shot = params;       // p[:4]
        const double* rd = params + 4;     // p[4:8]
        int nstrips = (h + 127) / 128;
        parallel_for(nstrips, [&](int si) {
            int y0 = si * 128;
            int y1 = std::min(h, y0 + 128);
            int rows = y1 - y0;
            size_t first = size_t(y0) * w;
            size_t cnt = size_t(rows) * w;
            ContigCtx ctx = make_contig_ctx(first, cnt, shift_f32, sin_id);
            std::vector<double> f;
            contig_fill(ctx, &f);
            for (int r = 0; r < rows; r += 2) {
                int ye = y0 + r;  // y0 is a multiple of 128, hence even
                for (int x = 0; x < w; x += 2) {
                    double yl;
                    compute_yl_f64_block(clean, w, x, ye, &yl);
                    for (int dy = 0; dy < 2; ++dy) {
                        int y = ye + dy;
                        for (int dx = 0; dx < 2; ++dx) {
                            int xx = x + dx;
                            size_t base = (size_t(r + dy) * w + xx) * 3;
                            double gg = (f[base + 0] + f[base + 1]) + f[base + 2];
                            int ci = ((y & 1) * 2) + (xx & 1);
                            double amp = std::sqrt(shot[ci] * yl + rd[ci]);
                            double c64 = static_cast<double>(clean[size_t(y) * w + xx]);
                            double v = c64 + amp * gg;
                            if (v < 0.0) v = 0.0;
                            if (v > 65535.0) v = 65535.0;
                            out_guess[size_t(y) * w + xx] = static_cast<uint16_t>(std::nearbyint(v));
                        }
                    }
                }
            }
        });
        return;
    }

    const char* cfa = cfa_names[cfa_id];
    double a0 = params[0] / 256.0, a1 = params[1] / 256.0, a2 = params[2] / 256.0;
    double b0 = params[3], b1 = params[4], b2 = params[5];
    int nstrips = (h + 95) / 96;
    parallel_for(nstrips, [&](int si) {
        int y = si * 96;
        int end = std::min(y + 96, h);
        int lo = std::max(y - 6, 0), hi = std::min(h, end + 6);
        std::vector<double> f;
        std::vector<float> rgb32, gtmp;
        if (is_x7u) {
            strip_gauss_x7u(lo, hi, w, &f);
        } else {
            size_t first = size_t(lo) * w;
            size_t cnt = size_t(hi - lo) * w;
            ContigCtx ctx = make_contig_ctx(first, cnt, shift_f32, sin_id);
            contig_fill(ctx, &f);
        }
        camera_rgb_cfa(clean, h, w, lo, hi, const_cast<char*>(cfa), &rgb32, &gtmp);
        for (int yy = y; yy < end; ++yy) {
            size_t rloc = size_t(yy - lo);
            for (int x = 0; x < w; ++x) {
                size_t o3 = (rloc * w + x) * 3;
                double rgb0 = static_cast<double>(rgb32[o3 + 0]);
                double rgb1 = static_cast<double>(rgb32[o3 + 1]);
                double rgb2 = static_cast<double>(rgb32[o3 + 2]);
                double d0 = std::sqrt(rgb0 * a0 + b0) * f[o3 + 0];
                double d1 = std::sqrt(rgb1 * a1 + b1) * f[o3 + 1];
                double d2 = std::sqrt(rgb2 * a2 + b2) * f[o3 + 2];
                double delta = (d0 + d1) + d2;
                double v = static_cast<double>(clean[size_t(yy) * w + x]) + delta;
                if (v < 0.0) v = 0.0;
                if (v > 65535.0) v = 65535.0;
                out_guess[size_t(yy) * w + x] = static_cast<uint16_t>(std::nearbyint(v));
            }
        }
    });
}

// ---------------- Strict zlib, bit reader, uvarint ----------------

bool zlib_decompress_exact(const uint8_t* src, size_t src_len, std::vector<uint8_t>* dst, size_t expected_len) {
    // Mirrors Python _checked_zlib: d.decompress(payload, n + 1), requires len(a) == n, d.eof, no unused_data/tail.
    // Providing n+1 bytes of output room is essential so inflate can read EOB + Adler-32 trailer when output is exactly n bytes.
    dst->assign(expected_len + 1, 0);
    z_stream zs;
    std::memset(&zs, 0, sizeof(zs));
    if (inflateInit(&zs) != Z_OK) return false;
    zs.next_in = const_cast<Bytef*>(reinterpret_cast<const Bytef*>(src));
    zs.avail_in = static_cast<uInt>(src_len);
    uint8_t dummy = 0;
    zs.next_out = expected_len ? reinterpret_cast<Bytef*>(dst->data()) : &dummy;
    zs.avail_out = static_cast<uInt>(expected_len + 1);
    int ret = inflate(&zs, Z_FINISH);
    bool ok = (ret == Z_STREAM_END) && (zs.total_out == expected_len) && (zs.avail_in == 0);
    inflateEnd(&zs);
    if (ok) dst->resize(expected_len);
    return ok;
}

struct ByteBitReader {
    const uint8_t* p;
    size_t n;
    size_t pos = 0;

    // Reads count LSB-first bits starting at byte pos (byte-aligned start as in _unpack_bits_checked).
    // Returns vector<uint8_t> of 0/1 values and advances pos by ceil(count/8).
    bool read_bitmap(size_t count, std::vector<uint8_t>* bits_out) {
        size_t nbytes = (count + 7) / 8;
        if (pos + nbytes > n) return false;
        bits_out->assign(count, 0);
        for (size_t i = 0; i < count; ++i) {
            (*bits_out)[i] = (p[pos + (i >> 3)] >> (i & 7)) & 1u;
        }
        if (count % 8 && (p[pos + nbytes - 1] >> (count % 8)) != 0) return false;
        pos += nbytes;
        return true;
    }

    bool read_uvarints(size_t count, unsigned max_bytes, std::vector<uint64_t>* vals_out) {
        vals_out->assign(count, 0);
        if (count == 0) return true;
        for (size_t i = 0; i < count; ++i) {
            if (pos >= n) return false;
            size_t start = pos;
            uint64_t val = 0;
            unsigned nb = 0;
            for (;;) {
                if (pos >= n || nb >= max_bytes) return false;
                uint8_t b = p[pos++];
                ++nb;
                if (b < 0x80) {
                    val |= (uint64_t(b) << (7 * (nb - 1)));  // terminal byte carries the top 7 bits too
                    if (nb > 1 && b == 0) return false;      // non-canonical encoding
                    break;
                }
                val |= (uint64_t(b & 0x7F) << (7 * (nb - 1)));
            }
            (void)start;
            vals_out->at(i) = val;
        }
        return true;
    }
};

bool valid_shift_params(float shift, const double* params, int nparams) {
    double s = static_cast<double>(shift);
    if (!(s >= -2.0 && s <= 105.0)) return false;  // NaN fails comparison too
    for (int i = 0; i < nparams; ++i) {
        if (!std::isfinite(params[i]) || params[i] < 0.0) return false;
    }
    return true;
}

void sha256_u16le(const uint16_t* p, size_t count, uint8_t out[32]) {
#if defined(__BYTE_ORDER__) && __BYTE_ORDER__ == __ORDER_LITTLE_ENDIAN__
    sha256_one(reinterpret_cast<const uint8_t*>(p), count * sizeof(uint16_t), out);
#else
    Sha256Ctx ctx;
    sha256_init(&ctx);
    uint8_t buf[8192];
    for (size_t done = 0; done < count; ) {
        size_t chunk = std::min<size_t>(count - done, 4096);
        for (size_t j = 0; j < chunk; ++j) {
            buf[2 * j] = uint8_t(p[done + j]);
            buf[2 * j + 1] = uint8_t(p[done + j] >> 8);
        }
        sha256_update(&ctx, buf, chunk * 2);
        done += chunk;
    }
    sha256_final(&ctx, out);
#endif
}

int restore_impl(const uint16_t* clean, uint16_t* out_orig, uint32_t width, uint32_t height,
                 const uint8_t* payload, size_t payload_size, char* out_sha_hex,
                 const uint16_t* pre_guess = nullptr) {
    if (out_sha_hex) out_sha_hex[0] = '\0';
    if (!clean || !out_orig || !payload) return RAWJXL_ERR_INVALID_ARG;
    if (width == 0 || height == 0 || (width & 1) || (height & 1)) return RAWJXL_ERR_FORMAT;
    if (uint64_t(width) * height > (1ull << 26)) return RAWJXL_ERR_FORMAT;

    static const uint8_t kOwner[] = {'R','a','w','M','a','x','C','o','m','p','a','c','t','\0'};
    static const uint8_t kFrameMagic[] = {'R','M','A','X','A','P','P','2'};

    std::vector<uint8_t> prefixed_buf;
    if (payload_size >= 8 &&
        (payload_size < 14 || std::memcmp(payload, kOwner, 14) != 0) &&
        (std::memcmp(payload, "RMAXBAY1", 8) == 0 || std::memcmp(payload, "RMAXBAY2", 8) == 0)) {
        // Convenience input: header without "RawMaxCompact\0" prefix (with or without trailing outer SHA-256).
        const uint8_t* body = payload;
        size_t body_n = payload_size;
        if (payload_size > 32) {
            uint8_t tmp_sha[32];
            Sha256Ctx sctx;
            sha256_init(&sctx);
            sha256_update(&sctx, kOwner, 14);
            sha256_update(&sctx, payload, payload_size - 32);
            sha256_final(&sctx, tmp_sha);
            if (std::memcmp(tmp_sha, payload + payload_size - 32, 32) == 0) {
                body_n = payload_size - 32;  // strip supplied trailer; we re-append canonical trailer below
            }
        }
        prefixed_buf.reserve(14 + body_n + 32);
        prefixed_buf.insert(prefixed_buf.end(), kOwner, kOwner + 14);
        prefixed_buf.insert(prefixed_buf.end(), body, body + body_n);
        uint8_t outer_sha[32];
        sha256_one(prefixed_buf.data(), prefixed_buf.size(), outer_sha);
        prefixed_buf.insert(prefixed_buf.end(), outer_sha, outer_sha + 32);
        payload = prefixed_buf.data();
        payload_size = prefixed_buf.size();
    }

    const uint8_t* data = payload;
    size_t n = payload_size;

    // _split_recovery
    if (n >= 14 + 8 && std::memcmp(data, kOwner, 14) == 0 &&
        std::memcmp(data + 14, kFrameMagic, 8) == 0) {
        size_t at = 14;
        size_t start = at + 92;
        if (n < start + 14 + 160 + 32) return RAWJXL_ERR_FORMAT;
        data += start;
        n -= start;
    }

    if (n < 14 + 8 || std::memcmp(data, kOwner, 14) != 0) return RAWJXL_ERR_FORMAT;

    // Outer SHA-256 check on data[0 .. n-32]
    if (n < 14 + 160 + 32) return RAWJXL_ERR_FORMAT;
    uint8_t h_outer[32];
    sha256_one(data, n - 32, h_outer);
    if (std::memcmp(h_outer, data + n - 32, 32) != 0) return RAWJXL_ERR_DIGEST;

    const uint8_t* hd = data + 14;
    size_t hd_avail = n - 14;

    uint8_t clean_sha[32];
    sha256_u16le(clean, size_t(width) * height, clean_sha);

    const size_t total_px = size_t(width) * height;
    std::vector<uint16_t> guess(total_px);
    std::vector<int32_t> vals;

    if (std::memcmp(hd, "RMAXBAY1", 8) == 0) {
        if (hd_avail < 160) return RAWJXL_ERR_FORMAT;
        uint8_t ver = hd[8], adreno = hd[9], wdt = hd[10], reserved = hd[11];
        uint32_t w = rd_u32(hd + 12), h = rd_u32(hd + 16);
        float shift_f32 = rd_f32(hd + 20);
        uint32_t msize = rd_u32(hd + 24), vsize = rd_u32(hd + 28);
        double p[8];
        for (int i = 0; i < 8; ++i) p[i] = rd_f64(hd + 32 + 8 * i);
        const uint8_t* c_sha = hd + 96;
        const uint8_t* o_sha = hd + 128;

        if (ver != 1 || adreno > 1 || (wdt != 1 && wdt != 2 && wdt != 4) || reserved != 0 ||
            w < 4 || (w & 1) || h < 2 || (h & 1) || uint64_t(w) * h > (1ull << 26) ||
            w != width || h != height) return RAWJXL_ERR_FORMAT;
        if (!valid_shift_params(shift_f32, p, 8)) return RAWJXL_ERR_FORMAT;
        if (hd_avail != 160ull + msize + vsize + 32ull) return RAWJXL_ERR_FORMAT;
        if (std::memcmp(clean_sha, c_sha, 32) != 0) return RAWJXL_ERR_DIGEST;

        size_t mask_size = (total_px + 7) / 8;
        std::vector<uint8_t> mb, vb;
        const uint8_t* beg_ptr = hd + 160;
        if (!zlib_decompress_exact(beg_ptr, msize, &mb, mask_size)) return RAWJXL_ERR_FORMAT;
        if (total_px % 8 && (mb[mask_size - 1] >> (total_px % 8)) != 0) return RAWJXL_ERR_FORMAT;

        ByteBitReader br{mb.data(), mb.size(), 0};
        std::vector<uint8_t> mask_bits;
        if (!br.read_bitmap(total_px, &mask_bits)) return RAWJXL_ERR_FORMAT;
        size_t n_nz = 0;
        for (size_t i = 0; i < total_px; ++i) n_nz += mask_bits[i];

        if (!zlib_decompress_exact(beg_ptr + msize, vsize, &vb, n_nz * size_t(wdt))) return RAWJXL_ERR_FORMAT;
        vals.resize(n_nz);
        size_t vp = 0;
        for (size_t i = 0; i < n_nz; ++i) {
            int32_t v = 0;
            if (wdt == 1) { v = static_cast<int8_t>(vb[vp]); vp += 1; }
            else if (wdt == 2) { v = static_cast<int16_t>(uint16_t(vb[vp]) | (uint16_t(vb[vp + 1]) << 8)); vp += 2; }
            else { v = int32_t(rd_u32(vb.data() + vp)); vp += 4; }
            if (v == 0 || v < -65535 || v > 65535) return RAWJXL_ERR_FORMAT;
            vals[i] = v;
        }

        predict_v1(clean, int(width), int(height), shift_f32, adreno != 0, p, p + 4, guess.data());

        std::vector<uint16_t> result(total_px);
        size_t vi = 0;
        for (size_t i = 0; i < total_px; ++i) {
            int32_t o = int32_t(guess[i]);
            if (mask_bits[i]) o += vals[vi++];
            if (o < 0 || o > 65535) return RAWJXL_ERR_FORMAT;
            result[i] = static_cast<uint16_t>(o);
        }
        uint8_t orig_sha[32];
        sha256_u16le(result.data(), total_px, orig_sha);
        if (out_sha_hex) sha256_hex(orig_sha, out_sha_hex);
        if (std::memcmp(orig_sha, o_sha, 32) != 0) return RAWJXL_ERR_DIGEST;
        std::memcpy(out_orig, result.data(), total_px * sizeof(uint16_t));
        return RAWJXL_OK;
    }

    if (std::memcmp(hd, "RMAXBAY2", 8) == 0) {
        if (hd_avail < 172) return RAWJXL_ERR_FORMAT;
        uint8_t ver = hd[8], predictor = hd[9], sin_id = hd[10], cfa_id = hd[11], flags = hd[12], codec = hd[13];
        uint16_t reserved = rd_u16(hd + 14);
        uint32_t w = rd_u32(hd + 16), h = rd_u32(hd + 20);
        float shift_f32 = rd_f32(hd + 24);
        uint32_t nz_count = rd_u32(hd + 28), esc_count = rd_u32(hd + 32);
        uint32_t raw_size = rd_u32(hd + 36), comp_size = rd_u32(hd + 40);
        double params[8];
        for (int i = 0; i < 8; ++i) params[i] = rd_f64(hd + 44 + 8 * i);
        const uint8_t* c_sha = hd + 108;
        const uint8_t* o_sha = hd + 140;

        if (ver != 2 || predictor > 1 || sin_id >= 4 || cfa_id >= 4 || (flags & ~1u) ||
            (codec != 0 && codec != 1) || reserved != 0 ||
            w < 4 || (w & 1) || h < 2 || (h & 1) || uint64_t(w) * h > (1ull << 26) ||
            w != width || h != height) return RAWJXL_ERR_FORMAT;
        bool is_x7u = (flags & 1) != 0;
        if (is_x7u) {
            bool w_ok = (w == 8192 || w == 6144 || w == 4096);
            if (predictor != 1 || sin_id != 3 || !w_ok) return RAWJXL_ERR_FORMAT;
        }
        if (predictor == 0 && sin_id == 3) return RAWJXL_ERR_FORMAT;
        if (!valid_shift_params(shift_f32, params, 8)) return RAWJXL_ERR_FORMAT;
        if (predictor == 1 && (params[6] != 0.0 || params[7] != 0.0)) return RAWJXL_ERR_FORMAT;
        if (nz_count > total_px || esc_count > nz_count) return RAWJXL_ERR_FORMAT;
        size_t beg_off = 14 + 172;
        if (uint64_t(beg_off) + comp_size + 32ull != uint64_t(n)) return RAWJXL_ERR_FORMAT;

        uint32_t pm1_count = nz_count - esc_count;
        size_t sign_len = (size_t(pm1_count) + 7) / 8;
        size_t esc_flag_len = esc_count ? ((size_t(nz_count) + 7) / 8) : 0;
        size_t min_raw, max_raw;
        if (codec == 0) {
            min_raw = size_t(nz_count) + sign_len + esc_flag_len + size_t(esc_count);
            max_raw = 4ull * nz_count + sign_len + esc_flag_len + 3ull * esc_count;
        } else {
            size_t mask_len = (total_px + 7) / 8;
            min_raw = mask_len + sign_len + esc_flag_len + size_t(esc_count);
            max_raw = mask_len + sign_len + esc_flag_len + 3ull * esc_count;
        }
        size_t cap_raw = std::min<size_t>(max_raw, 280u * 1024u * 1024u);
        if (raw_size < min_raw || raw_size > cap_raw) return RAWJXL_ERR_FORMAT;
        if (std::memcmp(clean_sha, c_sha, 32) != 0) return RAWJXL_ERR_DIGEST;

        std::vector<uint8_t> raw_buf;
        if (!zlib_decompress_exact(data + beg_off, comp_size, &raw_buf, raw_size)) return RAWJXL_ERR_FORMAT;

        ByteBitReader br{raw_buf.data(), raw_buf.size(), 0};
        std::vector<size_t> sparse_idx;
        std::vector<uint8_t> dense_mask;
        if (codec == 0) {
            std::vector<uint64_t> gaps;
            if (!br.read_uvarints(nz_count, 4, &gaps)) return RAWJXL_ERR_FORMAT;
            sparse_idx.resize(nz_count);
            uint64_t cum = 0;
            for (uint32_t k = 0; k < nz_count; ++k) {
                uint64_t step = gaps[k] + 1;
                cum += step;
                uint64_t ix = cum - 1;
                if (ix >= total_px) return RAWJXL_ERR_FORMAT;
                sparse_idx[k] = static_cast<size_t>(ix);
            }
        } else {
            if (!br.read_bitmap(total_px, &dense_mask)) return RAWJXL_ERR_FORMAT;
            size_t cnt = 0;
            for (size_t i = 0; i < total_px; ++i) cnt += dense_mask[i];
            if (cnt != nz_count) return RAWJXL_ERR_FORMAT;
        }

        std::vector<uint8_t> sign_bits;
        if (!br.read_bitmap(pm1_count, &sign_bits)) return RAWJXL_ERR_FORMAT;
        vals.assign(nz_count, 0);

        std::vector<uint8_t> is_esc;
        if (esc_count) {
            if (!br.read_bitmap(nz_count, &is_esc)) return RAWJXL_ERR_FORMAT;
            size_t ec = 0;
            for (size_t i = 0; i < nz_count; ++i) ec += is_esc[i];
            if (ec != esc_count) return RAWJXL_ERR_FORMAT;
            std::vector<uint64_t> esc_zz;
            if (!br.read_uvarints(esc_count, 3, &esc_zz)) return RAWJXL_ERR_FORMAT;
            size_t s_i = 0, e_i = 0;
            for (uint32_t i = 0; i < nz_count; ++i) {
                if (is_esc[i]) {
                    uint64_t zz = esc_zz[e_i++];
                    int64_t ev = static_cast<int64_t>((zz >> 1) ^ uint64_t(-static_cast<int64_t>(zz & 1)));
                    if (ev < -65535 || ev > 65535 || (ev > -2 && ev < 2)) return RAWJXL_ERR_FORMAT;
                    vals[i] = static_cast<int32_t>(ev);
                } else {
                    vals[i] = sign_bits[s_i++] ? 1 : -1;
                }
            }
        } else {
            for (uint32_t i = 0; i < nz_count; ++i) vals[i] = sign_bits[i] ? 1 : -1;
        }
        if (br.pos != raw_size) return RAWJXL_ERR_FORMAT;

        std::vector<uint16_t> result(total_px);
        auto assemble = [&](const uint16_t* gs, uint8_t sha_out[32]) -> bool {
            if (codec == 0) {
                std::memcpy(result.data(), gs, total_px * sizeof(uint16_t));
                for (uint32_t k = 0; k < nz_count; ++k) {
                    int32_t o = int32_t(result[sparse_idx[k]]) + vals[k];
                    if (o < 0 || o > 65535) return false;
                    result[sparse_idx[k]] = static_cast<uint16_t>(o);
                }
            } else {
                size_t vi = 0;
                for (size_t i = 0; i < total_px; ++i) {
                    int32_t o = int32_t(gs[i]);
                    if (dense_mask[i]) o += vals[vi++];
                    if (o < 0 || o > 65535) return false;
                    result[i] = static_cast<uint16_t>(o);
                }
            }
            sha256_u16le(result.data(), total_px, sha_out);
            return std::memcmp(sha_out, o_sha, 32) == 0;
        };

        // Payloads packed on Metal (default on macOS) use k_predict_v2_u16's exact float32 field +
        // double-float/double-float triple-float reduction order. Try that bit-exact CPU model first;
        // if orig SHA-256 differs (e.g. payload packed on pure CPU), fall back to CPU reference model.
        // Both attempts are strictly gated by the embedded orig SHA-256 and never silently accept a mismatch.
        bool sha_ok = false;
        uint8_t orig_sha[32];
        if (pre_guess != nullptr) {
            sha_ok = assemble(pre_guess, orig_sha);
            if (sha_ok) {
                if (out_sha_hex) sha256_hex(orig_sha, out_sha_hex);
                std::memcpy(out_orig, result.data(), total_px * sizeof(uint16_t));
                return RAWJXL_OK;
            }
        }
        if (predictor == 1 && sin_id == 1 && !is_x7u && w >= 6 && h >= 6) {
            mxp::predict_v2_metal_840(clean, int(width), int(height), cfa_id, shift_f32, params, guess.data(),
                                      [](int n, auto fn) { parallel_for(n, fn); }, det_log_f64, det_cos_2pi_f64);
            sha_ok = assemble(guess.data(), orig_sha);
        }
        if (!sha_ok) {
            predict_v2(clean, int(width), int(height), predictor, sin_id, cfa_id, is_x7u, shift_f32, params, guess.data());
            if (!assemble(guess.data(), orig_sha)) {
                if (out_sha_hex) sha256_hex(orig_sha, out_sha_hex);
                return RAWJXL_ERR_DIGEST;
            }
        }
        if (out_sha_hex) sha256_hex(orig_sha, out_sha_hex);
        std::memcpy(out_orig, result.data(), total_px * sizeof(uint16_t));
        return RAWJXL_OK;
    }

    return RAWJXL_ERR_FORMAT;
}

// ================= OPPO RAW MAX forward reversible denoise (C++ port) =================
// Ported from rawmax_inverse_all.py forward path (process_one and helpers).
// Must be compiled with -ffp-contract=off -fno-fast-math (enforced by CMake).

double fwd_now_ms() {
    using namespace std::chrono;
    return duration<double, std::milli>(steady_clock::now().time_since_epoch()).count();
}

struct ScopedThreadLimitFwd {
    int prev;
    bool active;
    explicit ScopedThreadLimitFwd(int n) : prev(global_thread_limit_slot().load(std::memory_order_relaxed)), active(n >= 1) {
        if (active) global_thread_limit_slot().store(n, std::memory_order_relaxed);
    }
    ~ScopedThreadLimitFwd() {
        if (active) global_thread_limit_slot().store(prev, std::memory_order_relaxed);
    }
};

inline void wr_u16(uint8_t* p, uint16_t v) { p[0] = uint8_t(v); p[1] = uint8_t(v >> 8); }
inline void wr_u32(uint8_t* p, uint32_t v) { p[0] = uint8_t(v); p[1] = uint8_t(v >> 8); p[2] = uint8_t(v >> 16); p[3] = uint8_t(v >> 24); }
inline void wr_f32(uint8_t* p, float v) { wr_u32(p, u32f(v)); }
inline void wr_f64(uint8_t* p, double v) {
    uint64_t u = 0;
    std::memcpy(&u, &v, sizeof(u));
    wr_u32(p, uint32_t(u & 0xffffffffu));
    wr_u32(p + 4, uint32_t(u >> 32));
}

double median_d(std::vector<double> v) {
    if (v.empty()) return 0.0;
    size_t n = v.size();
    size_t mid = n / 2;
    std::nth_element(v.begin(), v.begin() + mid, v.end());
    double hi = v[mid];
    if (n % 2) return hi;
    double lo = *std::max_element(v.begin(), v.begin() + mid);
    return 0.5 * (lo + hi);
}

float median_f(const std::vector<float>& src) {
    std::vector<float> v = src;
    if (v.empty()) return 0.0f;
    size_t n = v.size(), mid = n / 2;
    std::nth_element(v.begin(), v.begin() + mid, v.end());
    float hi = v[mid];
    if (n % 2) return hi;
    float lo = *std::max_element(v.begin(), v.begin() + mid);
    return static_cast<float>(0.5 * (static_cast<double>(lo) + static_cast<double>(hi)));
}

double quantile_linear(std::vector<double> v, double q) {
    if (v.empty()) return 0.0;
    std::sort(v.begin(), v.end());
    double pos = static_cast<double>(v.size() - 1) * q;
    size_t lo = static_cast<size_t>(std::floor(pos));
    size_t hi = std::min(lo + 1, v.size() - 1);
    double frac = pos - static_cast<double>(lo);
    return v[lo] + frac * (v[hi] - v[lo]);
}

double quantile_linear_f(const std::vector<float>& src, double q) {
    std::vector<double> v(src.begin(), src.end());
    return quantile_linear(std::move(v), q);
}

double nanmedian_d(const std::vector<double>& src) {
    std::vector<double> v;
    v.reserve(src.size());
    for (double x : src) if (!std::isnan(x)) v.push_back(x);
    if (v.empty()) return std::numeric_limits<double>::quiet_NaN();
    std::sort(v.begin(), v.end());
    size_t n = v.size();
    if (n % 2) return v[n / 2];
    return 0.5 * (v[n / 2 - 1] + v[n / 2]);
}

// Deterministic SplitMix64 for witness subsampling (replaces numpy PCG64 sample offsets).
struct SplitMix64 {
    uint64_t s;
    explicit SplitMix64(uint64_t seed) : s(seed) {}
    uint64_t next() {
        uint64_t z = (s += 0x9e3779b97f4a7c15ULL);
        z = (z ^ (z >> 30)) * 0xbf58476d1ce4e5b9ULL;
        z = (z ^ (z >> 27)) * 0x94d049bb133111ebULL;
        return z ^ (z >> 31);
    }
    int uniform_int(int n) { return n <= 1 ? 0 : static_cast<int>(next() % static_cast<uint64_t>(n)); }
    double uniform01() { return (next() >> 11) * (1.0 / 9007199254740992.0); }
};

bool solve_linear_6(double Ain[6][6], const double bin[6], double xout[6]) {
    double A[6][7];
    for (int i = 0; i < 6; ++i) {
        for (int j = 0; j < 6; ++j) A[i][j] = Ain[i][j];
        A[i][6] = bin[i];
    }
    for (int k = 0; k < 6; ++k) {
        int piv = k;
        for (int i = k + 1; i < 6; ++i) if (std::fabs(A[i][k]) > std::fabs(A[piv][k])) piv = i;
        if (std::fabs(A[piv][k]) < 1e-30 || !std::isfinite(A[piv][k])) return false;
        if (piv != k) for (int j = k; j < 7; ++j) std::swap(A[k][j], A[piv][j]);
        for (int i = k + 1; i < 6; ++i) {
            double f = A[i][k] / A[k][k];
            for (int j = k; j < 7; ++j) A[i][j] -= f * A[k][j];
        }
    }
    for (int i = 5; i >= 0; --i) {
        double s = A[i][6];
        for (int j = i + 1; j < 6; ++j) s -= A[i][j] * xout[j];
        xout[i] = s / A[i][i];
        if (!std::isfinite(xout[i])) return false;
    }
    return true;
}

// ---- Forward field PRNG modes ----
enum class FMode { Ieee32 = 0, Adreno840 = 1, Mali = 2, X7u750 = 3 };

inline int fmode_to_sin_id(FMode m) { return static_cast<int>(m); }
inline FMode sin_id_to_fmode(int id) {
    switch (id) { case 1: return FMode::Adreno840; case 2: return FMode::Mali; case 3: return FMode::X7u750; default: return FMode::Ieee32; }
}
inline const char* fmode_name(FMode m) {
    switch (m) {
        case FMode::Adreno840: return "adreno840";
        case FMode::Mali: return "mali";
        case FMode::X7u750: return "x7u_750";
        default: return "ieee32";
    }
}

PrngKind fmode_prng(FMode m) {
    switch (m) {
        case FMode::Adreno840: return PrngKind::Adreno840;
        case FMode::Mali: return PrngKind::Mali;
        default: return PrngKind::Ieee32;
    }
}

// Scalar _noise_fn_for_mode(mode)(s):
//   adreno840 -> det_gauss_f64(_pro_random_840(...)) mean cast float32
//   mali      -> _pro_gauss(_pro_random_mali(...)) float32 mean
//   others    -> _std_noise_s(s) (pro_random_std_one + pro_gauss_f32, float32)
float noise_s_f32(FMode m, float s) {
    if (m == FMode::Adreno840) {
        double g0 = det_gauss_f64(pro_random_840_one(addf(s, 1.0f)), pro_random_840_one(addf(s, 100.0f)));
        double g1 = det_gauss_f64(pro_random_840_one(addf(s, 2.0f)), pro_random_840_one(addf(s, 200.0f)));
        double g2 = det_gauss_f64(pro_random_840_one(addf(s, 3.0f)), pro_random_840_one(addf(s, 300.0f)));
        return static_cast<float>(((g0 + g1) + g2) / 3.0);
    }
    PrngKind rk = (m == FMode::Mali) ? PrngKind::Mali : PrngKind::Ieee32;
    float g0 = pro_gauss_f32(eval_prng(rk, addf(s, 1.0f)), eval_prng(rk, addf(s, 100.0f)));
    float g1 = pro_gauss_f32(eval_prng(rk, addf(s, 2.0f)), eval_prng(rk, addf(s, 200.0f)));
    float g2 = pro_gauss_f32(eval_prng(rk, addf(s, 3.0f)), eval_prng(rk, addf(s, 300.0f)));
    return divf(addf(addf(g0, g1), g2), 3.0f);
}

namespace vec840 {

inline uint64x2_t mul_u64_lane(uint64x2_t a, uint64x2_t b) {
    uint64_t r[2] = { a[0] * b[0], a[1] * b[1] };
    return vld1q_u64(r);
}

// Exact lane-wise equivalent of scalar adreno840_sin_f32_one (with -ffp-contract=off)
inline float32x4_t adreno840_sin_f32_vec4(float32x4_t x) {
    float32x4_t ax = vabsq_f32(x);
    uint32x4_t bits = vreinterpretq_u32_f32(ax);
    int32x4_t exp_i = vsubq_s32(vreinterpretq_s32_u32(vshrq_n_u32(bits, 23)), vdupq_n_s32(127));
    exp_i = vmaxq_s32(vminq_s32(exp_i, vdupq_n_s32(25)), vdupq_n_s32(0));
    uint32x4_t mantissa32 = vorrq_u32(vandq_u32(bits, vdupq_n_u32(0x7fffffu)), vdupq_n_u32(0x800000u));

    int64_t e0[2] = {exp_i[0], exp_i[1]}, e1[2] = {exp_i[2], exp_i[3]};
    uint64_t ml[2] = {mantissa32[0], mantissa32[1]};
    uint64_t mh[2] = {mantissa32[2], mantissa32[3]};
    uint64x2_t m0 = vld1q_u64(ml), m1 = vld1q_u64(mh);
    int64x2_t ex0 = vld1q_s64(e0), ex1 = vld1q_s64(e1);
    const uint64x2_t kmul = vdupq_n_u64(0xa2f9836e4eULL >> 1);
    uint64x2_t hi0 = mul_u64_lane(m0, kmul), hi1 = mul_u64_lane(m1, kmul);
    int64x2_t sh_lo_bits0 = vsubq_s64(ex0, vdupq_n_s64(27));
    int64x2_t sh_lo_bits1 = vsubq_s64(ex1, vdupq_n_s64(27));
    uint64x2_t lo0 = mul_u64_lane(m0, vshlq_u64(vdupq_n_u64(0x441529fc27ULL), sh_lo_bits0));
    uint64x2_t lo1 = mul_u64_lane(m1, vshlq_u64(vdupq_n_u64(0x441529fc27ULL), sh_lo_bits1));
    uint64x2_t t0 = vaddq_u64(vshlq_u64(hi0, ex0), vshrq_n_u64(lo0, 14));
    uint64x2_t t1 = vaddq_u64(vshlq_u64(hi1, ex1), vshrq_n_u64(lo1, 14));
    uint64x2_t q0 = vshrq_n_u64(t0, 62), q1 = vshrq_n_u64(t1, 62);
    // f = (t ^ ((q & 1) * -1ULL)) & 0x3fffffffffffffffULL
    uint64x2_t negmask0 = vreinterpretq_u64_s64(vnegq_s64(vreinterpretq_s64_u64(vandq_u64(q0, vdupq_n_u64(1)))));
    uint64x2_t negmask1 = vreinterpretq_u64_s64(vnegq_s64(vreinterpretq_s64_u64(vandq_u64(q1, vdupq_n_u64(1)))));
    const uint64x2_t mask62 = vdupq_n_u64(0x3fffffffffffffffULL);
    uint64x2_t f0 = vandq_u64(veorq_u64(t0, negmask0), mask62);
    uint64x2_t f1 = vandq_u64(veorq_u64(t1, negmask1), mask62);

    // e_frexp from double(f) exponent field - 1022; 0 when f == 0
    uint64x2_t db0 = vreinterpretq_u64_f64(vcvtq_f64_u64(f0));
    uint64x2_t db1 = vreinterpretq_u64_f64(vcvtq_f64_u64(f1));
    int64x2_t efr0 = vsubq_s64(vreinterpretq_s64_u64(vshrq_n_u64(vandq_u64(db0, vdupq_n_u64(0x7FFULL << 52)), 52)), vdupq_n_s64(1022));
    int64x2_t efr1 = vsubq_s64(vreinterpretq_s64_u64(vshrq_n_u64(vandq_u64(db1, vdupq_n_u64(0x7FFULL << 52)), 52)), vdupq_n_s64(1022));
    efr0 = vbslq_s64(vceqq_u64(f0, vdupq_n_u64(0)), vdupq_n_s64(0), efr0);
    efr1 = vbslq_s64(vceqq_u64(f1, vdupq_n_u64(0)), vdupq_n_s64(0), efr1);
    int64x2_t v_s64_0 = vsubq_s64(efr0, vdupq_n_s64(32)); int64x2_t sh64_0 = vbslq_s64(vcgtq_s64(vdupq_n_s64(0), v_s64_0), vdupq_n_s64(0), v_s64_0);
    int64x2_t v_s64_1 = vsubq_s64(efr1, vdupq_n_s64(32)); int64x2_t sh64_1 = vbslq_s64(vcgtq_s64(vdupq_n_s64(0), v_s64_1), vdupq_n_s64(0), v_s64_1);

    uint64x2_t fs0 = vshlq_u64(f0, vnegq_s64(sh64_0));
    uint64x2_t fs1 = vshlq_u64(f1, vnegq_s64(sh64_1));
    uint32x2_t u_lo = vmovn_u64(fs0);   // low 32 bits of f >> sh (already < 2^32)
    uint32x2_t u_hi = vmovn_u64(fs1);
    uint32x4_t u32_all = vcombine_u32(u_lo, u_hi);
    float32x4_t val = vcvtq_f32_u32(u32_all);

    uint32x4_t sh32 = vcombine_u32(vmovn_u64(vreinterpretq_u64_s64(sh64_0)), vmovn_u64(vreinterpretq_u64_s64(sh64_1)));
    uint32x4_t p2_bits = vshlq_n_u32(vaddq_u32(sh32, vdupq_n_u32(uint32_t(127 - 62))), 23);
    float32x4_t p2 = vreinterpretq_f32_u32(p2_bits);
    float32x4_t u = vmulq_f32(val, p2);

    uint32x4_t small = vcleq_f32(ax, vdupq_n_f32(f32u(0x3fc90fdbu)));
    u = vbslq_f32(small, vmulq_f32(ax, vdupq_n_f32(f32u(kOneOverPiU))), u);

    const float32x4_t half_pi = vdupq_n_f32(f32u(0x3fc90fdbu));
    float32x4_t r = vmulq_f32(u, half_pi);
    float32x4_t y = vmulq_f32(r, vdupq_n_f32(0.5f));
    float32x4_t y2 = vmulq_f32(y, y);
    float32x4_t p = vaddq_f32(vmulq_f32(vdupq_n_f32(f32u(0x3a2e9c5bu)), y2), vdupq_n_f32(f32u(0xbc4fb223u)));
    p = vaddq_f32(vmulq_f32(p, y2), vdupq_n_f32(f32u(0x3e08873eu)));
    p = vaddq_f32(vmulq_f32(p, y2), vdupq_n_f32(f32u(0xbf2aaaa4u)));
    float32x4_t out = vaddq_f32(vmulq_f32(vmulq_f32(p, y2), r), r);

    uint32x4_t q32 = vcombine_u32(vmovn_u64(q0), vmovn_u64(q1));
    uint32x4_t qpar = vshrq_n_u32(vandq_u32(q32, vdupq_n_u32(2)), 1);
    uint32x4_t xsign = vshrq_n_u32(vreinterpretq_u32_f32(x), 31);
    uint32x4_t negm = vceqq_u32(veorq_u32(qpar, xsign), vdupq_n_u32(1));
    return vbslq_f32(negm, vnegq_f32(out), out);
}

inline float32x4_t fract_f32_vec4(float32x4_t x) {
    float32x4_t f = vsubq_f32(x, vrndmq_f32(x));
    float32x4_t mx = vdupq_n_f32(f32u(kFracMaxU));
    return vbslq_f32(vcgtq_f32(f, mx), mx, f);
}
inline float32x4_t clipf_vec4(float32x4_t x, float32x4_t lo, float32x4_t hi) {
    return vbslq_f32(vcgtq_f32(x, hi), hi, vbslq_f32(vcgtq_f32(lo, x), lo, x));
}

inline float32x4_t pro_random_840_vec4(float32x4_t x) {
    float32x4_t s = adreno840_sin_f32_vec4(x);
    float32x4_t y = fract_f32_vec4(vmulq_f32(vdupq_n_f32(10000.0f), s));
    y = fract_f32_vec4(vmulq_f32(vdupq_n_f32(100.0f), y));
    y = clipf_vec4(y, vdupq_n_f32(f32u(kClipLoU)), vdupq_n_f32(f32u(kFracMaxU)));
    // Scalar branch: x < 2**26 uses this path; others use pro_random_adreno_one
    uint32x4_t big = vcgeq_f32(x, vdupq_n_f32(8388608.0f * 8.0f));
    if (vmaxvq_u32(big) != 0) {
        float tmp[4], xb[4];
        vst1q_f32(tmp, y); vst1q_f32(xb, x);
        for (int i = 0; i < 4; ++i) if (xb[i] >= 8388608.0f * 8.0f) tmp[i] = pro_random_840_one(xb[i]);
        y = vld1q_f32(tmp);
    }
    return y;
}

inline float64x2_t det_log_f64_vec2(float32x2_t u2) {
    uint32x2_t bits = vreinterpret_u32_f32(u2);
    uint32x2_t adj = vadd_u32(bits, vdup_n_u32(uint32_t(0x3F800000u - 0x3F3504F3u)));
    uint32x2_t exp_u = vshr_n_u32(adj, 23);
    int32x2_t exp = vsub_u32(exp_u, vdup_n_u32(127)); // two's complement exact
    uint32x2_t m_bits = vadd_u32(vsub_u32(bits, vshl_n_u32(exp_u, 23)), vdup_n_u32(0x3F800000u));
    float64x2_t m = vcvt_f64_f32(vreinterpret_f32_u32(m_bits));
    float64x2_t z = vdivq_f64(vsubq_f64(m, vdupq_n_f64(1.0)), vaddq_f64(m, vdupq_n_f64(1.0)));
    float64x2_t z2 = vmulq_f64(z, z);
    float64x2_t poly = vaddq_f64(vmulq_f64(vdupq_n_f64(1.0 / 11.0), z2), vdupq_n_f64(1.0 / 9.0));
    poly = vaddq_f64(vmulq_f64(poly, z2), vdupq_n_f64(1.0 / 7.0));
    poly = vaddq_f64(vmulq_f64(poly, z2), vdupq_n_f64(1.0 / 5.0));
    poly = vaddq_f64(vmulq_f64(poly, z2), vdupq_n_f64(1.0 / 3.0));
    poly = vaddq_f64(vmulq_f64(poly, z2), vdupq_n_f64(1.0));
    float64x2_t exp_d = vcvt_f64_f32(vcvt_f32_s32(vreinterpret_s32_u32(exp)));
    return vaddq_f64(vmulq_f64(exp_d, vdupq_n_f64(0.69314718055994530942)), vmulq_f64(vmulq_f64(vdupq_n_f64(2.0), z), poly));
}

inline float64x2_t det_cos_2pi_f64_vec2(float32x2_t v2) {
    float64x2_t v = vcvt_f64_f32(v2);
    uint64x2_t c05 = vcgtq_f64(v, vdupq_n_f64(0.5));
    v = vbslq_f64(c05, vsubq_f64(vdupq_n_f64(1.0), v), v);
    uint64x2_t neg = vcgtq_f64(v, vdupq_n_f64(0.25));
    float64x2_t t = vbslq_f64(neg, vsubq_f64(vdupq_n_f64(0.5), v), v);
    float64x2_t x = vmulq_f64(t, vdupq_n_f64(6.2831853071795864769));
    float64x2_t x2 = vmulq_f64(x, x);
    float64x2_t c = vsubq_f64(vmulq_f64(vdupq_n_f64(1.0 / 87178291200.0), x2), vdupq_n_f64(1.0 / 479001600.0));
    c = vaddq_f64(vmulq_f64(c, x2), vdupq_n_f64(1.0 / 3628800.0));
    c = vsubq_f64(vmulq_f64(c, x2), vdupq_n_f64(1.0 / 40320.0));
    c = vaddq_f64(vmulq_f64(c, x2), vdupq_n_f64(1.0 / 720.0));
    c = vsubq_f64(vmulq_f64(c, x2), vdupq_n_f64(1.0 / 24.0));
    c = vaddq_f64(vmulq_f64(c, x2), vdupq_n_f64(0.5));
    float64x2_t res = vsubq_f64(vdupq_n_f64(1.0), vmulq_f64(x2, c));
    return vbslq_f64(neg, vnegq_f64(res), res);
}

inline float64x2_t det_gauss_f64_vec2(float32x2_t u2, float32x2_t v2) {
    float64x2_t lg = det_log_f64_vec2(u2);
    float64x2_t rad = vmulq_f64(vdupq_n_f64(-2.0), lg);
    rad = vbslq_f64(vcgtq_f64(vdupq_n_f64(0.0), rad), vdupq_n_f64(0.0), rad);
    return vmulq_f64(vsqrtq_f64(rad), det_cos_2pi_f64_vec2(v2));
}

inline float32x4_t noise_s_840_vec4(float32x4_t s) {
    float32x4_t u0 = pro_random_840_vec4(vaddq_f32(s, vdupq_n_f32(1.0f)));
    float32x4_t v0 = pro_random_840_vec4(vaddq_f32(s, vdupq_n_f32(100.0f)));
    float32x4_t u1 = pro_random_840_vec4(vaddq_f32(s, vdupq_n_f32(2.0f)));
    float32x4_t v1 = pro_random_840_vec4(vaddq_f32(s, vdupq_n_f32(200.0f)));
    float32x4_t u2 = pro_random_840_vec4(vaddq_f32(s, vdupq_n_f32(3.0f)));
    float32x4_t v2 = pro_random_840_vec4(vaddq_f32(s, vdupq_n_f32(300.0f)));

    alignas(16) float ub0[4], vb0[4], ub1[4], vb1[4], ub2[4], vb2[4];
    vst1q_f32(ub0, u0); vst1q_f32(vb0, v0);
    vst1q_f32(ub1, u1); vst1q_f32(vb1, v1);
    vst1q_f32(ub2, u2); vst1q_f32(vb2, v2);

    float64x2_t g0_lo = det_gauss_f64_vec2(vld1_f32(ub0), vld1_f32(vb0));
    float64x2_t g0_hi = det_gauss_f64_vec2(vld1_f32(ub0 + 2), vld1_f32(vb0 + 2));
    float64x2_t g1_lo = det_gauss_f64_vec2(vld1_f32(ub1), vld1_f32(vb1));
    float64x2_t g1_hi = det_gauss_f64_vec2(vld1_f32(ub1 + 2), vld1_f32(vb1 + 2));
    float64x2_t g2_lo = det_gauss_f64_vec2(vld1_f32(ub2), vld1_f32(vb2));
    float64x2_t g2_hi = det_gauss_f64_vec2(vld1_f32(ub2 + 2), vld1_f32(vb2 + 2));

    float64x2_t three = vdupq_n_f64(3.0);
    float32x2_t lo = vcvt_f32_f64(vdivq_f64(vaddq_f64(vaddq_f64(g0_lo, g1_lo), g2_lo), three));
    float32x2_t hi = vcvt_f32_f64(vdivq_f64(vaddq_f64(vaddq_f64(g0_hi, g1_hi), g2_hi), three));
    return vcombine_f32(lo, hi);
}


// Ordered-accumulation inner loops for Adreno840 shift correlation (NEON 4-wide noise, scalar exact-order reduction).
#if defined(__aarch64__) || defined(__ARM_NEON)
inline void corr_accum_840(const float* i2p, const float* i0p, const float* dyp, size_t n, float cand, double* num, double* den2) {
    float32x4_t vc = vdupq_n_f32(cand);
    size_t i = 0;
    for (; i + 16 <= n; i += 16) {
        float b2[16], b0[16];
        for (int q = 0; q < 4; ++q) {
            vst1q_f32(b2 + 4*q, noise_s_840_vec4(vaddq_f32(vld1q_f32(i2p + i + 4*q), vc)));
            vst1q_f32(b0 + 4*q, noise_s_840_vec4(vaddq_f32(vld1q_f32(i0p + i + 4*q), vc)));
        }
        for (int j = 0; j < 16; ++j) {
            float df = subf(b2[j], b0[j]);
            *num += static_cast<double>(mulf(dyp[i + j], df));
            *den2 += static_cast<double>(mulf(df, df));
        }
    }
    for (; i < n; ++i) {
        float df = subf(noise_s_f32(FMode::Adreno840, addf(i2p[i], cand)), noise_s_f32(FMode::Adreno840, addf(i0p[i], cand)));
        *num += static_cast<double>(mulf(dyp[i], df));
        *den2 += static_cast<double>(mulf(df, df));
    }
}

inline void corr_accum_840_seqn(const float* dxp, size_t n, int n0, float cand, double* num, double* den2) {
    size_t i = 0;
    for (; i + 16 <= n; i += 16) {
        float s2[16], s0[16], b2[16], b0[16];
        for (int j = 0; j < 16; ++j) {
            s0[j] = addf(static_cast<float>(n0 + static_cast<int>(i) + j), cand);
            s2[j] = addf(static_cast<float>(n0 + static_cast<int>(i) + j + 2), cand);
        }
        for (int q = 0; q < 4; ++q) {
            vst1q_f32(b2 + 4*q, noise_s_840_vec4(vld1q_f32(s2 + 4*q)));
            vst1q_f32(b0 + 4*q, noise_s_840_vec4(vld1q_f32(s0 + 4*q)));
        }
        for (int j = 0; j < 16; ++j) {
            float df = subf(b2[j], b0[j]);
            *num += static_cast<double>(mulf(dxp[i + j], df));
            *den2 += static_cast<double>(mulf(df, df));
        }
    }
    for (; i < n; ++i) {
        float a = static_cast<float>(n0 + static_cast<int>(i));
        float df = subf(noise_s_f32(FMode::Adreno840, addf(static_cast<float>(n0 + static_cast<int>(i) + 2), cand)),
                        noise_s_f32(FMode::Adreno840, addf(a, cand)));
        *num += static_cast<double>(mulf(dxp[i], df));
        *den2 += static_cast<double>(mulf(df, df));
    }
}
} // namespace vec840

inline void noise_diff_840_to_double(const double* n2f, const double* n0f, float cf, size_t n, double* df_out, double* m_out) {
    float32x4_t vcf = vdupq_n_f32(cf);
    double m = *m_out;
    size_t i = 0;
    for (; i + 16 <= n; i += 16) {
        float s2[16], s0[16], t2[16], t0[16];
        for (int j = 0; j < 16; ++j) {
            s2[j] = static_cast<float>(n2f[i + j]);
            s0[j] = static_cast<float>(n0f[i + j]);
        }
        for (int q = 0; q < 4; ++q) {
            vst1q_f32(t2 + 4*q, vec840::noise_s_840_vec4(vaddq_f32(vld1q_f32(s2 + 4*q), vcf)));
            vst1q_f32(t0 + 4*q, vec840::noise_s_840_vec4(vaddq_f32(vld1q_f32(s0 + 4*q), vcf)));
        }
        for (int j = 0; j < 16; ++j) {
            double v = static_cast<double>(subf(t2[j], t0[j]));
            df_out[i + j] = v; m += v;
        }
    }
    for (; i < n; ++i) {
        float f2 = noise_s_f32(FMode::Adreno840, addf(n2f[i], cf));
        float f0 = noise_s_f32(FMode::Adreno840, addf(n0f[i], cf));
        double v = static_cast<double>(subf(f2, f0));
        df_out[i] = v; m += v;
    }
    *m_out = m;
}
#else
inline void corr_accum_840_scalar(const float* i2p, const float* i0p, const float* dyp, size_t n, float cand, double* num, double* den2, FMode mode) {
    for (size_t idx = 0; idx < n; ++idx) {
        float df = subf(noise_s_f32(mode, addf(i2p[idx], cand)), noise_s_f32(mode, addf(i0p[idx], cand)));
        *num += static_cast<double>(mulf(dyp[idx], df));
        *den2 += static_cast<double>(mulf(df, df));
    }
}
#endif

// Fills out[(k*3 + ch)] for all k in [0, size) and ch in 0..2.
void contig_fill(const ContigCtx& c, std::vector<double>* out) {
    out->assign(c.size * 3, 0.0);
    PrngKind rnd_kind = (c.sin_mode == 1) ? PrngKind::Adreno840
                       : (c.sin_mode == 2) ? PrngKind::Mali
                       : (c.sin_mode == 3) ? PrngKind::X7u750
                                          : PrngKind::Ieee32;
    if (c.table_window && c.size > 0) {
        // In table_window mode ua/ub are truncated to int32 before PRNG evaluation, and
        // det_gauss_f64(ra, rb) = sqrt(max(0, -2*det_log(ra))) * det_cos(rb), then divided by 3.0.
        // Precomputing rad[x] and cosv[x] once per integer x in a shared interval executes the exact
        // same IEEE-754 operations with the exact same operands per (k, ch), while sharing PRNG/log/sqrt
        // across neighbouring pixels and allowing sequential (prefetch-friendly) table reads.
        float s0 = addf(static_cast<float>(static_cast<int64_t>(c.first)), c.shift_f32);
        float sl = addf(static_cast<float>(static_cast<int64_t>(c.first + c.size - 1)), c.shift_f32);
        const int64_t lo_i = static_cast<int64_t>(int32_t(addf(s0, 1.0f))) - 4;
        const int64_t hi_i = static_cast<int64_t>(int32_t(addf(sl, 300.0f))) + 4;
        const size_t tab_n = static_cast<size_t>(hi_i - lo_i + 1);
        std::vector<double> rad(tab_n), cosv(tab_n);
        size_t t = 0;
#if defined(__aarch64__) || defined(__ARM_NEON)
        if (c.sin_mode == 1) {
            const float64x2_t two_neg = vdupq_n_f64(-2.0);
            const float64x2_t zero_d = vdupq_n_f64(0.0);
            for (; t + 4 <= tab_n; t += 4) {
                float xx[4], uu[4];
                for (int j = 0; j < 4; ++j) xx[j] = static_cast<float>(lo_i + static_cast<int64_t>(t + j));
                vst1q_f32(uu, vec840::pro_random_840_vec4(vld1q_f32(xx)));
                float64x2_t l0 = vmulq_f64(vec840::det_log_f64_vec2(vld1_f32(uu)), two_neg);
                float64x2_t l1 = vmulq_f64(vec840::det_log_f64_vec2(vld1_f32(uu + 2)), two_neg);
                l0 = vbslq_f64(vcgtq_f64(zero_d, l0), zero_d, l0);
                l1 = vbslq_f64(vcgtq_f64(zero_d, l1), zero_d, l1);
                vst1q_f64(&rad[t], vsqrtq_f64(l0));
                vst1q_f64(&rad[t + 2], vsqrtq_f64(l1));
                vst1q_f64(&cosv[t], vec840::det_cos_2pi_f64_vec2(vld1_f32(uu)));
                vst1q_f64(&cosv[t + 2], vec840::det_cos_2pi_f64_vec2(vld1_f32(uu + 2)));
            }
        }
#endif
        for (; t < tab_n; ++t) {
            float u = eval_prng(rnd_kind, static_cast<float>(lo_i + static_cast<int64_t>(t)));
            double rad_arg = (-2.0) * det_log_f64(u);
            if (rad_arg < 0.0) rad_arg = 0.0;
            rad[t] = std::sqrt(rad_arg);
            cosv[t] = det_cos_2pi_f64(u);
        }
        double* dst = out->data();
        const int64_t tn64 = static_cast<int64_t>(tab_n);
        for (size_t k = 0; k < c.size; ++k) {
            float s = addf(static_cast<float>(static_cast<int64_t>(c.first + k)), c.shift_f32);
            double g[3];
            for (int ch = 0; ch < 3; ++ch) {
                int32_t ia = int32_t(addf(s, static_cast<float>(ch + 1)));
                int32_t ib = int32_t(addf(s, static_cast<float>(100 * (ch + 1))));
                int64_t a = static_cast<int64_t>(ia) - lo_i;
                int64_t b = static_cast<int64_t>(ib) - lo_i;
                if (a < 0 || b < 0 || a >= tn64 || b >= tn64) {
                    float ra = eval_prng(rnd_kind, static_cast<float>(ia));
                    float rb = eval_prng(rnd_kind, static_cast<float>(ib));
                    g[ch] = det_gauss_f64(ra, rb) / 3.0;
                } else {
                    g[ch] = (rad[static_cast<size_t>(a)] * cosv[static_cast<size_t>(b)]) / 3.0;
                }
            }
            dst[k * 3 + 0] = g[0];
            dst[k * 3 + 1] = g[1];
            dst[k * 3 + 2] = g[2];
        }
        return;
    }
    for (size_t k = 0; k < c.size; ++k) {
        float s = addf(static_cast<float>(static_cast<int64_t>(c.first + k)), c.shift_f32);
        double g[3];
        for (int ch = 0; ch < 3; ++ch) {
            int d1 = ch + 1;
            int d2 = 100 * (ch + 1);
            float ua = addf(s, static_cast<float>(d1));
            float ub = addf(s, static_cast<float>(d2));
            if (c.table_window) {
                ua = static_cast<float>(int32_t(ua));
                ub = static_cast<float>(int32_t(ub));
            }
            float ra = eval_prng(rnd_kind, ua);
            float rb = eval_prng(rnd_kind, ub);
            g[ch] = det_gauss_f64(ra, rb) / 3.0;
        }
        (*out)[k * 3 + 0] = g[0];
        (*out)[k * 3 + 1] = g[1];
        (*out)[k * 3 + 2] = g[2];
    }
}

void noise_s_vec(FMode m, const float* s, size_t n, float* out) {
    for (size_t i = 0; i < n; ++i) out[i] = noise_s_f32(m, s[i]);
}

// Deterministic 3-channel Gaussian field (_contiguous_gauss_gen / _rgb_field_mode deterministic=True, before channel division).
// Returns double[3] mean-of-three values (divided by 3 as Python does at the end).
void rgb_field_mode_f64(FMode m, float n_f32, float shift_f32, double out3[3]) {
    float s = addf(n_f32, shift_f32);
    PrngKind rk = fmode_prng(m);
    double a[3], b[3];
    for (int k = 0; k < 3; ++k) {
        float u = eval_prng(rk, addf(s, static_cast<float>(k + 1)));
        float v = eval_prng(rk, addf(s, static_cast<float>(100 * (k + 1))));
        a[k] = std::sqrt(std::max(0.0, -2.0 * det_log_f64(u)));
        b[k] = det_cos_2pi_f64(v);
        out3[k] = (a[k] * b[k]) / 3.0;
    }
}

// Non-deterministic float32 3-channel field (_rgb_field_mode(..., deterministic=False)).
void rgb_field_mode_f32(FMode m, float n_f32, float shift_f32, float out3[3]) {
    float s = addf(n_f32, shift_f32);
    const float two_pi = 6.2831853071795864769f;
    if (m == FMode::X7u750) {
        float u[3], v[3];
        for (int k = 0; k < 3; ++k) {
            u[k] = pro_random_x7u_one(addf(s, static_cast<float>(k + 1)));
            v[k] = pro_random_x7u_one(addf(s, static_cast<float>(100 * (k + 1))));
        }
        for (int k = 0; k < 3; ++k) {
            float r = std::sqrt(mulf(-2.0f, std::log(u[k])));
            float cs = std::cos(mulf(two_pi, v[k]));
            out3[k] = divf(mulf(r, cs), 3.0f);
        }
        return;
    }
    PrngKind rk = fmode_prng(m);
    for (int k = 0; k < 3; ++k) {
        float ux = eval_prng(rk, addf(s, static_cast<float>(k + 1)));
        float uy = eval_prng(rk, addf(s, static_cast<float>(100 * (k + 1))));
        out3[k] = divf(pro_gauss_f32(ux, uy), 3.0f);
    }
}

// _rgb_field(n, shift, use_adreno) for _refine_rgb: _pro_gauss(random(...))/3, float32.
void rgb_field_std_f32(float n_f32, float shift_f32, bool use_adreno, float out3[3]) {
    float s = addf(n_f32, shift_f32);
    PrngKind rk = use_adreno ? PrngKind::Adreno840 : PrngKind::Ieee32;
    for (int k = 0; k < 3; ++k) {
        float ux = eval_prng(rk, addf(s, static_cast<float>(k + 1)));
        float uy = eval_prng(rk, addf(s, static_cast<float>(100 * (k + 1))));
        out3[k] = divf(pro_gauss_f32(ux, uy), 3.0f);
    }
}



struct ShiftExactResult {
    double s_est = 0.0;
    double fine_ulp = 1.0;
    double shifts[3] = {0, 0, 0};
    double corrs[3] = {0, 0, 0};
};

struct ShiftRobustResult {
    double s_est = 0.0;
    double fine_ulp = 1.0;
    double shifts[3] = {0, 0, 0};
    double corrs[3] = {0, 0, 0};
};

ShiftExactResult detect_exact_shift_cpp(const uint16_t* orig, int W, int H, FMode mode) {
    ShiftExactResult out;
    if (static_cast<int64_t>(H) * W < (1LL << 23) + 32LL * W) {
        out.s_est = 0.0; out.fine_ulp = 1.0;
        return out;
    }
    int pitches[3] = {1, 2, 4}, octs[3] = {23, 24, 25}, steps[3] = {1, 2, 4};
    for (int bi = 0; bi < 3; ++bi) {
        int oct_e = octs[bi];
        int lo_y = (1 << oct_e) / W + 2;
        int hi_y = std::min(H - 2, (1 << (oct_e + 1)) / W - 2);
        if (hi_y - lo_y < 32) {
            out.shifts[bi] = 0; out.corrs[bi] = 0.0;
            continue;
        }
        int win = std::min(128, hi_y - lo_y);
        int y0 = (lo_y + hi_y - win) / 2, y1 = y0 + win;
        int x0 = std::max(0, (W - 4096) / 2), x1 = std::min(W, x0 + 4096);
        int rows = y1 - y0, cols = x1 - x0;
        std::vector<float> dy(static_cast<size_t>(rows - 2) * cols);
        std::vector<double> abs_dy;
        abs_dy.reserve(dy.size());
        for (int r = 0; r < rows - 2; ++r) {
            for (int c = 0; c < cols; ++c) {
                float v = subf(static_cast<float>(orig[static_cast<size_t>(y0 + r + 2) * W + (x0 + c)]),
                               static_cast<float>(orig[static_cast<size_t>(y0 + r) * W + (x0 + c)]));
                dy[static_cast<size_t>(r) * cols + c] = v;
                abs_dy.push_back(std::fabs(static_cast<double>(v)));
            }
        }
        double cap = median_d(abs_dy) * 5.0 + 5.0;
        double dy_norm2 = 0.0;
        for (size_t i = 0; i < dy.size(); ++i) {
            double dv = std::min(std::max(static_cast<double>(dy[i]), -cap), cap);
            dy[i] = static_cast<float>(dv);
            dy_norm2 += static_cast<double>(mulf(dy[i], dy[i]));
        }
        double dy_norm = std::sqrt(dy_norm2) + 1e-8;
        if (dy_norm == 1e-8) {
            out.shifts[bi] = static_cast<double>(0);
            out.corrs[bi] = 0.0;
            continue;
        }
        std::vector<int64_t> left(rows), n_first(rows);
        int64_t high_max = INT64_MIN, left_min = INT64_MAX;
        std::vector<float> n_grid(static_cast<size_t>(rows) * cols);
        for (int r = 0; r < rows; ++r) {
            int64_t yy = y0 + r;
            int64_t nl = static_cast<int64_t>(static_cast<float>(yy * W + x0));
            int64_t nh = static_cast<int64_t>(addf(static_cast<float>(yy * W + (x1 - 1)), static_cast<float>((oct_e == 23) ? 103 : (oct_e == 24 ? 102 : 100))));
            // compute high from exact q_range last below
            (void)nh;
            left[r] = nl;
            n_first[r] = static_cast<float>(yy * W + x0);
            if (nl < left_min) left_min = nl;
            for (int c = 0; c < cols; ++c) {
                n_grid[static_cast<size_t>(r) * cols + c] = static_cast<float>(yy * W + (x0 + c));
            }
        }
        int q_last = (oct_e == 23) ? 103 : (oct_e == 24 ? 102 : 100);
        std::vector<int64_t> high_v(rows);
        int64_t max_row_span = 0;
        for (int r = 0; r < rows; ++r) {
            high_v[r] = static_cast<int64_t>(addf(n_grid[static_cast<size_t>(r) * cols + (cols - 1)], static_cast<float>(q_last)));
            const int64_t row_span = (high_v[r] - left[r]) + 1;
            if (row_span > max_row_span) max_row_span = row_span;
        }
        (void)high_max; (void)left_min;
        // Each row r only reads coarse_field[r*width + sh_idx] with
        // sh_idx = int64(addf(n_grid[r,c], q)) - left[r] in [0, high_v[r] - left[r]]. Size rows by
        // the per-row span (~cols + q_last), not high_max - left_min (which spanned all rows*W and
        // allocated/computed ~rows times more elements). Values at every read index are unchanged.
        const int64_t span = max_row_span + 32;
        int width = static_cast<int>((span + 63) / 64 * 64);
        std::vector<float> coarse_field(static_cast<size_t>(rows) * width);
        parallel_for(rows, [&](int r) {
            float* dst = coarse_field.data() + static_cast<size_t>(r) * width;
            int col = 0;
#if defined(__aarch64__) || defined(__ARM_NEON)
            if (mode == FMode::Adreno840) {
                for (; col + 16 <= width; col += 16) {
                    float xb[16];
                    for (int j = 0; j < 16; ++j) xb[j] = static_cast<float>(left[r] + static_cast<int64_t>(col + j));
                    for (int q = 0; q < 4; ++q) {
                        vst1q_f32(dst + col + 4*q, vec840::noise_s_840_vec4(vld1q_f32(xb + 4*q)));
                    }
                }
            }
#endif
            for (; col < width; ++col) {
                dst[col] = noise_s_f32(mode, static_cast<float>(left[r] + static_cast<int64_t>(col)));
            }
        });
        std::vector<int> qs;
        for (int q = 0; q <= q_last; q += steps[bi]) qs.push_back(q);
        std::vector<double> r_for_q(qs.size(), -1.0);
        parallel_for(static_cast<int>(qs.size()), [&](int qi) {
            int q = qs[qi];
            double num = 0.0, den2 = 0.0;
            for (int r = 0; r < rows - 2; ++r) {
                const float* cfp0 = &coarse_field[static_cast<size_t>(r) * width];
                const float* cfp2 = &coarse_field[static_cast<size_t>(r + 2) * width];
                for (int c = 0; c < cols; ++c) {
                    float ng = n_grid[static_cast<size_t>(r) * cols + c];
                    int64_t sh_idx = static_cast<int64_t>(addf(ng, static_cast<float>(q))) - left[r];
                    if (sh_idx < 0 || sh_idx >= width) sh_idx = std::min<int64_t>(std::max<int64_t>(sh_idx, 0), width - 1);
                    float df = subf(cfp2[sh_idx], cfp0[sh_idx]);
                    num += static_cast<double>(mulf(dy[static_cast<size_t>(r) * cols + c], df));
                    den2 += static_cast<double>(mulf(df, df));
                }
            }
            r_for_q[qi] = num / (dy_norm * (std::sqrt(den2) + 1e-8));
        });
        int best_q = qs[0];
        double best_r = -1.0;
        for (size_t qi = 0; qi < qs.size(); ++qi) {
            if (r_for_q[qi] > best_r) { best_r = r_for_q[qi]; best_q = qs[qi]; }
        }
        out.shifts[bi] = static_cast<double>(best_q);
        out.corrs[bi] = best_r;
    }
    double s_est = 0.0;
    if (out.corrs[0] >= 0.08) s_est = out.shifts[0];
    else if (out.corrs[1] >= 0.08) s_est = out.shifts[1];
    else if (out.corrs[2] >= 0.08) s_est = out.shifts[2];
    else {
        out.s_est = out.shifts[0]; out.fine_ulp = 1.0;
        return out;
    }
    double fine_ulp = 1.0;

    for (int e = 22; e >= 15; --e) {
        double ulp = std::ldexp(1.0, e - 23);
        int y_lo = std::max(0, (1 << e) / W), y_hi = std::min(H, (1 << (e + 1)) / W);
        if (y_hi - y_lo < 4) continue;
        if (y_hi - y_lo > 128) { int mid = (y_lo + y_hi) / 2; y_lo = mid - 64; y_hi = mid + 64; }
        int rows = y_hi - y_lo, cols = W;
        std::vector<float> dy(static_cast<size_t>(rows - 2) * cols);
        std::vector<double> abs_dy(dy.size());
        for (int r = 0; r < rows - 2; ++r)
            for (int c = 0; c < cols; ++c) {
                float v = subf(static_cast<float>(orig[static_cast<size_t>(y_lo + r + 2) * W + c]),
                               static_cast<float>(orig[static_cast<size_t>(y_lo + r) * W + c]));
                dy[static_cast<size_t>(r) * cols + c] = v;
                abs_dy[static_cast<size_t>(r) * cols + c] = std::fabs(static_cast<double>(v));
            }
        double cap = median_d(abs_dy) * 5.0 + 5.0, d2 = 0.0;
        for (size_t i = 0; i < dy.size(); ++i) {
            dy[i] = static_cast<float>(std::min(std::max(static_cast<double>(dy[i]), -cap), cap));
            d2 += static_cast<double>(mulf(dy[i], dy[i]));
        }
        double dy_norm = std::sqrt(d2) + 1e-8;
        double best_s = s_est, best_r = -1.0;
        double rv[5];
        {
            size_t grid = static_cast<size_t>(rows - 2) * cols;
            std::vector<float> i0s(grid), i2s(grid);
            for (int r = 0; r < rows - 2; ++r) {
                for (int c = 0; c < cols; ++c) {
                    size_t idx = static_cast<size_t>(r) * cols + c;
                    i0s[idx] = static_cast<float>(static_cast<int64_t>(y_lo + r) * W + c);
                    i2s[idx] = static_cast<float>(static_cast<int64_t>(y_lo + r + 2) * W + c);
                }
            }
            parallel_for(5, [&](int ki) {
                int k = ki - 2;
                float cand = static_cast<float>(s_est + k * ulp);
                double num = 0.0, den2 = 0.0;
#if defined(__aarch64__) || defined(__ARM_NEON)
                if (mode == FMode::Adreno840) {
                    vec840::corr_accum_840(i2s.data(), i0s.data(), dy.data(), grid, cand, &num, &den2);
                } else
#endif
                {
                    for (size_t idx = 0; idx < grid; ++idx) {
                        float df = subf(noise_s_f32(mode, addf(i2s[idx], cand)), noise_s_f32(mode, addf(i0s[idx], cand)));
                        num += static_cast<double>(mulf(dy[idx], df));
                        den2 += static_cast<double>(mulf(df, df));
                    }
                }
                rv[ki] = num / (dy_norm * (std::sqrt(den2) + 1e-8));
            });
            for (int ki = 0; ki < 5; ++ki) {
                double r = rv[ki];
                double cand = static_cast<double>(static_cast<float>(s_est + (ki - 2) * ulp));
                if (r > best_r) { best_r = r; best_s = cand; }
            }
        }
        std::sort(rv, rv + 5, std::greater<double>());
        if (best_r > 0.10 && (best_r - rv[1]) > 0.02) {
            s_est = best_s; fine_ulp = ulp;
        } else break;
    }

    int top_rows = std::min(H, std::max(8, (32768 + W - 1) / W));
    if (fine_ulp <= 0.005 && static_cast<int64_t>(top_rows) * W >= 32768) {
        for (int e = 14; e >= 5; --e) {
            double ulp = std::ldexp(1.0, e - 23);
            int n0 = (1 << e), n1 = (1 << (e + 1));
            if (n1 > top_rows * W) continue;
            int len = n1 - n0;
            std::vector<float> dx(len - 2);
            std::vector<double> abs_dx(len - 2);
            for (int i = 0; i < len - 2; ++i) {
                float v = subf(static_cast<float>(orig[n0 + i + 2]), static_cast<float>(orig[n0 + i]));
                dx[i] = v; abs_dx[i] = std::fabs(static_cast<double>(v));
            }
            double cap = median_d(abs_dx) * 5.0 + 5.0, d2 = 0.0;
            for (int i = 0; i < len - 2; ++i) {
                dx[i] = static_cast<float>(std::min(std::max(static_cast<double>(dx[i]), -cap), cap));
                d2 += static_cast<double>(mulf(dx[i], dx[i]));
            }
            double dx_norm = std::sqrt(d2) + 1e-8;
            double best_s = s_est, best_r = -1.0;
            double rv[5];
            parallel_for(5, [&](int ki) {
                int k = ki - 2;
                float cand = static_cast<float>(s_est + k * ulp);
                double num = 0.0, den2 = 0.0;
#if defined(__aarch64__) || defined(__ARM_NEON)
                if (mode == FMode::Adreno840) {
                    vec840::corr_accum_840_seqn(dx.data(), static_cast<size_t>(len - 2), n0, cand, &num, &den2);
                } else
#endif
                {
                    for (int i = 0; i < len - 2; ++i) {
                        float a = static_cast<float>(n0 + i);
                        float df = subf(noise_s_f32(mode, addf(static_cast<float>(n0 + i + 2), cand)),
                                        noise_s_f32(mode, addf(a, cand)));
                        (void)a;
                        num += static_cast<double>(mulf(dx[i], df));
                        den2 += static_cast<double>(mulf(df, df));
                    }
                }
                rv[ki] = num / (dx_norm * (std::sqrt(den2) + 1e-8));
            });
            for (int ki = 0; ki < 5; ++ki) {
                double r = rv[ki];
                double cand = static_cast<double>(static_cast<float>(s_est + (ki - 2) * ulp));
                if (r > best_r) { best_r = r; best_s = cand; }
            }
            std::sort(rv, rv + 5, std::greater<double>());
            if (best_r > 0.10 && (best_r - rv[1]) > 0.02) {
                s_est = best_s; fine_ulp = ulp;
            } else break;
        }
    }
    out.s_est = s_est;
    out.fine_ulp = fine_ulp;
    return out;
}

float x7u_index_one(int y, int x, int w) {
    int64_t stride = 8358, left = 82, top = 60;
    if (w == 8192) { stride = 8358; left = 82; top = 60; }
    else if (w == 6144) { stride = 8378; left = 1046; top = 60; }
    else if (w == 4096) { stride = 4180; left = 40; top = 28; }
    float row = static_cast<float>((static_cast<int64_t>(y) + top) * stride);
    return addf(row, static_cast<float>(static_cast<int64_t>(x) + left));
}

std::vector<double> sorted_unique_vec(std::vector<double> v) {
    std::sort(v.begin(), v.end());
    v.erase(std::unique(v.begin(), v.end()), v.end());
    return v;
}

using PairVec = std::vector<std::pair<double, double>>;  // (cand, r)

void stable_sort_by_r_desc(PairVec& v) {
    std::stable_sort(v.begin(), v.end(), [](const std::pair<double, double>& a, const std::pair<double, double>& b) {
        return a.second > b.second;
    });
}

bool corr_band_2d_robust(const uint16_t* orig, int W, int H, FMode mode,
                         int64_t n_lo, int64_t n_hi,
                         const std::vector<double>& cands, int max_rows, int stride_x,
                         PairVec* out) {
    out->clear();
    int y_lo = std::max(0, static_cast<int>(n_lo / W));
    int y_hi = std::min(H, static_cast<int>((n_hi + W - 1) / W));
    if (y_hi - y_lo < 4) return false;
    int sy = std::max(1, (y_hi - y_lo) / max_rows);
    std::vector<int64_t> yy_vals, xx_vals;
    for (int y = y_lo; y < y_hi - 2; y += sy) yy_vals.push_back(y);
    for (int x = 0; x < W; x += stride_x) xx_vals.push_back(x);
    int nr = static_cast<int>(yy_vals.size()), nc = static_cast<int>(xx_vals.size());
    std::vector<float> dy(static_cast<size_t>(nr) * nc);
    std::vector<uint8_t> in_b(static_cast<size_t>(nr) * nc, 0);
    std::vector<float> inb_abs_dy;
    inb_abs_dy.reserve(static_cast<size_t>(nr) * nc);
    for (int r = 0; r < nr; ++r) {
        for (int c = 0; c < nc; ++c) {
            int y = static_cast<int>(yy_vals[r]), x = static_cast<int>(xx_vals[c]);
            float a0 = static_cast<float>(orig[static_cast<size_t>(y) * W + x]);
            float a2 = static_cast<float>(orig[static_cast<size_t>(y + 2) * W + x]);
            size_t idx = static_cast<size_t>(r) * nc + c;
            float d = subf(a2, a0);
            dy[idx] = d;
            int64_t idx0 = yy_vals[r] * W + xx_vals[c];
            bool ok = (idx0 >= n_lo) && (idx0 + 2LL * W < n_hi) && (a0 > 0.0f) && (a2 > 0.0f) && (a0 < 65000.0f) && (a2 < 65000.0f);
            in_b[idx] = ok ? 1 : 0;
            if (ok) inb_abs_dy.push_back(std::fabs(d));
        }
    }
    if (inb_abs_dy.size() < 256) return false;
    double thr = quantile_linear_f(inb_abs_dy, 0.35);
    double lim = std::max(thr, 30.0);
    std::vector<uint8_t> mask(static_cast<size_t>(nr) * nc, 0);
    int mask_cnt = 0;
    for (size_t i = 0; i < dy.size(); ++i) {
        if (in_b[i] && static_cast<double>(std::fabs(dy[i])) <= lim) { mask[i] = 1; ++mask_cnt; }
    }
    if (mask_cnt < 128) {
        mask_cnt = 0;
        for (size_t i = 0; i < dy.size(); ++i) {
            mask[i] = in_b[i] ? 1 : 0;
            if (mask[i]) ++mask_cnt;
        }
    }
    std::vector<double> dy_m(mask_cnt), n0f, n2f;
    n0f.reserve(mask_cnt); n2f.reserve(mask_cnt);
    int k = 0;
    for (int r = 0; r < nr; ++r) {
        for (int c = 0; c < nc; ++c) {
            size_t i = static_cast<size_t>(r) * nc + c;
            if (mask[i]) {
                dy_m[k++] = static_cast<double>(dy[i]);
                int64_t idx0 = yy_vals[r] * W + xx_vals[c];
                n0f.push_back(static_cast<float>(idx0));
                n2f.push_back(static_cast<float>(idx0 + 2LL * W));
            }
        }
    }
    double dmean = 0.0;
    for (double v : dy_m) dmean += v;
    dmean /= static_cast<double>(mask_cnt);
    double dn = 0.0;
    for (double& v : dy_m) { v -= dmean; dn += v * v; }
    double dy_n = std::sqrt(dn) + 1e-12;

    out->resize(cands.size());
    parallel_for(static_cast<int>(cands.size()), [&](int ci) {
        double c = cands[ci];
        float cf = static_cast<float>(c);
        std::vector<double> df(mask_cnt);
        double m = 0.0;
#if defined(__aarch64__) || defined(__ARM_NEON)
        if (mode == FMode::Adreno840) {
            noise_diff_840_to_double(n2f.data(), n0f.data(), cf, static_cast<size_t>(mask_cnt), df.data(), &m);
        } else
#endif
        for (int i = 0; i < mask_cnt; ++i) {
            float f2 = noise_s_f32(mode, addf(n2f[i], cf));
            float f0 = noise_s_f32(mode, addf(n0f[i], cf));
            double v = static_cast<double>(subf(f2, f0));
            df[i] = v; m += v;
        }
        m /= static_cast<double>(mask_cnt);
        double num = 0.0, den = 0.0;
        for (int i = 0; i < mask_cnt; ++i) {
            double d = df[i] - m;
            num += dy_m[i] * d;
            den += d * d;
        }
        double r = num / (dy_n * (std::sqrt(den) + 1e-12));
        (*out)[ci] = {c, r};
    });
    return true;
}

ShiftRobustResult detect_shift_robust_cpp(const uint16_t* orig, int W, int H, FMode mode) {
    ShiftExactResult ex = detect_exact_shift_cpp(orig, W, H, mode);
    ShiftRobustResult out;
    out.s_est = ex.s_est; out.fine_ulp = ex.fine_ulp;
    for (int i = 0; i < 3; ++i) { out.shifts[i] = ex.shifts[i]; out.corrs[i] = ex.corrs[i]; }

    bool has_24 = static_cast<int64_t>(H) * W >= (1LL << 24) + 32LL * W;
    double mx12 = std::max(out.corrs[1], out.corrs[2]);
    bool need_coarse = has_24 ? (mx12 < 0.08 || (out.corrs[0] < 0.10 && mx12 >= 0.08)) : (out.corrs[0] < 0.10);
    bool need_fine = out.fine_ulp > 0.005;
    if (!need_coarse && !need_fine) return out;

    int64_t total_px = static_cast<int64_t>(H) * W;
    PairVec res, chk;
    auto first_r_max = [](const PairVec& v) -> double {
        double best = v.empty() ? 0.0 : v[0].second;
        for (size_t i = 1; i < v.size(); ++i) if (v[i].second > best) best = v[i].second;
        return best;
    };

    if (need_coarse) {
        int sx_coarse = (total_px < (1LL << 24)) ? 2 : 4;
        std::vector<double> q0_104;
        for (int q = 0; q < 104; ++q) q0_104.push_back(static_cast<double>(q));
        if (!corr_band_2d_robust(orig, W, H, mode, 1LL << 23, std::min<int64_t>(1LL << 24, total_px), q0_104, 80, sx_coarse, &res)) {
            std::vector<double> half_cands;
            for (int k = 0; k < 208; ++k) half_cands.push_back(0.5 * k);
            if (!corr_band_2d_robust(orig, W, H, mode, 1LL << 22, std::min<int64_t>(1LL << 23, total_px), half_cands, 80, 2, &res))
                return out;
            stable_sort_by_r_desc(res);
            double top_q = res[0].first, top_r = res[0].second;
            double gap22 = top_r - res[1].second;
            if (top_r < 0.04 || gap22 < 0.02) return out;
            std::vector<double> cands21_tmp;
            for (int d : {-1, 0, 1}) {
                double v = top_q + 0.25 * d;
                if (0.0 <= v && v <= 104.0) cands21_tmp.push_back(v);
            }
            std::vector<double> cands21 = sorted_unique_vec(cands21_tmp);
            cands21.push_back(std::fmod(top_q + 37.0, 104.0));
            if (!corr_band_2d_robust(orig, W, H, mode, 1LL << 21, 1LL << 22, cands21, 64, 2, &chk)) chk.clear();
            double r21_best = 0.0, r21_ctrl = 0.0;
            if (!chk.empty()) {
                PairVec front(chk.begin(), chk.end() - 1);
                r21_best = first_r_max(front);
                r21_ctrl = chk.back().second;
            }
            if (top_r < 0.08 && (r21_best - r21_ctrl) < 0.02) return out;
            out.s_est = top_q;
            out.shifts[0] = static_cast<double>(static_cast<long long>(std::nearbyint(top_q)));
            out.corrs[0] = std::max(out.corrs[0], top_r);
            out.corrs[1] = std::max(out.corrs[1], r21_best);
            out.fine_ulp = 0.5;
        } else {
            stable_sort_by_r_desc(res);
            double top_q = res[0].first, top_r = res[0].second;
            double gap23 = top_r - res[1].second;
            if (top_r < 0.04 || gap23 < 0.02) {
                std::vector<double> even_q;
                for (int q = 0; q < 104; q += 2) even_q.push_back(static_cast<double>(q));
                if (!corr_band_2d_robust(orig, W, H, mode, 1LL << 24, 1LL << 25, even_q, 64, 4, &res)) return out;
                stable_sort_by_r_desc(res);
                if (res[0].second < 0.04 || (res[0].second - res[1].second) < 0.02) return out;
                out.s_est = res[0].first;
                out.corrs[1] = std::max(out.corrs[1], res[0].second);
            } else {
                int itq = static_cast<int>(top_q);
                std::vector<double> cands24_tmp;
                for (int d : {-2, 0, 2}) {
                    int v = itq + d;
                    if (0 <= v && v <= 104) cands24_tmp.push_back(static_cast<double>(v));
                }
                std::vector<double> cands24 = sorted_unique_vec(cands24_tmp);
                cands24.push_back(static_cast<double>((itq + 37) % 104));
                double r_chk_best = 0.0, r_chk_ctrl = 0.0;
                if (corr_band_2d_robust(orig, W, H, mode, 1LL << 24, 1LL << 25, cands24, 64, 4, &chk) && !chk.empty()) {
                    PairVec front(chk.begin(), chk.end() - 1);
                    r_chk_best = first_r_max(front);
                    r_chk_ctrl = chk.back().second;
                } else {
                    std::vector<double> c22_tmp;
                    for (int d : {-1, 0, 1}) {
                        double v = top_q + 0.5 * d;
                        if (0.0 <= v && v <= 104.0) c22_tmp.push_back(v);
                    }
                    std::vector<double> c22 = sorted_unique_vec(c22_tmp);
                    c22.push_back(std::fmod(top_q + 37.0, 104.0));
                    if (corr_band_2d_robust(orig, W, H, mode, 1LL << 22, 1LL << 23, c22, 64, 2, &chk) && !chk.empty()) {
                        PairVec front(chk.begin(), chk.end() - 1);
                        r_chk_best = first_r_max(front);
                        r_chk_ctrl = chk.back().second;
                    }
                }
                if (top_r < 0.08 && (r_chk_best - r_chk_ctrl) < 0.02) return out;
                out.s_est = top_q;
                out.shifts[0] = static_cast<double>(static_cast<int>(top_q));
                out.corrs[0] = std::max(out.corrs[0], top_r);
                out.corrs[1] = std::max(out.corrs[1], r_chk_best);
            }
            out.fine_ulp = 1.0;
        }
    } else {
        std::vector<double> ic_tmp;
        const int rads[3] = {1, 2, 3};
        for (int i = 0; i < 3; ++i) {
            for (int d = -rads[i]; d <= rads[i]; ++d) {
                double v = out.shifts[i] + d;
                if (0 <= v && v <= 104) ic_tmp.push_back(v);
            }
        }
        std::vector<double> int_cands = sorted_unique_vec(ic_tmp);
        if (corr_band_2d_robust(orig, W, H, mode, 1LL << 23, std::min<int64_t>(1LL << 24, total_px), int_cands, 64, 4, &res) && !res.empty()) {
            stable_sort_by_r_desc(res);
            if (res[0].second > 0.03 && (res.size() < 2 || res[0].second - res[1].second > 0.01)) {
                out.s_est = res[0].first;
                out.fine_ulp = 1.0;
            }
        }
    }

    int e_start = (out.fine_ulp <= 0.5) ? 21 : 22;
    double s_est = out.s_est, fine_ulp = out.fine_ulp;
    for (int e = e_start; e >= 15; --e) {
        double ulp = std::ldexp(1.0, e - 23);
        std::vector<double> cands;
        for (int k : {-2, -1, 0, 1, 2}) cands.push_back(static_cast<double>(static_cast<float>(s_est + k * ulp)));
        if (!corr_band_2d_robust(orig, W, H, mode, 1LL << e, 1LL << (e + 1), cands, 80, (e >= 18 ? 2 : 1), &res) || res.empty())
            continue;
        stable_sort_by_r_desc(res);
        if (res[0].second > 0.03 && (res[0].second - res[1].second) > 0.01) {
            s_est = res[0].first;
            fine_ulp = ulp;
        } else break;
    }

    int top_rows = std::min(H, std::max(16, (32768 + W - 1) / W));
    if (fine_ulp <= 0.01 && static_cast<int64_t>(top_rows) * W >= 32768) {
        int N = top_rows * W;
        std::vector<float> flat_top(N);
        for (int i = 0; i < N; ++i) flat_top[i] = static_cast<float>(orig[i]);
        for (int e = 14; e >= 5; --e) {
            double ulp = std::ldexp(1.0, e - 23);
            int n0 = (1 << e), n1 = (1 << (e + 1));
            if (n1 > N) continue;
            int len_dx = (n1 - n0) - 2;
            std::vector<float> dx(len_dx), inb_abs_dx;
            std::vector<int64_t> idxs;
            for (int i = 0; i < len_dx; ++i) {
                float a = flat_top[n0 + i], b = flat_top[n0 + i + 2];
                float d = subf(b, a);
                dx[i] = d;
                if (a > 0.0f && b > 0.0f && a < 65000.0f && b < 65000.0f) {
                    inb_abs_dx.push_back(std::fabs(d));
                    idxs.push_back(n0 + i);
                }
            }
            if (idxs.size() < 32) continue;
            double thr = quantile_linear_f(inb_abs_dx, 0.5);
            double lim = std::max(thr, 30.0);
            std::vector<double> dx_m;
            std::vector<float> ia, ib;
            for (size_t j = 0; j < idxs.size(); ++j) {
                int64_t pos = idxs[j];
                double ad = std::fabs(static_cast<double>(dx[pos - n0]));
                if (ad <= lim) {
                    dx_m.push_back(static_cast<double>(dx[pos - n0]));
                    ia.push_back(static_cast<float>(pos));
                    ib.push_back(static_cast<float>(pos + 2));
                }
            }
            if (dx_m.size() < 32) {
                dx_m.clear(); ia.clear(); ib.clear();
                for (size_t j = 0; j < idxs.size(); ++j) {
                    int64_t pos = idxs[j];
                    dx_m.push_back(static_cast<double>(dx[pos - n0]));
                    ia.push_back(static_cast<float>(pos));
                    ib.push_back(static_cast<float>(pos + 2));
                }
            }
            double m = 0.0;
            for (double v : dx_m) m += v;
            m /= static_cast<double>(dx_m.size());
            double dn = 0.0;
            for (double& v : dx_m) { v -= m; dn += v * v; }
            double dx_n = std::sqrt(dn) + 1e-12;

            PairVec pres(5);
            parallel_for(5, [&](int ki) {
                int k = ki - 2;
                float cand = static_cast<float>(s_est + k * ulp);
                std::vector<double> df(dx_m.size());
                double mm = 0.0;
                for (size_t i = 0; i < df.size(); ++i) {
                    double v = static_cast<double>(subf(noise_s_f32(mode, addf(ib[i], cand)), noise_s_f32(mode, addf(ia[i], cand))));
                    df[i] = v; mm += v;
                }
                mm /= static_cast<double>(df.size());
                double num = 0.0, den = 0.0;
                for (size_t i = 0; i < df.size(); ++i) { double d = df[i] - mm; num += dx_m[i] * d; den += d * d; }
                pres[ki] = {static_cast<double>(cand), num / (dx_n * (std::sqrt(den) + 1e-12))};
            });
            stable_sort_by_r_desc(pres);
            if (pres[0].second > 0.05 && (pres[0].second - pres[1].second) > 0.015) {
                s_est = pres[0].first;
                fine_ulp = ulp;
            } else break;
        }
    }
    out.s_est = s_est;
    out.fine_ulp = fine_ulp;
    return out;
}

struct ShiftMemo;
std::vector<double> compare_sin_models_cpp(const uint16_t* orig, int W, int H,
                                           FMode cand_mode, float cand_shift,
                                           FMode ref_mode, float ref_shift, ShiftMemo* memo);

struct ShiftMemo {
    bool rob_valid[4] = {false, false, false, false};
    ShiftRobustResult rob[4];
    std::vector<std::pair<std::array<uint32_t, 4>, std::vector<double>>> cmp_cache;

    const ShiftRobustResult& get_rob(const uint16_t* orig, int W, int H, FMode m) {
        int idx = static_cast<int>(m);
        if (idx < 0 || idx >= 4) return rob[0];
        if (!rob_valid[idx]) {
            rob[idx] = detect_shift_robust_cpp(orig, W, H, m);
            rob_valid[idx] = true;
        }
        return rob[idx];
    }

    static uint32_t fbits(float f) { uint32_t u; std::memcpy(&u, &f, 4); return u; }

    const std::vector<double>& get_cmp(const uint16_t* orig, int W, int H,
                                       FMode cm, float cs, FMode rm, float rs) {
        std::array<uint32_t, 4> key = {static_cast<uint32_t>(cm), fbits(cs), static_cast<uint32_t>(rm), fbits(rs)};
        for (const auto& kv : cmp_cache) if (kv.first == key) return kv.second;
        std::vector<double> v = compare_sin_models_cpp(orig, W, H, cm, cs, rm, rs, nullptr);
        cmp_cache.emplace_back(key, std::move(v));
        return cmp_cache.back().second;
    }
};

std::vector<double> compare_sin_models_cpp(const uint16_t* orig, int W, int H,
                                           FMode cand_mode, float cand_shift,
                                           FMode ref_mode, float ref_shift, ShiftMemo* memo = nullptr) {
    if (memo) return memo->get_cmp(orig, W, H, cand_mode, cand_shift, ref_mode, ref_shift);
    std::vector<double> gains;
    int64_t total = static_cast<int64_t>(H) * W;
    int octs4[4] = {21, 22, 23, 24};
    int octs3[3] = {22, 23, 24};
    int noct = (total < (1LL << 24)) ? 4 : 3;
    std::vector<double> oct_gain(noct, 0.0);
    std::vector<uint8_t> oct_ok(noct, 0);
    parallel_for(noct, [&](int oi) {
        int e = (noct == 4) ? octs4[oi] : octs3[oi];
        int y_lo = std::max(0, (1 << e) / W + 2);
        int y_hi = std::min(H - 2, (1 << (e + 1)) / W - 2);
        if (y_hi - y_lo < 8) return;
        int sy = std::max(1, (y_hi - y_lo) / 64);
        std::vector<int> ys, xs;
        for (int y = y_lo; y < y_hi - 2; y += sy) ys.push_back(y);
        for (int x = 0; x < W; x += 4) xs.push_back(x);
        int nr = static_cast<int>(ys.size()), nc = static_cast<int>(xs.size());
        std::vector<float> dy(static_cast<size_t>(nr) * nc), abs_inb;
        std::vector<uint8_t> in_b(static_cast<size_t>(nr) * nc, 0);
        for (int r = 0; r < nr; ++r) {
            for (int c = 0; c < nc; ++c) {
                float p0 = static_cast<float>(orig[static_cast<size_t>(ys[r]) * W + xs[c]]);
                float p2 = static_cast<float>(orig[static_cast<size_t>(ys[r] + 2) * W + xs[c]]);
                size_t idx = static_cast<size_t>(r) * nc + c;
                dy[idx] = subf(p2, p0);
                bool ok = (p0 > 0.0f && p2 > 0.0f && p0 < 65000.0f && p2 < 65000.0f);
                in_b[idx] = ok ? 1 : 0;
                if (ok) abs_inb.push_back(std::fabs(dy[idx]));
            }
        }
        if (abs_inb.size() < 512) return;
        double thr = std::max(quantile_linear_f(abs_inb, 0.35), 30.0);
        std::vector<uint8_t> mask(static_cast<size_t>(nr) * nc, 0);
        int mcnt = 0;
        for (size_t i = 0; i < dy.size(); ++i) {
            if (in_b[i] && static_cast<double>(std::fabs(dy[i])) <= thr) { mask[i] = 1; ++mcnt; }
        }
        if (mcnt < 256) {
            mcnt = 0;
            for (size_t i = 0; i < dy.size(); ++i) { mask[i] = in_b[i]; if (mask[i]) ++mcnt; }
        }
        std::vector<double> dy_m(mcnt);
        std::vector<float> n0f, n2f;
        int k = 0;
        for (int r = 0; r < nr; ++r)
            for (int c = 0; c < nc; ++c) {
                size_t i = static_cast<size_t>(r) * nc + c;
                if (mask[i]) {
                    dy_m[k++] = static_cast<double>(dy[i]);
                    n0f.push_back(static_cast<float>(static_cast<int64_t>(ys[r]) * W + xs[c]));
                    n2f.push_back(static_cast<float>(static_cast<int64_t>(ys[r] + 2) * W + xs[c]));
                }
            }
        double m = 0.0;
        for (double v : dy_m) m += v;
        m /= mcnt;
        double dn = 0.0;
        for (double& v : dy_m) { v -= m; dn += v * v; }
        double dy_n = std::sqrt(dn) + 1e-12;
        auto corr_fn = [&](FMode fm, float ph) -> double {
            std::vector<double> df(mcnt);
            double mm = 0.0;
            for (int i = 0; i < mcnt; ++i) {
                double v = static_cast<double>(subf(noise_s_f32(fm, addf(n2f[i], ph)), noise_s_f32(fm, addf(n0f[i], ph))));
                df[i] = v; mm += v;
            }
            mm /= mcnt;
            double num = 0.0, den = 0.0;
            for (int i = 0; i < mcnt; ++i) { double d = df[i] - mm; num += dy_m[i] * d; den += d * d; }
            return num / (dy_n * (std::sqrt(den) + 1e-12));
        };
        double r_ref = corr_fn(ref_mode, ref_shift);
        double r_cand = corr_fn(cand_mode, cand_shift);
        if (std::max(r_cand, r_ref) > 0.04) { oct_gain[oi] = r_cand - r_ref; oct_ok[oi] = 1; }
    });
    for (int oi = 0; oi < noct; ++oi) if (oct_ok[oi]) gains.push_back(oct_gain[oi]);
    return gains;
}

std::pair<bool, double> decide_adreno_robust_cpp(const uint16_t* orig, int W, int H, float shift_f32,
                                                  bool prefer_840, bool has_ref, float ref_shift,
                                                  ShiftMemo* memo = nullptr) {
    std::vector<double> gains = has_ref ? compare_sin_models_cpp(orig, W, H, FMode::Adreno840, shift_f32, FMode::Ieee32, ref_shift, memo)
                                        : compare_sin_models_cpp(orig, W, H, FMode::Adreno840, shift_f32, FMode::Ieee32, shift_f32, memo);
    double s = 0.0;
    for (double g : gains) s += g;
    double mean_g = gains.empty() ? 0.0 : (s / static_cast<double>(gains.size()));
    if (prefer_840) {
        double mn = gains.empty() ? 0.0 : *std::min_element(gains.begin(), gains.end());
        bool ok = (!gains.empty() && s > 0.005 && mn > -0.002);
        return {ok, mean_g};
    }
    double mn = gains.empty() ? 0.0 : *std::min_element(gains.begin(), gains.end());
    bool ok = (gains.size() >= 2 && mn > 0.005);
    return {ok, mean_g};
}

std::pair<double, FMode> select_phase_model_cpp(const uint16_t* orig, int W, int H, bool prefer_840,
                                                 bool allow_other_840, double corrs_out[3], ShiftMemo* memo = nullptr) {
    ShiftMemo local_memo;
    ShiftMemo* memo_p = memo ? memo : &local_memo;
    FMode mode_hint = prefer_840 ? FMode::Adreno840 : FMode::Ieee32;
    const ShiftRobustResult& ex = memo_p->get_rob(orig, W, H, mode_hint);
    for (int i = 0; i < 3; ++i) corrs_out[i] = ex.corrs[i];
    double mx_corrs = std::max({ex.corrs[0], ex.corrs[1], ex.corrs[2]});
    if (prefer_840) {
        auto d0 = decide_adreno_robust_cpp(orig, W, H, static_cast<float>(ex.s_est), true, false, 0.0f, memo_p);
        bool use_adreno = d0.first;
        if (!use_adreno || mx_corrs < 0.08) {
            const ShiftRobustResult& ref = memo_p->get_rob(orig, W, H, FMode::Ieee32);
            double mx_ref = std::max({ref.corrs[0], ref.corrs[1], ref.corrs[2]});
            if (mx_ref >= 0.08) {
                if (mx_corrs >= 0.08) {
                    use_adreno = decide_adreno_robust_cpp(orig, W, H, static_cast<float>(ex.s_est), true, true, static_cast<float>(ref.s_est), memo_p).first;
                } else {
                    use_adreno = false;
                }
                if (!use_adreno) {
                    for (int i = 0; i < 3; ++i) corrs_out[i] = ref.corrs[i];
                    return {ref.s_est, FMode::Ieee32};
                }
            } else if (mx_corrs >= 0.08) {
                use_adreno = true;
            }
        }
        return {ex.s_est, use_adreno ? FMode::Adreno840 : FMode::Ieee32};
    }
    if (allow_other_840 && mx_corrs >= 0.08) {
        auto cand_ad = decide_adreno_robust_cpp(orig, W, H, static_cast<float>(ex.s_est), false, false, 0.0f, memo_p);
        if (cand_ad.first) {
            const ShiftRobustResult& ad = memo_p->get_rob(orig, W, H, FMode::Adreno840);
            if (std::max({ad.corrs[0], ad.corrs[1], ad.corrs[2]}) >= 0.08) {
                bool conf = decide_adreno_robust_cpp(orig, W, H, static_cast<float>(ad.s_est), false, true, static_cast<float>(ex.s_est), memo_p).first;
                if (conf) {
                    for (int i = 0; i < 3; ++i) corrs_out[i] = ad.corrs[i];
                    return {ad.s_est, FMode::Adreno840};
                }
            }
        }
    }
    return {ex.s_est, FMode::Ieee32};
}

std::pair<double, FMode> select_phase_and_sin_model_cpp(const uint16_t* orig, int W, int H,
                                                         const std::string& gen, bool use_hw_sin,
                                                         double corrs_out[3], ShiftMemo* memo = nullptr) {
    ShiftMemo local_memo;
    ShiftMemo* memo_p = memo ? memo : &local_memo;
    if (!use_hw_sin) {
        const ShiftRobustResult& ex = memo_p->get_rob(orig, W, H, FMode::Ieee32);
        for (int i = 0; i < 3; ++i) corrs_out[i] = ex.corrs[i];
        return {ex.s_est, FMode::Ieee32};
    }
    if (gen == "X9U" || gen == "X8U") {
        auto r = select_phase_model_cpp(orig, W, H, true, false, corrs_out, memo_p);
        return {r.first, r.second == FMode::Adreno840 ? FMode::Adreno840 : FMode::Ieee32};
    }
    if (gen == "X9" || gen == "X9sPro" || gen == "X9Pro" || gen == "X9s") {
        const ShiftRobustResult& ex = memo_p->get_rob(orig, W, H, FMode::Mali);
        for (int i = 0; i < 3; ++i) corrs_out[i] = ex.corrs[i];
        double mx = std::max({corrs_out[0], corrs_out[1], corrs_out[2]});
        if (mx < 0.08) {
            const ShiftRobustResult& ref = memo_p->get_rob(orig, W, H, FMode::Ieee32);
            double mxr = std::max({ref.corrs[0], ref.corrs[1], ref.corrs[2]});
            if (mxr >= 0.08) {
                std::vector<double> gains = compare_sin_models_cpp(orig, W, H, FMode::Mali, static_cast<float>(ref.s_est), FMode::Ieee32, static_cast<float>(ref.s_est), memo_p);
                double sg = 0.0; for (double g : gains) sg += g;
                if (!gains.empty() && sg > 0.0) {
                    for (int i = 0; i < 3; ++i) corrs_out[i] = ref.corrs[i];
                    return {ref.s_est, FMode::Mali};
                }
            }
            for (int i = 0; i < 3; ++i) corrs_out[i] = ref.corrs[i];
            return {ref.s_est, FMode::Ieee32};
        }
        std::vector<double> gains = compare_sin_models_cpp(orig, W, H, FMode::Mali, static_cast<float>(ex.s_est), FMode::Ieee32, static_cast<float>(ex.s_est), memo_p);
        if (gains.size() >= 2 && *std::max_element(gains.begin(), gains.end()) < -0.005) {
            const ShiftRobustResult& ref = memo_p->get_rob(orig, W, H, FMode::Ieee32);
            if (std::max({ref.corrs[0], ref.corrs[1], ref.corrs[2]}) >= 0.08) {
                std::vector<double> gains2 = compare_sin_models_cpp(orig, W, H, FMode::Mali, static_cast<float>(ex.s_est), FMode::Ieee32, static_cast<float>(ref.s_est), memo_p);
                if (gains2.size() >= 2 && *std::max_element(gains2.begin(), gains2.end()) < -0.005) {
                    for (int i = 0; i < 3; ++i) corrs_out[i] = ref.corrs[i];
                    return {ref.s_est, FMode::Ieee32};
                }
            }
        }
        return {ex.s_est, FMode::Mali};
    }
    // Cross-device auto noise-field selection across {Adreno840, Mali, Ieee32}.
    const ShiftRobustResult& ex = memo_p->get_rob(orig, W, H, FMode::Ieee32);
    for (int i = 0; i < 3; ++i) corrs_out[i] = ex.corrs[i];
    if (std::max({ex.corrs[0], ex.corrs[1], ex.corrs[2]}) < 0.05) return {ex.s_est, FMode::Ieee32};

    std::vector<double> ga = compare_sin_models_cpp(orig, W, H, FMode::Adreno840, static_cast<float>(ex.s_est), FMode::Ieee32, static_cast<float>(ex.s_est), memo_p);
    std::vector<double> gm = compare_sin_models_cpp(orig, W, H, FMode::Mali, static_cast<float>(ex.s_est), FMode::Ieee32, static_cast<float>(ex.s_est), memo_p);
    auto stats_vec = [](const std::vector<double>& v, double* out_min, double* out_sum, double* out_mean) {
        if (v.empty()) { *out_min = -1.0; *out_sum = -1.0; *out_mean = -1.0; return; }
        double mn = v[0], sm = 0.0;
        for (double x : v) { if (x < mn) mn = x; sm += x; }
        *out_min = mn; *out_sum = sm; *out_mean = sm / static_cast<double>(v.size());
    };
    double min_a, sum_a, mean_a, min_m, sum_m, mean_m;
    stats_vec(ga, &min_a, &sum_a, &mean_a);
    stats_vec(gm, &min_m, &sum_m, &mean_m);

    bool try_adreno = (ga.size() >= 2 && min_a > 0.002 && sum_a > 0.006);
    bool try_mali = (gm.size() >= 2 && min_m > 0.0005 && sum_m > 0.002);

    auto confirm_adreno = [&]() -> std::pair<bool, std::pair<double, FMode>> {
        const ShiftRobustResult& ad = memo_p->get_rob(orig, W, H, FMode::Adreno840);
        if (std::max({ad.corrs[0], ad.corrs[1], ad.corrs[2]}) >= 0.08) {
            std::vector<double> ga2 = compare_sin_models_cpp(orig, W, H, FMode::Adreno840, static_cast<float>(ad.s_est), FMode::Ieee32, static_cast<float>(ex.s_est), memo_p);
            double mn2, sm2, me2;
            stats_vec(ga2, &mn2, &sm2, &me2);
            if (ga2.size() >= 2 && mn2 > 0.001 && sm2 > 0.004) {
                for (int i = 0; i < 3; ++i) corrs_out[i] = ad.corrs[i];
                return {true, {ad.s_est, FMode::Adreno840}};
            }
        }
        return {false, {ex.s_est, FMode::Ieee32}};
    };
    auto confirm_mali = [&]() -> std::pair<bool, std::pair<double, FMode>> {
        const ShiftRobustResult& mres = memo_p->get_rob(orig, W, H, FMode::Mali);
        if (std::max({mres.corrs[0], mres.corrs[1], mres.corrs[2]}) >= 0.08) {
            std::vector<double> gm2 = compare_sin_models_cpp(orig, W, H, FMode::Mali, static_cast<float>(mres.s_est), FMode::Ieee32, static_cast<float>(ex.s_est), memo_p);
            double mn2, sm2, me2;
            stats_vec(gm2, &mn2, &sm2, &me2);
            if (gm2.size() >= 2 && mn2 > 0.0003 && sm2 > 0.0015) {
                for (int i = 0; i < 3; ++i) corrs_out[i] = mres.corrs[i];
                return {true, {mres.s_est, FMode::Mali}};
            }
        }
        return {false, {ex.s_est, FMode::Ieee32}};
    };

    if (try_adreno && (!try_mali || mean_a >= mean_m)) {
        auto r = confirm_adreno();
        if (r.first) return r.second;
    }
    if (try_mali) {
        auto r = confirm_mali();
        if (r.first) return r.second;
    }
    if (try_adreno && try_mali && mean_a < mean_m) {
        auto r = confirm_adreno();
        if (r.first) return r.second;
    }
    return {ex.s_est, FMode::Ieee32};
}

std::pair<bool, double> verify_x7u_phase_cpp(const uint16_t* orig, int W, int H) {
    if ((W != 8192 && W != 6144 && W != 4096) || (H != 6144 && H != 3072)) return {false, 0.0};
    const int bands_6144[3] = {200, 1400, 4800};
    const int bands_3072[3] = {200, 1200, 2400};
    std::vector<double> gaps;
    double best_ok = 0.0;
    for (int b = 0; b < 3; ++b) {
        int y0 = (H == 6144) ? bands_6144[b] : bands_3072[b];
        std::vector<int> ys, xs;
        for (int y = y0; y < y0 + 128; y += 2) ys.push_back(y);
        for (int x = 0; x < W; x += 4) xs.push_back(x);
        int nr = static_cast<int>(ys.size()), nc = static_cast<int>(xs.size());
        std::vector<float> dy(static_cast<size_t>(nr) * nc), inb_abs;
        std::vector<uint8_t> in_b(static_cast<size_t>(nr) * nc, 0);
        for (int r = 0; r < nr; ++r)
            for (int c = 0; c < nc; ++c) {
                float p0 = static_cast<float>(orig[static_cast<size_t>(ys[r]) * W + xs[c]]);
                float p2 = static_cast<float>(orig[static_cast<size_t>(ys[r] + 2) * W + xs[c]]);
                size_t idx = static_cast<size_t>(r) * nc + c;
                dy[idx] = subf(p2, p0);
                bool ok = (p0 > 0.0f && p2 > 0.0f && p0 < 65000.0f && p2 < 65000.0f);
                in_b[idx] = ok ? 1 : 0;
                if (ok) inb_abs.push_back(std::fabs(dy[idx]));
            }
        if (inb_abs.size() < 512) continue;
        double thr = std::max(quantile_linear_f(inb_abs, 0.4), 30.0);
        std::vector<uint8_t> m(static_cast<size_t>(nr) * nc, 0);
        int mcnt = 0;
        for (size_t i = 0; i < dy.size(); ++i) { if (in_b[i] && static_cast<double>(std::fabs(dy[i])) <= thr) { m[i] = 1; ++mcnt; } }
        if (mcnt < 256) { mcnt = 0; for (size_t i = 0; i < dy.size(); ++i) { m[i] = in_b[i]; if (m[i]) ++mcnt; } }
        std::vector<double> dy_m(mcnt);
        std::vector<float> n0s(mcnt), n2s(mcnt);
        int k = 0;
        for (int r = 0; r < nr; ++r)
            for (int c = 0; c < nc; ++c) {
                size_t i = static_cast<size_t>(r) * nc + c;
                if (m[i]) {
                    dy_m[k] = static_cast<double>(dy[i]);
                    n0s[k] = x7u_index_one(ys[r], xs[c], W);
                    n2s[k] = x7u_index_one(ys[r] + 2, xs[c], W);
                    ++k;
                }
            }
        double mean = 0.0;
        for (double v : dy_m) mean += v;
        mean /= mcnt;
        double dn = 0.0;
        for (double& v : dy_m) { v -= mean; dn += v * v; }
        double dy_n = std::sqrt(dn) + 1e-12;

        auto eval_df = [&](bool offset64) {
            std::vector<double> df(mcnt);
            double mm = 0.0;
            for (int i = 0; i < mcnt; ++i) {
                float a = n2s[i], b = n0s[i];
                if (offset64) { a = addf(a, 64.0f); b = addf(b, 64.0f); }
                float fa[3], fb[3];
                rgb_field_mode_f32(FMode::X7u750, a, 0.0f, fa);
                rgb_field_mode_f32(FMode::X7u750, b, 0.0f, fb);
                float s3 = addf(subf(fa[0], fb[0]), addf(subf(fa[1], fb[1]), subf(fa[2], fb[2])));
                // Python: (field(n2) - field(n0)).sum(1) -> float32 sum of 3 components: (d0 + d1) + d2
                float d0 = subf(fa[0], fb[0]), d1 = subf(fa[1], fb[1]), d2 = subf(fa[2], fb[2]);
                s3 = addf(addf(d0, d1), d2);
                df[i] = static_cast<double>(s3);
                mm += df[i];
            }
            mm /= mcnt;
            double num = 0.0, den = 0.0;
            for (int i = 0; i < mcnt; ++i) { double d = df[i] - mm; num += dy_m[i] * d; den += d * d; }
            return num / (dy_n * (std::sqrt(den) + 1e-12));
        };
        double r_ok = eval_df(false), r_bad = eval_df(true);
        gaps.push_back(r_ok - r_bad);
        best_ok = std::max(best_ok, r_ok);
    }
    if (gaps.empty()) return {false, 0.0};
    double med_gap = median_d(gaps);
    return {(best_ok > 0.08 && med_gap > 0.04), best_ok};
}

static const struct { const char* name; double v[6]; } kProfileRows4Gen[] = {
    {"X9U_Wide", {324.293385888, 326.951238248, 332.907829822, 143.573145464, 142.885905632, 143.90204241}},
    {"X9U_Main1X", {26.453851833, 16.775607415, 32.747185508, 503.243148307, 456.288024261, 504.236022119}},
    {"X9U_Main2X", {102.070500383, 156.861944619, 105.279984802, 265.769135436, 333.915459293, 265.996049634}},
    {"X9U_Tele1", {218.895539828, 233.688043014, 220.89365788, 54.732329413, 55.256440768, 57.367771915}},
    {"X9U_Tele2", {49.980686933, 52.078478916, 48.351788928, 25.057880771, 25.919299159, 26.265772048}},
    {"X7U_Wide", {201.3886872, 197.785317, 196.1774804, 87.0518528, 86.4371528, 86.8528905}},
    {"X7U_Main1X", {64.1844836, 32.8801905, 51.8495496, 988.3026034, 894.3245276, 986.3565707}},
    {"X7U_Main2X", {105.2799848, 156.8619446, 102.0705004, 265.9960496, 333.9154593, 265.7691354}},
    {"X7U_Tele1", {237.8262448, 219.8945989, 229.5498412, 55.3376536, 56.0500507, 55.1752279}},
    {"X7U_Tele2", {208.6560457, 196.6649517, 207.9717856, 105.558658, 102.6473056, 101.7957353}},
    {"X8U_Wide", {194.206485, 198.580763, 200.905446, 88.799287, 87.19929, 86.769599}},
    {"X8U_Main", {11.806756, 5.739896, 9.331856, 178.765683, 166.230321, 184.938505}},
    {"X8U_Tele1", {82.428978, 79.028509, 86.057591, 19.21806, 17.474237, 18.578906}},
    {"X8U_Tele2", {52.337725, 49.144272, 52.304197, 26.834007, 26.369516, 25.726033}},
    {"X9_Wide", {210.4390804, 223.6646503, 233.5474083, 0.0, 0.0, 0.0}},
    {"X9_Main", {31.4621189, 48.1804483, 22.8362466, 68.9350669, 71.2111217, 68.273283}},
    {"X9_Tele", {43.0585086, 51.3492658, 43.7919457, 39.9040364, 42.5947376, 41.4687511}},
};
static constexpr int kNumProfileRows4Gen = 17;

const double* profile_table_row(const std::string& name) {
    for (int i = 0; i < kNumProfileRows4Gen; ++i)
        if (name == kProfileRows4Gen[i].name) return kProfileRows4Gen[i].v;
    return nullptr;
}

std::vector<std::string> lens_candidates_4gen(const std::string& gen, double focal_mm, uint32_t wl) {
    std::vector<std::string> out;
    if (focal_mm <= 0.0 || wl != 65535) return out;
    struct Entry { double mm; const char* a; const char* b; };
    static const Entry t_x9u[] = {{2.63, "X9U_Wide", nullptr}, {7.73, "X9U_Main1X", "X9U_Main2X"}, {20.10, "X9U_Tele1", nullptr}, {34.80, "X9U_Tele2", nullptr}};
    static const Entry t_x7u[] = {{2.59, "X7U_Wide", nullptr}, {8.67, "X7U_Main1X", "X7U_Main2X"}, {15.38, "X7U_Tele1", nullptr}, {22.36, "X7U_Tele2", nullptr}};
    static const Entry t_x8u[] = {{2.30, "X8U_Wide", nullptr}, {8.67, "X8U_Main", nullptr}, {16.53, "X8U_Tele1", nullptr}, {24.85, "X8U_Tele2", nullptr}};
    static const Entry t_x9[] = {{2.31, "X9_Wide", nullptr}, {6.06, "X9_Main", nullptr}, {13.85, "X9_Tele", nullptr}};
    const Entry* tab = nullptr; size_t n = 0;
    if (gen == "X9U") { tab = t_x9u; n = 4; }
    else if (gen == "X7U") { tab = t_x7u; n = 4; }
    else if (gen == "X8U") { tab = t_x8u; n = 4; }
    else if (gen == "X9") { tab = t_x9; n = 3; }
    else return out;
    for (size_t i = 0; i < n; ++i) {
        if (std::fabs(focal_mm - tab[i].mm) <= 0.06) {
            out.push_back(tab[i].a);
            if (tab[i].b) out.push_back(tab[i].b);
            return out;
        }
    }
    return out;
}

struct WitnessSet {
    std::vector<float> rgb;    // N*3 (float32 as in Python c)
    std::vector<float> field;  // N*3 (float32 u)
    std::vector<float> obs;    // N (float32 dy)
    std::vector<uint8_t> fold; // N (0 or 1)
    size_t n() const { return obs.size(); }
};

bool witnesses_cfa_cpp(const uint16_t* a, int w, int h, float shift_f32, const char cfa[4],
                       FMode sin_mode, int stride_opt, int offset_opt, WitnessSet* out) {
    int st = (stride_opt > 0) ? stride_opt : w;
    int margin, step;
    std::vector<std::pair<int, int>> ranges;
    if (h >= 2200) {
        ranges = {{96, std::min(504, h - 20)}, {548, std::min(1004, h - 20)},
                  {h / 3 + 16, h * 7 / 16 - 20}, {h * 7 / 16 + 20, h * 13 / 24 - 12},
                  {h * 2 / 3 + 16, h * 3 / 4 - 20}, {h * 3 / 4 + 20, h - 96}};
    } else {
        margin = std::max(16, std::min(64, h / 24));
        step = (h - 2 * margin) / 6;
        for (int b = 0; b < 6; ++b) ranges.push_back({margin + b * step, margin + (b + 1) * step - 16});
    }
    int sy_w = 3, sx_w = 7;
    if (h * w < 10000000) { sy_w = 3; sx_w = 7; }
    else if (h * w < 20000000) { sy_w = 4; sx_w = 9; }
    else { sy_w = 7; sx_w = 15; }

    SplitMix64 rng(983);
    std::vector<int64_t> ys, xs;
    std::vector<uint8_t> folds;
    for (size_t band = 0; band < ranges.size(); ++band) {
        int lo = ranges[band].first, hi = ranges[band].second;
        if (hi - lo < 16) continue;
        std::vector<int64_t> yy, xx;
        for (int y = lo; y < hi; y += sy_w)
            for (int x = 8; x < w - 16; x += sx_w) { yy.push_back(y); xx.push_back(x); }
        for (size_t i = 0; i < yy.size(); ++i) {
            ys.push_back(yy[i]);
            xs.push_back(std::min<int64_t>(xx[i] + rng.uniform_int(sx_w), w - 4));
            folds.push_back(static_cast<uint8_t>(band % 2));
        }
    }
    if (ys.empty()) return false;

    int r_idx = 0, b_idx = 0, g_idxs[2] = {1, 3}, gcnt = 0;
    for (int i = 0; i < 4; ++i) {
        if (cfa[i] == 'R') r_idx = i;
        else if (cfa[i] == 'B') b_idx = i;
        else if (gcnt < 2) g_idxs[gcnt++] = i;
    }
    int ry = r_idx / 2, rx = r_idx % 2, by = b_idx / 2, bx = b_idx % 2;
    int g0y = g_idxs[0] / 2, g0x = g_idxs[0] % 2, g1y = g_idxs[1] / 2, g1x = g_idxs[1] % 2;

    auto px = [&](int64_t y, int64_t x) -> float { return static_cast<float>(a[static_cast<size_t>(y) * w + x]); };
    auto rgb_at = [&](int64_t j, int64_t k, int d, float out3[3]) {
        out3[0] = px(j + d + ry, k + rx);
        float gsum = addf(px(j + d + g0y, k + g0x), px(j + d + g1y, k + g1x));
        out3[1] = mulf(0.5f, gsum);
        out3[2] = px(j + d + by, k + bx);
    };

    std::vector<float> crgb, ffield, obs;
    std::vector<uint8_t> cf;
    crgb.reserve(ys.size() * 3); ffield.reserve(ys.size() * 3);
    obs.reserve(ys.size()); cf.reserve(ys.size());
    for (size_t i = 0; i < ys.size(); ++i) {
        int64_t y = ys[i], x = xs[i];
        int64_t j = y & ~1LL, k = x & ~1LL;
        float rm6[3], rm4[3], rp6[3], rp8[3];
        rgb_at(j, k, -6, rm6); rgb_at(j, k, -4, rm4);
        rgb_at(j, k, 6, rp6); rgb_at(j, k, 8, rp8);
        float up[3], lo[3], c[3];
        for (int ch = 0; ch < 3; ++ch) {
            up[ch] = mulf(0.5f, addf(rm6[ch], rm4[ch]));
            lo[ch] = mulf(0.5f, addf(rp6[ch], rp8[ch]));
            c[ch] = mulf(0.5f, addf(up[ch], lo[ch]));
        }
        float cmin = std::min({c[0], c[1], c[2]});
        float cmax = std::max({c[0], c[1], c[2]});
        if (cmin < 42.0f || cmax >= 56000.0f) continue;
        float dmax = std::max({std::fabs(subf(up[0], lo[0])), std::fabs(subf(up[1], lo[1])), std::fabs(subf(up[2], lo[2]))});
        float cmean = divf(addf(addf(c[0], c[1]), c[2]), 3.0f);
        if (dmax >= addf(45.0f, mulf(0.045f, cmean))) continue;
        uint16_t a0 = a[static_cast<size_t>(y) * w + x], a2 = a[static_cast<size_t>(y + 2) * w + x];
        if (!(a0 > 0 && a2 > 0 && a0 < 65535 && a2 < 65535)) continue;

        float n0f, n2f;
        if (sin_mode == FMode::X7u750) {
            n0f = x7u_index_one(static_cast<int>(y), static_cast<int>(x), w);
            n2f = x7u_index_one(static_cast<int>(y + 2), static_cast<int>(x), w);
        } else {
            n0f = static_cast<float>(y * st + x + offset_opt);
            n2f = static_cast<float>((y + 2) * st + x + offset_opt);
        }
        float u2[3], u0[3];
        rgb_field_mode_f32(sin_mode, n2f, shift_f32, u2);
        rgb_field_mode_f32(sin_mode, n0f, shift_f32, u0);
        for (int ch = 0; ch < 3; ++ch) {
            crgb.push_back(c[ch]);
            ffield.push_back(subf(u2[ch], u0[ch]));
        }
        obs.push_back(subf(static_cast<float>(a2), static_cast<float>(a0)));
        cf.push_back(folds[i]);
    }
    if (obs.size() < 4096) return false;
    out->rgb = std::move(crgb);
    out->field = std::move(ffield);
    out->obs = std::move(obs);
    out->fold = std::move(cf);
    return true;
}

struct MatchScores { double cost, gain, reduction, se; size_t cnt; };

bool match_rows_4gen_cpp(const WitnessSet& wit, bool has_wit, const std::vector<std::string>& choices,
                         std::string* chosen_name, std::string* scores_summary) {
    if (!has_wit || choices.empty()) return false;
    size_t n = wit.n();
    std::vector<std::vector<float>> preds(choices.size(), std::vector<float>(n));
    for (size_t ci = 0; ci < choices.size(); ++ci) {
        const double* pd = profile_table_row(choices[ci]);
        if (!pd) return false;
        float p[6];
        for (int k = 0; k < 6; ++k) p[k] = static_cast<float>(pd[k]);
        for (size_t i = 0; i < n; ++i) {
            float acc[3];
            for (int ch = 0; ch < 3; ++ch) {
                float v = addf(mulf(wit.rgb[i * 3 + ch], divf(p[ch], 256.0f)), p[3 + ch]);
                if (v < 1e-6f) v = 1e-6f;
                acc[ch] = mulf(wit.field[i * 3 + ch], std::sqrt(v));
            }
            preds[ci][i] = addf(addf(acc[0], acc[1]), acc[2]);
        }
    }

    double fold_caps[2];
    for (int fi = 0; fi < 2; ++fi) {
        size_t cnt = 0;
        double max_sc2 = 0.0;
        for (size_t i = 0; i < n; ++i) if ((fi == 1) == (wit.fold[i] != 0)) ++cnt;
        if (cnt < 2048) return false;
        double max_sc = 0.0;
        for (size_t ci = 0; ci < choices.size(); ++ci) {
            double ss = 0.0;
            for (size_t i = 0; i < n; ++i) if ((fi == 1) == (wit.fold[i] != 0)) {
                double v = static_cast<double>(preds[ci][i]);
                ss += v * v;
            }
            double sc = std::sqrt(ss / static_cast<double>(cnt));
            if (sc > max_sc) max_sc = sc;
        }
        max_sc2 = max_sc;
        if (max_sc2 < 0.5) return false;
        fold_caps[fi] = 2.0 * max_sc2;
    }

    std::vector<std::array<MatchScores, 2>> tests(choices.size());
    for (size_t ci = 0; ci < choices.size(); ++ci) {
        for (int fi = 0; fi < 2; ++fi) {
            size_t cnt = 0;
            double uu = 0.0;
            for (size_t i = 0; i < n; ++i) if ((fi == 1) == (wit.fold[i] != 0)) {
                double u = static_cast<double>(preds[ci][i]);
                uu += u * u;
                ++cnt;
            }
            if (uu < 1.0) return false;
            double scale = std::sqrt(uu / static_cast<double>(cnt));
            double c_own = 2.0 * scale;
            double urc = 0.0, urc2 = 0.0, md = 0.0, mr = 0.0;
            for (size_t i = 0; i < n; ++i) if ((fi == 1) == (wit.fold[i] != 0)) {
                double d = static_cast<double>(wit.obs[i]);
                double u = static_cast<double>(preds[ci][i]);
                double r = d - u;
                double rc = std::min(std::max(r, -c_own), c_own);
                urc += u * rc;
                double t = u * rc;
                urc2 += t * t;
                md += std::min(std::fabs(d), c_own);
                mr += std::min(std::fabs(r), c_own);
            }
            double gain = 1.0 + urc / uu;
            double se = std::sqrt(urc2) / uu;
            double reduction = (md / cnt - mr / cnt) / scale;
            double cost_sum = 0.0;
            for (size_t i = 0; i < n; ++i) if ((fi == 1) == (wit.fold[i] != 0)) {
                double d = static_cast<double>(wit.obs[i]);
                double r = d - static_cast<double>(preds[ci][i]);
                cost_sum += std::min(std::fabs(r), fold_caps[fi]);
            }
            tests[ci][fi] = {cost_sum / static_cast<double>(cnt), gain, reduction, se, cnt};
        }
    }
    size_t best0 = 0, best1 = 0;
    for (size_t ci = 1; ci < choices.size(); ++ci) {
        if (tests[ci][0].cost < tests[best0][0].cost) best0 = ci;
        if (tests[ci][1].cost < tests[best1][1].cost) best1 = ci;
    }
    if (scores_summary) {
        std::string s;
        for (int fi = 0; fi < 2; ++fi) {
            char buf[32];
            std::snprintf(buf, sizeof(buf), "%.4f", tests[best0][fi].gain);
            if (fi) s += " / ";
            s += buf;
        }
        *scores_summary = s;
    }
    if (best0 != best1) return false;
    for (int fi = 0; fi < 2; ++fi) {
        const auto& t = tests[best0][fi];
        if (std::fabs(t.gain - 1.0) > 0.07 || t.se > 0.035 || t.reduction <= 0.015 || (t.gain / std::max(t.se, 1e-6)) < 15.0)
            return false;
    }
    *chosen_name = choices[best0];
    return true;
}

bool fit_frame_profile_cpp(const WitnessSet& wit, bool has_wit, float* out_p6_f32) {
    if (!has_wit) return false;
    size_t n = wit.n();
    size_t n0 = 0, n1 = 0;
    for (size_t i = 0; i < n; ++i) { if (wit.fold[i]) ++n1; else ++n0; }
    if (n0 < 2048 || n1 < 2048) return false;


    auto run_lm = [&](const std::vector<size_t>& idx, const std::array<double, 6>& init) {
        size_t m = idx.size();
        std::vector<double> C(m * 3), U(m * 3), DY(m);
        for (size_t k = 0; k < m; ++k) {
            size_t i = idx[k];
            for (int ch = 0; ch < 3; ++ch) {
                C[k * 3 + ch] = static_cast<double>(wit.rgb[i * 3 + ch]) / 256.0;
                U[k * 3 + ch] = static_cast<double>(wit.field[i * 3 + ch]);
            }
            DY[k] = static_cast<double>(wit.obs[i]);
        }
        std::vector<double> p(init.begin(), init.end());
        std::vector<double> v(m * 3), amp(m * 3), pred(m), res(m), sc(m), wt(m);
        auto obj = [&](const std::vector<double>& q) -> double {
            double total = 0.0;
            for (size_t i = 0; i < m; ++i) {
                double pr = 0.0;
                for (int ch = 0; ch < 3; ++ch) {
                    double vv = C[i * 3 + ch] * q[ch] + q[3 + ch];
                    if (vv < 0.25) vv = 0.25;
                    pr += U[i * 3 + ch] * std::sqrt(vv);
                }
                double rr = std::fabs(DY[i] - pr);
                double term = (rr <= sc[i]) ? (0.5 * rr * rr) : (sc[i] * (rr - 0.5 * sc[i]));
                total += term / (sc[i] * sc[i]);
            }
            return total;
        };
        for (int it = 0; it < 14; ++it) {
            for (size_t i = 0; i < m; ++i) {
                double uu_v = 0.0, pr = 0.0;
                for (int ch = 0; ch < 3; ++ch) {
                    double vv = C[i * 3 + ch] * p[ch] + p[3 + ch];
                    if (vv < 0.25) vv = 0.25;
                    v[i * 3 + ch] = vv;
                    double am = std::sqrt(vv);
                    amp[i * 3 + ch] = am;
                    pr += U[i * 3 + ch] * am;
                    uu_v += U[i * 3 + ch] * U[i * 3 + ch] * vv;
                }
                pred[i] = pr;
                res[i] = DY[i] - pr;
                double uu_sqrt = std::sqrt(std::max(uu_v, 1.0));
                sc[i] = std::max(uu_sqrt * 2.0, 4.0);
                wt[i] = std::min(1.0, sc[i] / std::max(std::fabs(res[i]), 1e-8)) / (sc[i] * sc[i]);
            }
            double H[6][6] = {{0}}, g[6] = {0};
            for (size_t i = 0; i < m; ++i) {
                double jv[6];
                for (int ch = 0; ch < 3; ++ch) {
                    double sj = U[i * 3 + ch] * (0.5 / amp[i * 3 + ch]);
                    jv[ch] = sj * C[i * 3 + ch];
                    jv[3 + ch] = sj;
                }
                double wj[6];
                for (int a = 0; a < 6; ++a) wj[a] = wt[i] * jv[a];
                for (int a = 0; a < 6; ++a) {
                    g[a] += jv[a] * (wt[i] * res[i]);
                    for (int b = a; b < 6; ++b) H[a][b] += jv[a] * wj[b];
                }
            }
            for (int a = 0; a < 6; ++a) {
                for (int b = 0; b < a; ++b) H[a][b] = H[b][a];
                H[a][a] += 1e-5;
            }
            double step_arr[6];
            if (!solve_linear_6(H, g, step_arr)) break;
            std::vector<double> step(step_arr, step_arr + 6);
            double base_o = obj(p);
            bool improved = false;
            static const double facs[5] = {1.0, 0.5, 0.25, 0.125, 0.0625};
            static const double lo_b[6] = {0, 0, 0, 0.25, 0.25, 0.25};
            static const double hi_b[6] = {2000, 2000, 2000, 4000, 4000, 4000};
            for (double fac : facs) {
                std::vector<double> q(6);
                for (int k = 0; k < 6; ++k) q[k] = std::min(std::max(p[k] + fac * step[k], lo_b[k]), hi_b[k]);
                if (obj(q) < base_o - 1e-9) { p = q; improved = true; break; }
            }
            if (!improved) break;
        }
        return p;
    };

    std::vector<size_t> m0_idx, all_idx;
    for (size_t i = 0; i < n; ++i) {
        if (!wit.fold[i]) m0_idx.push_back(i);
        all_idx.push_back(i);
    }
    double uu_d = 0.0, uu_dy = 0.0;
    std::vector<double> rgb_mean_m0;
    rgb_mean_m0.reserve(m0_idx.size());
    for (size_t i : m0_idx) {
        double us = static_cast<double>(addf(addf(wit.field[i * 3], wit.field[i * 3 + 1]), wit.field[i * 3 + 2]));
        double dyv = static_cast<double>(wit.obs[i]);
        uu_d += us * us;
        uu_dy += us * dyv;
        rgb_mean_m0.push_back(static_cast<double>(divf(addf(addf(wit.rgb[i * 3], wit.rgb[i * 3 + 1]), wit.rgb[i * 3 + 2]), 3.0f)));
    }
    double a0 = std::max(uu_dy / std::max(uu_d, 1.0), 1.0);
    double lum0 = median_d(rgb_mean_m0) / 256.0;
    double init_s = std::min(a0 * a0 / std::max(2.0 * lum0, 1.0), 300.0);
    double init_r = std::max(a0 * a0 * 0.5, 1.0);
    std::array<double, 6> init_arr{init_s, init_s, init_s, init_r, init_r, init_r};
    std::vector<double> p_f0 = run_lm(m0_idx, init_arr);

    // Validate p_f0 on held-out fold 1
    size_t m1_cnt = n - m0_idx.size();
    double u1u1 = 0.0;
    std::vector<double> u1(m1_cnt), d1(m1_cnt), r1(m1_cnt);
    size_t k = 0;
    for (size_t i = 0; i < n; ++i) if (wit.fold[i]) {
        double pr = 0.0;
        for (int ch = 0; ch < 3; ++ch) {
            double v = static_cast<double>(wit.rgb[i * 3 + ch]) / 256.0 * p_f0[ch] + p_f0[3 + ch];
            if (v < 0.25) v = 0.25;
            pr += static_cast<double>(wit.field[i * 3 + ch]) * std::sqrt(v);
        }
        u1[k] = pr;
        d1[k] = static_cast<double>(wit.obs[i]);
        r1[k] = d1[k] - pr;
        u1u1 += pr * pr;
        ++k;
    }
    if (u1u1 < 1.0) return false;
    double sc1 = std::sqrt(u1u1 / static_cast<double>(m1_cnt));
    double u1rc = 0.0, u1rc2 = 0.0, md = 0.0, mr = 0.0;
    for (size_t i = 0; i < m1_cnt; ++i) {
        double rc = std::min(std::max(r1[i], -2.0 * sc1), 2.0 * sc1);
        u1rc += u1[i] * rc;
        u1rc2 += (u1[i] * rc) * (u1[i] * rc);
        md += std::min(std::fabs(d1[i]), 2.0 * sc1);
        mr += std::min(std::fabs(r1[i]), 2.0 * sc1);
    }
    double gain1 = 1.0 + u1rc / u1u1;
    double se1 = std::sqrt(u1rc2) / u1u1;
    double red1 = (md / m1_cnt - mr / m1_cnt) / sc1;
    if (std::fabs(gain1 - 1.0) > 0.12 || se1 > 0.05 || red1 <= 0.015 || (gain1 / std::max(se1, 1e-6)) < 12.0)
        return false;

    std::array<double, 6> pf0_arr{p_f0[0], p_f0[1], p_f0[2], p_f0[3], p_f0[4], p_f0[5]};
    std::vector<double> p_all = run_lm(all_idx, pf0_arr);
    for (int i = 0; i < 6; ++i) out_p6_f32[i] = static_cast<float>(p_all[i]);
    return true;
}

bool profile_for_frame_4gen_cpp(const uint16_t* orig, int w, int h, float shift_f32,
                                const std::vector<std::string>& choices, const char cfa[4],
                                FMode sin_mode, bool is_x7u, float out_p6_f32[6], std::string* tag_out) {
    WitnessSet wit;
    int stride = is_x7u ? ((w == 8192) ? 8358 : (w == 6144 ? 8378 : 4180)) : w;
    bool has_wit = witnesses_cfa_cpp(orig, w, h, shift_f32, cfa, sin_mode, stride, 0, &wit);
    if (!choices.empty()) {
        std::string chosen, summary;
        if (match_rows_4gen_cpp(wit, has_wit, choices, &chosen, &summary)) {
            const double* pd = profile_table_row(chosen);
            for (int i = 0; i < 6; ++i) out_p6_f32[i] = static_cast<float>(pd[i]);
            if (tag_out) *tag_out = chosen;
            return true;
        }
    }
    if (fit_frame_profile_cpp(wit, has_wit, out_p6_f32)) {
        if (tag_out) *tag_out = "frame_rgb";
        return true;
    }
    return false;
}

// Templated camera_rgb_cfa identical to the uint16 version (Pass 1 uint16, Pass 2 float32 current).
template <typename T>
void camera_rgb_cfa_gen_t(const T* clean, int full_h, int full_w, int y0, int y1, const char cfa[4],
                          std::vector<float>* out_rgb, std::vector<float>* out_g) {
    (void)full_h;
    int wh = y1 - y0;
    out_rgb->assign(size_t(wh) * full_w * 3, 0.0f);
    out_g->assign(size_t(wh) * full_w, 0.0f);
    float* G = out_g->data();

    auto P = [&](int yl, int xx) -> float {
        int ry = refl_index(yl, wh);
        int rx = refl_index(xx, full_w);
        return static_cast<float>(clean[(size_t(ry) + y0) * full_w + rx]);
    };
    auto is_rb_local = [&](int yl, int xx) -> bool {
        int idx = (yl & 1) * 2 + (xx & 1);
        return cfa[idx] != 'G';
    };

    for (int yy = 0; yy < wh; ++yy) {
        for (int xx = 0; xx < full_w; ++xx) {
            float c = P(yy, xx);
            float l1 = P(yy, xx - 1), r1 = P(yy, xx + 1);
            float u1 = P(yy - 1, xx), d1 = P(yy + 1, xx);
            float l2 = P(yy, xx - 2), r2 = P(yy, xx + 2);
            float u2 = P(yy - 2, xx), d2 = P(yy + 2, xx);

            float gval = c;
            if (is_rb_local(yy, xx)) {
                float gh = mulf(addf(l1, r1), 0.5f);
                float gv = mulf(addf(u1, d1), 0.5f);
                float dh = addf(std::fabs(subf(l1, r1)), std::fabs(subf(subf(mulf(2.0f, c), l2), r2)));
                float dv = addf(std::fabs(subf(u1, d1)), std::fabs(subf(subf(mulf(2.0f, c), u2), d2)));
                float wh_v = divf(1.0f, addf(mulf(dh, dh), 16.0f));
                float wv_v = divf(1.0f, addf(mulf(dv, dv), 16.0f));
                gval = divf(addf(mulf(wh_v, gh), mulf(wv_v, gv)), addf(wh_v, wv_v));
            }
            G[size_t(yy) * full_w + xx] = gval;
        }
    }

    auto Gp = [&](int yy, int xx) -> float {
        int ry = refl_index(yy, wh);
        int rx = refl_index(xx, full_w);
        return G[size_t(ry) * full_w + rx];
    };

    int r_idx = (cfa[0] == 'R') ? 0 : (cfa[1] == 'R' ? 1 : (cfa[2] == 'R' ? 2 : 3));
    int b_idx = (cfa[0] == 'B') ? 0 : (cfa[1] == 'B' ? 1 : (cfa[2] == 'B' ? 2 : 3));

    for (int yy = 0; yy < wh; ++yy) {
        for (int xx = 0; xx < full_w; ++xx) {
            int gidx = (yy & 1) * 2 + (xx & 1);
            size_t o = (size_t(yy) * full_w + xx) * 3;
            float Gc = G[size_t(yy) * full_w + xx];
            if (gidx == r_idx || gidx == b_idx) {
                float gtl = Gp(yy - 1, xx - 1), gtr = Gp(yy - 1, xx + 1);
                float gbl = Gp(yy + 1, xx - 1), gbr = Gp(yy + 1, xx + 1);
                float dgtl = subf(gtl, Gc), dgtr = subf(gtr, Gc), dgbl = subf(gbl, Gc), dgbr = subf(gbr, Gc);
                float wtl = divf(1.0f, addf(mulf(dgtl, dgtl), 16.0f));
                float wtr = divf(1.0f, addf(mulf(dgtr, dgtr), 16.0f));
                float wbl = divf(1.0f, addf(mulf(dgbl, dgbl), 16.0f));
                float wbr = divf(1.0f, addf(mulf(dgbr, dgbr), 16.0f));
                float diag_num = addf(addf(addf(mulf(wtl, P(yy - 1, xx - 1)), mulf(wtr, P(yy - 1, xx + 1))),
                                           mulf(wbl, P(yy + 1, xx - 1))),
                                      mulf(wbr, P(yy + 1, xx + 1)));
                float diag_den = addf(addf(addf(wtl, wtr), wbl), wbr);
                float diag_interp = divf(diag_num, diag_den);
                if (gidx == r_idx) {
                    (*out_rgb)[o + 0] = P(yy, xx);
                    (*out_rgb)[o + 2] = diag_interp;
                } else {
                    (*out_rgb)[o + 2] = P(yy, xx);
                    (*out_rgb)[o + 0] = diag_interp;
                }
                (*out_rgb)[o + 1] = Gc;
            } else {
                float gl = Gp(yy, xx - 1), gr = Gp(yy, xx + 1), gu = Gp(yy - 1, xx), gd = Gp(yy + 1, xx);
                float dl = subf(gl, Gc), dr = subf(gr, Gc), du = subf(gu, Gc), dd = subf(gd, Gc);
                float wl = divf(1.0f, addf(mulf(dl, dl), 16.0f));
                float wr = divf(1.0f, addf(mulf(dr, dr), 16.0f));
                float wu = divf(1.0f, addf(mulf(du, du), 16.0f));
                float wd = divf(1.0f, addf(mulf(dd, dd), 16.0f));
                float h_interp = divf(addf(mulf(wl, P(yy, xx - 1)), mulf(wr, P(yy, xx + 1))), addf(wl, wr));
                float v_interp = divf(addf(mulf(wu, P(yy - 1, xx)), mulf(wd, P(yy + 1, xx))), addf(wu, wd));
                (*out_rgb)[o + 1] = Gc;
                int ry = r_idx / 2;
                if (gidx / 2 == ry) {
                    (*out_rgb)[o + 0] = h_interp;
                    (*out_rgb)[o + 2] = v_interp;
                } else {
                    (*out_rgb)[o + 2] = h_interp;
                    (*out_rgb)[o + 0] = v_interp;
                }
            }
            for (int c = 0; c < 3; ++c) {
                float v = (*out_rgb)[o + c];
                (*out_rgb)[o + c] = clipf(v, 0.0f, 65535.0f);
            }
        }
    }
}

double solve_own_quad_scalar(double y, double g, double a, double b, double prior) {
    if (a < 0.0 || b < 0.0) return std::min(std::max(y, 0.0), 65535.0);
    if (a == 0.0) return std::min(std::max(y - g * std::sqrt(b), 0.0), 65535.0);
    double ag = a * g;
    double disc = ag * ag + 4.0 * (a * y + b);
    double sd = std::sqrt(std::max(disc, 0.0));
    double tp = 0.5 * (-ag + sd);
    double tm = 0.5 * (-ag - sd);
    double xp = y - g * tp, xm = y - g * tm;
    double sb = std::sqrt(b);
    bool vp = (disc >= 0.0) && (tp >= sb) && (xp >= 0.0) && (xp <= 65535.0);
    bool vm = (disc >= 0.0) && (tm >= sb) && (xm >= 0.0) && (xm <= 65535.0);
    bool choose_m = vm && (!vp || (std::fabs(xm - prior) < std::fabs(xp - prior)));
    double turn_arg = (g < 0.0) ? (a * g * g / 4.0 - b / a) : 0.0;
    double turn = std::min(std::max(turn_arg, 0.0), 65535.0);
    double r0 = std::fabs(g * sb - y);
    double r1 = std::fabs(65535.0 + g * std::sqrt(a * 65535.0 + b) - y);
    double rt = std::fabs(turn + g * std::sqrt(a * turn + b) - y);
    double fallback = (r0 <= r1) ? 0.0 : 65535.0;
    if (rt < std::min(r0, r1)) fallback = turn;
    return choose_m ? xm : (vp ? xp : fallback);
}

void zero_integer_interval_scalar(double y, double g, double a, double b, uint16_t* out_lo, uint16_t* out_hi) {
    auto value = [&](double x) -> double { return x + g * std::sqrt(a * x + b); };
    double turn = 0.0;
    if (a > 0.0) {
        double t = (g < 0.0) ? (a * g * g / 4.0 - b / a) : 0.0;
        turn = std::min(std::max(t, 0.0), 65535.0);
    }
    int m0 = static_cast<int>(std::floor(turn)), m1 = static_cast<int>(std::ceil(turn));
    int mid = (value(m0) <= value(m1)) ? m0 : m1;
    bool ok = value(mid) < y;
    int l = -1, r = mid;
    for (int it = 0; it < 16; ++it) {
        int m = static_cast<int>(std::floor(static_cast<double>(l + r) / 2.0));
        bool good = (m >= 0) && (value(std::max(m, 0)) < y);
        if (good) r = m; else l = m;
    }
    int lower = r;
    l = mid; r = 65536;
    for (int it = 0; it < 16; ++it) {
        int m = static_cast<int>(std::floor(static_cast<double>(l + r) / 2.0));
        bool good = value(m) < y;
        if (good) l = m; else r = m;
    }
    *out_lo = static_cast<uint16_t>(ok ? lower : 1);
    *out_hi = static_cast<uint16_t>(ok ? l : 0);
}

double erfcx_pos_scalar(double x) {
    if (x <= 4.0) {
        const double p[5] = {3.16112374387056560e00, 1.13864154151050156e02, 3.77485237685302021e02,
                             3.20937758913846947e03, 1.85777706184603153e-01};
        const double q[4] = {2.36012909523441209e01, 2.44024637934444173e02, 1.28261652607737228e03,
                             2.84423683343917062e03};
        if (x < 0.46875) {
            double u = x, u2 = u * u;
            double num = (((p[4] * u2 + p[0]) * u2 + p[1]) * u2 + p[2]) * u2 + p[3];
            double den = (((u2 + q[0]) * u2 + q[1]) * u2 + q[2]) * u2 + q[3];
            return std::exp(u2) * (1.0 - u * num / den);
        }
        const double c[9] = {5.64188496988670089e-01, 8.88314979438837594e00, 6.61191906371416295e01,
                             2.98635138197400131e02, 8.81952221241769090e02, 1.71204761263407058e03,
                             2.05107837782607147e03, 1.23033935479799725e03, 2.15311535474403846e-08};
        const double d[8] = {1.57449261107098347e01, 1.17693950891312499e02, 5.37181101862009858e02,
                             1.62138957456669019e03, 3.29079923573345963e03, 4.36261909014324716e03,
                             3.43936767414372164e03, 1.23033935480374942e03};
        double u = x;
        double num = (((((((c[8] * u + c[0]) * u + c[1]) * u + c[2]) * u + c[3]) * u + c[4]) * u + c[5]) * u + c[6]) * u + c[7];
        double den = (((((((u + d[0]) * u + d[1]) * u + d[2]) * u + d[3]) * u + d[4]) * u + d[5]) * u + d[6]) * u + d[7];
        return num / den;
    }
    double u = x;
    double inv_u = 1.0 / u;
    double inv_u2 = inv_u * inv_u;
    const double pp[6] = {3.05326634961232344e-01, 3.60344899949804439e-01, 1.25781726111229246e-01,
                          1.60837851487422766e-02, 6.58749161529837803e-04, 1.63153871373020978e-02};
    const double qq[5] = {2.56852019228982242e00, 1.87295284992346047e00, 5.27905102951428412e-01,
                          6.05183413124413191e-02, 2.33520497626869185e-03};
    double num = ((((pp[5] * inv_u2 + pp[0]) * inv_u2 + pp[1]) * inv_u2 + pp[2]) * inv_u2 + pp[3]) * inv_u2 + pp[4];
    double den = ((((inv_u2 + qq[0]) * inv_u2 + qq[1]) * inv_u2 + qq[2]) * inv_u2 + qq[3]) * inv_u2 + qq[4];
    return inv_u * (0.56418958354775628695 - inv_u2 * num / den);
}

double trunc_normal_mean_scalar(double mu, double sigma, double hi_in) {
    double s = std::max(sigma, 0.75);
    double hi = std::max(hi_in, 0.0);
    double a = -mu / s;
    double b = (hi - mu) / s;
    const double inv_s2 = 0.7071067811865475244;
    const double sp2 = 1.2533141373155002512;
    double ez = 0.0;
    bool tiny = (b - a) <= 1e-7;
    if (tiny) {
        ez = 0.5 * (a + b);
    } else if (a >= 0.0) {
        double ar = a, br = b;
        double d = 0.5 * (br - ar) * (br + ar);
        double e = std::exp(-d);
        double denom = erfcx_pos_scalar(ar * inv_s2) * sp2 - e * erfcx_pos_scalar(br * inv_s2) * sp2;
        ez = (denom > 1e-300) ? (-std::expm1(-d) / denom) : (0.5 * (ar + br));
    } else if (b <= 0.0) {
        double ar = -b, br = -a;
        double d = 0.5 * (br - ar) * (br + ar);
        double e = std::exp(-d);
        double denom = erfcx_pos_scalar(ar * inv_s2) * sp2 - e * erfcx_pos_scalar(br * inv_s2) * sp2;
        ez = -((denom > 1e-300) ? (-std::expm1(-d) / denom) : (0.5 * (ar + br)));
    } else {
        double am = a, bm = b;
        double pa = std::exp(-0.5 * am * am) * 0.39894228040143267794;
        double pb = std::exp(-0.5 * bm * bm) * 0.39894228040143267794;
        double Z = 1.0 - 0.5 * (std::exp(-0.5 * bm * bm) * erfcx_pos_scalar(bm * inv_s2) +
                               std::exp(-0.5 * am * am) * erfcx_pos_scalar((-am) * inv_s2));
        ez = (Z > 1e-12) ? ((pa - pb) / Z) : (0.5 * (am + bm));
    }
    return std::min(std::max(mu + s * ez, 0.0), hi);
}

void restore_floor_cfa_cpp(const uint16_t* raw, std::vector<uint16_t>* clean_vec, int w, int h, const char cfa[4],
                           const std::vector<uint16_t>* lo_int, const std::vector<uint16_t>* hi_int,
                           uint64_t* total_touched_out) {
    const bool has_intervals = (lo_int != nullptr && hi_int != nullptr);
    std::vector<uint16_t>& clean = *clean_vec;
    uint64_t total[4] = {0, 0, 0, 0};
    if (std::min(h, w) < 12) return;
    bool any_zero = false;
    for (size_t i = 0, n = static_cast<size_t>(h) * w; i < n; i += 1) { if (raw[i] == 0) { any_zero = true; break; } }
    if (!any_zero) return;

    static const int offsets[24][2] = {
        {-4,-4},{-4,-2},{-4,0},{-4,2},{-4,4},
        {-2,-4},{-2,-2},{-2,0},{-2,2},{-2,4},
        {0,-4},{0,-2},{0,2},{0,4},
        {2,-4},{2,-2},{2,0},{2,2},{2,4},
        {4,-4},{4,-2},{4,0},{4,2},{4,4}
    };
    // Verify offsets order matches Python (2*i, 2*j) for i in -2..2, j in -2..2, (i or j) -> yes 25-1=24 entries.
    auto off_index = [](int dy, int dx) -> int {
        for (int k = 0; k < 24; ++k) if (offsets[k][0] == dy && offsets[k][1] == dx) return k;
        return -1;
    };

    int g_sites[2][2] = {{0, 0}, {0, 1}}, gn = 0;
    for (int idx = 0; idx < 4; ++idx) if (cfa[idx] == 'G' && gn < 2) { g_sites[gn][0] = idx / 2; g_sites[gn][1] = idx % 2; ++gn; }
    std::vector<float> green(static_cast<size_t>(h) * w, 0.0f);
    std::vector<uint8_t> valid(static_cast<size_t>(h) * w, 0);
    for (int gi = 0; gi < 2; ++gi) {
        int i = g_sites[gi][0], j = g_sites[gi][1];
        for (int y = i; y < h; y += 2)
            for (int x = j; x < w; x += 2) {
                bool ok = raw[static_cast<size_t>(y) * w + x] > 0;
                valid[static_cast<size_t>(y) * w + x] = ok ? 1 : 0;
                green[static_cast<size_t>(y) * w + x] = ok ? static_cast<float>(clean[static_cast<size_t>(y) * w + x]) : 0.0f;
            }
    }

    int hh = h / 2, hw = w / 2;
    std::vector<double> selected(24);
    std::vector<double> vals_col(24);
    for (int i = 0; i < 2; ++i) {
        for (int j = 0; j < 2; ++j) {
            int sidx = 2 * i + j;
            bool any_src_zero = false;
            for (int y = i; y < h && !any_src_zero; y += 2)
                for (int x = j; x < w; x += 2) if (raw[static_cast<size_t>(y) * w + x] == 0) { any_src_zero = true; break; }
            if (!any_src_zero) continue;
            bool is_g = (cfa[2 * i + j] == 'G');
            const int nb_g[4][2] = {{-1, -1}, {1, 1}, {-1, 1}, {1, -1}};
            const int nb_rb[4][2] = {{-1, 0}, {1, 0}, {0, -1}, {0, 1}};
            const int (*nbrs)[2] = is_g ? nb_g : nb_rb;

            std::vector<float> guide(static_cast<size_t>(hh) * hw, 0.0f);
            std::vector<uint8_t> count(static_cast<size_t>(hh) * hw, 0);
            for (int k = 0; k < 4; ++k) {
                int dy = nbrs[k][0], dx = nbrs[k][1];
                for (int ry = 1; ry < hh - 1; ++ry) {
                    int gy = 2 * ry + i + dy;
                    for (int rx = 1; rx < hw - 1; ++rx) {
                        int gx = 2 * rx + j + dx;
                        size_t gi = static_cast<size_t>(ry) * hw + rx;
                        size_t ki = static_cast<size_t>(gy) * w + gx;
                        guide[gi] = addf(guide[gi], green[ki]);
                        count[gi] = static_cast<uint8_t>(count[gi] + valid[ki]);
                    }
                }
            }
            for (size_t gi = 0; gi < guide.size(); ++gi) {
                uint8_t c = count[gi];
                guide[gi] = divf(guide[gi], static_cast<float>(c >= 1 ? c : 1));
            }

            for (int y0 = 3; y0 < hh - 3; y0 += 96) {
                int y1 = std::min(y0 + 96, hh - 3);
                for (int cy = y0; cy < y1; ++cy) {
                    for (int cx = 3; cx < hw - 3; ++cx) {
                        size_t half_idx = static_cast<size_t>(cy) * hw + cx;
                        size_t full_idx = static_cast<size_t>(2 * cy + i) * w + (2 * cx + j);
                        if (raw[full_idx] != 0) continue;
                        if (has_intervals) { if (!((*lo_int)[full_idx] < (*hi_int)[full_idx])) continue; }
                        else { if (!(clean[full_idx] > 0)) continue; }

                        float target = guide[half_idx];
                        float values[24], scaled[24];
                        bool similar[24];
                        int finite_cnt = 0;
                        for (int oi = 0; oi < 24; ++oi) {
                            int dy = offsets[oi][0], dx = offsets[oi][1];
                            int ky = cy + dy / 2, kx = cx + dx / 2;
                            size_t gi = static_cast<size_t>(ky) * hw + kx;
                            float gk = guide[gi];
                            float gap = subf(gk, target);
                            bool ok = raw[static_cast<size_t>(2 * cy + i + dy) * w + (2 * cx + j + dx)] > 0;
                            float val = ok ? static_cast<float>(clean[static_cast<size_t>(2 * cy + i + dy) * w + (2 * cx + j + dx)])
                                           : std::numeric_limits<float>::quiet_NaN();
                            values[oi] = val;
                            similar[oi] = ok && (count[gi] >= 2) && (static_cast<double>(std::fabs(gap)) <= 4.0 + 0.08 * static_cast<double>(target));
                            if (!is_g) {
                                float ratio = std::min(std::max(divf(addf(target, 4.0f), addf(gk, 4.0f)), 0.5f), 2.0f);
                                bool good_r = ok && (count[gi] >= 2) && (static_cast<double>(std::fabs(gap)) <= 12.0 + 0.25 * static_cast<double>(target));
                                scaled[oi] = good_r ? mulf(val, ratio) : std::numeric_limits<float>::quiet_NaN();
                            } else {
                                scaled[oi] = val;
                            }
                            if (std::isfinite(val)) ++finite_cnt;
                        }
                        if (finite_cnt < 6) continue;

                        bool has_guide = count[half_idx] >= 2;
                        int sim_cnt = 0, fin_scaled_cnt = 0;
                        for (int oi = 0; oi < 24; ++oi) { if (similar[oi]) ++sim_cnt; if (std::isfinite(scaled[oi])) ++fin_scaled_cnt; }
                        bool use_sim = has_guide && (sim_cnt >= 4);
                        int sel_n = 0;
                        for (int oi = 0; oi < 24; ++oi) {
                            double v = std::numeric_limits<double>::quiet_NaN();
                            if (!is_g) {
                                bool use_r = has_guide && (fin_scaled_cnt >= 4);
                                float raw_sel = use_sim ? (similar[oi] ? scaled[oi] : std::numeric_limits<float>::quiet_NaN())
                                                       : (use_r ? scaled[oi] : values[oi]);
                                v = static_cast<double>(raw_sel);
                            } else {
                                float raw_sel = (!use_sim || similar[oi]) ? values[oi] : std::numeric_limits<float>::quiet_NaN();
                                v = static_cast<double>(raw_sel);
                            }
                            selected[sel_n++] = v;
                        }
                        double med = nanmedian_d(std::vector<double>(selected.begin(), selected.begin() + sel_n));
                        std::vector<double> absdev(sel_n);
                        for (int k = 0; k < sel_n; ++k) absdev[k] = std::fabs(selected[k] - med);
                        double mad = 1.4826 * nanmedian_d(absdev);
                        if (std::isnan(med) || std::isnan(mad)) continue;

                        double lower_d = 0.0, bound_d = 0.0, hi_arg = 0.0;
                        float lower_f = 0.0f, bound_f = static_cast<float>(clean[full_idx]);
                        if (has_intervals) { lower_f = static_cast<float>((*lo_int)[full_idx]); bound_f = static_cast<float>((*hi_int)[full_idx]); }
                        lower_d = static_cast<double>(lower_f);
                        bound_d = static_cast<double>(bound_f);
                        hi_arg = static_cast<double>(bound_f - lower_f);

                        double dir_hi = med;
                        bool is_thin = false;
                        const int dirs[4][2] = {{2, 0}, {0, 2}, {2, 2}, {2, -2}};
                        for (int d = 0; d < 4; ++d) {
                            int dy = dirs[d][0], dx = dirs[d][1];
                            int i1 = off_index(dy, dx), i2 = off_index(-dy, -dx);
                            int i3 = off_index(2 * dy, 2 * dx), i4 = off_index(-2 * dy, -2 * dx);
                            double left = static_cast<double>(values[i1]), right = static_cast<double>(values[i2]);
                            if (!std::isfinite(left)) left = static_cast<double>(values[i3]);
                            if (!std::isfinite(right)) right = static_cast<double>(values[i4]);
                            double ori = 0.5 * (left + right);
                            bool sup = std::isfinite(ori) && (std::fabs(left - right) <= 3.0) && (ori <= bound_d + 1.0) &&
                                       (ori > med + std::max(3.0, 2.5 * mad));
                            if (sup) { is_thin = true; if (ori > dir_hi) dir_hi = ori; }
                        }
                        double mu_eff = is_thin ? dir_hi : med;
                        double est = lower_d + trunc_normal_mean_scalar(mu_eff - lower_d, std::max(mad, 1.0), hi_arg);
                        double cap = std::min(std::max(std::nearbyint(est), lower_d), bound_d);
                        bool take = false;
                        if (has_intervals) take = (med <= 128.0 && mad <= 8.0 && static_cast<double>(static_cast<float>(clean[full_idx])) != cap);
                        else take = (med <= 128.0 && mad <= 8.0 && bound_d > cap);
                        if (take) {
                            clean[full_idx] = static_cast<uint16_t>(cap);
                            total[sidx] += 1;
                        }
                    }
                }
            }
        }
    }
    uint64_t s = 0;
    for (int k = 0; k < 4; ++k) s += total[k];
    if (total_touched_out) *total_touched_out = s;
}

// ---------------- IEEE-754 binary16 (FP16) helpers & shadowFloat refinement ----------------

inline uint16_t f32_to_fp16(float value) {
    uint32_t f = u32f(value);
    uint32_t sign = (f >> 16) & 0x8000u;
    uint32_t exp = (f >> 23) & 0xFFu;
    uint32_t mant = f & 0x7FFFFFu;
    if (exp == 0xFFu) {
        if (mant == 0) return static_cast<uint16_t>(sign | 0x7C00u); // Inf
        uint16_t qmant = static_cast<uint16_t>(mant >> 13);
        return static_cast<uint16_t>(sign | 0x7C00u | (qmant ? qmant : 1u));
    }
    int32_t unbiased = static_cast<int32_t>(exp) - 127;
    if (unbiased > 15) return static_cast<uint16_t>(sign | 0x7C00u); // overflow -> Inf
    if (unbiased < -24) return static_cast<uint16_t>(sign); // underflow -> +-0
    if (unbiased < -14) {
        // Subnormal binary16: shift implicit leading 1 + mantissa right by (-14 - unbiased) + 13
        uint32_t full = 0x800000u | mant;
        int shift = (-14 - unbiased) + 13; // 14..23
        uint32_t half_bit = 1u << (shift - 1);
        uint32_t low_mask = (1u << shift) - 1u;
        uint32_t rem = full & low_mask;
        uint32_t hmant = full >> shift;
        if (rem > half_bit || (rem == half_bit && (hmant & 1u))) ++hmant;
        return static_cast<uint16_t>(sign | hmant);
    }
    uint32_t hexp = static_cast<uint32_t>(unbiased + 15);
    uint32_t hmant = mant >> 13;
    uint32_t rem = mant & 0x1FFFu;
    if (rem > 0x1000u || (rem == 0x1000u && (hmant & 1u))) {
        ++hmant;
        if (hmant == 0x400u) {
            hmant = 0;
            ++hexp;
            if (hexp >= 31u) return static_cast<uint16_t>(sign | 0x7C00u);
        }
    }
    return static_cast<uint16_t>(sign | (hexp << 10) | hmant);
}

inline float fp16_to_f32(uint16_t h) {
    uint32_t sign = (static_cast<uint32_t>(h & 0x8000u)) << 16;
    uint32_t exp = (h >> 10) & 0x1Fu;
    uint32_t mant = h & 0x3FFu;
    if (exp == 0) {
        if (mant == 0) return f32u(sign);
        // Normalize subnormal
        exp = 1;
        while ((mant & 0x400u) == 0) { mant <<= 1; --exp; }
        mant &= 0x3FFu;
        uint32_t fexp = (exp + (127 - 15)) << 23;
        return f32u(sign | fexp | (mant << 13));
    }
    if (exp == 31u) {
        return f32u(sign | 0x7F800000u | (mant << 13));
    }
    uint32_t fexp = (exp + (127 - 15)) << 23;
    return f32u(sign | fexp | (mant << 13));
}

struct Fp16BucketLut {
    int32_t lo[65536];
    int32_t hi[65536];
    uint8_t count[65536];
    uint8_t bits[65536];       // exact log2(count) if count is power of 2 and >1, else 0
    uint16_t u16_to_fp16[65536]; // direct uint16 -> normalized [0,1] binary16 LUT
    int32_t fp16_to_u16[65536];  // round(fp16_to_f32(h) * 65535.0f) if finite in [-0.5, 65535.5], else -1
};

const Fp16BucketLut& get_fp16_bucket_lut() {
    static const Fp16BucketLut lut = []() {
        Fp16BucketLut t;
        for (int i = 0; i < 65536; ++i) {
            t.lo[i] = -1; t.hi[i] = -1; t.count[i] = 0; t.bits[i] = 0;
            float v = fp16_to_f32(static_cast<uint16_t>(i)) * 65535.0f;
            if (std::isfinite(v) && v >= -0.5f && v <= 65535.5f) {
                t.fp16_to_u16[i] = static_cast<int32_t>(std::min(std::max(std::nearbyint(v), 0.0f), 65535.0f));
            } else {
                t.fp16_to_u16[i] = -1;
            }
        }
        for (uint32_t u = 0; u <= 65535u; ++u) {
            uint16_t h = f32_to_fp16(static_cast<float>(u) / 65535.0f);
            t.u16_to_fp16[u] = h;
            if (t.lo[h] < 0) t.lo[h] = static_cast<int32_t>(u);
            t.hi[h] = static_cast<int32_t>(u);
        }
        for (int i = 0; i < 65536; ++i) {
            if (t.lo[i] >= 0) {
                uint32_t k = static_cast<uint32_t>(t.hi[i] - t.lo[i] + 1);
                t.count[i] = static_cast<uint8_t>(std::min<uint32_t>(k, 255u));
                if (k > 1 && (k & (k - 1)) == 0) {
                    uint8_t b = 0;
                    while ((1u << b) < k) ++b;
                    t.bits[i] = b;
                }
            }
        }
        return t;
    }();
    return lut;
}

inline float smoothstep_f32(float x) {
    float a = std::min(std::max(x, 0.0f), 1.0f);
    return a * a * (3.0f - 2.0f * a);
}

inline int reflect101_idx(int i, int n) {
    if (n <= 1) return 0;
    while (i < 0 || i >= n) {
        if (i < 0) i = -i;
        if (i >= n) i = 2 * n - 2 - i;
    }
    return i;
}

void build_gauss_kernel_1d(float sigma, std::vector<float>* k_out) {
    int radius = std::max(1, static_cast<int>(std::ceil(static_cast<double>(sigma) * 3.0)));
    k_out->resize(static_cast<size_t>(2 * radius + 1));
    double inv2s2 = 1.0 / (2.0 * static_cast<double>(sigma) * static_cast<double>(sigma));
    double sum = 0.0;
    for (int d = -radius; d <= radius; ++d) {
        double v = std::exp(-static_cast<double>(d * d) * inv2s2);
        (*k_out)[static_cast<size_t>(d + radius)] = static_cast<float>(v);
        sum += v;
    }
    float inv_sum = static_cast<float>(1.0 / sum);
    for (float& v : *k_out) v *= inv_sum;
}

void gauss_blur_2d_sep(const float* src, float* dst, float* tmp, int h, int w, float sigma) {
    std::vector<float> kern;
    build_gauss_kernel_1d(sigma, &kern);
    int rad = static_cast<int>(kern.size()) / 2;
    // Horizontal pass: src -> tmp
    for (int y = 0; y < h; ++y) {
        const float* srow = src + static_cast<size_t>(y) * w;
        float* trow = tmp + static_cast<size_t>(y) * w;
        for (int x = 0; x < w; ++x) {
            float acc = 0.0f;
            if (x >= rad && x + rad < w) {
                for (int d = -rad; d <= rad; ++d) acc += srow[x + d] * kern[static_cast<size_t>(d + rad)];
            } else {
                for (int d = -rad; d <= rad; ++d) acc += srow[reflect101_idx(x + d, w)] * kern[static_cast<size_t>(d + rad)];
            }
            trow[x] = acc;
        }
    }
    // Vertical pass: tmp -> dst
    for (int y = 0; y < h; ++y) {
        float* drow = dst + static_cast<size_t>(y) * w;
        std::memset(drow, 0, static_cast<size_t>(w) * sizeof(float));
        for (int d = -rad; d <= rad; ++d) {
            float kv = kern[static_cast<size_t>(d + rad)];
            const float* trow = tmp + static_cast<size_t>(reflect101_idx(y + d, h)) * w;
            for (int x = 0; x < w; ++x) drow[x] += trow[x] * kv;
        }
    }
}

void morph5x5_spread(const float* src, float* spread_out, float* tmp_max, float* tmp_min, int h, int w) {
    // Horizontal 5-tap max & min (clamp border, matching cv2.dilate/erode BORDER_CONSTANT/REPLICATE)
    for (int y = 0; y < h; ++y) {
        const float* s = src + static_cast<size_t>(y) * w;
        float* tmax = tmp_max + static_cast<size_t>(y) * w;
        float* tmin = tmp_min + static_cast<size_t>(y) * w;
        for (int x = 0; x < w; ++x) {
            float mx = s[x], mn = s[x];
            for (int d = -2; d <= 2; ++d) {
                int xx = std::min(std::max(x + d, 0), w - 1);
                float v = s[xx];
                if (v > mx) mx = v;
                if (v < mn) mn = v;
            }
            tmax[x] = mx;
            tmin[x] = mn;
        }
    }
    // Vertical 5-tap max & min -> spread = dilate - erode
    for (int y = 0; y < h; ++y) {
        float* dst = spread_out + static_cast<size_t>(y) * w;
        for (int x = 0; x < w; ++x) {
            float mx = -1e30f, mn = 1e30f;
            for (int d = -2; d <= 2; ++d) {
                int yy = std::min(std::max(y + d, 0), h - 1);
                float vx = tmp_max[static_cast<size_t>(yy) * w + x];
                float vn = tmp_min[static_cast<size_t>(yy) * w + x];
                if (vx > mx) mx = vx;
                if (vn < mn) mn = vn;
            }
            dst[x] = mx - mn;
        }
    }
}

// Computes Codex shadowFloat FP16 output in parallel strips with 32-cell halo.
// For clean_u16 < 32: retains sub-integer pre-rounding estimate + green-guided shadow smoothing
// within [clean - 0.49, clean + 0.49] and zero-floor feasible intervals.
// For clean_u16 >= 32: exact float(clean_u16) / 65535.0f -> binary16.
void shadow_float_fp16_cfa_cpp(const uint16_t* orig, const uint16_t* clean_u16,
                               const int16_t* u_frac_i16,
                               const uint16_t* lo_int, const uint16_t* hi_int,
                               int w, int h, int cfa_id,
                               uint16_t* out_fp16_bits) {
    const int hh = h / 2;
    const int hw = w / 2;
    const int ph[4] = {cfa_id, cfa_id ^ 1, cfa_id ^ 2, 3 - cfa_id};
    const int strip_cells = 144;
    const int halo_cells = 20;
    const int nstrips = (hh + strip_cells - 1) / strip_cells;
    const bool has_intervals = (lo_int != nullptr && hi_int != nullptr);
    const Fp16BucketLut& lut = get_fp16_bucket_lut();

    parallel_for(nstrips, [&](int si) {
        int cy0 = si * strip_cells;
        int cy1 = std::min(hh, cy0 + strip_cells);
        int top = std::max(0, cy0 - halo_cells);
        int bot = std::min(hh, cy1 + halo_cells);
        int sh = bot - top;

        // Find horizontal bounding box of shadow cells (max < 32) in this strip; bright regions use LUT directly.
        int cx_min = hw, cx_max = -1;
        for (int cy = cy0; cy < cy1; ++cy) {
            const uint16_t* r0 = clean_u16 + static_cast<size_t>(2 * cy) * w;
            const uint16_t* r1 = r0 + w;
            for (int cx = 0; cx < hw; ++cx) {
                uint16_t mx = std::max({r0[2 * cx], r0[2 * cx + 1], r1[2 * cx], r1[2 * cx + 1]});
                if (mx < 32) {
                    if (cx < cx_min) cx_min = cx;
                    if (cx > cx_max) cx_max = cx;
                }
            }
        }
        if (cx_max < cx_min) {
            for (int y = 2 * cy0; y < 2 * cy1; ++y) {
                const uint16_t* srow = clean_u16 + static_cast<size_t>(y) * w;
                uint16_t* drow = out_fp16_bits + static_cast<size_t>(y) * w;
                for (int x = 0; x < w; ++x) drow[x] = lut.u16_to_fp16[srow[x]];
            }
            return;
        }

        int left = std::max(0, cx_min - halo_cells);
        int right = std::min(hw, cx_max + 1 + halo_cells);
        int sw = right - left;
        size_t sn = static_cast<size_t>(sh) * sw;

        // Fast-fill bright left/right margins via LUT
        for (int y = 2 * cy0; y < 2 * cy1; ++y) {
            const uint16_t* srow = clean_u16 + static_cast<size_t>(y) * w;
            uint16_t* drow = out_fp16_bits + static_cast<size_t>(y) * w;
            for (int x = 0; x < 2 * cx_min; ++x) drow[x] = lut.u16_to_fp16[srow[x]];
            for (int x = 2 * (cx_max + 1); x < w; ++x) drow[x] = lut.u16_to_fp16[srow[x]];
        }

        std::vector<float> x_p[4], v_p[4], w_p[4], y_p[4], prior_p[4], diff_p[4];
        std::vector<uint8_t> ok_p[4], safe_p[4];
        std::vector<float> lo_p[4], hi_p[4];
        for (int k = 0; k < 4; ++k) {
            x_p[k].resize(sn); v_p[k].resize(sn); w_p[k].resize(sn);
            y_p[k].resize(sn); prior_p[k].resize(sn); diff_p[k].resize(sn);
            ok_p[k].resize(sn); safe_p[k].resize(sn);
            lo_p[k].resize(sn); hi_p[k].resize(sn);
        }

        for (int ly = 0; ly < sh; ++ly) {
            int cy = top + ly;
            for (int k = 0; k < 4; ++k) {
                int py = 2 * cy + (ph[k] >> 1);
                int px_off = ph[k] & 1;
                size_t row_base = static_cast<size_t>(py) * w + px_off;
                size_t dst_base = static_cast<size_t>(ly) * sw;
                for (int lx = 0; lx < sw; ++lx) {
                    int cx = left + lx;
                    size_t gi = row_base + static_cast<size_t>(cx) * 2;
                    size_t di = dst_base + lx;
                    float xv = static_cast<float>(clean_u16[gi]);
                    bool ok = (orig[gi] > 0);
                    float lov = (!ok && has_intervals) ? static_cast<float>(lo_int[gi]) : 0.0f;
                    float hiv = (!ok && has_intervals) ? static_cast<float>(hi_int[gi]) : 65535.0f;
                    float uv = ok ? (xv + static_cast<float>(u_frac_i16[gi]) * (1.0f / 32768.0f)) : xv;
                    x_p[k][di] = xv;
                    ok_p[k][di] = ok ? 1 : 0;
                    safe_p[k][di] = (lov <= xv && xv <= hiv) ? 1 : 0;
                    lo_p[k][di] = lov;
                    hi_p[k][di] = hiv;
                    v_p[k][di] = uv;
                    w_p[k][di] = ok ? 1.0f : 0.08f;
                }
            }
        }

        std::vector<float> tmp(sn), buf_a(sn), buf_b(sn), buf_c(sn);
        std::vector<float> gs(sn), gb(sn), g_num(sn), g_den(sn);
        for (size_t i = 0; i < sn; ++i) {
            float gw = w_p[1][i] + w_p[2][i];
            g_num[i] = v_p[1][i] * w_p[1][i] + v_p[2][i] * w_p[2][i];
            g_den[i] = gw;
        }
        gauss_blur_2d_sep(g_num.data(), buf_a.data(), tmp.data(), sh, sw, 0.94f);
        gauss_blur_2d_sep(g_den.data(), buf_b.data(), tmp.data(), sh, sw, 0.94f);
        for (size_t i = 0; i < sn; ++i) gs[i] = buf_a[i] / std::max(buf_b[i], 0.05f);

        gauss_blur_2d_sep(g_num.data(), buf_a.data(), tmp.data(), sh, sw, 1.8f);
        gauss_blur_2d_sep(g_den.data(), buf_b.data(), tmp.data(), sh, sw, 1.8f);
        for (size_t i = 0; i < sn; ++i) gb[i] = buf_a[i] / std::max(buf_b[i], 0.05f);

        std::vector<float> spread(sn);
        morph5x5_spread(gs.data(), spread.data(), buf_a.data(), buf_b.data(), sh, sw);

        std::vector<float> activity(sn, 0.0f);
        std::vector<float> w_blur_min(sn, 1e9f);
        for (int k = 0; k < 4; ++k) {
            gauss_blur_2d_sep(x_p[k].data(), y_p[k].data(), tmp.data(), sh, sw, 0.95f);
            for (size_t i = 0; i < sn; ++i) {
                float d = std::fabs(x_p[k][i] - y_p[k][i]);
                diff_p[k][i] = d;
                buf_c[i] = d * d;
            }
            gauss_blur_2d_sep(buf_c.data(), buf_a.data(), tmp.data(), sh, sw, 1.05f);
            for (size_t i = 0; i < sn; ++i) if (buf_a[i] > activity[i]) activity[i] = buf_a[i];

            gauss_blur_2d_sep(w_p[k].data(), buf_a.data(), tmp.data(), sh, sw, 1.55f);
            for (size_t i = 0; i < sn; ++i) if (buf_a[i] < w_blur_min[i]) w_blur_min[i] = buf_a[i];

            for (size_t i = 0; i < sn; ++i) buf_c[i] = v_p[k][i] * w_p[k][i];
            gauss_blur_2d_sep(buf_c.data(), buf_a.data(), tmp.data(), sh, sw, 1.8f);
            gauss_blur_2d_sep(w_p[k].data(), buf_b.data(), tmp.data(), sh, sw, 1.8f);
            for (size_t i = 0; i < sn; ++i) prior_p[k][i] = buf_a[i] / std::max(buf_b[i], 0.05f);
        }

        const float strength[4] = {0.72f, 0.48f, 0.48f, 0.72f};
        for (int cy = cy0; cy < cy1; ++cy) {
            int ly = cy - top;
            size_t row_off = static_cast<size_t>(ly) * sw;
            for (int cx = cx_min; cx <= cx_max; ++cx) {
                size_t di = row_off + static_cast<size_t>(cx - left);
                float xmax = std::max({x_p[0][di], x_p[1][di], x_p[2][di], x_p[3][di]});
                if (xmax >= 32.0f) {
                    for (int k = 0; k < 4; ++k) {
                        int py = 2 * cy + (ph[k] >> 1);
                        int px = 2 * cx + (ph[k] & 1);
                        size_t gi = static_cast<size_t>(py) * w + px;
                        out_fp16_bits[gi] = lut.u16_to_fp16[clean_u16[gi]];
                    }
                    continue;
                }
                float xmin = std::min({x_p[0][di], x_p[1][di], x_p[2][di], x_p[3][di]});
                float local = smoothstep_f32((xmin - 0.5f) / 2.0f);
                float sa = smoothstep_f32((32.0f - xmax) / (32.0f - 18.0f)) * local;
                float max_diff = std::max({diff_p[0][di], diff_p[1][di], diff_p[2][di], diff_p[3][di]});
                float m = sa;
                m *= smoothstep_f32((1.22f - activity[di]) / 0.90f);
                m *= smoothstep_f32((3.7f - spread[di]) / 2.1f) * smoothstep_f32((2.0f - max_diff) / 0.9f);
                m *= smoothstep_f32((w_blur_min[di] - 0.12f) / 0.35f);

                float dg = gs[di] - gb[di];
                float gb_d = gb[di] + 0.5f;
                for (int k = 0; k < 4; ++k) {
                    float xv = x_p[k][di];
                    float vv = v_p[k][di];
                    float pr = prior_p[k][di];
                    float ratio = std::min(std::max((pr + 0.5f) / gb_d, 0.12f), 2.0f);
                    float zv = pr + ratio * dg;
                    float center = ok_p[k][di] ? (vv + strength[k] * (zv - vv)) : (xv * 0.1f + 0.9f * zv);
                    center = std::min(std::max(center, lo_p[k][di]), hi_p[k][di]);
                    float prior0 = xv + sa * std::min(std::max(vv - xv, -0.5f), 0.5f);
                    float soft = safe_p[k][di] ? (prior0 + m * std::min(std::max(center - prior0, -1.0f), 1.0f)) : xv;
                    float fv = std::min(std::max(soft, xv - 0.49f), xv + 0.49f);
                    fv = std::min(std::max(fv, 0.0f), 65535.0f);
                    int py = 2 * cy + (ph[k] >> 1);
                    int px = 2 * cx + (ph[k] & 1);
                    size_t gi = static_cast<size_t>(py) * w + px;
                    out_fp16_bits[gi] = f32_to_fp16(fv / 65535.0f);
                }
            }
        }
    });
}

void invert_profile_cfa_cpp(const uint16_t* orig, int w, int h, float shift_f32,
                            const float p6_f32[6], const char cfa[4], int sin_id, bool is_x7u,
                            std::vector<uint16_t>* clean_out, uint64_t* floor_touched_out, double* floor_ms_out = nullptr,
                            int cfa_id_for_fp16 = -1, std::vector<uint16_t>* fp16_bits_out = nullptr) {
    const size_t npx_inv = static_cast<size_t>(h) * w;
    clean_out->resize(npx_inv);
    const bool want_fp16 = (fp16_bits_out != nullptr && cfa_id_for_fp16 >= 0 && cfa_id_for_fp16 <= 3);
    std::unique_ptr<int16_t[]> u_frac_i16;
    if (want_fp16) u_frac_i16.reset(new int16_t[npx_inv]);
    bool has_zero = false;
    for (size_t i = 0, n = static_cast<size_t>(h) * w; i < n; ++i) { if (orig[i] == 0) { has_zero = true; break; } }
    std::vector<uint16_t> lo_int, hi_int;
    if (has_zero) {
        lo_int.assign(static_cast<size_t>(h) * w, 1);
        hi_int.assign(static_cast<size_t>(h) * w, 0);
    }

    float pr[6];
    for (int k = 0; k < 6; ++k) pr[k] = p6_f32[k];
    const float pa_f[3] = {divf(pr[0], 256.0f), divf(pr[1], 256.0f), divf(pr[2], 256.0f)};
    const float pb_f[3] = {pr[3], pr[4], pr[5]};
    const double pa_d[3] = {static_cast<double>(pr[0]) / 256.0, static_cast<double>(pr[1]) / 256.0, static_cast<double>(pr[2]) / 256.0};
    const double pb_d[3] = {static_cast<double>(pr[3]), static_cast<double>(pr[4]), static_cast<double>(pr[5])};

    int nb = (h + 95) / 96;
    parallel_for(nb, [&](int b) {
        int y = b * 96;
        int end = std::min(y + 96, h);
        int lo = std::max(y - 6, 0), hi = std::min(h, end + 6);
        int srows = hi - lo;
        size_t swh = static_cast<size_t>(srows) * w;
        std::vector<double> fd;
        if (is_x7u) {
            strip_gauss_x7u(lo, hi, w, &fd);
        } else {
            ContigCtx ctx = make_contig_ctx(static_cast<size_t>(lo) * w, swh, shift_f32, sin_id);
            contig_fill(ctx, &fd);
        }
        std::vector<float> ff32(swh * 3);
        for (size_t k = 0; k < swh * 3; ++k) ff32[k] = static_cast<float>(fd[k]);

        // Pass 1
        std::vector<float> obs(swh), rgb1, gtmp1;
        for (size_t i = 0; i < swh; ++i) obs[i] = static_cast<float>(orig[static_cast<size_t>(lo) * w + i]);
        camera_rgb_cfa_gen_t<uint16_t>(orig, h, w, lo, hi, cfa, &rgb1, &gtmp1);
        std::vector<float> current(swh);
        for (size_t i = 0; i < swh; ++i) {
            float d0 = mulf(std::sqrt(addf(mulf(rgb1[i * 3], pa_f[0]), pb_f[0])), ff32[i * 3]);
            float d1 = mulf(std::sqrt(addf(mulf(rgb1[i * 3 + 1], pa_f[1]), pb_f[1])), ff32[i * 3 + 1]);
            float d2 = mulf(std::sqrt(addf(mulf(rgb1[i * 3 + 2], pa_f[2]), pb_f[2])), ff32[i * 3 + 2]);
            float delta = addf(addf(d0, d1), d2);
            current[i] = clipf(subf(obs[i], delta), 0.0f, 65535.0f);
        }

        // Pass 2 (current is float32 — never quantize to uint16 before _camera_rgb_cfa)
        std::vector<float> rgb2f, gtmp2;
        camera_rgb_cfa_gen_t<float>(current.data(), srows, w, 0, srows, cfa, &rgb2f, &gtmp2);
        std::vector<double> rgbd(swh * 3);
        for (size_t i = 0; i < swh; ++i) {
            for (int c = 0; c < 3; ++c) {
                double v = static_cast<double>(rgb2f[i * 3 + c]) * pa_d[c] + pb_d[c];
                if (v < 0.0) v = 0.0;
                rgbd[i * 3 + c] = std::sqrt(v) * static_cast<double>(ff32[i * 3 + c]);
            }
        }

        int local_begin = y - lo, local_end = end - lo;
        for (int r = local_begin; r < local_end; ++r) {
            int gy = lo + r;
            for (int x = 0; x < w; ++x) {
                size_t si = static_cast<size_t>(r) * w + x;
                size_t gi = static_cast<size_t>(gy) * w + x;
                int idx = ((gy & 1) * 2) + (x & 1);
                char ch = cfa[idx];
                int c0 = (ch == 'R') ? 0 : (ch == 'G' ? 1 : 2);
                int o1 = 0, o2 = 0, on = 0;
                for (int j = 0; j < 3; ++j) if (j != c0) { if (on == 0) o1 = j; else o2 = j; ++on; }
                double d_other = rgbd[si * 3 + o1] + rgbd[si * 3 + o2];
                double y_eff = static_cast<double>(obs[si]) - d_other;
                double g0 = static_cast<double>(ff32[si * 3 + c0]);
                double a0 = pa_d[c0], b0 = pb_d[c0];
                double outv = solve_own_quad_scalar(y_eff, g0, a0, b0, static_cast<double>(current[si]));
                if (has_zero && orig[gi] == 0) {
                    uint16_t ulo = 1, uhi = 0;
                    zero_integer_interval_scalar(1.0 - d_other, g0, a0, b0, &ulo, &uhi);
                    lo_int[gi] = ulo;
                    hi_int[gi] = uhi;
                    if (ulo <= uhi) {
                        outv = std::min(std::max(std::nearbyint(outv), static_cast<double>(ulo)), static_cast<double>(uhi));
                    }
                }
                if (orig[gi] == 65535) outv = 65535.0;
                double clipped = std::min(std::max(outv, 0.0), 65535.0);
                double rounded = std::nearbyint(clipped);
                (*clean_out)[gi] = static_cast<uint16_t>(rounded);
                if (want_fp16) {
                    if (rounded < 34.0) {
                        double frac = std::min(std::max((clipped - rounded) * 32768.0, -16384.0), 16384.0);
                        u_frac_i16[gi] = static_cast<int16_t>(std::nearbyint(frac));
                    } else {
                        u_frac_i16[gi] = 0;
                    }
                }
            }
        }
    });

    double tfms0 = fwd_now_ms();
    uint64_t touched = 0;
    restore_floor_cfa_cpp(orig, clean_out, w, h, cfa,
                          has_zero ? &lo_int : nullptr, has_zero ? &hi_int : nullptr, &touched);
    if (floor_touched_out) *floor_touched_out = touched;
    if (floor_ms_out) *floor_ms_out += (fwd_now_ms() - tfms0);

    if (want_fp16) {
        fp16_bits_out->resize(npx_inv);
        shadow_float_fp16_cfa_cpp(orig, clean_out->data(), u_frac_i16.get(),
                                  has_zero ? lo_int.data() : nullptr,
                                  has_zero ? hi_int.data() : nullptr,
                                  w, h, cfa_id_for_fp16, fp16_bits_out->data());
    }
}

void compute_y_lum_f32_cpp(const std::vector<float>& src, int w, int h, std::vector<float>* out) {
    out->assign(static_cast<size_t>(w) * h, 0.0f);
    int nb = std::max(1, h / 128);
    parallel_for(nb, [&](int bi) {
        int by0 = (h / 2) * bi / nb, by1 = (h / 2) * (bi + 1) / nb;
        for (int by = by0; by < by1; ++by) {
            int y = 2 * by;
            for (int bx = 0; bx < w / 2; ++bx) {
                int x = 2 * bx;
                float c00 = src[static_cast<size_t>(y) * w + x];
                float c01 = src[static_cast<size_t>(y) * w + x + 1];
                float c10 = src[static_cast<size_t>(y + 1) * w + x];
                float c11 = src[static_cast<size_t>(y + 1) * w + x + 1];
                float yq = divf(addf(addf(c00, mulf(0.5f, addf(c01, c10))), c11), 3.0f);
                out->at(static_cast<size_t>(y) * w + x) = yq;
                out->at(static_cast<size_t>(y) * w + x + 1) = yq;
                out->at(static_cast<size_t>(y + 1) * w + x) = yq;
                out->at(static_cast<size_t>(y + 1) * w + x + 1) = yq;
            }
        }
    });
}

struct FitChCache {
    std::vector<int32_t> p0, p1;  // flat indices in full image of Y_lum pairs
    std::vector<float> do_v, df_v;
    bool valid = false;
};

void fit_global_amp_cpp(const std::vector<float>& orig_f32, const std::vector<float>& y_lum,
                        const std::vector<float>& field, int W, int H, const char cfa[4],
                        FitChCache cache[4], double shot4[4], double read4[4]) {
    int y_fit0 = std::min(2048, H / 3);
    y_fit0 -= (y_fit0 % 2);
    static const double edges[12] = {10, 100, 250, 500, 1000, 2000, 4000, 8000, 12000, 18000, 28000, 45000};
    const char* cnames[4] = {"00", "01", "10", "11"}; (void)cnames;
    int ch_y[4] = {0, 0, 1, 1}, ch_x[4] = {0, 1, 0, 1};

    double sc_out[4], rc_out[4];
    parallel_for(4, [&](int ci) {
        int yo = ch_y[ci], xo = ch_x[ci];
        FitChCache& cch = cache[ci];
        std::vector<double> ym_v;
        if (!cch.valid) {
            // Build selected pairs in (r, c) row-major order matching numpy boolean indexing
            std::vector<float> op_tmp, fp_tmp;
            int r = 0;
            for (int y = y_fit0 + yo; y + 2 < H; y += 2, ++r) {
                int y0i = y, y1i = y + 2;
                // Need next row within range: op[1:] exists iff y + 2 < H
                for (int x = xo; x < W; x += 2) {
                    float a0 = orig_f32[static_cast<size_t>(y0i) * W + x];
                    float a1 = orig_f32[static_cast<size_t>(y1i) * W + x];
                    float d = subf(a1, a0);
                    bool keep = (a1 > 10.0f) && (a0 > 10.0f) && (std::fabs(d) < 600.0f);
                    if (keep) {
                        cch.p0.push_back(static_cast<int32_t>(static_cast<size_t>(y1i) * W + x));
                        cch.p1.push_back(static_cast<int32_t>(static_cast<size_t>(y0i) * W + x));
                        cch.do_v.push_back(d);
                        cch.df_v.push_back(subf(field[static_cast<size_t>(y1i) * W + x], field[static_cast<size_t>(y0i) * W + x]));
                    }
                }
            }
            cch.valid = true;
            (void)op_tmp; (void)fp_tmp;
        }
        size_t npair = cch.do_v.size();
        ym_v.resize(npair);
        std::vector<double> bin_groups[13];
        std::vector<double> do_bins[13], df_bins[13];
        for (size_t i = 0; i < npair; ++i) {
            float lsum = addf(y_lum[static_cast<size_t>(cch.p0[i])], y_lum[static_cast<size_t>(cch.p1[i])]);
            double ym = 0.5 * static_cast<double>(lsum);
            ym_v[i] = ym;
            int b = static_cast<int>(std::upper_bound(edges, edges + 12, ym) - edges);
            if (b >= 0 && b < 13) {
                bin_groups[b].push_back(ym);
                do_bins[b].push_back(static_cast<double>(cch.do_v[i]));
                df_bins[b].push_back(static_cast<double>(cch.df_v[i]));
            }
        }
        std::vector<double> xs, a2s;
        for (int b = 1; b < 12; ++b) {
            if (bin_groups[b].size() < 1500) continue;
            double num = 0.0, den = 0.0;
            for (size_t k = 0; k < bin_groups[b].size(); ++k) {
                double d_o = do_bins[b][k], d_f = df_bins[b][k];
                num += d_o * d_f;
                den += d_f * d_f;
            }
            if (den > 0.0 && num > 0.0) {
                xs.push_back(median_d(bin_groups[b]));
                a2s.push_back(std::pow(num / den, 2));
            }
        }
        double sc = 0.05, rc = 150.0;
        if (xs.size() >= 2) {
            std::vector<double> slopes;
            for (size_t i = 0; i < xs.size(); ++i)
                for (size_t j = i + 1; j < xs.size(); ++j)
                    if (xs[j] - xs[i] > 150.0) slopes.push_back((a2s[j] - a2s[i]) / (xs[j] - xs[i]));
            sc = std::max(slopes.empty() ? 0.05 : median_d(slopes), 0.0);
            std::vector<double> rc_all, rc_low;
            for (size_t i = 0; i < xs.size(); ++i) {
                double v = a2s[i] - sc * xs[i];
                rc_all.push_back(v);
                if (xs[i] < 1500.0) rc_low.push_back(v);
            }
            rc = std::max(rc_low.empty() ? median_d(rc_all) : median_d(rc_low), 1.0);
        } else if (xs.size() == 1) {
            sc = 0.03; rc = std::max(a2s[0], 1.0);
        }
        sc_out[ci] = sc; rc_out[ci] = rc;
    });
    for (int i = 0; i < 4; ++i) { shot4[i] = sc_out[i]; read4[i] = rc_out[i]; }
    int g0 = -1, g1 = -1;
    for (int i = 0; i < 4; ++i) if (cfa[i] == 'G') { if (g0 < 0) g0 = i; else g1 = i; }
    if (g0 >= 0 && g1 >= 0) {
        double sg = 0.5 * (shot4[g0] + shot4[g1]);
        double rg = 0.5 * (read4[g0] + read4[g1]);
        shot4[g0] = shot4[g1] = sg;
        read4[g0] = read4[g1] = rg;
    }
}

// ---------------- _refine_rgb for predictor=0 on X9U ----------------

inline float rgb_blend_one(float r, float g, float b) {
    float luma = divf(addf(addf(r, g), b), 3.0f);
    float t = clipf(divf(subf(luma, 320.0f), 448.0f), 0.0f, 1.0f);
    return subf(1.0f, mulf(mulf(t, t), subf(mulf(3.0f, 1.0f), mulf(2.0f, t))));
}
inline double rgb_blend_d(double r, double g, double b) {
    double luma = (r + g + b) / 3.0;
    double t = std::min(std::max((luma - 320.0) / 448.0, 0.0), 1.0);
    return 1.0 - t * t * (3.0 - 2.0 * t);
}

std::vector<double> rgb_observations_cpp(const uint16_t* orig, const std::vector<float>& base, int w, int h,
                                         const char cfa[4], float shift_f32, bool use_adreno,
                                         int y0, int y1, const std::vector<int>& axes) {
    std::vector<double> rows;
    SplitMix64 rng(42);
    int r_idx = 0, b_idx = 0, g0 = 1, g1 = 3;
    for (int i = 0; i < 4; ++i) { if (cfa[i] == 'R') r_idx = i; else if (cfa[i] == 'B') b_idx = i; }
    int gc = 0;
    for (int i = 0; i < 4; ++i) if (cfa[i] == 'G') { if (gc == 0) g0 = i; else g1 = i; ++gc; }

    for (int y = y0; y < y1 - 3; y += 32) {
        int last = std::min(y + 32, y1 - 2);
        int rloc = (last - y + 2) / 2;  // rows in _bayer_rgb of slice base[y:last+2]
        int cloc = w / 2;
        std::vector<float> lrgb(static_cast<size_t>(rloc) * cloc * 3, 0.0f);
        // slice base[y:last+2] starts at global row y (y is even -> local parity == global parity)
        for (int by = 0; by < rloc; ++by) {
            int gy0 = y + 2 * by;
            if (gy0 + 1 >= h) break;
            for (int bx = 0; bx < cloc; ++bx) {
                int gx0 = 2 * bx;
                if (gx0 + 1 >= w) continue;
                float pr = base[static_cast<size_t>(gy0 + r_idx / 2) * w + (gx0 + r_idx % 2)];
                float pg0 = base[static_cast<size_t>(gy0 + g0 / 2) * w + (gx0 + g0 % 2)];
                float pg1 = base[static_cast<size_t>(gy0 + g1 / 2) * w + (gx0 + g1 % 2)];
                float pb = base[static_cast<size_t>(gy0 + b_idx / 2) * w + (gx0 + b_idx % 2)];
                size_t o = (static_cast<size_t>(by) * cloc + bx) * 3;
                lrgb[o] = pr;
                lrgb[o + 1] = mulf(addf(pg0, pg1), 0.5f);
                lrgb[o + 2] = pb;
            }
        }
        for (int yy = y; yy < last; ++yy) {
            std::vector<int> xjs;
            for (int xx = 0; xx < w - 2; xx += 11) {
                int jx = std::min(xx + rng.uniform_int(11), w - 3);
                xjs.push_back(jx);
            }
            for (int ax : axes) {
                for (int jx : xjs) {
                    int y2 = (ax == 0) ? (yy + 2) : yy;
                    int x2 = (ax == 0) ? jx : (jx + 2);
                    int by0 = (yy - y) / 2, bx0 = jx / 2;
                    int by1 = (y2 - y) / 2, bx1 = x2 / 2;
                    const float* c0p = &lrgb[(static_cast<size_t>(by0) * cloc + bx0) * 3];
                    const float* c1p = &lrgb[(static_cast<size_t>(by1) * cloc + bx1) * 3];
                    float l0s = addf(addf(c0p[0], c0p[1]), c0p[2]);
                    float l1s = addf(addf(c1p[0], c1p[1]), c1p[2]);
                    double luma = static_cast<double>(divf(addf(l0s, l1s), 6.0f));
                    uint16_t a0u = orig[static_cast<size_t>(yy) * w + jx], a1u = orig[static_cast<size_t>(y2) * w + x2];
                    if (!(luma >= 12.0 && luma < 768.0 && a0u >= 1 && a1u >= 1)) continue;
                    float dc0 = std::fabs(c1p[0] - c0p[0]), dc1 = std::fabs(c1p[1] - c0p[1]), dc2 = std::fabs(c1p[2] - c0p[2]);
                    float mdc = std::max({dc0, dc1, dc2});
                    if (mdc >= addf(24.0f, mulf(0.08f, static_cast<float>(luma)))) continue;
                    float f0[3], f1[3];
                    rgb_field_std_f32(static_cast<float>(static_cast<int64_t>(yy) * w + jx), shift_f32, use_adreno, f0);
                    rgb_field_std_f32(static_cast<float>(static_cast<int64_t>(y2) * w + x2), shift_f32, use_adreno, f1);
                    for (int k = 0; k < 3; ++k) rows.push_back(static_cast<double>(c0p[k]));
                    for (int k = 0; k < 3; ++k) rows.push_back(static_cast<double>(c1p[k]));
                    for (int k = 0; k < 3; ++k) rows.push_back(static_cast<double>(f0[k]));
                    for (int k = 0; k < 3; ++k) rows.push_back(static_cast<double>(f1[k]));
                    rows.push_back(static_cast<double>(static_cast<float>(a0u)));
                    rows.push_back(static_cast<double>(static_cast<float>(a1u)));
                    rows.push_back(static_cast<double>(base[static_cast<size_t>(yy) * w + jx]));
                    rows.push_back(static_cast<double>(base[static_cast<size_t>(y2) * w + x2]));
                    rows.push_back(luma);
                }
            }
        }
    }
    return rows;
}

double refine_eval_obj(const std::vector<double>& rows, size_t m, const std::vector<double>& q,
                       const std::vector<double>& x0, const std::vector<double>& x1,
                       const std::vector<double>& wt0, const std::vector<double>& wt1,
                       const std::vector<double>& target, const std::vector<double>& cap,
                       const std::vector<double>& strat) {
    (void)q;
    double total = 0.0;
    for (size_t i = 0; i < m; ++i) {
        double pr0 = 0.0, pr1 = 0.0;
        for (int c = 0; c < 3; ++c) {
            pr0 += wt0[i * 3 + c] * std::sqrt(x0[i * 3 + c] * q[c] + q[3 + c]);
            pr1 += wt1[i * 3 + c] * std::sqrt(x1[i * 3 + c] * q[c] + q[3 + c]);
        }
        double r = target[i] - (pr1 - pr0);
        double v = std::fabs(r);
        double term = (v <= cap[i]) ? (0.5 * v * v) : (cap[i] * (v - 0.5 * cap[i]));
        total += strat[i] * term;
    }
    return total;
}

std::array<double, 6> rgb_fit_cpp(const std::vector<double>& rows, size_t m, const std::array<double, 6>& prior) {
    std::vector<double> x0(m * 3), x1(m * 3), wt0(m * 3), wt1(m * 3), target(m), cap(m), strat(m);
    int bc[6] = {0};
    std::vector<int> bins(m, 0);
    for (size_t i = 0; i < m; ++i) {
        const double* r = &rows[i * 17];
        double w0 = rgb_blend_d(r[0], r[1], r[2]), w1 = rgb_blend_d(r[3], r[4], r[5]);
        double b0 = r[12] - r[14], b1 = r[13] - r[15];
        target[i] = r[15] - r[14] + w1 * b1 - w0 * b0;
        cap[i] = 6.0 + 0.035 * r[16];
        double lum = r[16];
        int bi = 0;
        if (lum >= 40) ++bi;
        if (lum >= 80) ++bi;
        if (lum >= 160) ++bi;
        if (lum >= 320) ++bi;
        if (lum >= 480) ++bi;
        bins[i] = bi;
        bc[bi]++;
        for (int c = 0; c < 3; ++c) {
            x0[i * 3 + c] = r[c] / 256.0;
            x1[i * 3 + c] = r[3 + c] / 256.0;
            wt0[i * 3 + c] = w0 * r[6 + c];
            wt1[i * 3 + c] = w1 * r[9 + c];
        }
    }
    for (size_t i = 0; i < m; ++i) strat[i] = 1.0 / std::max(2000, bc[bins[i]]);
    std::vector<double> p(prior.begin(), prior.end());
    double loss = refine_eval_obj(rows, m, p, x0, x1, wt0, wt1, target, cap, strat);
    for (int it = 0; it < 8; ++it) {
        double H[6][6] = {{0}}, g[6] = {0};
        for (size_t i = 0; i < m; ++i) {
            const double* r = &rows[i * 17];
            double a0[3], a1[3];
            for (int c = 0; c < 3; ++c) {
                a0[c] = std::sqrt(p[c] * x0[i * 3 + c] + p[3 + c]);
                a1[c] = std::sqrt(p[c] * x1[i * 3 + c] + p[3 + c]);
            }
            double pr0 = 0.0, pr1 = 0.0;
            for (int c = 0; c < 3; ++c) { pr0 += wt0[i * 3 + c] * a0[c]; pr1 += wt1[i * 3 + c] * a1[c]; }
            double res = target[i] - (pr1 - pr0);
            double weight = strat[i] * std::min(1.0, cap[i] / std::max(std::fabs(res), 1e-8));
            double jv[6];
            for (int c = 0; c < 3; ++c) {
                double j0 = wt0[i * 3 + c] / (2.0 * a0[c]);
                double j1 = wt1[i * 3 + c] / (2.0 * a1[c]);
                jv[c] = j1 * x1[i * 3 + c] - j0 * x0[i * 3 + c];
                jv[3 + c] = j1 - j0;
            }
            (void)r;
            double wj[6];
            for (int a = 0; a < 6; ++a) wj[a] = weight * jv[a];
            for (int a = 0; a < 6; ++a) {
                g[a] += jv[a] * (weight * res);
                for (int b = a; b < 6; ++b) H[a][b] += jv[a] * wj[b];
            }
        }
        for (int a = 0; a < 6; ++a) {
            for (int b = 0; b < a; ++b) H[a][b] = H[b][a];
            H[a][a] += 1e-6;
        }
        double step_arr[6];
        if (!solve_linear_6(H, g, step_arr)) break;
        bool improved = false;
        static const double facs[5] = {1.0, 0.5, 0.25, 0.125, 0.0625};
        for (double fac : facs) {
            std::vector<double> q(6);
            for (int c = 0; c < 6; ++c) q[c] = std::min(std::max(p[c] + fac * step_arr[c], c < 3 ? 0.0 : 4.0), 4096.0);
            double score = refine_eval_obj(rows, m, q, x0, x1, wt0, wt1, target, cap, strat);
            if (score < loss - 1e-8) { p = q; loss = score; improved = true; break; }
        }
        if (!improved) break;
    }
    return {p[0], p[1], p[2], p[3], p[4], p[5]};
}

bool rgb_validate_cpp(const std::vector<double>& rows, size_t m, const std::array<double, 6>& p) {
    if (m < 8192) return false;
    double old_s[6] = {0}, new_s[6] = {0};
    int cnt[6] = {0};
    static const double lo_b[6] = {12, 40, 80, 160, 320, 480};
    static const double hi_b[6] = {40, 80, 160, 320, 480, 768};
    for (size_t i = 0; i < m; ++i) {
        const double* r = &rows[i * 17];
        double w0 = rgb_blend_d(r[0], r[1], r[2]), w1 = rgb_blend_d(r[3], r[4], r[5]);
        double a0[3], a1[3];
        for (int c = 0; c < 3; ++c) {
            a0[c] = std::sqrt(p[c] * r[c] / 256.0 + p[3 + c]);
            a1[c] = std::sqrt(p[c] * r[3 + c] / 256.0 + p[3 + c]);
        }
        double d0 = r[6] * a0[0] + r[7] * a0[1] + r[8] * a0[2];
        double d1 = r[9] * a1[0] + r[10] * a1[1] + r[11] * a1[2];
        double b0 = r[14], b1 = r[15];
        double out0 = std::nearbyint(std::min(std::max((1 - w0) * b0 + w0 * (r[12] - d0), 0.0), 65535.0));
        double out1 = std::nearbyint(std::min(std::max((1 - w1) * b1 + w1 * (r[13] - d1), 0.0), 65535.0));
        double old_e = (std::nearbyint(b1) - std::nearbyint(b0)) * (std::nearbyint(b1) - std::nearbyint(b0));
        double new_e = (out1 - out0) * (out1 - out0);
        for (int k = 0; k < 6; ++k) {
            if (r[16] >= lo_b[k] && r[16] < hi_b[k]) { old_s[k] += old_e; new_s[k] += new_e; cnt[k]++; }
        }
    }
    std::vector<double> ratios;
    for (int k = 0; k < 6; ++k) if (cnt[k] >= 1024 && old_s[k] > 0.0) ratios.push_back(new_s[k] / old_s[k]);
    if (ratios.size() < 2) return false;
    double mn = *std::min_element(ratios.begin(), ratios.end());
    double mx = *std::max_element(ratios.begin(), ratios.end());
    double sm = 0.0; for (double v : ratios) sm += v;
    double mean = sm / ratios.size();
    return (mn < 0.98 && mx <= 1.03 && mean < 0.995);
}

void refine_rgb_cpp(const uint16_t* orig, int w, int h, std::vector<float>* base_vec, const char cfa[4],
                    float shift_f32, bool use_adreno, const double shot4[4], const double read4[4]) {
    std::vector<float>& base = *base_vec;
    int start = (h / 3) / 2 * 2, end = (h * 13 / 24) / 2 * 2, hold = (h * 2 / 3) / 2 * 2;
    std::vector<double> train = rgb_observations_cpp(orig, base, w, h, cfa, shift_f32, use_adreno, start, end, {0});
    size_t mtrain = train.size() / 17;
    if (mtrain < 8192) return;
    double lmin = 1e30, lmax = -1e30;
    for (size_t i = 0; i < mtrain; ++i) { double l = train[i * 17 + 16]; lmin = std::min(lmin, l); lmax = std::max(lmax, l); }
    if (lmax - lmin < 80.0) return;

    double smean = (shot4[0] + shot4[1] + shot4[2] + shot4[3]) / 4.0;
    double rmean = (read4[0] + read4[1] + read4[2] + read4[3]) / 4.0;
    std::array<double, 6> prior{std::min(std::max(256.0 * smean, 4.0), 4096.0), std::min(std::max(256.0 * smean, 4.0), 4096.0),
                                std::min(std::max(256.0 * smean, 4.0), 4096.0), std::min(std::max(rmean, 4.0), 4096.0),
                                std::min(std::max(rmean, 4.0), 4096.0), std::min(std::max(rmean, 4.0), 4096.0)};
    std::array<double, 6> par = rgb_fit_cpp(train, mtrain, prior);
    std::vector<double> valrows = rgb_observations_cpp(orig, base, w, h, cfa, shift_f32, use_adreno, hold, h, {0, 1});
    if (!rgb_validate_cpp(valrows, valrows.size() / 17, par)) return;

    float pa[3] = {static_cast<float>(par[0] / 256.0), static_cast<float>(par[1] / 256.0), static_cast<float>(par[2] / 256.0)};
    float pb[3] = {static_cast<float>(par[3]), static_cast<float>(par[4]), static_cast<float>(par[5])};
    int r_idx = 0, b_idx = 0, g0 = 1, g1 = 3;
    for (int i = 0; i < 4; ++i) { if (cfa[i] == 'R') r_idx = i; else if (cfa[i] == 'B') b_idx = i; }
    int gc = 0;
    for (int i = 0; i < 4; ++i) if (cfa[i] == 'G') { if (gc == 0) g0 = i; else g1 = i; ++gc; }

    int nblocks = (h + 127) / 128;
    parallel_for(nblocks, [&](int bi) {
        int y = bi * 128, yend = std::min(y + 128, h);
        // Precompute per-2x2-block rgb and mix for rows [y, yend)
        for (int by = y; by < yend; by += 2) {
            for (int bx = 0; bx < w; bx += 2) {
                float pr = base[static_cast<size_t>(by + r_idx / 2) * w + (bx + r_idx % 2)];
                float pg0 = base[static_cast<size_t>(by + g0 / 2) * w + (bx + g0 % 2)];
                float pg1 = base[static_cast<size_t>(by + g1 / 2) * w + (bx + g1 % 2)];
                float pbv = base[static_cast<size_t>(by + b_idx / 2) * w + (bx + b_idx % 2)];
                float gr = mulf(addf(pg0, pg1), 0.5f);
                float mix = rgb_blend_one(pr, gr, pbv);
                if (mix <= 0.0f) continue;
                float ch[3] = {pr, gr, pbv};
                float amp[3];
                for (int c = 0; c < 3; ++c) amp[c] = std::sqrt(addf(mulf(ch[c], pa[c]), pb[c]));
                int max_dy = std::min(2, yend - by);
                for (int dy = 0; dy < max_dy; ++dy) {
                    for (int dx = 0; dx < 2 && (bx + dx) < w; ++dx) {
                        int py = by + dy, px = bx + dx;
                        float f[3];
                        rgb_field_std_f32(static_cast<float>(static_cast<int64_t>(py) * w + px), shift_f32, use_adreno, f);
                        float delta = addf(addf(mulf(f[0], amp[0]), mulf(f[1], amp[1])), mulf(f[2], amp[2]));
                        size_t idx = static_cast<size_t>(py) * w + px;
                        float dst = base[idx];
                        float a0v = static_cast<float>(orig[idx]);
                        base[idx] = addf(mulf(subf(1.0f, mix), dst), mulf(mix, subf(a0v, delta)));
                    }
                }
            }
        }
    });
}

int cap_black_red_cpp(const uint16_t* orig, std::vector<uint16_t>& clean, const std::vector<float>& field,
                      int w, int h, const char cfa[4]) {
    int pos = 0;
    for (int i = 0; i < 4; ++i) if (cfa[i] == 'R') pos = i;
    int ry0 = pos / 2, rx0 = pos % 2;
    int hh = h / 2, hw = w / 2;
    if (hh < 5 || hw < 5) return 0;
    static const int offsets[12][2] = {
        {-1, 0}, {1, 0}, {0, -1}, {0, 1},
        {-2, -1}, {-2, 1}, {2, -1}, {2, 1},
        {-1, -2}, {1, -2}, {-1, 2}, {1, 2}
    };
    int changed = 0;
    std::vector<double> vals(12);
    for (int y0 = 2; y0 < hh - 2; y0 += 128) {
        int y1 = std::min(y0 + 128, hh - 2);
        for (int y = y0; y < y1; ++y) {
            for (int x = 2; x < hw - 2; ++x) {
                size_t s_idx = static_cast<size_t>(2 * y + ry0) * w + (2 * x + rx0);
                if (orig[s_idx] != 0 || clean[s_idx] == 0 || !(field[s_idx] < 0.0f)) continue;
                int fin = 0;
                for (int k = 0; k < 12; ++k) {
                    size_t niy = static_cast<size_t>(2 * (y + offsets[k][0]) + ry0) * w + (2 * (x + offsets[k][1]) + rx0);
                    if (orig[niy] > 0) { vals[k] = static_cast<double>(clean[niy]); ++fin; }
                    else vals[k] = std::numeric_limits<double>::quiet_NaN();
                }
                if (fin < 6) continue;
                double med = nanmedian_d(vals);
                std::vector<double> ad(12);
                for (int k = 0; k < 12; ++k) ad[k] = std::fabs(vals[k] - med);
                double mad = nanmedian_d(ad) * 1.4826;
                double cap = std::nearbyint(med + mad);
                if (med <= 128.0 && mad <= 4.0 && static_cast<double>(clean[s_idx]) > cap) {
                    clean[s_idx] = static_cast<uint16_t>(cap);
                    ++changed;
                }
            }
        }
    }
    return changed;
}

// Field predictor=0 path (process_one non-profile branch)
void field_denoise_cpp(const uint16_t* orig, int w, int h, FMode sin_mode, float shift_f32, const char cfa[4],
                       const std::string& gen, bool zero_bl, std::vector<uint16_t>* clean_out,
                       double shot_out[4], double read_out[4]) {
    size_t npx = static_cast<size_t>(w) * h;
    std::vector<float> field(npx), orig_f32(npx), y_lum(npx), clean_f32(npx);
    int strips = (h + 255) / 256;
    parallel_for(strips, [&](int si) {
        int y0 = si * 256, y1 = std::min(y0 + 256, h);
        for (int y = y0; y < y1; ++y) {
            for (int x = 0; x < w; ++x) {
                float n = static_cast<float>(static_cast<int64_t>(y) * w + x);
                field[static_cast<size_t>(y) * w + x] = noise_s_f32(sin_mode, addf(n, shift_f32));
            }
        }
    });
    for (size_t i = 0; i < npx; ++i) orig_f32[i] = static_cast<float>(orig[i]);

    compute_y_lum_f32_cpp(orig_f32, w, h, &y_lum);
    FitChCache cache[4];
    double shot[4] = {0}, rd[4] = {0};
    for (int it = 0; it < 2; ++it) {
        fit_global_amp_cpp(orig_f32, y_lum, field, w, h, cfa, cache, shot, rd);
        if (it == 1) for (int k = 0; k < 4; ++k) { cache[k].valid = false; std::vector<int32_t>().swap(cache[k].p0); std::vector<int32_t>().swap(cache[k].p1); std::vector<float>().swap(cache[k].do_v); std::vector<float>().swap(cache[k].df_v); }
        int cstrips = (h + 511) / 512;
        parallel_for(cstrips, [&](int si) {
            int y0 = si * 512, y1 = std::min(y0 + 512, h);
            for (int y = y0; y < y1; ++y) {
                int pr = (y & 1) * 2;
                for (int x = 0; x < w; ++x) {
                    int ci = pr + (x & 1);
                    size_t i = static_cast<size_t>(y) * w + x;
                    float amp = static_cast<float>(std::sqrt(shot[ci] * static_cast<double>(y_lum[i]) + rd[ci]));
                    clean_f32[i] = clipf(subf(orig_f32[i], mulf(amp, field[i])), 0.0f, 65535.0f);
                }
            }
        });
        if (it == 0) compute_y_lum_f32_cpp(clean_f32, w, h, &y_lum);
    }
    std::vector<float>().swap(y_lum);

    bool rgb_model = (gen == "X9U");
    if (rgb_model) refine_rgb_cpp(orig, w, h, &clean_f32, cfa, shift_f32, (sin_mode == FMode::Adreno840), shot, rd);

    clean_out->assign(npx, 0);
    for (size_t i = 0; i < npx; ++i) {
        float v = std::rint(clean_f32[i]);
        if (rgb_model) v = clipf(v, 0.0f, 65535.0f);
        (*clean_out)[i] = static_cast<uint16_t>(v);
    }
    if (rgb_model && zero_bl) cap_black_red_cpp(orig, *clean_out, field, w, h, cfa);
    for (int i = 0; i < 4; ++i) { shot_out[i] = shot[i]; read_out[i] = rd[i]; }
}

// ---------------- RMAXBAY2 payload packing ----------------

void compute_guess_for_pack(const uint16_t* clean, int w, int h, int predictor, int sin_id, int cfa_id,
                            bool is_x7u, float shift_f32, const double params[8], uint16_t* guess_out) {
    bool any_p = false;
    for (int i = 0; i < 8; ++i) if (params[i] != 0.0) any_p = true;
    if (!any_p) {
        std::memcpy(guess_out, clean, size_t(w) * h * sizeof(uint16_t));
        return;
    }
    // Match restore_impl's predictor choice so first attempt hits and cross-platform Mac Metal also hits for adreno840 p=1.
    if (predictor == 1 && sin_id == 1 && !is_x7u && w >= 6 && h >= 6) {
        mxp::predict_v2_metal_840(clean, w, h, cfa_id, shift_f32, params, guess_out,
                                  [](int n, auto fn) { parallel_for(n, fn); }, det_log_f64, det_cos_2pi_f64);
        return;
    }
    predict_v2(clean, w, h, predictor, sin_id, cfa_id, is_x7u, shift_f32, params, guess_out);
}

inline void put_uvarint(std::vector<uint8_t>& out, uint64_t v) {
    while (v >= 0x80ULL) {
        out.push_back(static_cast<uint8_t>((v & 0x7FULL) | 0x80U));
        v >>= 7;
    }
    out.push_back(static_cast<uint8_t>(v));
}

std::vector<uint8_t> zlib_compress6_vec(const uint8_t* src, size_t n) {
    uLongf bound = compressBound(static_cast<uLong>(n));
    std::vector<uint8_t> dst(static_cast<size_t>(bound) + 16);
    uLongf dlen = bound;
    uint8_t dummy = 0;
    const Bytef* in = n ? src : &dummy;
    int rc = compress2(reinterpret_cast<Bytef*>(dst.data()), &dlen, in, static_cast<uLong>(n), 6);
    if (rc != Z_OK) throw std::bad_alloc();
    dst.resize(static_cast<size_t>(dlen));
    return dst;
}

int pack_recovery_v2_cpp(const uint16_t* orig, const uint16_t* clean, int w, int h,
                         int predictor, int sin_id, int cfa_id, bool is_x7u, float shift_f32,
                         const double params[8], std::vector<uint8_t>* out_payload,
                         int* codec_out, uint32_t* nz_out, std::vector<uint16_t>* guess_buf = nullptr) {
    size_t total = static_cast<size_t>(w) * h;
    if (w < 4 || (w & 1) || h < 2 || (h & 1) || total > (1ull << 26)) return RAWJXL_ERR_INVALID_ARG;
    if (predictor < 0 || predictor > 1 || sin_id < 0 || sin_id >= 4 || cfa_id < 0 || cfa_id >= 4) return RAWJXL_ERR_INVALID_ARG;
    if (predictor == 0 && sin_id == 3) return RAWJXL_ERR_INVALID_ARG;
    double prm[8];
    for (int i = 0; i < 8; ++i) prm[i] = params[i];
    if (predictor == 1) { prm[6] = 0.0; prm[7] = 0.0; }
    if (!valid_shift_params(shift_f32, prm, 8)) return RAWJXL_ERR_INVALID_ARG;

    std::vector<uint16_t> guess_buf_local;
    if (!guess_buf) {
        guess_buf_local.resize(total);
        guess_buf = &guess_buf_local;
    }
    if (guess_buf->size() != total) guess_buf->resize(total);
    std::vector<uint16_t>& guess = *guess_buf;
    compute_guess_for_pack(clean, w, h, predictor, sin_id, cfa_id, is_x7u, shift_f32, prm, guess.data());

    std::vector<uint32_t> nz_idx;
    std::vector<int32_t> nz_vals;
    // Pre-count nz in parallel blocks to size reserve & speed up (deterministic order by sequential second pass? 50M simple scan ~30ms; do parallel count + serial prefix + parallel fill).
    const int nchunks = 64;
    size_t chunk_sz = (total + nchunks - 1) / nchunks;
    std::vector<uint32_t> chunk_nz(nchunks, 0);
    parallel_for(nchunks, [&](int ci) {
        size_t a = static_cast<size_t>(ci) * chunk_sz, b = std::min(total, a + chunk_sz);
        uint32_t cnt = 0;
        for (size_t i = a; i < b; ++i) if (orig[i] != guess[i]) ++cnt;
        chunk_nz[ci] = cnt;
    });
    size_t nz_total = 0;
    for (int ci = 0; ci < nchunks; ++ci) nz_total += chunk_nz[ci];
    nz_idx.resize(nz_total);
    nz_vals.resize(nz_total);
    std::vector<size_t> chunk_off(nchunks);
    size_t acc = 0;
    for (int ci = 0; ci < nchunks; ++ci) { chunk_off[ci] = acc; acc += chunk_nz[ci]; }
    parallel_for(nchunks, [&](int ci) {
        size_t a = static_cast<size_t>(ci) * chunk_sz, b = std::min(total, a + chunk_sz);
        size_t pos = chunk_off[ci];
        for (size_t i = a; i < b; ++i) {
            if (orig[i] != guess[i]) {
                nz_idx[pos] = static_cast<uint32_t>(i);
                nz_vals[pos] = static_cast<int32_t>(orig[i]) - static_cast<int32_t>(guess[i]);
                ++pos;
            }
        }
    });

    uint32_t nz_count = static_cast<uint32_t>(nz_total);
    uint32_t pm1_count = 0, esc_count = 0;
    for (size_t i = 0; i < nz_total; ++i) {
        if (nz_vals[i] == 1 || nz_vals[i] == -1) ++pm1_count;
        else ++esc_count;
    }

    std::vector<uint8_t> sign_bytes((static_cast<size_t>(pm1_count) + 7) / 8, 0);
    std::vector<uint8_t> esc_flag_bytes(esc_count ? ((static_cast<size_t>(nz_count) + 7) / 8) : 0, 0);
    std::vector<uint8_t> esc_bytes;
    if (esc_count) esc_bytes.reserve(static_cast<size_t>(esc_count) * 2);
    uint32_t si = 0;
    for (size_t i = 0; i < nz_total; ++i) {
        int32_t v = nz_vals[i];
        if (v == 1 || v == -1) {
            if (v == 1) sign_bytes[si >> 3] |= static_cast<uint8_t>(1u << (si & 7));
            ++si;
        } else {
            uint32_t idx = static_cast<uint32_t>(i);
            esc_flag_bytes[idx >> 3] |= static_cast<uint8_t>(1u << (idx & 7));
            int64_t ev = static_cast<int64_t>(v);
            uint64_t zz = (static_cast<uint64_t>(ev) << 1) ^ static_cast<uint64_t>(ev >> 63);
            put_uvarint(esc_bytes, zz);
        }
    }

    // sparse raw
    std::vector<uint8_t> raw_s;
    if (nz_count > 0) {
        raw_s.reserve(static_cast<size_t>(nz_count) * 2 + sign_bytes.size() + esc_flag_bytes.size() + esc_bytes.size());
        uint64_t prev = 0;
        for (uint32_t k = 0; k < nz_count; ++k) {
            uint64_t gap = (k == 0) ? static_cast<uint64_t>(nz_idx[k]) : static_cast<uint64_t>(nz_idx[k]) - prev - 1;
            prev = nz_idx[k];
            put_uvarint(raw_s, gap);
        }
    }
    raw_s.insert(raw_s.end(), sign_bytes.begin(), sign_bytes.end());
    raw_s.insert(raw_s.end(), esc_flag_bytes.begin(), esc_flag_bytes.end());
    raw_s.insert(raw_s.end(), esc_bytes.begin(), esc_bytes.end());

    bool force_sparse = (nz_count == 0 || static_cast<uint64_t>(nz_count) * 20ULL < total);
    bool force_dense = (!force_sparse && static_cast<uint64_t>(nz_count) * 5ULL > total);
    int codec = 0;
    size_t raw_size = raw_s.size();
    std::vector<uint8_t> comp;
    if (force_sparse) {
        codec = 0;
        comp = zlib_compress6_vec(raw_s.data(), raw_s.size());
    } else {
        std::vector<uint8_t> raw_d((total + 7) / 8, 0);
        for (size_t i = 0; i < nz_idx.size(); ++i) {
            uint32_t ix = nz_idx[i];
            raw_d[ix >> 3] |= static_cast<uint8_t>(1u << (ix & 7));
        }
        raw_d.insert(raw_d.end(), sign_bytes.begin(), sign_bytes.end());
        raw_d.insert(raw_d.end(), esc_flag_bytes.begin(), esc_flag_bytes.end());
        raw_d.insert(raw_d.end(), esc_bytes.begin(), esc_bytes.end());
        if (force_dense) {
            codec = 1;
            raw_size = raw_d.size();
            comp = zlib_compress6_vec(raw_d.data(), raw_d.size());
        } else {
            std::vector<uint8_t> comp_s = zlib_compress6_vec(raw_s.data(), raw_s.size());
            std::vector<uint8_t> comp_d = zlib_compress6_vec(raw_d.data(), raw_d.size());
            if (comp_s.size() <= comp_d.size()) {
                codec = 0;
                raw_size = raw_s.size();
                comp = std::move(comp_s);
            } else {
                codec = 1;
                raw_size = raw_d.size();
                comp = std::move(comp_d);
            }
        }
    }

    uint8_t owner[14] = {'R','a','w','M','a','x','C','o','m','p','a','c','t','\0'};
    uint8_t hd[172];
    std::memset(hd, 0, sizeof(hd));
    std::memcpy(hd, "RMAXBAY2", 8);
    hd[8] = 2;
    hd[9] = static_cast<uint8_t>(predictor);
    hd[10] = static_cast<uint8_t>(sin_id);
    hd[11] = static_cast<uint8_t>(cfa_id);
    hd[12] = static_cast<uint8_t>(is_x7u ? 1 : 0);
    hd[13] = static_cast<uint8_t>(codec);
    wr_u16(hd + 14, 0);
    wr_u32(hd + 16, static_cast<uint32_t>(w));
    wr_u32(hd + 20, static_cast<uint32_t>(h));
    wr_f32(hd + 24, shift_f32);
    wr_u32(hd + 28, nz_count);
    wr_u32(hd + 32, esc_count);
    wr_u32(hd + 36, static_cast<uint32_t>(raw_size));
    wr_u32(hd + 40, static_cast<uint32_t>(comp.size()));
    for (int i = 0; i < 8; ++i) wr_f64(hd + 44 + 8 * i, prm[i]);
    uint8_t csha[32], osha[32];
    parallel_for(2, [&](int which) {
        if (which == 0) sha256_u16le(clean, total, csha);
        else sha256_u16le(orig, total, osha);
    });
    std::memcpy(hd + 108, csha, 32);
    std::memcpy(hd + 140, osha, 32);

    out_payload->clear();
    out_payload->reserve(14 + 172 + comp.size() + 32);
    out_payload->insert(out_payload->end(), owner, owner + 14);
    out_payload->insert(out_payload->end(), hd, hd + 172);
    out_payload->insert(out_payload->end(), comp.begin(), comp.end());
    uint8_t outer[32];
    sha256_one(out_payload->data(), out_payload->size(), outer);
    out_payload->insert(out_payload->end(), outer, outer + 32);
    if (codec_out) *codec_out = codec;
    if (nz_out) *nz_out = nz_count;
    return RAWJXL_OK;
}

// ---------------- Compact Two-Stage RMAXFP16 Payload Packing & Restore ----------------
//
// Format ("RawMaxCompact\0" + "RMAXFP16" header + bucket refinement block + inner RMAXBAY2 + outer SHA-256):
//   Stage 1: Recover exact clean_u16 from IEEE-754 binary16 fp16_bits using exact bucket [L(h), R(h)]:
//     - K(h) <= 1 (clean < 2048, incl. all shadowFloat < 32 DN): round(fp16_to_f32(h) * 65535.0f), 0 bits stored!
//     - h == 0x3C00 (1.0, K=17 saturated highlight bucket): 1-bit is_max bitmap (zlib-compressed) + 4-bit nibbles for non-65535.
//     - Power-of-2 K in {2, 4, 8, 16, 32}: exact log2(K) bits tightly bit-packed in raster order (0 position overhead).
//     - Rare boundary non-pow2 K > 1: raw remainder bytes (zlib-compressed).
//   Stage 2: Embedded standard RMAXBAY2 payload reconstructs orig_u16 from exact clean_u16 with SHA-256 verification.
// Achieves ~28-42% smaller FP16 payload than naive RMAXBAY2 on rounded FP16, within ~0.5% of the Shannon limit.

constexpr uint16_t kFp16One = 0x3C00u;
constexpr uint32_t kZlibFlagBit = 0x80000000u;

int pack_recovery_fp16_cpp(const uint16_t* fp16_bits, const uint16_t* clean_u16,
                           int w, int h,
                           const std::vector<uint8_t>& inner_rmax2_payload,
                           std::vector<uint8_t>* out_payload) {
    const size_t total = static_cast<size_t>(w) * h;
    if (w < 4 || (w & 1) || h < 2 || (h & 1) || total > (1ull << 26)) return RAWJXL_ERR_INVALID_ARG;
    const Fp16BucketLut& lut = get_fp16_bucket_lut();

    uint32_t multi_count = 0;
    uint32_t sat_count = 0;
    uint32_t sat_nonmax_count = 0;
    uint64_t pow2_total_bits = 0;
    uint32_t other_count = 0;

    // Pass 1: parallel validate invariant & compute exact per-chunk stream sizes, concurrently with fp16_sha!
    const int nchunks = 32;
    const size_t chunk_sz = (total + nchunks - 1) / nchunks;
    struct ChunkCounts {
        uint32_t multi = 0, sat = 0, sat_nonmax = 0, other = 0;
        uint64_t pow2_bits = 0;
        int bad = 0;
    };
    std::vector<ChunkCounts> cc(nchunks);
    uint8_t fp16_sha[32];
    parallel_for(nchunks + 1, [&](int ci) {
        if (ci == nchunks) {
            sha256_u16le(fp16_bits, total, fp16_sha);
            return;
        }
        size_t a = static_cast<size_t>(ci) * chunk_sz;
        size_t b = std::min(total, a + chunk_sz);
        ChunkCounts c{};
        for (size_t i = a; i < b; ++i) {
            uint16_t hb = fp16_bits[i];
            uint16_t cu = clean_u16[i];
            uint8_t k = lut.count[hb];
            if (k <= 1) {
                if (lut.fp16_to_u16[hb] != static_cast<int32_t>(cu)) { c.bad = 1; break; }
            } else {
                int32_t lo = lut.lo[hb], hi = lut.hi[hb];
                if (static_cast<int32_t>(cu) < lo || static_cast<int32_t>(cu) > hi) { c.bad = 1; break; }
                ++c.multi;
                if (hb == kFp16One) {
                    ++c.sat;
                    if (cu != 65535u) ++c.sat_nonmax;
                } else if (lut.bits[hb] > 0) {
                    c.pow2_bits += lut.bits[hb];
                } else {
                    ++c.other;
                }
            }
        }
        cc[ci] = c;
    });
    for (int ci = 0; ci < nchunks; ++ci) {
        if (cc[ci].bad) return RAWJXL_ERR_FORMAT;
        multi_count += cc[ci].multi;
        sat_count += cc[ci].sat;
        sat_nonmax_count += cc[ci].sat_nonmax;
        pow2_total_bits += cc[ci].pow2_bits;
        other_count += cc[ci].other;
    }

    const size_t sat_mask_raw_len = (static_cast<size_t>(sat_count) + 7u) / 8u;
    const size_t sat_nibble_len = (static_cast<size_t>(sat_nonmax_count) + 1u) / 2u;
    const size_t pow2_bytes_len = static_cast<size_t>((pow2_total_bits + 7ull) / 8ull);

    struct ChunkStreams {
        std::vector<uint8_t> sat_mask;
        std::vector<uint8_t> sat_nib;
        std::vector<uint8_t> pow2;
        std::vector<uint8_t> other;
    };
    std::vector<ChunkStreams> cstreams(nchunks);

    // Pass 2: parallel per-chunk bit-packed emission, then deterministic bit-stitch (~1ms for 1.5MB).
    parallel_for(nchunks, [&](int ci) {
        const ChunkCounts& c = cc[ci];
        if (c.multi == 0) return;
        ChunkStreams& cs = cstreams[ci];
        cs.sat_mask.assign((static_cast<size_t>(c.sat) + 7u) / 8u, 0);
        cs.sat_nib.assign((static_cast<size_t>(c.sat_nonmax) + 1u) / 2u, 0);
        cs.pow2.assign(static_cast<size_t>((c.pow2_bits + 7ull) / 8ull), 0);
        cs.other.reserve(c.other);

        size_t a = static_cast<size_t>(ci) * chunk_sz;
        size_t b = std::min(total, a + chunk_sz);
        uint32_t si = 0, sni = 0;
        uint64_t bit_acc = 0;
        int acc_bits = 0;
        size_t pow2_pos = 0;
        for (size_t i = a; i < b; ++i) {
            uint16_t hb = fp16_bits[i];
            uint8_t k = lut.count[hb];
            if (k <= 1) continue;
            uint32_t rem = static_cast<uint32_t>(static_cast<int32_t>(clean_u16[i]) - lut.lo[hb]);
            if (hb == kFp16One) {
                if (clean_u16[i] == 65535u) {
                    cs.sat_mask[si >> 3] |= static_cast<uint8_t>(1u << (si & 7));
                } else {
                    uint8_t nib = static_cast<uint8_t>(rem & 0x0Fu);
                    if ((sni & 1u) == 0) cs.sat_nib[sni >> 1] = nib;
                    else cs.sat_nib[sni >> 1] |= static_cast<uint8_t>(nib << 4);
                    ++sni;
                }
                ++si;
            } else if (lut.bits[hb] > 0) {
                uint8_t nb = lut.bits[hb];
                bit_acc |= (static_cast<uint64_t>(rem) << acc_bits);
                acc_bits += nb;
                while (acc_bits >= 8) {
                    cs.pow2[pow2_pos++] = static_cast<uint8_t>(bit_acc & 0xFFu);
                    bit_acc >>= 8;
                    acc_bits -= 8;
                }
            } else {
                cs.other.push_back(static_cast<uint8_t>(rem));
            }
        }
        if (acc_bits > 0) {
            cs.pow2[pow2_pos++] = static_cast<uint8_t>(bit_acc & 0xFFu);
        }
    });

    auto append_bits = [](std::vector<uint8_t>& dst, uint64_t& bit_pos, const uint8_t* src, uint64_t nbits) {
        if (nbits == 0) return;
        const size_t full_bytes = static_cast<size_t>(nbits >> 3);
        const unsigned rem_bits = static_cast<unsigned>(nbits & 7u);
        const unsigned shift = static_cast<unsigned>(bit_pos & 7u);
        const size_t dp = static_cast<size_t>(bit_pos >> 3);
        if (shift == 0) {
            if (full_bytes > 0) std::memcpy(dst.data() + dp, src, full_bytes);
            if (rem_bits > 0) dst[dp + full_bytes] = static_cast<uint8_t>(src[full_bytes] & ((1u << rem_bits) - 1u));
        } else {
            const unsigned rshift = 8u - shift;
            for (size_t k = 0; k < full_bytes; ++k) {
                uint8_t v = src[k];
                dst[dp + k] |= static_cast<uint8_t>(v << shift);
                dst[dp + k + 1] = static_cast<uint8_t>(v >> rshift);
            }
            if (rem_bits > 0) {
                uint8_t v = static_cast<uint8_t>(src[full_bytes] & ((1u << rem_bits) - 1u));
                dst[dp + full_bytes] |= static_cast<uint8_t>(v << shift);
                if (shift + rem_bits > 8u) dst[dp + full_bytes + 1] = static_cast<uint8_t>(v >> rshift);
            }
        }
        bit_pos += nbits;
    };

    std::vector<uint8_t> sat_mask_raw(sat_mask_raw_len, 0);
    std::vector<uint8_t> sat_nibbles(sat_nibble_len, 0);
    std::vector<uint8_t> pow2_bytes(pow2_bytes_len, 0);
    std::vector<uint8_t> other_raw;
    other_raw.reserve(other_count);
    uint64_t sat_bit_pos = 0, nib_bit_pos = 0, pow2_bit_pos = 0;
    for (int ci = 0; ci < nchunks; ++ci) {
        const ChunkCounts& c = cc[ci];
        if (c.multi == 0) continue;
        const ChunkStreams& cs = cstreams[ci];
        append_bits(sat_mask_raw, sat_bit_pos, cs.sat_mask.data(), c.sat);
        append_bits(sat_nibbles, nib_bit_pos, cs.sat_nib.data(), uint64_t(c.sat_nonmax) * 4ull);
        append_bits(pow2_bytes, pow2_bit_pos, cs.pow2.data(), c.pow2_bits);
        if (!cs.other.empty()) other_raw.insert(other_raw.end(), cs.other.begin(), cs.other.end());
    }

    // Compress sat_mask and other_raw with zlib only when strictly smaller (never expand).
    std::vector<uint8_t> sat_mask_out;
    uint32_t sat_mask_len_field = 0;
    if (!sat_mask_raw.empty()) {
        std::vector<uint8_t> z = zlib_compress6_vec(sat_mask_raw.data(), sat_mask_raw.size());
        if (z.size() < sat_mask_raw.size()) {
            sat_mask_len_field = static_cast<uint32_t>(z.size()) | kZlibFlagBit;
            sat_mask_out = std::move(z);
        } else {
            sat_mask_len_field = static_cast<uint32_t>(sat_mask_raw.size());
            sat_mask_out = std::move(sat_mask_raw);
        }
    }

    std::vector<uint8_t> other_out;
    uint32_t other_len_field = 0;
    if (!other_raw.empty()) {
        std::vector<uint8_t> z = zlib_compress6_vec(other_raw.data(), other_raw.size());
        if (z.size() < other_raw.size()) {
            other_len_field = static_cast<uint32_t>(z.size()) | kZlibFlagBit;
            other_out = std::move(z);
        } else {
            other_len_field = static_cast<uint32_t>(other_raw.size());
            other_out = std::move(other_raw);
        }
    }

    const size_t bucket_size = 24u + sat_mask_out.size() + sat_nibbles.size() + pow2_bytes.size() + other_out.size();
    if (bucket_size > 0x7FFFFFFFu || inner_rmax2_payload.size() > 0x7FFFFFFFu) return RAWJXL_ERR_TOO_LARGE;

    uint8_t owner[14] = {'R','a','w','M','a','x','C','o','m','p','a','c','t','\0'};
    uint8_t hd[64];
    std::memset(hd, 0, sizeof(hd));
    std::memcpy(hd, "RMAXFP16", 8);
    hd[8] = 1; // version
    hd[9] = 0; // flags
    wr_u16(hd + 10, 0);
    wr_u32(hd + 12, static_cast<uint32_t>(w));
    wr_u32(hd + 16, static_cast<uint32_t>(h));
    wr_u32(hd + 20, multi_count);
    wr_u32(hd + 24, static_cast<uint32_t>(bucket_size));
    wr_u32(hd + 28, static_cast<uint32_t>(inner_rmax2_payload.size()));
    std::memcpy(hd + 32, fp16_sha, 32);

    uint8_t bhd[24];
    wr_u32(bhd + 0, sat_count);
    wr_u32(bhd + 4, sat_mask_len_field);
    wr_u32(bhd + 8, sat_nonmax_count);
    wr_u32(bhd + 12, static_cast<uint32_t>(pow2_bytes_len));
    wr_u32(bhd + 16, other_count);
    wr_u32(bhd + 20, other_len_field);

    out_payload->clear();
    out_payload->reserve(14u + 64u + bucket_size + inner_rmax2_payload.size() + 32u);
    out_payload->insert(out_payload->end(), owner, owner + 14);
    out_payload->insert(out_payload->end(), hd, hd + 64);
    out_payload->insert(out_payload->end(), bhd, bhd + 24);
    out_payload->insert(out_payload->end(), sat_mask_out.begin(), sat_mask_out.end());
    out_payload->insert(out_payload->end(), sat_nibbles.begin(), sat_nibbles.end());
    out_payload->insert(out_payload->end(), pow2_bytes.begin(), pow2_bytes.end());
    out_payload->insert(out_payload->end(), other_out.begin(), other_out.end());
    out_payload->insert(out_payload->end(), inner_rmax2_payload.begin(), inner_rmax2_payload.end());
    uint8_t outer[32];
    sha256_one(out_payload->data(), out_payload->size(), outer);
    out_payload->insert(out_payload->end(), outer, outer + 32);
    return RAWJXL_OK;
}

int32_t restore_fp16_impl(const uint16_t* fp16_bits, uint16_t* out_orig,
                          uint32_t width, uint32_t height,
                          const uint8_t* payload, size_t payload_size,
                          char* out_sha_hex, const uint16_t* pre_guess = nullptr) {
    if (out_sha_hex) out_sha_hex[0] = '\0';
    if (!fp16_bits || !out_orig || !payload || payload_size < 32) return RAWJXL_ERR_INVALID_ARG;
    if (width < 4 || height < 2 || (width & 1u) || (height & 1u)) return RAWJXL_ERR_INVALID_ARG;
    uint64_t total64 = uint64_t(width) * uint64_t(height);
    if (total64 > (1ull << 26)) return RAWJXL_ERR_INVALID_ARG;
    const size_t total = static_cast<size_t>(total64);

    // Check if payload is RMAXFP16 (with or without "RawMaxCompact\0" prefix)
    std::vector<uint8_t> normalized;
    const uint8_t* data = payload;
    size_t n = payload_size;
    bool is_rmaxfp16 = false;
    if (n >= 14 + 64 + 32 && std::memcmp(data, "RawMaxCompact\0", 14) == 0 &&
        std::memcmp(data + 14, "RMAXFP16", 8) == 0) {
        is_rmaxfp16 = true;
    } else if (n >= 64 + 32 && std::memcmp(data, "RMAXFP16", 8) == 0) {
        normalized.reserve(14 + n);
        static const uint8_t kOwner[14] = {'R','a','w','M','a','x','C','o','m','p','a','c','t','\0'};
        normalized.insert(normalized.end(), kOwner, kOwner + 14);
        normalized.insert(normalized.end(), data, data + n);
        data = normalized.data();
        n = normalized.size();
        is_rmaxfp16 = true;
    }

    if (!is_rmaxfp16) {
        // Legacy RMAXBAY1/RMAXBAY2 on FP16: convert fp16 -> round(f32 * 65535) then delegate to restore_impl.
        std::vector<uint16_t> q(total);
        for (size_t i = 0; i < total; ++i) {
            float v = fp16_to_f32(fp16_bits[i]) * 65535.0f;
            if (!std::isfinite(v) || v < -0.5f || v > 65535.5f) return RAWJXL_ERR_FORMAT;
            q[i] = static_cast<uint16_t>(std::min(std::max(std::nearbyint(v), 0.0f), 65535.0f));
        }
        return restore_impl(q.data(), out_orig, width, height, payload, payload_size, out_sha_hex);
    }

    // Verify outer SHA-256 and FP16 image SHA-256 in parallel!
    const uint8_t* hd = data + 14;
    uint8_t ver = hd[8], flags = hd[9];
    uint16_t res = rd_u16(hd + 10);
    uint32_t w = rd_u32(hd + 12), h = rd_u32(hd + 16);
    uint32_t multi_count = rd_u32(hd + 20);
    uint32_t bucket_size = rd_u32(hd + 24);
    uint32_t inner_size = rd_u32(hd + 28);
    const uint8_t* expect_fp16_sha = hd + 32;

    if (ver != 1 || flags != 0 || res != 0 || w != width || h != height) return RAWJXL_ERR_FORMAT;
    if (bucket_size < 24 || inner_size < 172) return RAWJXL_ERR_FORMAT;
    if (uint64_t(14 + 64) + bucket_size + inner_size + 32ull != uint64_t(n)) return RAWJXL_ERR_FORMAT;

    uint8_t outer_calc[32], calc_fp16_sha[32];
    parallel_for(2, [&](int which) {
        if (which == 0) sha256_one(data, n - 32, outer_calc);
        else sha256_u16le(fp16_bits, total, calc_fp16_sha);
    });
    if (std::memcmp(outer_calc, data + n - 32, 32) != 0) return RAWJXL_ERR_DIGEST;
    if (std::memcmp(calc_fp16_sha, expect_fp16_sha, 32) != 0) return RAWJXL_ERR_DIGEST;

    const uint8_t* bblk = data + 14 + 64;
    uint32_t sat_count = rd_u32(bblk + 0);
    uint32_t sat_mask_field = rd_u32(bblk + 4);
    uint32_t sat_nonmax_count = rd_u32(bblk + 8);
    uint32_t pow2_bytes_len = rd_u32(bblk + 12);
    uint32_t other_count = rd_u32(bblk + 16);
    uint32_t other_field = rd_u32(bblk + 20);

    bool sat_mask_zlib = (sat_mask_field & kZlibFlagBit) != 0;
    uint32_t sat_mask_stored = sat_mask_field & ~kZlibFlagBit;
    bool other_zlib = (other_field & kZlibFlagBit) != 0;
    uint32_t other_stored = other_field & ~kZlibFlagBit;
    size_t sat_nibble_len = (static_cast<size_t>(sat_nonmax_count) + 1u) / 2u;

    if (uint64_t(24) + sat_mask_stored + sat_nibble_len + pow2_bytes_len + other_stored != uint64_t(bucket_size)) {
        return RAWJXL_ERR_FORMAT;
    }

    size_t pos = 24;
    const uint8_t* sat_mask_ptr = bblk + pos; pos += sat_mask_stored;
    const uint8_t* sat_nib_ptr = bblk + pos;  pos += sat_nibble_len;
    const uint8_t* pow2_ptr = bblk + pos;     pos += pow2_bytes_len;
    const uint8_t* other_ptr = bblk + pos;    pos += other_stored;

    const size_t sat_mask_raw_len = (static_cast<size_t>(sat_count) + 7u) / 8u;
    std::vector<uint8_t> sat_mask_buf;
    if (sat_count > 0) {
        if (sat_mask_zlib) {
            if (!zlib_decompress_exact(sat_mask_ptr, sat_mask_stored, &sat_mask_buf, sat_mask_raw_len))
                return RAWJXL_ERR_FORMAT;
        } else {
            if (sat_mask_stored != sat_mask_raw_len) return RAWJXL_ERR_FORMAT;
            sat_mask_buf.assign(sat_mask_ptr, sat_mask_ptr + sat_mask_stored);
        }
    } else if (sat_mask_stored != 0) {
        return RAWJXL_ERR_FORMAT;
    }

    std::vector<uint8_t> other_buf;
    if (other_count > 0) {
        if (other_zlib) {
            if (!zlib_decompress_exact(other_ptr, other_stored, &other_buf, other_count))
                return RAWJXL_ERR_FORMAT;
        } else {
            if (other_stored != other_count) return RAWJXL_ERR_FORMAT;
            other_buf.assign(other_ptr, other_ptr + other_stored);
        }
    } else if (other_stored != 0) {
        return RAWJXL_ERR_FORMAT;
    }

    // Stage 1: Reconstruct exact clean_u16 directly into out_orig (aliasing safe when out_orig != fp16_bits;
    // eliminates 100 MB temporary buffer allocation and single-threaded zero-fill).
    const Fp16BucketLut& lut = get_fp16_bucket_lut();
    std::vector<uint16_t> clean_tmp;
    uint16_t* clean_u16 = out_orig;
    if (out_orig == fp16_bits) {
        clean_tmp.resize(total);
        clean_u16 = clean_tmp.data();
    }
    uint32_t seen_multi = 0, si = 0, sni = 0, oi = 0;
    uint64_t bit_pos = 0;
    const uint64_t max_bits = uint64_t(pow2_bytes_len) * 8ull;

    for (size_t i = 0; i < total; ++i) {
        uint16_t hb = fp16_bits[i];
        uint8_t k = lut.count[hb];
        if (k <= 1) {
            int32_t v = lut.fp16_to_u16[hb];
            if (v < 0) return RAWJXL_ERR_FORMAT;
            clean_u16[i] = static_cast<uint16_t>(v);
        } else {
            ++seen_multi;
            int32_t lo = lut.lo[hb], hi = lut.hi[hb];
            if (hb == kFp16One) {
                if (si >= sat_count) return RAWJXL_ERR_FORMAT;
                bool is_max = ((sat_mask_buf[si >> 3] >> (si & 7)) & 1u) != 0;
                ++si;
                if (is_max) {
                    clean_u16[i] = 65535u;
                } else {
                    if (sni >= sat_nonmax_count) return RAWJXL_ERR_FORMAT;
                    uint8_t byte_v = sat_nib_ptr[sni >> 1];
                    uint32_t rem = (sni & 1u) ? ((byte_v >> 4) & 0x0Fu) : (byte_v & 0x0Fu);
                    ++sni;
                    int32_t val = lo + static_cast<int32_t>(rem);
                    if (val < lo || val > hi) return RAWJXL_ERR_FORMAT;
                    clean_u16[i] = static_cast<uint16_t>(val);
                }
            } else if (lut.bits[hb] > 0) {
                uint8_t nb = lut.bits[hb];
                if (bit_pos + nb > max_bits) return RAWJXL_ERR_FORMAT;
                size_t bp = static_cast<size_t>(bit_pos >> 3);
                unsigned bo = static_cast<unsigned>(bit_pos & 7u);
                uint32_t word = pow2_ptr[bp];
                if (bo + nb > 8u && bp + 1u < pow2_bytes_len) word |= static_cast<uint32_t>(pow2_ptr[bp + 1u]) << 8;
                uint32_t rem = (word >> bo) & ((1u << nb) - 1u);
                bit_pos += nb;
                int32_t val = lo + static_cast<int32_t>(rem);
                if (val < lo || val > hi) return RAWJXL_ERR_FORMAT;
                clean_u16[i] = static_cast<uint16_t>(val);
            } else {
                if (oi >= other_count) return RAWJXL_ERR_FORMAT;
                uint32_t rem = other_buf[oi++];
                int32_t val = lo + static_cast<int32_t>(rem);
                if (val < lo || val > hi) return RAWJXL_ERR_FORMAT;
                clean_u16[i] = static_cast<uint16_t>(val);
            }
        }
    }

    if (seen_multi != multi_count || si != sat_count || sni != sat_nonmax_count || oi != other_count ||
        ((bit_pos + 7ull) / 8ull) != pow2_bytes_len) {
        return RAWJXL_ERR_FORMAT;
    }

    // Stage 2: Delegate exact clean_u16 -> orig_u16 to standard RMAXBAY2 restorer (verifies clean_sha + orig_sha).
    const uint8_t* inner_ptr = data + 14 + 64 + bucket_size;
    return restore_impl(clean_u16, out_orig, width, height, inner_ptr, inner_size, out_sha_hex, pre_guess);
}

std::string to_lower_ascii(std::string s) {
    for (char& c : s) if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
    return s;
}

std::string detect_gen_cpp(const char* make_s, const char* model_s, const char* ucm_s) {
    std::string make = to_lower_ascii(make_s ? make_s : "");
    std::string model = to_lower_ascii(model_s ? model_s : "");
    std::string uniq = to_lower_ascii(ucm_s ? ucm_s : "");
    std::string hay = model + " | " + uniq;
    auto has = [&](const char* sub) { return hay.find(sub) != std::string::npos; };

    bool is_oppo_family = (make == "oppo" || make == "oneplus" || make == "realme" || make.empty() ||
                           has("oppo") || has("oneplus") || has("realme"));
    if (!is_oppo_family) return "OTHER";

    if (has("find x9 ultra") || has("pma110") || has("pma120")) return "X9U";
    if (has("find x8 ultra") || has("pkj110")) return "X8U";
    if (has("find x7 ultra") || has("phy110")) return "X7U";
    if (has("find x9s pro") || has("pme110")) return "X9sPro";
    if (has("find x9 pro")) return "X9Pro";
    if (has("find x9s")) return "X9s";
    if ((has("find x9") && !has("pro") && !has("ultra")) || has("plj110")) return "X9";
    // Any other OPPO / OnePlus / Realme (or unlabeled) RAW enters cross-device auto detection
    // (auto noise-field selection + strict held-out RGB fit; falls back cleanly to passthrough if absent).
    if (make == "oppo" || make == "oneplus" || make == "realme" || has("oppo") || has("oneplus") || has("realme") || has("find ")) {
        return "AUTO";
    }
    if (make.empty() && model.empty() && uniq.empty()) return "AUTO";
    return "OTHER";
}

int cfa_str_to_id(const char* s) {
    if (!s) return -1;
    static const char* names[4] = {"RGGB", "GRBG", "GBRG", "BGGR"};
    for (int i = 0; i < 4; ++i) if (std::strcmp(s, names[i]) == 0) return i;
    return -1;
}

struct CoreParams {
    int mode = 0, predictor = 0, sin_id = 0, cfa_id = 0;
    bool is_x7u = false;
    float shift_f32 = 0.0f;
    double params[8] = {0};
    std::string profile_tag;
    double correlation = 0.0;
};

struct StageTimes {
    double shift_ms = 0.0, profile_ms = 0.0, inverse_ms = 0.0, floor_ms = 0.0, field_ms = 0.0, pack_ms = 0.0, verify_ms = 0.0, total_ms = 0.0;
};
int oppo_denoise_core_cpp(const uint16_t* orig, uint16_t* out_clean, int w, int h,
                          const std::string& gen, double focal_mm, uint32_t wl, bool zero_bl,
                          int cfa_id, int force_branch, bool use_hw_sin,
                          CoreParams* cp, StageTimes* st, uint64_t* floor_touched_out,
                          std::vector<uint16_t>* out_fp16_bits = nullptr) {
    // times_ms: [0]=shift, [1]=model(included in shift), [2]=profile, [3]=inverse, [4]=floor/refine(in field/pack), [5]=pack
    const char* cfa_names[4] = {"RGGB", "GRBG", "GBRG", "BGGR"};
    const char* cfa = cfa_names[cfa_id];
    cp->cfa_id = cfa_id;
    size_t npx = static_cast<size_t>(w) * h;
    cp->is_x7u = false;
    *floor_touched_out = 0;
    if (out_fp16_bits) out_fp16_bits->clear();

    auto lossless_fallback = [&](int reason) {
        std::memcpy(out_clean, orig, npx * sizeof(uint16_t));
        if (out_fp16_bits) out_fp16_bits->clear();
        cp->mode = 0; cp->predictor = 0; cp->sin_id = 0; cp->is_x7u = false;
        cp->shift_f32 = 0.0f;
        std::memset(cp->params, 0, sizeof(cp->params));
        cp->profile_tag.clear();
        return reason;
    };

    bool small_size = (static_cast<int64_t>(w) * h < 2000000 || static_cast<int64_t>(w) * h > (1LL << 26));
    bool is_calibrated = (gen == "X7U" || gen == "X8U" || gen == "X9" || gen == "X9U");
    bool is_auto_cross = (gen == "AUTO" || gen == "X9sPro" || gen == "X9Pro" || gen == "X9s");
    bool gen_supported = is_calibrated || is_auto_cross;
    if (force_branch == 0 && (small_size || !gen_supported)) {
        return lossless_fallback(small_size ? 1 : 2);
    }

    bool run_x7u = (gen == "X7U" || force_branch == 3) && force_branch != 1 && force_branch != 2;
    if (run_x7u) {
        if (force_branch == 0 && !zero_bl) return lossless_fallback(3);
        double t0 = fwd_now_ms();
        auto vx = verify_x7u_phase_cpp(orig, w, h);
        st->shift_ms += fwd_now_ms() - t0;
        cp->correlation = vx.second;
        if (!vx.first && force_branch == 0) return lossless_fallback(4);
        std::vector<std::string> choices = lens_candidates_4gen(gen, focal_mm, wl);
        float prof[6];
        double tp0 = fwd_now_ms();
        bool okp = profile_for_frame_4gen_cpp(orig, w, h, 0.0f, choices, cfa, FMode::X7u750, true, prof, &cp->profile_tag);
        st->profile_ms += fwd_now_ms() - tp0;
        if (okp) {
            double ti0 = fwd_now_ms();
            std::vector<uint16_t> clean_tmp;
            double f0_ms = st->floor_ms;
            invert_profile_cfa_cpp(orig, w, h, 0.0f, prof, cfa, 3, true, &clean_tmp, floor_touched_out, &st->floor_ms,
                                   out_fp16_bits ? cfa_id : -1, out_fp16_bits);
            std::memcpy(out_clean, clean_tmp.data(), npx * sizeof(uint16_t));
            st->inverse_ms += (fwd_now_ms() - ti0) - (st->floor_ms - f0_ms);
            cp->mode = 1; cp->predictor = 1; cp->sin_id = 3; cp->is_x7u = true; cp->shift_f32 = 0.0f;
            for (int i = 0; i < 6; ++i) cp->params[i] = static_cast<double>(prof[i]);
            cp->params[6] = cp->params[7] = 0.0;
            return 0;
        }
        return lossless_fallback(4);
    }

    // Uncalibrated cross-device OPPO models require zero black level for the synthetic RGB noise model.
    if (is_auto_cross && force_branch == 0 && !zero_bl) {
        return lossless_fallback(3);
    }

    double ts0 = fwd_now_ms();
    double corrs[3] = {0, 0, 0};
    auto sel = select_phase_and_sin_model_cpp(orig, w, h, gen_supported ? gen : "OTHER", use_hw_sin, corrs);
    st->shift_ms += fwd_now_ms() - ts0;
    double shift_d = sel.first;
    FMode sin_mode = sel.second;
    double max_corr = std::max({corrs[0], corrs[1], corrs[2]});
    cp->correlation = max_corr;
    if (force_branch == 0 && max_corr < 0.08) return lossless_fallback(5);

    float shift_f32 = static_cast<float>(shift_d);
    bool want_profile = (force_branch != 2) && (zero_bl || force_branch == 1);
    if (want_profile) {
        // Known calibrated devices try preset matching first then frame fit;
        // cross-device uncalibrated models always pass empty choices and require held-out frame RGB fit.
        std::vector<std::string> choices = is_calibrated ? lens_candidates_4gen(gen, focal_mm, wl) : std::vector<std::string>{};
        float prof[6];
        std::string tag;
        double tp0 = fwd_now_ms();
        bool okp = profile_for_frame_4gen_cpp(orig, w, h, shift_f32, choices, cfa, sin_mode, false, prof, &tag);
        st->profile_ms += fwd_now_ms() - tp0;
        if (okp) {
            double ti0 = fwd_now_ms();
            std::vector<uint16_t> clean_tmp;
            double f0_ms = st->floor_ms;
            invert_profile_cfa_cpp(orig, w, h, shift_f32, prof, cfa, fmode_to_sin_id(sin_mode), false, &clean_tmp, floor_touched_out, &st->floor_ms,
                                   out_fp16_bits ? cfa_id : -1, out_fp16_bits);
            std::memcpy(out_clean, clean_tmp.data(), npx * sizeof(uint16_t));
            st->inverse_ms += (fwd_now_ms() - ti0) - (st->floor_ms - f0_ms);
            cp->mode = 1; cp->predictor = 1; cp->sin_id = fmode_to_sin_id(sin_mode); cp->is_x7u = false; cp->shift_f32 = shift_f32;
            for (int i = 0; i < 6; ++i) cp->params[i] = static_cast<double>(prof[i]);
            cp->params[6] = cp->params[7] = 0.0;
            cp->profile_tag = tag;
            return 0;
        }
    }

    // For uncalibrated cross-device models, require held-out RGB fit; never fall through to field predictor=0.
    if (is_auto_cross && force_branch == 0) {
        return lossless_fallback(6);
    }

    // Field predictor=0 path (stage timings)
    double tf0 = fwd_now_ms();
    std::vector<uint16_t> clean_tmp;
    double shot[4] = {0}, rd[4] = {0};
    field_denoise_cpp(orig, w, h, sin_mode, shift_f32, cfa, is_calibrated ? gen : "OTHER", zero_bl, &clean_tmp, shot, rd);
    std::memcpy(out_clean, clean_tmp.data(), npx * sizeof(uint16_t));
    st->field_ms += fwd_now_ms() - tf0;
    cp->mode = 2; cp->predictor = 0; cp->sin_id = fmode_to_sin_id(sin_mode); cp->is_x7u = false; cp->shift_f32 = shift_f32;
    for (int i = 0; i < 4; ++i) cp->params[i] = shot[i];
    for (int i = 0; i < 4; ++i) cp->params[4 + i] = rd[i];
    cp->profile_tag.clear();
    return 0;
}

int oppo_denoise_entry_cpp(const uint16_t* orig, uint16_t* out_clean, uint32_t width, uint32_t height,
                           const rawjxl_oppo_denoise_options* opt, uint8_t** out_payload, size_t* out_payload_size,
                           rawjxl_oppo_denoise_info* info,
                           bool want_fp16 = false, int32_t* out_is_fp16 = nullptr) {
    const double t_start = fwd_now_ms();
    if (out_is_fp16) *out_is_fp16 = 0;
    if (width < 4 || height < 2 || (width & 1u) || (height & 1u) || uint64_t(width) * height > (1ull << 26)) {
        set_core_error("rawjxl_oppo_denoise: dimensions must satisfy even w>=4, even h>=2, w*h<=2^26");
        return RAWJXL_ERR_INVALID_ARG;
    }
    const int w = static_cast<int>(width), h = static_cast<int>(height);
    const size_t npx = size_t(width) * height;

    const char* make_s = opt ? opt->make : nullptr;
    const char* model_s = opt ? opt->model : nullptr;
    const char* ucm_s = opt ? opt->unique_camera_model : nullptr;
    std::string gen = (opt && opt->force_gen && opt->force_gen[0]) ? std::string(opt->force_gen)
                                                                     : detect_gen_cpp(make_s, model_s, ucm_s);
    double focal_mm = opt ? opt->focal_mm : 0.0;
    uint32_t wl = opt ? opt->white_level : 0;
    bool zero_bl = opt ? (opt->zero_black_level != 0) : true;
    int cfa_id = 0;
    if (opt) {
        cfa_id = opt->cfa_id;
        if (cfa_id < 0 || cfa_id > 3) {
            int from_str = cfa_str_to_id(opt->cfa_pattern);
            cfa_id = (from_str >= 0) ? from_str : 0;
        }
    }
    int force_branch = (opt && opt->force_branch >= 0 && opt->force_branch <= 3) ? opt->force_branch : 0;
    bool use_hw_sin = !(opt && opt->disable_hw_sin != 0);
    bool skip_verify = (opt && opt->skip_self_verify != 0);

    rawjxl_oppo_denoise_info local_info;
    std::memset(&local_info, 0, sizeof(local_info));
    std::snprintf(local_info.gen, sizeof(local_info.gen), "%s", gen.c_str());

    CoreParams cp;
    cp.cfa_id = cfa_id;
    StageTimes st;
    uint64_t floor_touched = 0;
    std::vector<uint16_t> clean_vec(npx, 0);
    std::vector<uint16_t> fp16_vec;

    int fb_reason = oppo_denoise_core_cpp(orig, clean_vec.data(), w, h, gen, focal_mm, wl, zero_bl,
                                         cfa_id, force_branch, use_hw_sin, &cp, &st, &floor_touched,
                                         want_fp16 ? &fp16_vec : nullptr);

    const bool produce_fp16 = want_fp16 && (cp.mode == 1) && (fp16_vec.size() == npx);
    bool active_fp16 = false;

    std::vector<uint8_t> payload;
    double tp0 = fwd_now_ms();
    int codec = 0;
    uint32_t nz_count = 0;
    std::vector<uint16_t> guess_reuse;
    guess_reuse.reserve(npx);
    int rc_pack = pack_recovery_v2_cpp(orig, clean_vec.data(), w, h, cp.predictor, cp.sin_id, cfa_id, cp.is_x7u,
                                       cp.shift_f32, cp.params, &payload, &codec, &nz_count, &guess_reuse);
    if (rc_pack == RAWJXL_OK && produce_fp16) {
        std::vector<uint8_t> fp16_payload;
        int rc_fp = pack_recovery_fp16_cpp(fp16_vec.data(), clean_vec.data(), w, h, payload, &fp16_payload);
        if (rc_fp == RAWJXL_OK) {
            payload = std::move(fp16_payload);
            active_fp16 = true;
        }
    }
    if (rc_pack != RAWJXL_OK) {
        std::memcpy(clean_vec.data(), orig, npx * sizeof(uint16_t));
        fp16_vec.clear();
        active_fp16 = false;
        cp.mode = 0; cp.predictor = 0; cp.sin_id = 0; cp.is_x7u = false; cp.shift_f32 = 0.0f;
        std::memset(cp.params, 0, sizeof(cp.params));
        cp.profile_tag.clear();
        fb_reason = 7;
        rc_pack = pack_recovery_v2_cpp(orig, clean_vec.data(), w, h, 0, 0, cfa_id, false, 0.0f, cp.params,
                                       &payload, &codec, &nz_count, &guess_reuse);
        if (rc_pack != RAWJXL_OK) {
            set_core_error("pack_recovery_v2 failed");
            return rc_pack;
        }
    }
    st.pack_ms = fwd_now_ms() - tp0;

    double tv0 = fwd_now_ms();
    if (!skip_verify) {
        std::vector<uint16_t> verify_buf(npx);
        int vrc = active_fp16
            ? restore_fp16_impl(fp16_vec.data(), verify_buf.data(), width, height, payload.data(), payload.size(), nullptr, guess_reuse.data())
            : restore_impl(clean_vec.data(), verify_buf.data(), width, height, payload.data(), payload.size(), nullptr, guess_reuse.data());
        if (vrc != RAWJXL_OK || std::memcmp(verify_buf.data(), orig, npx * sizeof(uint16_t)) != 0) {
            std::memcpy(clean_vec.data(), orig, npx * sizeof(uint16_t));
            fp16_vec.clear();
            active_fp16 = false;
            cp.mode = 0; cp.predictor = 0; cp.sin_id = 0; cp.is_x7u = false; cp.shift_f32 = 0.0f;
            std::memset(cp.params, 0, sizeof(cp.params));
            cp.profile_tag.clear();
            fb_reason = 7;
            double fparams[8] = {0};
            rc_pack = pack_recovery_v2_cpp(orig, clean_vec.data(), w, h, 0, 0, cfa_id, false, 0.0f, fparams,
                                           &payload, &codec, &nz_count, &guess_reuse);
            vrc = (rc_pack == RAWJXL_OK) ? restore_impl(clean_vec.data(), verify_buf.data(), width, height, payload.data(), payload.size(), nullptr, guess_reuse.data()) : rc_pack;
            if (vrc != RAWJXL_OK || std::memcmp(verify_buf.data(), orig, npx * sizeof(uint16_t)) != 0) {
                st.verify_ms = fwd_now_ms() - tv0;
                set_core_error("internal self-verification failed (lossless fallback also failed)");
                return RAWJXL_ERR_DIGEST;
            }
        }
    }
    st.verify_ms = fwd_now_ms() - tv0;
    st.total_ms = fwd_now_ms() - t_start;

    if (active_fp16) {
        std::memcpy(out_clean, fp16_vec.data(), npx * sizeof(uint16_t));
        if (out_is_fp16) *out_is_fp16 = 1;
    } else {
        std::memcpy(out_clean, clean_vec.data(), npx * sizeof(uint16_t));
        if (out_is_fp16) *out_is_fp16 = 0;
    }
    uint8_t* mem = static_cast<uint8_t*>(std::malloc(payload.size() ? payload.size() : 1));
    if (!mem) {
        set_core_error("out of memory allocating denoise payload");
        return RAWJXL_ERR_NOMEM;
    }
    std::memcpy(mem, payload.data(), payload.size());
    *out_payload = mem;
    *out_payload_size = payload.size();

    local_info.mode = cp.mode;
    local_info.predictor = cp.predictor;
    local_info.sin_id = cp.sin_id;
    local_info.cfa_id = cfa_id;
    local_info.is_x7u = cp.is_x7u ? 1 : 0;
    local_info.codec = codec;
    local_info.fallback_reason = fb_reason;
    std::snprintf(local_info.profile_tag, sizeof(local_info.profile_tag), "%s", cp.profile_tag.c_str());
    local_info.shift = static_cast<double>(cp.shift_f32);
    local_info.correlation = cp.correlation;
    for (int i = 0; i < 8; ++i) local_info.params[i] = cp.params[i];
    local_info.payload_size = payload.size();
    std::vector<uint64_t> diff_part(16, 0);
    size_t diff_chunk = (npx + 15) / 16;
    parallel_for(16, [&](int ci) {
        size_t a = static_cast<size_t>(ci) * diff_chunk, b = std::min(npx, a + diff_chunk);
        uint64_t c = 0;
        for (size_t i = a; i < b; ++i) if (clean_vec[i] != orig[i]) ++c;
        diff_part[ci] = c;
    });
    uint64_t diff_cnt = 0;
    for (int ci = 0; ci < 16; ++ci) diff_cnt += diff_part[ci];
    local_info.diff_pixels = diff_cnt;
    local_info.floor_touched = floor_touched;
    local_info.shift_ms = st.shift_ms;
    local_info.model_ms = st.field_ms;  // predictor=0 field fit/denoise time when mode=2, else 0
    local_info.profile_ms = st.profile_ms;
    local_info.inverse_ms = st.inverse_ms;
    local_info.floor_ms = st.floor_ms;
    local_info.pack_ms = st.pack_ms;
    local_info.verify_ms = st.verify_ms;
    local_info.total_ms = st.total_ms;
    if (info) *info = local_info;
    return RAWJXL_OK;
}

}  // namespace
}  // namespace rawjxl_detail

extern "C" {

int32_t rawjxl_oppo_restore_u16(const uint16_t* clean, uint16_t* out_orig,
                                uint32_t width, uint32_t height,
                                const uint8_t* payload, size_t payload_size,
                                char* out_sha256_hex) {
    try {
        return rawjxl_detail::restore_impl(clean, out_orig, width, height, payload, payload_size, out_sha256_hex);
    } catch (const std::bad_alloc&) {
        return RAWJXL_ERR_NOMEM;
    } catch (...) {
        return RAWJXL_ERR_FORMAT;
    }
}

int32_t rawjxl_oppo_restore_fp16(const uint16_t* fp16_bits, uint16_t* out_orig,
                                 uint32_t width, uint32_t height,
                                 const uint8_t* payload, size_t payload_size,
                                 char* out_sha256_hex) {
    try {
        return rawjxl_detail::restore_fp16_impl(fp16_bits, out_orig, width, height, payload, payload_size, out_sha256_hex);
    } catch (const std::bad_alloc&) {
        return RAWJXL_ERR_NOMEM;
    } catch (...) {
        return RAWJXL_ERR_FORMAT;
    }
}

int32_t rawjxl_oppo_denoise_u16(const uint16_t* orig, uint16_t* out_clean,
                                uint32_t width, uint32_t height,
                                const rawjxl_oppo_denoise_options* opt,
                                uint8_t** out_payload, size_t* out_payload_size,
                                rawjxl_oppo_denoise_info* info) {
    if (out_payload) *out_payload = nullptr;
    if (out_payload_size) *out_payload_size = 0;
    if (info) std::memset(info, 0, sizeof(*info));
    if (!orig || !out_clean || !out_payload || !out_payload_size) {
        rawjxl_detail::set_core_error("rawjxl_oppo_denoise_u16: null pointer argument");
        return RAWJXL_ERR_INVALID_ARG;
    }
    try {
        int nthreads = (opt && opt->num_threads >= 1) ? opt->num_threads : 0;
        rawjxl_detail::ScopedThreadLimitFwd tlimit(nthreads);
        rawjxl_detail::ScopedParallelScope scope;
        return rawjxl_detail::oppo_denoise_entry_cpp(orig, out_clean, width, height, opt, out_payload, out_payload_size, info, false, nullptr);
    } catch (const std::bad_alloc&) {
        rawjxl_detail::set_core_error("rawjxl_oppo_denoise_u16: out of memory");
        return RAWJXL_ERR_NOMEM;
    } catch (const std::exception& e) {
        rawjxl_detail::set_core_error(std::string("rawjxl_oppo_denoise_u16 exception: ") + e.what());
        return RAWJXL_ERR_ENCODE;
    } catch (...) {
        rawjxl_detail::set_core_error("rawjxl_oppo_denoise_u16 unknown exception");
        return RAWJXL_ERR_ENCODE;
    }
}

int32_t rawjxl_oppo_denoise_fp16(const uint16_t* orig, uint16_t* out_pixels,
                                 uint32_t width, uint32_t height,
                                 const rawjxl_oppo_denoise_options* opt,
                                 int32_t* out_is_fp16,
                                 uint8_t** out_payload, size_t* out_payload_size,
                                 rawjxl_oppo_denoise_info* info) {
    if (out_payload) *out_payload = nullptr;
    if (out_payload_size) *out_payload_size = 0;
    if (out_is_fp16) *out_is_fp16 = 0;
    if (info) std::memset(info, 0, sizeof(*info));
    if (!orig || !out_pixels || !out_payload || !out_payload_size) {
        rawjxl_detail::set_core_error("rawjxl_oppo_denoise_fp16: null pointer argument");
        return RAWJXL_ERR_INVALID_ARG;
    }
    try {
        int nthreads = (opt && opt->num_threads >= 1) ? opt->num_threads : 0;
        rawjxl_detail::ScopedThreadLimitFwd tlimit(nthreads);
        rawjxl_detail::ScopedParallelScope scope;
        return rawjxl_detail::oppo_denoise_entry_cpp(orig, out_pixels, width, height, opt, out_payload, out_payload_size, info, true, out_is_fp16);
    } catch (const std::bad_alloc&) {
        rawjxl_detail::set_core_error("rawjxl_oppo_denoise_fp16: out of memory");
        return RAWJXL_ERR_NOMEM;
    } catch (const std::exception& e) {
        rawjxl_detail::set_core_error(std::string("rawjxl_oppo_denoise_fp16 exception: ") + e.what());
        return RAWJXL_ERR_ENCODE;
    } catch (...) {
        rawjxl_detail::set_core_error("rawjxl_oppo_denoise_fp16 unknown exception");
        return RAWJXL_ERR_ENCODE;
    }
}

}  // extern "C"
