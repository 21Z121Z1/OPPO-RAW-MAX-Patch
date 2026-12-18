// rawmax_metal.mm - Apple Silicon Metal GPU compute kernels (+ 10-core GCD native fallback)
// Precision (v4):
//   - adreno840_sin_f32 / pro_random_840: 0 ULP bit-exact 80-bit Payne-Hanek integer reduction
//   - det_log / det_cos_2pi / det_gauss: aligned to rawmax_inverse.py _det_log_f64 / _det_cos_2pi_f64
//     (zero libm calls): triple-float (float3, ~72-bit, division-free rsqrt) for noise_mean and
//     fast-path FMA float2 + boundary fallback float3 for k_gen_gauss3_adreno840.
//   - solve_own_quad / zero_interval: FMA double-float (float2) + exact df_rint (zero float32 double-rounding).
// Performance (v4):
//   - Hardware metal::fma(a, b, -p) two_prod + division-free Newton rsqrt in tf_sqrt
//   - Fast-path float2 (~99.997% pixels) with exact float3 half-ULP boundary fallback
//   - Direct ushort reads in pass1 (eliminates k_u16_to_f32 & b_obs) + concurrent encoder + buffer pool
// Compile:
//   clang++ -O3 -ffp-contract=off -shared -fobjc-arc -std=c++17 \
//           -framework Metal -framework Foundation \
//           rawmax_metal.mm -o librawmax_metal.dylib

#import <Foundation/Foundation.h>
#import <Metal/Metal.h>
#include <dispatch/dispatch.h>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <algorithm>
#include <mutex>
#include <string>
#include <vector>

static NSString* const kMetalShaderSource = @R"MSL(
#include <metal_stdlib>
using namespace metal;
#pragma clang fp contract(off)

constant int kCfaLut[4][4] = {
    {0, 1, 1, 2}, // 0: RGGB
    {1, 0, 2, 1}, // 1: GRBG
    {1, 2, 0, 1}, // 2: GBRG
    {2, 1, 1, 0}  // 3: BGGR
};

// ---- Double-float (float2: hi + lo, ~48-bit) & Triple-float (float3, ~72-bit) with hardware FMA ----
// Requires #pragma clang fp contract(off) so TwoSum/QuickTwoSum roundings are preserved verbatim,
// while explicit metal::fma(a, b, -p) gives exact 2-instruction IEEE-754 TwoProd.

inline float2 df_quick_two_sum(float a, float b) {
    float s = a + b;
    float e = b - (s - a);
    return float2(s, e);
}

inline float2 df_two_sum(float a, float b) {
    float s = a + b;
    float bb = s - a;
    float e = (a - (s - bb)) + (b - bb);
    return float2(s, e);
}

inline float2 df_two_prod(float a, float b) {
    float p = a * b;
    return float2(p, metal::fma(a, b, -p));
}

inline float2 df_add(float2 a, float2 b) {
    float2 s = df_two_sum(a.x, b.x);
    float e = s.y + (a.y + b.y);
    return df_quick_two_sum(s.x, e);
}

inline float2 df_sub(float2 a, float2 b) {
    return df_add(a, float2(-b.x, -b.y));
}

inline float2 df_mul(float2 a, float2 b) {
    float2 p = df_two_prod(a.x, b.x);
    float e = p.y + ((a.x * b.y) + (a.y * b.x));
    return df_quick_two_sum(p.x, e);
}

inline float2 df_mul_f32(float2 a, float b) {
    float2 p = df_two_prod(a.x, b);
    float e = p.y + a.y * b;
    return df_quick_two_sum(p.x, e);
}

inline float2 df_div(float2 a, float2 b) {
    float q1 = a.x / b.x;
    float2 r = df_sub(a, df_mul_f32(b, q1));
    float q2 = r.x / b.x;
    return df_quick_two_sum(q1, q2);
}

inline float2 df_sqrt(float2 a) {
    if (a.x <= 0.0f) return float2(0.0f, 0.0f);
    float x0 = precise::sqrt(a.x);
    float2 x = float2(x0, 0.0f);
    float2 s = df_add(x, df_div(a, x));
    return float2(s.x * 0.5f, s.y * 0.5f);
}

inline float df_to_f32(float2 a) {
    return a.x + a.y;
}

// Exact round-to-nearest-even of a float2 in [0, 65535] without float32 truncation double-rounding.
inline float df_rint(float2 a) {
    float2 n = df_quick_two_sum(a.x, a.y);
    float r = rint(n.x);
    float rem = n.x - r;
    if (rem == 0.5f && n.y > 0.0f) return r + 1.0f;
    if (rem == -0.5f && n.y < 0.0f) return r - 1.0f;
    return r;
}

inline bool df_lt(float2 a, float2 b) {
    return (a.x < b.x) || (a.x == b.x && a.y < b.y);
}

inline bool df_ge(float2 a, float2 b) {
    return !df_lt(a, b);
}

inline bool df_le(float2 a, float2 b) {
    return (a.x < b.x) || (a.x == b.x && a.y <= b.y);
}

inline float2 df_abs(float2 a) {
    return (a.x < 0.0f || (a.x == 0.0f && a.y < 0.0f)) ? float2(-a.x, -a.y) : a;
}

inline float2 df_clamp(float2 a, float lo, float hi) {
    if (a.x < lo || (a.x == lo && a.y < 0.0f)) return float2(lo, 0.0f);
    if (a.x > hi || (a.x == hi && a.y > 0.0f)) return float2(hi, 0.0f);
    return a;
}

// ---- Triple-float (float3: hi + mid + lo, ~72-bit significand, > IEEE double 53-bit) ----

inline float3 tf_renorm3(float a0, float a1, float a2) {
    float2 s = df_two_sum(a1, a2);
    float2 t = df_two_sum(a0, s.x);
    float2 u = df_two_sum(t.y, s.y);
    float2 v = df_quick_two_sum(t.x, u.x);
    float2 w = df_quick_two_sum(v.y, u.y);
    return float3(v.x, w.x, w.y);
}

inline float3 tf_add(float3 a, float3 b) {
    float2 s0 = df_two_sum(a.x, b.x);
    float2 s1 = df_two_sum(a.y, b.y);
    float2 s2 = df_two_sum(a.z, b.z);
    float2 t1 = df_two_sum(s0.y, s1.x);
    float t2 = ((s1.y + s2.x) + t1.y) + s2.y;
    return tf_renorm3(s0.x, t1.x, t2);
}

inline float3 tf_sub(float3 a, float3 b) {
    return tf_add(a, float3(-b.x, -b.y, -b.z));
}

inline float3 tf_mul(float3 a, float3 b) {
    float2 p00 = df_two_prod(a.x, b.x);
    float2 p01 = df_two_prod(a.x, b.y);
    float2 p10 = df_two_prod(a.y, b.x);
    float2 s1 = df_two_sum(p00.y, p01.x);
    float2 s2 = df_two_sum(s1.x, p10.x);
    float t2 = (((s1.y + s2.y) + p01.y) + p10.y) + ((a.x * b.z + a.z * b.x) + a.y * b.y);
    return tf_renorm3(p00.x, s2.x, t2);
}

inline float3 tf_mul_f32(float3 a, float b) {
    float2 p0 = df_two_prod(a.x, b);
    float2 p1 = df_two_prod(a.y, b);
    float2 s1 = df_two_sum(p0.y, p1.x);
    float t2 = (s1.y + p1.y) + a.z * b;
    return tf_renorm3(p0.x, s1.x, t2);
}

inline float3 tf_div(float3 a, float3 b) {
    float q0 = a.x / b.x;
    float3 r = tf_sub(a, tf_mul_f32(b, q0));
    float q1 = r.x / b.x;
    r = tf_sub(r, tf_mul_f32(b, q1));
    float q2 = r.x / b.x;
    return tf_renorm3(q0, q1, q2);
}

// Division-free Newton rsqrt (~72-bit): 24 -> 48 -> 72 bits using only rsqrt + mul/add.
inline float3 tf_sqrt(float3 a) {
    if (a.x <= 0.0f) return float3(0.0f, 0.0f, 0.0f);
    float3 r = float3(precise::rsqrt(a.x), 0.0f, 0.0f);
    const float3 one = float3(1.0f, 0.0f, 0.0f);
    float3 e = tf_sub(one, tf_mul(a, tf_mul(r, r)));
    float3 dr = tf_mul(r, e);
    r = tf_add(r, float3(dr.x * 0.5f, dr.y * 0.5f, dr.z * 0.5f));
    e = tf_sub(one, tf_mul(a, tf_mul(r, r)));
    dr = tf_mul(r, e);
    r = tf_add(r, float3(dr.x * 0.5f, dr.y * 0.5f, dr.z * 0.5f));
    return tf_mul(a, r);
}

// Exact round-to-nearest-even of normalized float3 to float32 (breaks exact half-ULP ties using a.z).
inline float tf_to_f32(float3 a) {
    float y2 = a.y + a.z;
    if (y2 == a.y && a.z != 0.0f && ((as_type<uint>(a.y) & 0x7fffffu) == 0u)) {
        y2 = metal::nextafter(a.y, (a.z > 0.0f) ? as_type<float>(0x7f800000u) : as_type<float>(0xff800000u));
    }
    return a.x + y2;
}

// Exact triple-float constants matching _det_log_f64 & _det_cos_2pi_f64 in rawmax_inverse.py
constant float3 kTF_LN2    = float3(as_type<float>(0x3f317218u), as_type<float>(0xb102e308u), as_type<float>(0xa5000000u));
constant float3 kTF_TWO_PI = float3(as_type<float>(0x40c90fdbu), as_type<float>(0xb43bbd2eu), as_type<float>(0xa8000000u));
constant float3 kTF_THIRD  = float3(as_type<float>(0x3eaaaaabu), as_type<float>(0xb22aaaabu), as_type<float>(0x25a00000u));
constant float3 kTF_LOG_0  = float3(as_type<float>(0x3dba2e8cu), as_type<float>(0xb13a2e8cu), as_type<float>(0x24c00000u)); // 1/11
constant float3 kTF_LOG_1  = float3(as_type<float>(0x3de38e39u), as_type<float>(0xb0638e39u), as_type<float>(0x00000000u)); // 1/9
constant float3 kTF_LOG_2  = float3(as_type<float>(0x3e124925u), as_type<float>(0xb1db6db7u), as_type<float>(0x24800000u)); // 1/7
constant float3 kTF_LOG_3  = float3(as_type<float>(0x3e4ccccdu), as_type<float>(0xb14ccccdu), as_type<float>(0x24800000u)); // 1/5
constant float3 kTF_LOG_4  = float3(as_type<float>(0x3eaaaaabu), as_type<float>(0xb22aaaabu), as_type<float>(0x25a00000u)); // 1/3
constant float3 kTF_LOG_5  = float3(as_type<float>(0x3f800000u), as_type<float>(0x00000000u), as_type<float>(0x00000000u)); // 1
constant float3 kTF_COS_0  = float3(as_type<float>(0x2d49cba5u), as_type<float>(0x208c07cau), as_type<float>(0x93c00000u)); //  1/14!
constant float3 kTF_COS_1  = float3(as_type<float>(0xb10f76c7u), as_type<float>(0xa4ff8d8au), as_type<float>(0x18800000u)); // -1/12!
constant float3 kTF_COS_2  = float3(as_type<float>(0x3493f27eu), as_type<float>(0xa808760au), as_type<float>(0x9b800000u)); //  1/10!
constant float3 kTF_COS_3  = float3(as_type<float>(0xb7d00d01u), as_type<float>(0x2abfcbfdu), as_type<float>(0x9e000000u)); // -1/8!
constant float3 kTF_COS_4  = float3(as_type<float>(0x3ab60b61u), as_type<float>(0xae13e93fu), as_type<float>(0x21e00000u)); //  1/6!
constant float3 kTF_COS_5  = float3(as_type<float>(0xbd2aaaabu), as_type<float>(0x30aaaaabu), as_type<float>(0xa4200000u)); // -1/4!
constant float3 kTF_COS_6  = float3(as_type<float>(0x3f000000u), as_type<float>(0x00000000u), as_type<float>(0x00000000u)); //  1/2!

// Deterministic natural log for positive finite float32 inputs (matches _det_log_f64 to ~4.4e-16).
inline float3 tf_det_log(float u_f32) {
    uint bits = as_type<uint>(u_f32);
    uint adj = bits + (0x3F800000u - 0x3F3504F3u);
    uint exp_u = adj >> 23;
    int exp_i = int(exp_u) - 127;
    uint m_bits = (bits - (exp_u << 23)) + 0x3F800000u;
    float m = as_type<float>(m_bits);
    float3 m_tf = float3(m, 0.0f, 0.0f);
    float3 z = tf_div(tf_sub(m_tf, float3(1.0f, 0.0f, 0.0f)), tf_add(m_tf, float3(1.0f, 0.0f, 0.0f)));
    float3 z2 = tf_mul(z, z);
    float3 p = tf_add(tf_mul(kTF_LOG_0, z2), kTF_LOG_1);
    p = tf_add(tf_mul(p, z2), kTF_LOG_2);
    p = tf_add(tf_mul(p, z2), kTF_LOG_3);
    p = tf_add(tf_mul(p, z2), kTF_LOG_4);
    p = tf_add(tf_mul(p, z2), kTF_LOG_5);
    float3 term = tf_mul(float3(2.0f * z.x, 2.0f * z.y, 2.0f * z.z), p);
    return tf_add(tf_mul_f32(kTF_LN2, float(exp_i)), term);
}

// Deterministic cos(2*pi*v) for v in [0, 1] (matches _det_cos_2pi_f64 to ~4.4e-16).
inline float3 tf_det_cos_2pi(float v_f32) {
    float3 v_tf = (v_f32 > 0.5f)
        ? tf_sub(float3(1.0f, 0.0f, 0.0f), float3(v_f32, 0.0f, 0.0f))
        : float3(v_f32, 0.0f, 0.0f);
    bool neg = (v_tf.x > 0.25f) || (v_tf.x == 0.25f && (v_tf.y > 0.0f || (v_tf.y == 0.0f && v_tf.z > 0.0f)));
    float3 t_tf = neg ? tf_sub(float3(0.5f, 0.0f, 0.0f), v_tf) : v_tf;
    float3 x = tf_mul(t_tf, kTF_TWO_PI);
    float3 x2 = tf_mul(x, x);
    float3 c = tf_add(tf_mul(kTF_COS_0, x2), kTF_COS_1);
    c = tf_add(tf_mul(c, x2), kTF_COS_2);
    c = tf_add(tf_mul(c, x2), kTF_COS_3);
    c = tf_add(tf_mul(c, x2), kTF_COS_4);
    c = tf_add(tf_mul(c, x2), kTF_COS_5);
    c = tf_add(tf_mul(c, x2), kTF_COS_6);
    float3 res = tf_sub(float3(1.0f, 0.0f, 0.0f), tf_mul(x2, c));
    return neg ? float3(-res.x, -res.y, -res.z) : res;
}

// Deterministic Box-Muller Gaussian sample (matches _det_gauss_f64 to IEEE double epsilon).
inline float3 tf_det_gauss(float u, float v) {
    float3 lg = tf_det_log(u);
    float3 neg2lg = float3(-2.0f * lg.x, -2.0f * lg.y, -2.0f * lg.z);
    if (neg2lg.x <= 0.0f) return float3(0.0f, 0.0f, 0.0f);
    return tf_mul(tf_sqrt(neg2lg), tf_det_cos_2pi(v));
}

// Fast-path FMA double-float (~48-bit) Gaussian for single-channel gauss/3 field generation.
inline float2 df_det_log(float u_f32) {
    uint bits = as_type<uint>(u_f32);
    uint adj = bits + (0x3F800000u - 0x3F3504F3u);
    uint exp_u = adj >> 23;
    int exp_i = int(exp_u) - 127;
    uint m_bits = (bits - (exp_u << 23)) + 0x3F800000u;
    float m = as_type<float>(m_bits);
    float2 m_df = float2(m, 0.0f);
    float2 z = df_div(df_sub(m_df, float2(1.0f, 0.0f)), df_add(m_df, float2(1.0f, 0.0f)));
    float2 z2 = df_mul(z, z);
    float2 p = df_add(df_mul(kTF_LOG_0.xy, z2), kTF_LOG_1.xy);
    p = df_add(df_mul(p, z2), kTF_LOG_2.xy);
    p = df_add(df_mul(p, z2), kTF_LOG_3.xy);
    p = df_add(df_mul(p, z2), kTF_LOG_4.xy);
    p = df_add(df_mul(p, z2), kTF_LOG_5.xy);
    float2 term = df_mul(float2(2.0f * z.x, 2.0f * z.y), p);
    return df_add(df_mul_f32(kTF_LN2.xy, float(exp_i)), term);
}

inline float2 df_det_cos_2pi(float v_f32) {
    float2 v_df = (v_f32 > 0.5f)
        ? df_sub(float2(1.0f, 0.0f), float2(v_f32, 0.0f))
        : float2(v_f32, 0.0f);
    bool neg = (v_df.x > 0.25f) || (v_df.x == 0.25f && v_df.y > 0.0f);
    float2 t_df = neg ? df_sub(float2(0.5f, 0.0f), v_df) : v_df;
    float2 x = df_mul(t_df, kTF_TWO_PI.xy);
    float2 x2 = df_mul(x, x);
    float2 c = df_add(df_mul(kTF_COS_0.xy, x2), kTF_COS_1.xy);
    c = df_add(df_mul(c, x2), kTF_COS_2.xy);
    c = df_add(df_mul(c, x2), kTF_COS_3.xy);
    c = df_add(df_mul(c, x2), kTF_COS_4.xy);
    c = df_add(df_mul(c, x2), kTF_COS_5.xy);
    c = df_add(df_mul(c, x2), kTF_COS_6.xy);
    float2 res = df_sub(float2(1.0f, 0.0f), df_mul(x2, c));
    return neg ? float2(-res.x, -res.y) : res;
}

inline float2 df_det_gauss(float u, float v) {
    float2 lg = df_det_log(u);
    float2 neg2lg = float2(-2.0f * lg.x, -2.0f * lg.y);
    if (neg2lg.x <= 0.0f) return float2(0.0f, 0.0f);
    return df_mul(df_sqrt(neg2lg), df_det_cos_2pi(v));
}

// Conservative guard: triggers if |a.x| < 2^-13 (cos(2*pi*v) cancellation near 0.25/0.75)
// or if |a.y| is within 2^-14 * half_ulp of a float32 rounding tie (including negative half-ULP at 2^k).
inline bool df_near_half_ulp(float2 a) {
    uint ax = as_type<uint>(a.x) & 0x7fffffffu;
    uint ex = ax >> 23;
    if (ex < 114u) return true;
    float half_ulp = as_type<float>((ex - 24u) << 23);
    if ((ax & 0x7fffffu) == 0u && ((a.x > 0.0f) != (a.y > 0.0f)) && a.y != 0.0f) {
        half_ulp *= 0.5f;
    }
    return fabs(fabs(a.y) - half_ulp) <= (half_ulp * 6.103515625e-5f);
}

// Bit-exact match to tf_to_f32(tf_mul(tf_det_gauss(u, v), kTF_THIRD)) at ~2x speed.
inline float gauss3_chan_exact(float u, float v) {
    float2 g_df = df_mul(df_det_gauss(u, v), kTF_THIRD.xy);
    if (df_near_half_ulp(g_df)) {
        return tf_to_f32(tf_mul(tf_det_gauss(u, v), kTF_THIRD));
    }
    return df_to_f32(g_df);
}

// Exact float32 fract matching Python: f = x - floor(x); min(f, 0.99999994f)
inline float fract_f32(float x) {
    float f = x - floor(x);
    return min(f, as_type<float>(0x3f7fffffu));
}

// Bit-exact Adreno 8xx float32 sin approximation (80-bit 2/pi integer Payne-Hanek reduction)
// Matches _adreno840_sin_f32 in rawmax_inverse.py with 0 ULP difference for |x| < 2^26.
inline float adreno840_sin_f32(float x) {
    float ax = fabs(x);
    uint bits = as_type<uint>(ax);
    int exp_i = clamp(int(bits >> 23) - 127, 0, 25);
    ulong exponent = ulong(exp_i);
    ulong mantissa = ulong((bits & 0x7fffffu) | 0x800000u);

    ulong hi = mantissa * 0x517cc1b727ul; // 0xa2f9836e4e >> 1
    ulong lo = mantissa * (0x441529fc27ul >> (27ul - exponent));
    ulong t = (hi << exponent) + (lo >> 14);
    ulong q = t >> 62;
    ulong mask = (q & 1ul) ? 0xfffffffffffffffful : 0ul;
    ulong f = (t ^ mask) & 0x3ffffffffffffffful;

    int bitlen = (f == 0ul) ? 0 : (64 - int(clz(f)));
    int sh = max(0, bitlen - 32);
    float u = ldexp(float(f >> ulong(sh)), sh - 62);

    const float half_pi = as_type<float>(0x3fc90fdbu);
    const float two_over_pi = 0.6366197723675814f;
    if (ax <= half_pi) {
        u = ax * two_over_pi;
    }
    float r = u * half_pi;
    float y = r * 0.5f;
    float y2 = y * y;
    float p = as_type<float>(0x3a2e9c5bu) * y2 + as_type<float>(0xbc4fb223u);
    p = p * y2 + as_type<float>(0x3e08873eu);
    p = p * y2 + as_type<float>(0xbf2aaaa4u);
    float out = (p * y2) * r + r;
    bool neg = ((q & 2ul) != 0ul) ^ ((as_type<uint>(x) >> 31) != 0u);
    return neg ? -out : out;
}

inline float pro_random_840(float x) {
    float s = adreno840_sin_f32(x);
    float y = fract_f32(10000.0f * s);
    y = fract_f32(100.0f * y);
    return clamp(y, 0.01f, as_type<float>(0x3f7fffffu));
}

// Kernel 1: _pro_random_840(x)
kernel void k_adreno840_random(
    device const float* x [[buffer(0)]],
    device float* out [[buffer(1)]],
    constant uint& n [[buffer(2)]],
    uint gid [[thread_position_in_grid]])
{
    if (gid >= n) return;
    out[gid] = pro_random_840(x[gid]);
}

// Kernel 2: Deterministic _det_gauss_f64 mean = ((g0 + g1) + g2) / 3.0 rounded to float32
kernel void k_adreno840_noise_mean(
    device const float* s [[buffer(0)]],
    device float* out [[buffer(1)]],
    constant uint& n [[buffer(2)]],
    uint gid [[thread_position_in_grid]])
{
    if (gid >= n) return;
    float sv = s[gid];
    float3 g0 = tf_det_gauss(pro_random_840(sv + 1.0f), pro_random_840(sv + 100.0f));
    float3 g1 = tf_det_gauss(pro_random_840(sv + 2.0f), pro_random_840(sv + 200.0f));
    float3 g2 = tf_det_gauss(pro_random_840(sv + 3.0f), pro_random_840(sv + 300.0f));
    float3 sum = tf_add(tf_add(g0, g1), g2);
    out[gid] = tf_to_f32(tf_mul(sum, kTF_THIRD));
}

// Kernel 3: Batch shift correlation over qs[0..nq-1], one threadgroup per q
struct BatchCorrParams {
    int rows;
    int w_dy;
    int w_df;
    int nq;
    int slide_ulp1;
    float dy_norm;
};

kernel void k_batch_shift_corr(
    device const float* dy [[buffer(0)]],
    device const float* coarse_df [[buffer(1)]],
    device const int* col [[buffer(2)]],
    device const int* qs [[buffer(3)]],
    constant BatchCorrParams& P [[buffer(4)]],
    device float* out_corrs [[buffer(5)]],
    uint tg_id [[threadgroup_position_in_grid]],
    uint tid [[thread_position_in_threadgroup]],
    uint tpg [[threads_per_threadgroup]])
{
    if (int(tg_id) >= P.nq) return;
    int q = qs[tg_id];
    int total = P.rows * P.w_dy;

    float2 dot_acc = float2(0.0f, 0.0f);
    float2 norm_acc = float2(0.0f, 0.0f);

    for (int idx = int(tid); idx < total; idx += int(tpg)) {
        int r = idx / P.w_dy;
        int c = idx - r * P.w_dy;
        int df_col = (P.slide_ulp1 != 0) ? (c + q) : (col[c] + q);
        float d = dy[idx];
        float f = coarse_df[r * P.w_df + df_col];
        dot_acc = df_add(dot_acc, df_two_prod(d, f));
        norm_acc = df_add(norm_acc, df_two_prod(f, f));
    }

    threadgroup float2 s_dot[256];
    threadgroup float2 s_norm[256];
    s_dot[tid] = dot_acc;
    s_norm[tid] = norm_acc;
    threadgroup_barrier(mem_flags::mem_threadgroup);

    for (uint stride = tpg >> 1; stride > 0; stride >>= 1) {
        if (tid < stride) {
            s_dot[tid] = df_add(s_dot[tid], s_dot[tid + stride]);
            s_norm[tid] = df_add(s_norm[tid], s_norm[tid + stride]);
        }
        threadgroup_barrier(mem_flags::mem_threadgroup);
    }

    if (tid == 0) {
        float2 denom_rt = df_sqrt(s_norm[0]);
        float denom = P.dy_norm * (df_to_f32(denom_rt) + 1e-8f);
        out_corrs[tg_id] = df_to_f32(s_dot[0]) / denom;
    }
}

inline int reflect_idx(int i, int n) {
    if (i < 0) return -i;
    if (i >= n) return 2 * n - 2 - i;
    return i;
}

inline int cfa_color(int y, int x, int cfa_id) {
    int pos = ((y & 1) << 1) | (x & 1);
    return kCfaLut[cfa_id][pos];
}

inline int cfa_ry(int cfa_id) {
    return (cfa_id == 0 || cfa_id == 1) ? 0 : 1;
}

struct StripParams {
    int strip_h;
    int W;
    int y_start;
    int cfa_id;
    float shift;
    float a0, a1, a2;
    float b0, b1, b2;
    int out_y0;
    int out_rows;
    int global_y0;
};

// Kernel 4a: Compute directional Green plane G directly from global uint16 Bayer image (no b_obs buffer)
kernel void k_cfa_green_u16(
    device const ushort* orig_global [[buffer(0)]],
    device float* G_out [[buffer(1)]],
    constant StripParams& P [[buffer(2)]],
    uint2 gid [[thread_position_in_grid]])
{
    int x = int(gid.x);
    int y = int(gid.y);
    if (x >= P.W || y >= P.strip_h) return;

    int col = cfa_color(y, x, P.cfa_id);
    uint row0 = uint(P.y_start + y) * uint(P.W);
    float c = float(orig_global[row0 + uint(x)]);
    if (col == 1) {
        G_out[y * P.W + x] = c;
        return;
    }

    int xm1 = reflect_idx(x - 1, P.W);
    int xp1 = reflect_idx(x + 1, P.W);
    int xm2 = reflect_idx(x - 2, P.W);
    int xp2 = reflect_idx(x + 2, P.W);
    int ym1 = reflect_idx(y - 1, P.strip_h);
    int yp1 = reflect_idx(y + 1, P.strip_h);
    int ym2 = reflect_idx(y - 2, P.strip_h);
    int yp2 = reflect_idx(y + 2, P.strip_h);

    float l1 = float(orig_global[row0 + uint(xm1)]);
    float r1 = float(orig_global[row0 + uint(xp1)]);
    float u1 = float(orig_global[uint(P.y_start + ym1) * uint(P.W) + uint(x)]);
    float d1 = float(orig_global[uint(P.y_start + yp1) * uint(P.W) + uint(x)]);
    float l2 = float(orig_global[row0 + uint(xm2)]);
    float r2 = float(orig_global[row0 + uint(xp2)]);
    float u2 = float(orig_global[uint(P.y_start + ym2) * uint(P.W) + uint(x)]);
    float d2 = float(orig_global[uint(P.y_start + yp2) * uint(P.W) + uint(x)]);

    float gh = (l1 + r1) * 0.5f;
    float gv = (u1 + d1) * 0.5f;
    float dh = fabs(l1 - r1) + fabs(2.0f * c - l2 - r2);
    float dv = fabs(u1 - d1) + fabs(2.0f * c - u2 - d2);
    float wh = 1.0f / (dh * dh + 16.0f);
    float wv = 1.0f / (dv * dv + 16.0f);
    G_out[y * P.W + x] = (wh * gh + wv * gv) / (wh + wv);
}

// Kernel 4b: Generate 3-channel deterministic Gauss/3 field for strip (Adreno 840)
// Uses FMA float2 fast-path + exact float3 half-ULP boundary fallback (0-bit diff vs pure float3).
kernel void k_gen_gauss3_adreno840(
    device float* field [[buffer(0)]],
    constant StripParams& P [[buffer(1)]],
    uint2 gid [[thread_position_in_grid]])
{
    int x = int(gid.x);
    int y = int(gid.y);
    if (x >= P.W || y >= P.strip_h) return;

    ulong n_idx = ulong(P.y_start + y) * ulong(P.W) + ulong(x);
    float s = float(n_idx) + P.shift;

    uint base = (uint(y) * uint(P.W) + uint(x)) * 3u;
    field[base + 0u] = gauss3_chan_exact(pro_random_840(s + 1.0f), pro_random_840(s + 100.0f));
    field[base + 1u] = gauss3_chan_exact(pro_random_840(s + 2.0f), pro_random_840(s + 200.0f));
    field[base + 2u] = gauss3_chan_exact(pro_random_840(s + 3.0f), pro_random_840(s + 300.0f));
}

// Kernel 5: Compute directional Green plane G from float32 Bayer plane
kernel void k_cfa_green(
    device const float* plane [[buffer(0)]],
    device float* G_out [[buffer(1)]],
    constant StripParams& P [[buffer(2)]],
    uint2 gid [[thread_position_in_grid]])
{
    int x = int(gid.x);
    int y = int(gid.y);
    if (x >= P.W || y >= P.strip_h) return;

    int col = cfa_color(y, x, P.cfa_id);
    float c = plane[y * P.W + x];
    if (col == 1) {
        G_out[y * P.W + x] = c;
        return;
    }

    int xm1 = reflect_idx(x - 1, P.W);
    int xp1 = reflect_idx(x + 1, P.W);
    int xm2 = reflect_idx(x - 2, P.W);
    int xp2 = reflect_idx(x + 2, P.W);
    int ym1 = reflect_idx(y - 1, P.strip_h);
    int yp1 = reflect_idx(y + 1, P.strip_h);
    int ym2 = reflect_idx(y - 2, P.strip_h);
    int yp2 = reflect_idx(y + 2, P.strip_h);

    float l1 = plane[y * P.W + xm1];
    float r1 = plane[y * P.W + xp1];
    float u1 = plane[ym1 * P.W + x];
    float d1 = plane[yp1 * P.W + x];
    float l2 = plane[y * P.W + xm2];
    float r2 = plane[y * P.W + xp2];
    float u2 = plane[ym2 * P.W + x];
    float d2 = plane[yp2 * P.W + x];

    float gh = (l1 + r1) * 0.5f;
    float gv = (u1 + d1) * 0.5f;
    float dh = fabs(l1 - r1) + fabs(2.0f * c - l2 - r2);
    float dv = fabs(u1 - d1) + fabs(2.0f * c - u2 - d2);
    float wh = 1.0f / (dh * dh + 16.0f);
    float wv = 1.0f / (dv * dv + 16.0f);
    G_out[y * P.W + x] = (wh * gh + wv * gv) / (wh + wv);
}

inline float3 eval_rgb_at(
    device const float* plane,
    device const float* G,
    int y, int x, int H, int W, int cfa_id)
{
    int col = cfa_color(y, x, cfa_id);
    float c = plane[y * W + x];
    float g = G[y * W + x];

    int xm1 = reflect_idx(x - 1, W);
    int xp1 = reflect_idx(x + 1, W);
    int ym1 = reflect_idx(y - 1, H);
    int yp1 = reflect_idx(y + 1, H);

    float r_val, b_val;
    if (col == 0 || col == 2) {
        float tl = plane[ym1 * W + xm1];
        float tr = plane[ym1 * W + xp1];
        float bl = plane[yp1 * W + xm1];
        float br = plane[yp1 * W + xp1];

        float gtl = G[ym1 * W + xm1] - g;
        float gtr = G[ym1 * W + xp1] - g;
        float gbl = G[yp1 * W + xm1] - g;
        float gbr = G[yp1 * W + xp1] - g;

        float wtl = 1.0f / (gtl * gtl + 16.0f);
        float wtr = 1.0f / (gtr * gtr + 16.0f);
        float wbl = 1.0f / (gbl * gbl + 16.0f);
        float wbr = 1.0f / (gbr * gbr + 16.0f);
        float diag = (wtl * tl + wtr * tr + wbl * bl + wbr * br) / (wtl + wtr + wbl + wbr);
        if (col == 0) {
            r_val = c; b_val = diag;
        } else {
            r_val = diag; b_val = c;
        }
    } else {
        float l1 = plane[y * W + xm1];
        float r1 = plane[y * W + xp1];
        float u1 = plane[ym1 * W + x];
        float d1 = plane[yp1 * W + x];

        float gl = G[y * W + xm1] - g;
        float gr = G[y * W + xp1] - g;
        float gu = G[ym1 * W + x] - g;
        float gd = G[yp1 * W + x] - g;

        float wl = 1.0f / (gl * gl + 16.0f);
        float wr = 1.0f / (gr * gr + 16.0f);
        float h_i = (wl * l1 + wr * r1) / (wl + wr);

        float wu = 1.0f / (gu * gu + 16.0f);
        float wd = 1.0f / (gd * gd + 16.0f);
        float v_i = (wu * u1 + wd * d1) / (wu + wd);

        if ((y & 1) == cfa_ry(cfa_id)) {
            r_val = h_i; b_val = v_i;
        } else {
            r_val = v_i; b_val = h_i;
        }
    }
    return clamp(float3(r_val, g, b_val), 0.0f, 65535.0f);
}

kernel void k_cfa_rgb_out(
    device const float* plane [[buffer(0)]],
    device const float* G [[buffer(1)]],
    device float* rgb_out [[buffer(2)]],
    constant StripParams& P [[buffer(3)]],
    uint2 gid [[thread_position_in_grid]])
{
    int x = int(gid.x);
    int y = int(gid.y);
    if (x >= P.W || y >= P.strip_h) return;
    float3 rgb = eval_rgb_at(plane, G, y, x, P.strip_h, P.W, P.cfa_id);
    uint base = (uint(y) * uint(P.W) + uint(x)) * 3u;
    rgb_out[base + 0u] = rgb.x;
    rgb_out[base + 1u] = rgb.y;
    rgb_out[base + 2u] = rgb.z;
}

inline float3 eval_rgb_at_u16(
    device const ushort* orig_global,
    device const float* G,
    int y, int x, int y_start, int H, int W, int cfa_id)
{
    int col = cfa_color(y, x, cfa_id);
    uint row0 = uint(y_start + y) * uint(W);
    float c = float(orig_global[row0 + uint(x)]);
    float g = G[y * W + x];

    int xm1 = reflect_idx(x - 1, W);
    int xp1 = reflect_idx(x + 1, W);
    int ym1 = reflect_idx(y - 1, H);
    int yp1 = reflect_idx(y + 1, H);
    uint row_m1 = uint(y_start + ym1) * uint(W);
    uint row_p1 = uint(y_start + yp1) * uint(W);

    float r_val, b_val;
    if (col == 0 || col == 2) {
        float tl = float(orig_global[row_m1 + uint(xm1)]);
        float tr = float(orig_global[row_m1 + uint(xp1)]);
        float bl = float(orig_global[row_p1 + uint(xm1)]);
        float br = float(orig_global[row_p1 + uint(xp1)]);

        float gtl = G[ym1 * W + xm1] - g;
        float gtr = G[ym1 * W + xp1] - g;
        float gbl = G[yp1 * W + xm1] - g;
        float gbr = G[yp1 * W + xp1] - g;

        float wtl = 1.0f / (gtl * gtl + 16.0f);
        float wtr = 1.0f / (gtr * gtr + 16.0f);
        float wbl = 1.0f / (gbl * gbl + 16.0f);
        float wbr = 1.0f / (gbr * gbr + 16.0f);
        float diag = (wtl * tl + wtr * tr + wbl * bl + wbr * br) / (wtl + wtr + wbl + wbr);
        if (col == 0) {
            r_val = c; b_val = diag;
        } else {
            r_val = diag; b_val = c;
        }
    } else {
        float l1 = float(orig_global[row0 + uint(xm1)]);
        float r1 = float(orig_global[row0 + uint(xp1)]);
        float u1 = float(orig_global[row_m1 + uint(x)]);
        float d1 = float(orig_global[row_p1 + uint(x)]);

        float gl = G[y * W + xm1] - g;
        float gr = G[y * W + xp1] - g;
        float gu = G[ym1 * W + x] - g;
        float gd = G[yp1 * W + x] - g;

        float wl = 1.0f / (gl * gl + 16.0f);
        float wr = 1.0f / (gr * gr + 16.0f);
        float h_i = (wl * l1 + wr * r1) / (wl + wr);

        float wu = 1.0f / (gu * gu + 16.0f);
        float wd = 1.0f / (gd * gd + 16.0f);
        float v_i = (wu * u1 + wd * d1) / (wu + wd);

        if ((y & 1) == cfa_ry(cfa_id)) {
            r_val = h_i; b_val = v_i;
        } else {
            r_val = v_i; b_val = h_i;
        }
    }
    return clamp(float3(r_val, g, b_val), 0.0f, 65535.0f);
}

kernel void k_bayer_inv_pass1(
    device const ushort* orig_global [[buffer(0)]],
    device const float* G [[buffer(1)]],
    device const float* field [[buffer(2)]],
    device float* current [[buffer(3)]],
    constant StripParams& P [[buffer(4)]],
    uint2 gid [[thread_position_in_grid]])
{
    int x = int(gid.x);
    int y = int(gid.y);
    if (x >= P.W || y >= P.strip_h) return;

    float3 rgb = eval_rgb_at_u16(orig_global, G, y, x, P.y_start, P.strip_h, P.W, P.cfa_id);
    uint base = (uint(y) * uint(P.W) + uint(x)) * 3u;
    float d0 = df_to_f32(df_sqrt(df_add(df_two_prod(rgb.x, P.a0), float2(P.b0, 0.0f)))) * field[base + 0u];
    float d1 = df_to_f32(df_sqrt(df_add(df_two_prod(rgb.y, P.a1), float2(P.b1, 0.0f)))) * field[base + 1u];
    float d2 = df_to_f32(df_sqrt(df_add(df_two_prod(rgb.z, P.a2), float2(P.b2, 0.0f)))) * field[base + 2u];
    float delta = (d0 + d1) + d2;
    float obs_c = float(orig_global[uint(P.y_start + y) * uint(P.W) + uint(x)]);
    current[y * P.W + x] = clamp(obs_c - delta, 0.0f, 65535.0f);
}

// Double-float (~48-bit) own-channel quadratic solver matching CPU/Python float64 _solve_own_quad.
// Returns full float2 root so caller can apply exact df_rint without float32 truncation double-rounding.
inline float2 solve_own_quad_df(float2 y_eff, float2 g, float a, float b, float prior) {
    float2 a_df = float2(a, 0.0f);
    float2 b_df = float2(b, 0.0f);
    float2 sb = df_sqrt(b_df);
    if (a == 0.0f) {
        return df_clamp(df_sub(y_eff, df_mul(g, sb)), 0.0f, 65535.0f);
    }
    float2 ag = df_mul_f32(g, a);
    float2 ay_b = df_add(df_mul_f32(y_eff, a), b_df);
    float2 disc = df_add(df_mul(ag, ag), float2(4.0f * ay_b.x, 4.0f * ay_b.y));
    float2 sd = df_sqrt(disc);
    float2 tp = df_mul_f32(df_sub(sd, ag), 0.5f);
    float2 tm = df_mul_f32(df_sub(float2(-ag.x, -ag.y), sd), 0.5f);
    float2 xp = df_sub(y_eff, df_mul(g, tp));
    float2 xm = df_sub(y_eff, df_mul(g, tm));

    bool disc_ok = df_ge(disc, float2(0.0f, 0.0f));
    bool vp = disc_ok && df_ge(tp, sb) && df_ge(xp, float2(0.0f, 0.0f)) && df_le(xp, float2(65535.0f, 0.0f));
    bool vm = disc_ok && df_ge(tm, sb) && df_ge(xm, float2(0.0f, 0.0f)) && df_le(xm, float2(65535.0f, 0.0f));
    float2 pr = float2(prior, 0.0f);
    bool choose_m = vm && (!vp || df_lt(df_abs(df_sub(xm, pr)), df_abs(df_sub(xp, pr))));
    if (choose_m) return xm;
    if (vp) return xp;

    float2 turn = float2(0.0f, 0.0f);
    if (g.x < 0.0f || (g.x == 0.0f && g.y < 0.0f)) {
        float2 g2 = df_mul(g, g);
        float2 t1 = df_mul_f32(g2, 0.25f * a);
        float2 t2 = df_div(b_df, a_df);
        turn = df_clamp(df_sub(t1, t2), 0.0f, 65535.0f);
    }
    float2 r0 = df_abs(df_sub(df_mul(g, sb), y_eff));
    float2 r1 = df_abs(df_sub(df_add(float2(65535.0f, 0.0f), df_mul(g, df_sqrt(df_add(df_two_prod(a, 65535.0f), b_df)))), y_eff));
    float2 rt = df_abs(df_sub(df_add(turn, df_mul(g, df_sqrt(df_add(df_mul_f32(turn, a), b_df)))), y_eff));
    float2 fb = df_le(r0, r1) ? float2(0.0f, 0.0f) : float2(65535.0f, 0.0f);
    float2 rmin = df_le(r0, r1) ? r0 : r1;
    if (df_lt(rt, rmin)) fb = turn;
    return fb;
}

inline float2 eval_zero_fn_df(int m, float2 g, float a, float b) {
    float2 mf = float2(float(m), 0.0f);
    float2 rad = df_sqrt(df_add(df_two_prod(a, float(m)), float2(b, 0.0f)));
    return df_add(mf, df_mul(g, rad));
}

inline ushort2 zero_interval_df(float2 y_eff, float2 g, float a, float b) {
    float2 turn = float2(0.0f, 0.0f);
    if (a > 0.0f && (g.x < 0.0f || (g.x == 0.0f && g.y < 0.0f))) {
        float2 g2 = df_mul(g, g);
        turn = df_clamp(df_sub(df_mul_f32(g2, 0.25f * a), df_div(float2(b, 0.0f), float2(a, 0.0f))), 0.0f, 65535.0f);
    }
    float tf = df_to_f32(turn);
    int m0 = int(floor(tf));
    int m1 = int(ceil(tf));
    float2 v0 = eval_zero_fn_df(m0, g, a, b);
    float2 v1 = eval_zero_fn_df(m1, g, a, b);
    int mid = df_le(v0, v1) ? m0 : m1;
    float2 vmid = df_le(v0, v1) ? v0 : v1;
    if (!df_lt(vmid, y_eff)) return ushort2(1, 0);
    int l = -1, r = mid;
    for (int it = 0; it < 16; ++it) {
        int m = (l + r) >> 1;
        bool good = (m >= 0) && df_lt(eval_zero_fn_df(m, g, a, b), y_eff);
        if (good) r = m; else l = m;
    }
    int lo = r;
    l = mid; r = 65536;
    for (int it = 0; it < 16; ++it) {
        int m = (l + r) >> 1;
        bool good = df_lt(eval_zero_fn_df(m, g, a, b), y_eff);
        if (good) l = m; else r = m;
    }
    return ushort2(ushort(lo), ushort(l));
}

kernel void k_bayer_inv_pass2(
    device const ushort* orig_global [[buffer(0)]],
    device const float* current [[buffer(1)]],
    device const float* G2 [[buffer(2)]],
    device const float* field [[buffer(3)]],
    device ushort* clean_global [[buffer(4)]],
    device ushort* lower_global [[buffer(5)]],
    device ushort* upper_global [[buffer(6)]],
    constant StripParams& P [[buffer(7)]],
    constant int& write_intervals [[buffer(8)]],
    uint2 gid [[thread_position_in_grid]])
{
    int x = int(gid.x);
    int local_out_y = int(gid.y);
    if (x >= P.W || local_out_y >= P.out_rows) return;

    int y = P.out_y0 + local_out_y;
    uint out_idx = uint(P.global_y0 + local_out_y) * uint(P.W) + uint(x);
    ushort rv = orig_global[out_idx];
    if (write_intervals != 0) {
        lower_global[out_idx] = 1;
        upper_global[out_idx] = 0;
    }
    if (rv == 65535) {
        clean_global[out_idx] = 65535;
        return;
    }

    float3 rgb = eval_rgb_at(current, G2, y, x, P.strip_h, P.W, P.cfa_id);
    uint base = (uint(y) * uint(P.W) + uint(x)) * 3u;
    float f0 = field[base + 0u];
    float f1 = field[base + 1u];
    float f2 = field[base + 2u];
    float2 d0 = df_mul_f32(df_sqrt(df_add(df_two_prod(rgb.x, P.a0), float2(P.b0, 0.0f))), f0);
    float2 d1 = df_mul_f32(df_sqrt(df_add(df_two_prod(rgb.y, P.a1), float2(P.b1, 0.0f))), f1);
    float2 d2 = df_mul_f32(df_sqrt(df_add(df_two_prod(rgb.z, P.a2), float2(P.b2, 0.0f))), f2);

    int c0 = cfa_color(y, x, P.cfa_id);
    float2 d_other, g0;
    float a_own, b_own;
    if (c0 == 0) {
        d_other = df_add(d1, d2); g0 = float2(f0, 0.0f); a_own = P.a0; b_own = P.b0;
    } else if (c0 == 1) {
        d_other = df_add(d0, d2); g0 = float2(f1, 0.0f); a_own = P.a1; b_own = P.b1;
    } else {
        d_other = df_add(d0, d1); g0 = float2(f2, 0.0f); a_own = P.a2; b_own = P.b2;
    }

    float2 y_eff = df_sub(float2(float(rv), 0.0f), d_other);
    float2 sol = solve_own_quad_df(y_eff, g0, a_own, b_own, current[y * P.W + x]);
    float sol_i = df_rint(df_clamp(sol, 0.0f, 65535.0f));
    if (write_intervals != 0 && rv == 0) {
        ushort2 iv = zero_interval_df(df_sub(float2(1.0f, 0.0f), d_other), g0, a_own, b_own);
        lower_global[out_idx] = iv.x;
        upper_global[out_idx] = iv.y;
        if (iv.x <= iv.y) {
            sol_i = clamp(sol_i, float(iv.x), float(iv.y));
        }
    }
    clean_global[out_idx] = ushort(sol_i);
}
)MSL";

// ---- Exact CPU C++17 + GCD fallback (aligned 0-ULP with _det_log_f64 / _det_cos_2pi_f64) ----

static inline float cpu_u32_to_f32(uint32_t u) { float f; std::memcpy(&f, &u, 4); return f; }
static inline uint32_t cpu_f32_to_u32(float f) { uint32_t u; std::memcpy(&u, &f, 4); return u; }

static inline float cpu_fract_f32(float x) {
    float f = x - std::floor(x);
    return std::min(f, cpu_u32_to_f32(0x3f7fffffu));
}

static inline float cpu_adreno840_sin_f32(float x) {
    float ax = std::fabs(x);
    uint32_t bits = cpu_f32_to_u32(ax);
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

    const float half_pi = cpu_u32_to_f32(0x3fc90fdbu);
    const float two_over_pi = 0.6366197723675814f;
    if (ax <= half_pi) u = ax * two_over_pi;
    float r = u * half_pi;
    float y = r * 0.5f;
    float y2 = y * y;
    float p = cpu_u32_to_f32(0x3a2e9c5bu) * y2 + cpu_u32_to_f32(0xbc4fb223u);
    p = p * y2 + cpu_u32_to_f32(0x3e08873eu);
    p = p * y2 + cpu_u32_to_f32(0xbf2aaaa4u);
    float out = (p * y2) * r + r;
    bool neg = ((q & 2ull) != 0ull) ^ ((cpu_f32_to_u32(x) >> 31) != 0u);
    return neg ? -out : out;
}

static inline float cpu_pro_random_840(float x) {
    float s = cpu_adreno840_sin_f32(x);
    float y = cpu_fract_f32(10000.0f * s);
    y = cpu_fract_f32(100.0f * y);
    return std::clamp(y, 0.01f, cpu_u32_to_f32(0x3f7fffffu));
}

// Exact match to rawmax_inverse.py _det_log_f64
static inline double cpu_det_log_f64(float u_f32) {
    uint32_t bits = cpu_f32_to_u32(u_f32);
    uint32_t adj = bits + (0x3F800000u - 0x3F3504F3u);
    uint32_t exp_u = adj >> 23;
    int32_t exp_i = int32_t(exp_u) - 127;
    uint32_t m_bits = (bits - (exp_u << 23)) + 0x3F800000u;
    double m = double(cpu_u32_to_f32(m_bits));
    double z = (m - 1.0) / (m + 1.0);
    double z2 = z * z;
    double poly = (((((1.0 / 11.0) * z2 + (1.0 / 9.0)) * z2 + (1.0 / 7.0)) * z2 + (1.0 / 5.0)) * z2 + (1.0 / 3.0)) * z2 + 1.0;
    return double(exp_i) * 0.69314718055994530942 + (2.0 * z) * poly;
}

// Exact match to rawmax_inverse.py _det_cos_2pi_f64
static inline double cpu_det_cos_2pi_f64(float v_f32) {
    double v = double(v_f32);
    if (v > 0.5) v = 1.0 - v;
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

// Exact match to rawmax_inverse.py _det_gauss_f64
static inline double cpu_det_gauss_f64(float u, float v) {
    double rad = std::max(0.0, -2.0 * cpu_det_log_f64(u));
    return std::sqrt(rad) * cpu_det_cos_2pi_f64(v);
}

static inline int cpu_reflect_idx(int i, int n) {
    if (i < 0) return -i;
    if (i >= n) return 2 * n - 2 - i;
    return i;
}

static const int kCpuCfaLut[4][4] = {
    {0, 1, 1, 2},
    {1, 0, 2, 1},
    {1, 2, 0, 1},
    {2, 1, 1, 0}
};

static inline int cpu_cfa_color(int y, int x, int cfa_id) {
    return kCpuCfaLut[cfa_id][((y & 1) << 1) | (x & 1)];
}

static inline double cpu_solve_own_quad(double y_eff, double g, double a, double b, double prior) {
    if (a == 0.0) return std::clamp(y_eff - g * std::sqrt(b), 0.0, 65535.0);
    double ag = a * g;
    double disc = ag * ag + 4.0 * (a * y_eff + b);
    double sd = std::sqrt(std::max(disc, 0.0));
    double tp = 0.5 * (-ag + sd);
    double tm = 0.5 * (-ag - sd);
    double xp = y_eff - g * tp;
    double xm = y_eff - g * tm;
    double sb = std::sqrt(b);
    bool vp = (disc >= 0.0) && (tp >= sb) && (xp >= 0.0) && (xp <= 65535.0);
    bool vm = (disc >= 0.0) && (tm >= sb) && (xm >= 0.0) && (xm <= 65535.0);
    if (vm && (!vp || std::fabs(xm - prior) < std::fabs(xp - prior))) return xm;
    if (vp) return xp;
    double turn = (g < 0.0) ? std::clamp(a * g * g * 0.25 - b / a, 0.0, 65535.0) : 0.0;
    double r0 = std::fabs(g * sb - y_eff);
    double r1 = std::fabs(65535.0 + g * std::sqrt(a * 65535.0 + b) - y_eff);
    double rt = std::fabs(turn + g * std::sqrt(a * turn + b) - y_eff);
    double fb = (r0 <= r1) ? 0.0 : 65535.0;
    if (rt < std::min(r0, r1)) fb = turn;
    return fb;
}

static inline void cpu_eval_rgb(
    const float* plane, const float* G, int y, int x, int H, int W, int cfa_id,
    float& r_out, float& g_out, float& b_out)
{
    int col = cpu_cfa_color(y, x, cfa_id);
    float c = plane[y * W + x];
    float g = G[y * W + x];
    int xm1 = cpu_reflect_idx(x - 1, W), xp1 = cpu_reflect_idx(x + 1, W);
    int ym1 = cpu_reflect_idx(y - 1, H), yp1 = cpu_reflect_idx(y + 1, H);
    float rv, bv;
    if (col == 0 || col == 2) {
        float tl = plane[ym1 * W + xm1], tr = plane[ym1 * W + xp1];
        float bl = plane[yp1 * W + xm1], br = plane[yp1 * W + xp1];
        float gtl = G[ym1 * W + xm1] - g, gtr = G[ym1 * W + xp1] - g;
        float gbl = G[yp1 * W + xm1] - g, gbr = G[yp1 * W + xp1] - g;
        float wtl = 1.0f / (gtl * gtl + 16.0f), wtr = 1.0f / (gtr * gtr + 16.0f);
        float wbl = 1.0f / (gbl * gbl + 16.0f), wbr = 1.0f / (gbr * gbr + 16.0f);
        float diag = (wtl * tl + wtr * tr + wbl * bl + wbr * br) / (wtl + wtr + wbl + wbr);
        if (col == 0) { rv = c; bv = diag; } else { rv = diag; bv = c; }
    } else {
        float l1 = plane[y * W + xm1], r1 = plane[y * W + xp1];
        float u1 = plane[ym1 * W + x], d1 = plane[yp1 * W + x];
        float gl = G[y * W + xm1] - g, gr = G[y * W + xp1] - g;
        float gu = G[ym1 * W + x] - g, gd = G[yp1 * W + x] - g;
        float wl = 1.0f / (gl * gl + 16.0f), wr = 1.0f / (gr * gr + 16.0f);
        float h_i = (wl * l1 + wr * r1) / (wl + wr);
        float wu = 1.0f / (gu * gu + 16.0f), wd = 1.0f / (gd * gd + 16.0f);
        float v_i = (wu * u1 + wd * d1) / (wu + wd);
        int ry = (cfa_id == 0 || cfa_id == 1) ? 0 : 1;
        if ((y & 1) == ry) { rv = h_i; bv = v_i; } else { rv = v_i; bv = h_i; }
    }
    r_out = std::clamp(rv, 0.0f, 65535.0f);
    g_out = std::clamp(g, 0.0f, 65535.0f);
    b_out = std::clamp(bv, 0.0f, 65535.0f);
}

static void cpu_compute_green(const float* plane, float* G, int H, int W, int cfa_id) {
    dispatch_apply(size_t(H), dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^(size_t y_s) {
        int y = int(y_s);
        int ym1 = cpu_reflect_idx(y - 1, H), yp1 = cpu_reflect_idx(y + 1, H);
        int ym2 = cpu_reflect_idx(y - 2, H), yp2 = cpu_reflect_idx(y + 2, H);
        for (int x = 0; x < W; ++x) {
            float c = plane[y * W + x];
            if (cpu_cfa_color(y, x, cfa_id) == 1) {
                G[y * W + x] = c;
                continue;
            }
            int xm1 = cpu_reflect_idx(x - 1, W), xp1 = cpu_reflect_idx(x + 1, W);
            int xm2 = cpu_reflect_idx(x - 2, W), xp2 = cpu_reflect_idx(x + 2, W);
            float l1 = plane[y * W + xm1], r1 = plane[y * W + xp1];
            float u1 = plane[ym1 * W + x], d1 = plane[yp1 * W + x];
            float l2 = plane[y * W + xm2], r2 = plane[y * W + xp2];
            float u2 = plane[ym2 * W + x], d2 = plane[yp2 * W + x];
            float gh = (l1 + r1) * 0.5f, gv = (u1 + d1) * 0.5f;
            float dh = std::fabs(l1 - r1) + std::fabs(2.0f * c - l2 - r2);
            float dv = std::fabs(u1 - d1) + std::fabs(2.0f * c - u2 - d2);
            float wh = 1.0f / (dh * dh + 16.0f), wv = 1.0f / (dv * dv + 16.0f);
            G[y * W + x] = (wh * gh + wv * gv) / (wh + wv);
        }
    });
}

// ---- Metal State ----

struct MetalState {
    id<MTLDevice> device = nil;
    id<MTLCommandQueue> queue = nil;
    id<MTLComputePipelineState> p_random = nil;
    id<MTLComputePipelineState> p_noise_mean = nil;
    id<MTLComputePipelineState> p_batch_corr = nil;
    id<MTLComputePipelineState> p_cfa_green_u16 = nil;
    id<MTLComputePipelineState> p_gauss3 = nil;
    id<MTLComputePipelineState> p_cfa_green = nil;
    id<MTLComputePipelineState> p_cfa_rgb_out = nil;
    id<MTLComputePipelineState> p_inv_pass1 = nil;
    id<MTLComputePipelineState> p_inv_pass2 = nil;
    // Persistent reusable buffer pool for rm_invert_bayer_adreno840
    id<MTLBuffer> pool_orig = nil;
    id<MTLBuffer> pool_clean = nil;
    id<MTLBuffer> pool_lo = nil;
    id<MTLBuffer> pool_hi = nil;
    id<MTLBuffer> pool_field = nil;
    id<MTLBuffer> pool_G = nil;
    id<MTLBuffer> pool_cur = nil;
    bool initialized = false;
    bool metal_ok = false;
    std::string backend_name = "cpu_gcd";
};

static MetalState g_mtl;
static std::mutex g_mtl_mutex;
static std::mutex g_pool_mutex;

static inline id<MTLBuffer> ensure_mtl_buf(id<MTLBuffer> __strong& buf, size_t bytes, MTLResourceOptions opts) {
    size_t req = std::max<size_t>(bytes, 16);
    if (!buf || buf.length < req) {
        buf = [g_mtl.device newBufferWithLength:req options:opts];
    }
    return buf;
}

static id<MTLComputePipelineState> make_pso(id<MTLDevice> dev, id<MTLLibrary> lib, NSString* name) {
    id<MTLFunction> fn = [lib newFunctionWithName:name];
    if (!fn) return nil;
    NSError* err = nil;
    id<MTLComputePipelineState> pso = [dev newComputePipelineStateWithFunction:fn error:&err];
    if (err) {
        fprintf(stderr, "rawmax_metal PSO error (%s): %s\n", [name UTF8String], [[err localizedDescription] UTF8String]);
        return nil;
    }
    return pso;
}

extern "C" {

int rm_metal_init() {
    std::lock_guard<std::mutex> lk(g_mtl_mutex);
    if (g_mtl.initialized) return g_mtl.metal_ok ? 2 : 1;
    g_mtl.initialized = true;
    const char* force_cpu = std::getenv("RAWMAX_FORCE_CPU_NATIVE");
    if (force_cpu && force_cpu[0] == '1') {
        g_mtl.metal_ok = false;
        g_mtl.backend_name = "cpu_gcd";
        return 1;
    }
    @autoreleasepool {
        g_mtl.device = MTLCreateSystemDefaultDevice();
        if (!g_mtl.device) {
            g_mtl.metal_ok = false;
            g_mtl.backend_name = "cpu_gcd";
            return 1;
        }
        g_mtl.queue = [g_mtl.device newCommandQueue];
        if (!g_mtl.queue) {
            g_mtl.metal_ok = false;
            g_mtl.backend_name = "cpu_gcd";
            return 1;
        }

        MTLCompileOptions* opts = [[MTLCompileOptions alloc] init];
        if (@available(macOS 15.0, *)) {
            opts.mathMode = MTLMathModeSafe;
            opts.mathFloatingPointFunctions = MTLMathFloatingPointFunctionsPrecise;
        } else {
            #pragma clang diagnostic push
            #pragma clang diagnostic ignored "-Wdeprecated-declarations"
            opts.fastMathEnabled = NO;
            #pragma clang diagnostic pop
        }
        NSError* err = nil;
        id<MTLLibrary> lib = [g_mtl.device newLibraryWithSource:kMetalShaderSource options:opts error:&err];
        if (!lib) {
            fprintf(stderr, "rawmax_metal MSL compile error: %s\n", [[err localizedDescription] UTF8String]);
            g_mtl.metal_ok = false;
            g_mtl.backend_name = "cpu_gcd";
            return 1;
        }

        g_mtl.p_random = make_pso(g_mtl.device, lib, @"k_adreno840_random");
        g_mtl.p_noise_mean = make_pso(g_mtl.device, lib, @"k_adreno840_noise_mean");
        g_mtl.p_batch_corr = make_pso(g_mtl.device, lib, @"k_batch_shift_corr");
        g_mtl.p_cfa_green_u16 = make_pso(g_mtl.device, lib, @"k_cfa_green_u16");
        g_mtl.p_gauss3 = make_pso(g_mtl.device, lib, @"k_gen_gauss3_adreno840");
        g_mtl.p_cfa_green = make_pso(g_mtl.device, lib, @"k_cfa_green");
        g_mtl.p_cfa_rgb_out = make_pso(g_mtl.device, lib, @"k_cfa_rgb_out");
        g_mtl.p_inv_pass1 = make_pso(g_mtl.device, lib, @"k_bayer_inv_pass1");
        g_mtl.p_inv_pass2 = make_pso(g_mtl.device, lib, @"k_bayer_inv_pass2");

        g_mtl.metal_ok = (g_mtl.p_random && g_mtl.p_noise_mean && g_mtl.p_batch_corr &&
                          g_mtl.p_cfa_green_u16 && g_mtl.p_gauss3 && g_mtl.p_cfa_green &&
                          g_mtl.p_cfa_rgb_out && g_mtl.p_inv_pass1 && g_mtl.p_inv_pass2);
        if (g_mtl.metal_ok) {
            g_mtl.backend_name = std::string("metal:") + [[g_mtl.device name] UTF8String];
            return 2;
        }
        g_mtl.backend_name = "cpu_gcd";
        return 1;
    }
}

const char* rm_metal_backend_name() {
    if (!g_mtl.initialized) rm_metal_init();
    return g_mtl.backend_name.c_str();
}

static int run_1d_metal(id<MTLComputePipelineState> pso, const float* x, float* out, uint64_t n) {
    @autoreleasepool {
        size_t bytes = size_t(n) * sizeof(float);
        id<MTLBuffer> bx = [g_mtl.device newBufferWithBytes:x length:bytes options:MTLResourceStorageModeShared];
        id<MTLBuffer> bo = [g_mtl.device newBufferWithLength:bytes options:MTLResourceStorageModeShared];
        uint32_t nu = uint32_t(n);

        id<MTLCommandBuffer> cb = [g_mtl.queue commandBuffer];
        id<MTLComputeCommandEncoder> enc = [cb computeCommandEncoder];
        [enc setComputePipelineState:pso];
        [enc setBuffer:bx offset:0 atIndex:0];
        [enc setBuffer:bo offset:0 atIndex:1];
        [enc setBytes:&nu length:sizeof(nu) atIndex:2];
        MTLSize grid = MTLSizeMake(n, 1, 1);
        NSUInteger tg_sz = std::min<NSUInteger>(256, pso.maxTotalThreadsPerThreadgroup);
        [enc dispatchThreads:grid threadsPerThreadgroup:MTLSizeMake(tg_sz, 1, 1)];
        [enc endEncoding];
        [cb commit];
        [cb waitUntilCompleted];
        if (cb.status != MTLCommandBufferStatusCompleted) return 0;
        std::memcpy(out, bo.contents, bytes);
        return 1;
    }
}

int rm_adreno840_random(const float* x, float* out, uint64_t n) {
    if (!g_mtl.initialized) rm_metal_init();
    if (n == 0) return 1;
    if (g_mtl.metal_ok && run_1d_metal(g_mtl.p_random, x, out, n)) return 1;

    const size_t CHUNK = 16384;
    size_t blocks = (size_t(n) + CHUNK - 1) / CHUNK;
    dispatch_apply(blocks, dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^(size_t b) {
        size_t i0 = b * CHUNK;
        size_t i1 = std::min(i0 + CHUNK, size_t(n));
        for (size_t i = i0; i < i1; ++i) out[i] = cpu_pro_random_840(x[i]);
    });
    return 1;
}

int rm_adreno840_noise_mean(const float* s, float* out, uint64_t n) {
    if (!g_mtl.initialized) rm_metal_init();
    if (n == 0) return 1;
    if (g_mtl.metal_ok && run_1d_metal(g_mtl.p_noise_mean, s, out, n)) return 1;

    const size_t CHUNK = 8192;
    size_t blocks = (size_t(n) + CHUNK - 1) / CHUNK;
    dispatch_apply(blocks, dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^(size_t b) {
        size_t i0 = b * CHUNK;
        size_t i1 = std::min(i0 + CHUNK, size_t(n));
        for (size_t i = i0; i < i1; ++i) {
            float sv = s[i];
            double g0 = cpu_det_gauss_f64(cpu_pro_random_840(sv + 1.0f), cpu_pro_random_840(sv + 100.0f));
            double g1 = cpu_det_gauss_f64(cpu_pro_random_840(sv + 2.0f), cpu_pro_random_840(sv + 200.0f));
            double g2 = cpu_det_gauss_f64(cpu_pro_random_840(sv + 3.0f), cpu_pro_random_840(sv + 300.0f));
            out[i] = float(((g0 + g1) + g2) / 3.0);
        }
    });
    return 1;
}

struct BatchCorrParamsCPU {
    int32_t rows;
    int32_t w_dy;
    int32_t w_df;
    int32_t nq;
    int32_t slide_ulp1;
    float dy_norm;
};

int rm_batch_shift_corr(
    const float* dy, const float* coarse_df, const int32_t* col,
    int32_t rows, int32_t w_dy, int32_t w_df,
    const int32_t* qs, int32_t nq, int32_t slide_ulp1,
    float dy_norm, float* out_corrs)
{
    if (!g_mtl.initialized) rm_metal_init();
    if (nq <= 0 || rows <= 0 || w_dy <= 0) return 0;

    if (g_mtl.metal_ok) {
        @autoreleasepool {
            id<MTLBuffer> b_dy = [g_mtl.device newBufferWithBytes:dy length:size_t(rows) * w_dy * sizeof(float) options:MTLResourceStorageModeShared];
            id<MTLBuffer> b_df = [g_mtl.device newBufferWithBytes:coarse_df length:size_t(rows) * w_df * sizeof(float) options:MTLResourceStorageModeShared];
            id<MTLBuffer> b_col = [g_mtl.device newBufferWithBytes:col length:size_t(w_dy) * sizeof(int32_t) options:MTLResourceStorageModeShared];
            id<MTLBuffer> b_qs = [g_mtl.device newBufferWithBytes:qs length:size_t(nq) * sizeof(int32_t) options:MTLResourceStorageModeShared];
            id<MTLBuffer> b_out = [g_mtl.device newBufferWithLength:size_t(nq) * sizeof(float) options:MTLResourceStorageModeShared];

            BatchCorrParamsCPU P{rows, w_dy, w_df, nq, slide_ulp1, dy_norm};
            id<MTLCommandBuffer> cb = [g_mtl.queue commandBuffer];
            id<MTLComputeCommandEncoder> enc = [cb computeCommandEncoder];
            [enc setComputePipelineState:g_mtl.p_batch_corr];
            [enc setBuffer:b_dy offset:0 atIndex:0];
            [enc setBuffer:b_df offset:0 atIndex:1];
            [enc setBuffer:b_col offset:0 atIndex:2];
            [enc setBuffer:b_qs offset:0 atIndex:3];
            [enc setBytes:&P length:sizeof(P) atIndex:4];
            [enc setBuffer:b_out offset:0 atIndex:5];
            [enc dispatchThreadgroups:MTLSizeMake(nq, 1, 1) threadsPerThreadgroup:MTLSizeMake(256, 1, 1)];
            [enc endEncoding];
            [cb commit];
            [cb waitUntilCompleted];
            if (cb.status == MTLCommandBufferStatusCompleted) {
                std::memcpy(out_corrs, b_out.contents, size_t(nq) * sizeof(float));
                return 1;
            }
        }
    }

    // Native C++ 10-core GCD fallback
    dispatch_apply(size_t(nq), dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^(size_t qi) {
        int32_t q = qs[qi];
        double dot = 0.0, norm2 = 0.0;
        if (slide_ulp1) {
            for (int32_t r = 0; r < rows; ++r) {
                const float* drow = dy + size_t(r) * w_dy;
                const float* frow = coarse_df + size_t(r) * w_df + q;
                for (int32_t c = 0; c < w_dy; ++c) {
                    double d = drow[c], f = frow[c];
                    dot += d * f;
                    norm2 += f * f;
                }
            }
        } else {
            for (int32_t r = 0; r < rows; ++r) {
                const float* drow = dy + size_t(r) * w_dy;
                const float* frow = coarse_df + size_t(r) * w_df;
                for (int32_t c = 0; c < w_dy; ++c) {
                    double d = drow[c], f = frow[col[c] + q];
                    dot += d * f;
                    norm2 += f * f;
                }
            }
        }
        out_corrs[qi] = float(dot / (double(dy_norm) * (std::sqrt(norm2) + 1e-8)));
    });
    return 1;
}

struct StripParamsCPU {
    int32_t strip_h;
    int32_t W;
    int32_t y_start;
    int32_t cfa_id;
    float shift;
    float a0, a1, a2;
    float b0, b1, b2;
    int32_t out_y0;
    int32_t out_rows;
    int32_t global_y0;
};

int rm_camera_rgb_cfa(const float* plane, float* out_rgb, int32_t H, int32_t W, int32_t cfa_id) {
    if (!g_mtl.initialized) rm_metal_init();
    size_t n_px = size_t(H) * size_t(W);

    if (g_mtl.metal_ok) {
        @autoreleasepool {
            id<MTLBuffer> b_plane = [g_mtl.device newBufferWithBytes:plane length:n_px * sizeof(float) options:MTLResourceStorageModeShared];
            id<MTLBuffer> b_G = [g_mtl.device newBufferWithLength:n_px * sizeof(float) options:MTLResourceStorageModePrivate];
            id<MTLBuffer> b_rgb = [g_mtl.device newBufferWithLength:n_px * 3 * sizeof(float) options:MTLResourceStorageModeShared];

            StripParamsCPU P{H, W, 0, cfa_id, 0.0f, 0, 0, 0, 0, 0, 0, 0, H, 0};
            id<MTLCommandBuffer> cb = [g_mtl.queue commandBuffer];
            MTLSize grid = MTLSizeMake(W, H, 1);
            MTLSize tg = MTLSizeMake(16, 16, 1);

            id<MTLComputeCommandEncoder> e1 = [cb computeCommandEncoder];
            [e1 setComputePipelineState:g_mtl.p_cfa_green];
            [e1 setBuffer:b_plane offset:0 atIndex:0];
            [e1 setBuffer:b_G offset:0 atIndex:1];
            [e1 setBytes:&P length:sizeof(P) atIndex:2];
            [e1 dispatchThreads:grid threadsPerThreadgroup:tg];
            [e1 endEncoding];

            id<MTLComputeCommandEncoder> e2 = [cb computeCommandEncoder];
            [e2 setComputePipelineState:g_mtl.p_cfa_rgb_out];
            [e2 setBuffer:b_plane offset:0 atIndex:0];
            [e2 setBuffer:b_G offset:0 atIndex:1];
            [e2 setBuffer:b_rgb offset:0 atIndex:2];
            [e2 setBytes:&P length:sizeof(P) atIndex:3];
            [e2 dispatchThreads:grid threadsPerThreadgroup:tg];
            [e2 endEncoding];

            [cb commit];
            [cb waitUntilCompleted];
            if (cb.status == MTLCommandBufferStatusCompleted) {
                std::memcpy(out_rgb, b_rgb.contents, n_px * 3 * sizeof(float));
                return 1;
            }
        }
    }

    std::vector<float> G(n_px);
    cpu_compute_green(plane, G.data(), H, W, cfa_id);
    const float* Gp = G.data();
    dispatch_apply(size_t(H), dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^(size_t y_s) {
        int y = int(y_s);
        for (int x = 0; x < W; ++x) {
            float r, g, b;
            cpu_eval_rgb(plane, Gp, y, x, H, W, cfa_id, r, g, b);
            size_t base = (size_t(y) * W + x) * 3;
            out_rgb[base + 0] = r;
            out_rgb[base + 1] = g;
            out_rgb[base + 2] = b;
        }
    });
    return 1;
}

static inline void cpu_zero_interval(double y_eff, double g, double a, double b, uint16_t& lo_out, uint16_t& hi_out) {
    double turn = (a > 0.0 && g < 0.0) ? std::clamp(a * g * g * 0.25 - b / a, 0.0, 65535.0) : 0.0;
    int m0 = int(std::floor(turn)), m1 = int(std::ceil(turn));
    double v0 = double(m0) + g * std::sqrt(a * double(m0) + b);
    double v1 = double(m1) + g * std::sqrt(a * double(m1) + b);
    int mid = (v0 <= v1) ? m0 : m1;
    if (!(std::min(v0, v1) < y_eff)) { lo_out = 1; hi_out = 0; return; }
    int l = -1, r = mid;
    for (int it = 0; it < 16; ++it) {
        int m = (l + r) >> 1;
        if (m >= 0 && (double(m) + g * std::sqrt(a * double(m) + b) < y_eff)) r = m; else l = m;
    }
    lo_out = uint16_t(r);
    l = mid; r = 65536;
    for (int it = 0; it < 16; ++it) {
        int m = (l + r) >> 1;
        if (double(m) + g * std::sqrt(a * double(m) + b) < y_eff) l = m; else r = m;
    }
    hi_out = uint16_t(l);
}

int rm_invert_bayer_adreno840(
    const uint16_t* orig, uint16_t* clean,
    uint16_t* lower_out, uint16_t* upper_out,
    int32_t H, int32_t W, float shift,
    const float* params6, int32_t cfa_id)
{
    if (!g_mtl.initialized) rm_metal_init();
    float a0 = params6[0] / 256.0f, a1 = params6[1] / 256.0f, a2 = params6[2] / 256.0f;
    float b0 = params6[3], b1 = params6[4], b2 = params6[5];
    int32_t write_iv = (lower_out != nullptr && upper_out != nullptr) ? 1 : 0;

    if (g_mtl.metal_ok) {
        std::lock_guard<std::mutex> pool_lk(g_pool_mutex);
        @autoreleasepool {
            // v4 single-command-buffer strip pipeline:
            // - Persistent reusable buffer pool (avoids per-image ~150-300 MB MTLBuffer alloc/free)
            // - Direct ushort reads in pass1 (eliminates k_u16_to_f32 & b_obs)
            // - Concurrent encoder for independent (p_gauss3 + p_cfa_green_u16), then 1 serial encoder
            const int32_t STRIP = 512; // even, paired with even halo=6 to preserve CFA parity
            const int32_t MAX_SH = STRIP + 12;
            size_t max_px = size_t(MAX_SH) * size_t(W);
            size_t total_px = size_t(H) * size_t(W);
            size_t u16_bytes = total_px * sizeof(uint16_t);

            id<MTLBuffer> b_orig  = ensure_mtl_buf(g_mtl.pool_orig,  u16_bytes, MTLResourceStorageModeShared);
            id<MTLBuffer> b_clean = ensure_mtl_buf(g_mtl.pool_clean, u16_bytes, MTLResourceStorageModeShared);
            id<MTLBuffer> b_lo    = ensure_mtl_buf(g_mtl.pool_lo,    write_iv ? u16_bytes : 16, MTLResourceStorageModeShared);
            id<MTLBuffer> b_hi    = ensure_mtl_buf(g_mtl.pool_hi,    write_iv ? u16_bytes : 16, MTLResourceStorageModeShared);
            id<MTLBuffer> b_field = ensure_mtl_buf(g_mtl.pool_field, max_px * 3 * sizeof(float), MTLResourceStorageModePrivate);
            id<MTLBuffer> b_G     = ensure_mtl_buf(g_mtl.pool_G,     max_px * sizeof(float), MTLResourceStorageModePrivate);
            id<MTLBuffer> b_cur   = ensure_mtl_buf(g_mtl.pool_cur,   max_px * sizeof(float), MTLResourceStorageModePrivate);

            std::memcpy(b_orig.contents, orig, u16_bytes);

            MTLSize tg = MTLSizeMake(16, 16, 1);
            id<MTLCommandBuffer> cb = [g_mtl.queue commandBuffer];

            for (int32_t y = 0; y < H; y += STRIP) {
                int32_t end = std::min(y + STRIP, H);
                int32_t lo = std::max(y - 6, 0);
                int32_t hi = std::min(H, end + 6);
                int32_t sh = hi - lo;

                StripParamsCPU P{sh, W, lo, cfa_id, shift, a0, a1, a2, b0, b1, b2, y - lo, end - y, y};
                MTLSize grid_s = MTLSizeMake(W, sh, 1);
                MTLSize grid_o = MTLSizeMake(W, end - y, 1);

                // Encoder 1 (concurrent): independent gauss3 field + pass1 Green from uint16 orig
                id<MTLComputeCommandEncoder> ec = [cb computeCommandEncoderWithDispatchType:MTLDispatchTypeConcurrent];
                [ec setComputePipelineState:g_mtl.p_gauss3];
                [ec setBuffer:b_field offset:0 atIndex:0];
                [ec setBytes:&P length:sizeof(P) atIndex:1];
                [ec dispatchThreads:grid_s threadsPerThreadgroup:tg];

                [ec setComputePipelineState:g_mtl.p_cfa_green_u16];
                [ec setBuffer:b_orig offset:0 atIndex:0];
                [ec setBuffer:b_G offset:0 atIndex:1];
                [ec setBytes:&P length:sizeof(P) atIndex:2];
                [ec dispatchThreads:grid_s threadsPerThreadgroup:tg];
                [ec endEncoding];

                // Encoder 2 (serial): pass1 Picard -> pass2 Green -> pass2 exact df_rint solve
                id<MTLComputeCommandEncoder> es = [cb computeCommandEncoder];
                [es setComputePipelineState:g_mtl.p_inv_pass1];
                [es setBuffer:b_orig offset:0 atIndex:0];
                [es setBuffer:b_G offset:0 atIndex:1];
                [es setBuffer:b_field offset:0 atIndex:2];
                [es setBuffer:b_cur offset:0 atIndex:3];
                [es setBytes:&P length:sizeof(P) atIndex:4];
                [es dispatchThreads:grid_s threadsPerThreadgroup:tg];

                [es setComputePipelineState:g_mtl.p_cfa_green];
                [es setBuffer:b_cur offset:0 atIndex:0];
                [es setBuffer:b_G offset:0 atIndex:1];
                [es setBytes:&P length:sizeof(P) atIndex:2];
                [es dispatchThreads:grid_s threadsPerThreadgroup:tg];

                [es setComputePipelineState:g_mtl.p_inv_pass2];
                [es setBuffer:b_orig offset:0 atIndex:0];
                [es setBuffer:b_cur offset:0 atIndex:1];
                [es setBuffer:b_G offset:0 atIndex:2];
                [es setBuffer:b_field offset:0 atIndex:3];
                [es setBuffer:b_clean offset:0 atIndex:4];
                [es setBuffer:b_lo offset:0 atIndex:5];
                [es setBuffer:b_hi offset:0 atIndex:6];
                [es setBytes:&P length:sizeof(P) atIndex:7];
                [es setBytes:&write_iv length:sizeof(write_iv) atIndex:8];
                [es dispatchThreads:grid_o threadsPerThreadgroup:tg];
                [es endEncoding];
            }

            [cb commit];
            [cb waitUntilCompleted];
            if (cb.status == MTLCommandBufferStatusCompleted) {
                std::memcpy(clean, b_clean.contents, u16_bytes);
                if (write_iv) {
                    std::memcpy(lower_out, b_lo.contents, u16_bytes);
                    std::memcpy(upper_out, b_hi.contents, u16_bytes);
                }
                return 1;
            }
        }
    }

    // Native C++ 10-core GCD fallback (96-row strips with 6-row halo, exact double _det_gauss_f64)
    const int32_t STRIP = 96;
    int32_t n_strips = (H + STRIP - 1) / STRIP;
    dispatch_apply(size_t(n_strips), dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^(size_t si) {
        int32_t y0 = int32_t(si) * STRIP;
        int32_t end = std::min(y0 + STRIP, H);
        int32_t lo = std::max(y0 - 6, 0);
        int32_t hi = std::min(H, end + 6);
        int32_t sh = hi - lo;
        size_t npx = size_t(sh) * size_t(W);

        std::vector<float> obs(npx), G(npx), cur(npx), field(npx * 3);
        const uint16_t* raw_s = orig + size_t(lo) * size_t(W);
        for (size_t i = 0; i < npx; ++i) obs[i] = float(raw_s[i]);

        // Generate 3-channel deterministic Gauss/3 field
        for (int32_t r = 0; r < sh; ++r) {
            uint64_t row_base = uint64_t(lo + r) * uint64_t(W);
            for (int32_t x = 0; x < W; ++x) {
                float s = float(row_base + uint64_t(x)) + shift;
                size_t b = (size_t(r) * W + x) * 3;
                field[b + 0] = float(cpu_det_gauss_f64(cpu_pro_random_840(s + 1.0f), cpu_pro_random_840(s + 100.0f)) / 3.0);
                field[b + 1] = float(cpu_det_gauss_f64(cpu_pro_random_840(s + 2.0f), cpu_pro_random_840(s + 200.0f)) / 3.0);
                field[b + 2] = float(cpu_det_gauss_f64(cpu_pro_random_840(s + 3.0f), cpu_pro_random_840(s + 300.0f)) / 3.0);
            }
        }

        // Pass 1 Green + Picard
        for (int32_t r = 0; r < sh; ++r) {
            int ym1 = cpu_reflect_idx(r - 1, sh), yp1 = cpu_reflect_idx(r + 1, sh);
            int ym2 = cpu_reflect_idx(r - 2, sh), yp2 = cpu_reflect_idx(r + 2, sh);
            for (int32_t x = 0; x < W; ++x) {
                float c = obs[r * W + x];
                if (cpu_cfa_color(r, x, cfa_id) == 1) { G[r * W + x] = c; continue; }
                int xm1 = cpu_reflect_idx(x - 1, W), xp1 = cpu_reflect_idx(x + 1, W);
                int xm2 = cpu_reflect_idx(x - 2, W), xp2 = cpu_reflect_idx(x + 2, W);
                float l1 = obs[r * W + xm1], r1 = obs[r * W + xp1];
                float u1 = obs[ym1 * W + x], d1 = obs[yp1 * W + x];
                float l2 = obs[r * W + xm2], r2 = obs[r * W + xp2];
                float u2 = obs[ym2 * W + x], d2 = obs[yp2 * W + x];
                float gh = (l1 + r1) * 0.5f, gv = (u1 + d1) * 0.5f;
                float dh = std::fabs(l1 - r1) + std::fabs(2.0f * c - l2 - r2);
                float dv = std::fabs(u1 - d1) + std::fabs(2.0f * c - u2 - d2);
                float wh = 1.0f / (dh * dh + 16.0f), wv = 1.0f / (dv * dv + 16.0f);
                G[r * W + x] = (wh * gh + wv * gv) / (wh + wv);
            }
        }
        for (int32_t r = 0; r < sh; ++r) {
            for (int32_t x = 0; x < W; ++x) {
                float rv, gv, bv;
                cpu_eval_rgb(obs.data(), G.data(), r, x, sh, W, cfa_id, rv, gv, bv);
                size_t b = (size_t(r) * W + x) * 3;
                float d0 = float(std::sqrt(std::max(0.0, double(rv) * double(a0) + double(b0)))) * field[b + 0];
                float d1 = float(std::sqrt(std::max(0.0, double(gv) * double(a1) + double(b1)))) * field[b + 1];
                float d2 = float(std::sqrt(std::max(0.0, double(bv) * double(a2) + double(b2)))) * field[b + 2];
                cur[r * W + x] = std::clamp(obs[r * W + x] - ((d0 + d1) + d2), 0.0f, 65535.0f);
            }
        }

        // Pass 2 Green + dual-root quadratic
        for (int32_t r = 0; r < sh; ++r) {
            int ym1 = cpu_reflect_idx(r - 1, sh), yp1 = cpu_reflect_idx(r + 1, sh);
            int ym2 = cpu_reflect_idx(r - 2, sh), yp2 = cpu_reflect_idx(r + 2, sh);
            for (int32_t x = 0; x < W; ++x) {
                float c = cur[r * W + x];
                if (cpu_cfa_color(r, x, cfa_id) == 1) { G[r * W + x] = c; continue; }
                int xm1 = cpu_reflect_idx(x - 1, W), xp1 = cpu_reflect_idx(x + 1, W);
                int xm2 = cpu_reflect_idx(x - 2, W), xp2 = cpu_reflect_idx(x + 2, W);
                float l1 = cur[r * W + xm1], r1 = cur[r * W + xp1];
                float u1 = cur[ym1 * W + x], d1 = cur[yp1 * W + x];
                float l2 = cur[r * W + xm2], r2 = cur[r * W + xp2];
                float u2 = cur[ym2 * W + x], d2 = cur[yp2 * W + x];
                float gh = (l1 + r1) * 0.5f, gv = (u1 + d1) * 0.5f;
                float dh = std::fabs(l1 - r1) + std::fabs(2.0f * c - l2 - r2);
                float dv = std::fabs(u1 - d1) + std::fabs(2.0f * c - u2 - d2);
                float wh = 1.0f / (dh * dh + 16.0f), wv = 1.0f / (dv * dv + 16.0f);
                G[r * W + x] = (wh * gh + wv * gv) / (wh + wv);
            }
        }

        for (int32_t r = y0 - lo; r < end - lo; ++r) {
            size_t row_off = size_t(lo + r) * size_t(W);
            uint16_t* dst_row = clean + row_off;
            uint16_t* lo_row = write_iv ? (lower_out + row_off) : nullptr;
            uint16_t* hi_row = write_iv ? (upper_out + row_off) : nullptr;
            for (int32_t x = 0; x < W; ++x) {
                if (write_iv) { lo_row[x] = 1; hi_row[x] = 0; }
                uint16_t rv_raw = raw_s[r * W + x];
                if (rv_raw == 65535) { dst_row[x] = 65535; continue; }
                float rv, gv, bv;
                cpu_eval_rgb(cur.data(), G.data(), r, x, sh, W, cfa_id, rv, gv, bv);
                size_t b = (size_t(r) * W + x) * 3;
                double d0 = std::sqrt(std::max(0.0, double(rv) * double(a0) + double(b0))) * double(field[b + 0]);
                double d1 = std::sqrt(std::max(0.0, double(gv) * double(a1) + double(b1))) * double(field[b + 1]);
                double d2 = std::sqrt(std::max(0.0, double(bv) * double(a2) + double(b2))) * double(field[b + 2]);
                int c0 = cpu_cfa_color(r, x, cfa_id);
                double d_other, g0, a_own, b_own;
                if (c0 == 0) { d_other = d1 + d2; g0 = field[b + 0]; a_own = a0; b_own = b0; }
                else if (c0 == 1) { d_other = d0 + d2; g0 = field[b + 1]; a_own = a1; b_own = b1; }
                else { d_other = d0 + d1; g0 = field[b + 2]; a_own = a2; b_own = b2; }
                double sol = cpu_solve_own_quad(double(rv_raw) - d_other, g0, a_own, b_own, double(cur[r * W + x]));
                if (write_iv && rv_raw == 0) {
                    uint16_t lv, hv;
                    cpu_zero_interval(1.0 - d_other, g0, a_own, b_own, lv, hv);
                    lo_row[x] = lv; hi_row[x] = hv;
                    if (lv <= hv) sol = std::clamp(std::rint(sol), double(lv), double(hv));
                }
                dst_row[x] = uint16_t(std::rint(std::clamp(sol, 0.0, 65535.0)));
            }
        }
    });
    return 1;
}

} // extern "C"
