// SPDX-License-Identifier: Apache-2.0
#include "rawjxl_hash.h"

#include <cstring>
#if defined(__aarch64__)
#if defined(__APPLE__)
#include <sys/sysctl.h>
#elif defined(__ANDROID__) || defined(__linux__)
#include <sys/auxv.h>
#endif
#if defined(__has_include)
#if __has_include(<arm_neon.h>)
#include <arm_neon.h>
#define RAWJXL_HAVE_ARM_NEON_SHA 1
#endif
#endif
#endif


namespace rawjxl_detail {
namespace {

inline uint32_t rotl32(uint32_t x, unsigned n) { return (x << n) | (x >> (32u - n)); }
inline uint32_t rotr32(uint32_t x, unsigned n) { return (x >> n) | (x << (32u - n)); }

inline uint32_t load_le32(const uint8_t* p) {
    return uint32_t(p[0]) | (uint32_t(p[1]) << 8) | (uint32_t(p[2]) << 16) | (uint32_t(p[3]) << 24);
}
inline void store_le32(uint8_t* p, uint32_t v) {
    p[0] = uint8_t(v); p[1] = uint8_t(v >> 8); p[2] = uint8_t(v >> 16); p[3] = uint8_t(v >> 24);
}
inline uint32_t load_be32(const uint8_t* p) {
    return (uint32_t(p[0]) << 24) | (uint32_t(p[1]) << 16) | (uint32_t(p[2]) << 8) | uint32_t(p[3]);
}
inline void store_be32(uint8_t* p, uint32_t v) {
    p[0] = uint8_t(v >> 24); p[1] = uint8_t(v >> 16); p[2] = uint8_t(v >> 8); p[3] = uint8_t(v);
}

constexpr uint32_t kMd5T[64] = {
    0xd76aa478, 0xe8c7b756, 0x242070db, 0xc1bdceee, 0xf57c0faf, 0x4787c62a, 0xa8304613, 0xfd469501,
    0x698098d8, 0x8b44f7af, 0xffff5bb1, 0x895cd7be, 0x6b901122, 0xfd987193, 0xa679438e, 0x49b40821,
    0xf61e2562, 0xc040b340, 0x265e5a51, 0xe9b6c7aa, 0xd62f105d, 0x02441453, 0xd8a1e681, 0xe7d3fbc8,
    0x21e1cde6, 0xc33707d6, 0xf4d50d87, 0x455a14ed, 0xa9e3e905, 0xfcefa3f8, 0x676f02d9, 0x8d2a4c8a,
    0xfffa3942, 0x8771f681, 0x6d9d6122, 0xfde5380c, 0xa4beea44, 0x4bdecfa9, 0xf6bb4b60, 0xbebfbc70,
    0x289b7ec6, 0xeaa127fa, 0xd4ef3085, 0x04881d05, 0xd9d4d039, 0xe6db99e5, 0x1fa27cf8, 0xc4ac5665,
    0xf4292244, 0x432aff97, 0xab9423a7, 0xfc93a039, 0x655b59c3, 0x8f0ccc92, 0xffeff47d, 0x85845dd1,
    0x6fa87e4f, 0xfe2ce6e0, 0xa3014314, 0x4e0811a1, 0xf7537e82, 0xbd3af235, 0x2ad7d2bb, 0xeb86d391,
};

constexpr unsigned kMd5S[64] = {
    7,12,17,22, 7,12,17,22, 7,12,17,22, 7,12,17,22,
    5,9,14,20, 5,9,14,20, 5,9,14,20, 5,9,14,20,
    4,11,16,23, 4,11,16,23, 4,11,16,23, 4,11,16,23,
    6,10,15,21, 6,10,15,21, 6,10,15,21, 6,10,15,21,
};

void md5_block(Md5Ctx* c, const uint8_t* p) {
    uint32_t m[16];
    for (int i = 0; i < 16; ++i) m[i] = load_le32(p + 4 * i);
    uint32_t a = c->state[0], b = c->state[1], cc = c->state[2], d = c->state[3];
    for (int i = 0; i < 64; ++i) {
        uint32_t f; unsigned g;
        if (i < 16) { f = (b & cc) | (~b & d); g = unsigned(i); }
        else if (i < 32) { f = (d & b) | (~d & cc); g = (5u * unsigned(i) + 1u) & 15u; }
        else if (i < 48) { f = b ^ cc ^ d; g = (3u * unsigned(i) + 5u) & 15u; }
        else { f = cc ^ (b | ~d); g = (7u * unsigned(i)) & 15u; }
        uint32_t tmp = d;
        d = cc;
        cc = b;
        b = b + rotl32(a + f + kMd5T[i] + m[g], kMd5S[i]);
        a = tmp;
    }
    c->state[0] += a; c->state[1] += b; c->state[2] += cc; c->state[3] += d;
}

constexpr uint32_t kShaK[64] = {
    0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,
    0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
    0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,
    0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
    0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,
    0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
    0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,
    0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2,
};

void sha_block(Sha256Ctx* c, const uint8_t* p) {
    uint32_t w[64];
    for (int i = 0; i < 16; ++i) w[i] = load_be32(p + 4 * i);
    for (int i = 16; i < 64; ++i) {
        uint32_t s0 = rotr32(w[i-15], 7) ^ rotr32(w[i-15], 18) ^ (w[i-15] >> 3);
        uint32_t s1 = rotr32(w[i-2], 17) ^ rotr32(w[i-2], 19) ^ (w[i-2] >> 10);
        w[i] = w[i-16] + s0 + w[i-7] + s1;
    }
    uint32_t a=c->state[0],b=c->state[1],cc=c->state[2],d=c->state[3],
             e=c->state[4],f=c->state[5],g=c->state[6],h=c->state[7];
    for (int i = 0; i < 64; ++i) {
        uint32_t S1 = rotr32(e,6) ^ rotr32(e,11) ^ rotr32(e,25);
        uint32_t ch = (e & f) ^ (~e & g);
        uint32_t t1 = h + S1 + ch + kShaK[i] + w[i];
        uint32_t S0 = rotr32(a,2) ^ rotr32(a,13) ^ rotr32(a,22);
        uint32_t maj = (a & b) ^ (a & cc) ^ (b & cc);
        uint32_t t2 = S0 + maj;
        h=g; g=f; f=e; e=d+t1; d=cc; cc=b; b=a; a=t1+t2;
    }
    c->state[0]+=a; c->state[1]+=b; c->state[2]+=cc; c->state[3]+=d;
    c->state[4]+=e; c->state[5]+=f; c->state[6]+=g; c->state[7]+=h;
}

#if defined(RAWJXL_HAVE_ARM_NEON_SHA)
__attribute__((target("sha2,neon")))
void sha256_blocks_hw(uint32_t st[8], const uint8_t* p, size_t nblocks) {
    static const uint32_t K[64] = {
        0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,
        0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
        0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,
        0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
        0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,
        0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
        0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,
        0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2
    };
    auto rotr = [](uint32_t x, unsigned n) { return (x >> n) | (x << (32u - n)); };
    uint32x4_t s0 = vld1q_u32(st), s1 = vld1q_u32(st + 4);
    for (size_t b = 0; b < nblocks; ++b, p += 64) {
        uint32_t w[64];
        for (int i = 0; i < 16; ++i) {
            uint32_t v;
            std::memcpy(&v, p + 4 * i, 4);
            #if __BYTE_ORDER__ == __ORDER_LITTLE_ENDIAN__
            v = __builtin_bswap32(v);
            #endif
            w[i] = v;
        }
        for (int i = 16; i < 64; ++i) {
            uint32_t x = w[i-15], y = w[i-2];
            uint32_t sg0 = rotr(x, 7) ^ rotr(x, 18) ^ (x >> 3);
            uint32_t sg1 = rotr(y, 17) ^ rotr(y, 19) ^ (y >> 10);
            w[i] = w[i-16] + sg0 + w[i-7] + sg1;
        }
        uint32x4_t q0 = s0, q1 = s1;
        for (int j = 0; j < 16; ++j) {
            uint32x4_t wk = vaddq_u32(vld1q_u32(w + 4 * j), vld1q_u32(K + 4 * j));
            uint32x4_t nq0 = vsha256hq_u32(q0, q1, wk);
            uint32x4_t nq1 = vsha256h2q_u32(q1, q0, wk);
            q0 = nq0; q1 = nq1;
        }
        s0 = vaddq_u32(q0, s0);
        s1 = vaddq_u32(q1, s1);
    }
    vst1q_u32(st, s0); vst1q_u32(st + 4, s1);
}
#endif

bool sha_hw_available() {
#if defined(RAWJXL_HAVE_ARM_NEON_SHA)
    static const bool ok = []() -> bool {
    #if defined(__APPLE__)
        int val = 0;
        size_t sz = sizeof(val);
        if (sysctlbyname("hw.optional.arm.FEAT_SHA256", &val, &sz, nullptr, 0) == 0) return val != 0;
        return false;
    #elif defined(__ANDROID__) || defined(__linux__)
        return (getauxval(AT_HWCAP) & (1UL << 7 /* HWCAP_SHA2 */)) != 0;
    #else
        return false;
    #endif
    }();
    return ok;
#else
    return false;
#endif
}

void sha256_compress_many(Sha256Ctx* ctx, const uint8_t* p, size_t nblocks) {
#if defined(RAWJXL_HAVE_ARM_NEON_SHA)
    if (sha_hw_available()) {
        sha256_blocks_hw(ctx->state, p, nblocks);
        return;
    }
#endif
    for (size_t i = 0; i < nblocks; ++i) sha_block(ctx, p + i * 64);
}

}  // namespace

void md5_init(Md5Ctx* ctx) {
    ctx->state[0] = 0x67452301; ctx->state[1] = 0xefcdab89;
    ctx->state[2] = 0x98badcfe; ctx->state[3] = 0x10325476;
    ctx->bitlen = 0; ctx->buf_len = 0;
}

void md5_update(Md5Ctx* ctx, const void* data, size_t len) {
    const uint8_t* p = static_cast<const uint8_t*>(data);
    ctx->bitlen += uint64_t(len) * 8u;
    while (len > 0) {
        size_t take = 64 - ctx->buf_len;
        if (take > len) take = len;
        std::memcpy(ctx->buf + ctx->buf_len, p, take);
        ctx->buf_len += take; p += take; len -= take;
        if (ctx->buf_len == 64) { md5_block(ctx, ctx->buf); ctx->buf_len = 0; }
    }
}

void md5_final(Md5Ctx* ctx, uint8_t out[16]) {
    uint64_t saved_bits = ctx->bitlen;
    uint8_t pad[72] = {0x80};
    size_t pad_len = (ctx->buf_len < 56) ? (56 - ctx->buf_len) : (120 - ctx->buf_len);
    md5_update(ctx, pad, pad_len);
    uint8_t lenb[8];
    for (int i = 0; i < 8; ++i) lenb[i] = uint8_t(saved_bits >> (8 * i));
    md5_update(ctx, lenb, 8);
    for (int i = 0; i < 4; ++i) store_le32(out + 4 * i, ctx->state[i]);
}

void md5_one(const void* data, size_t len, uint8_t out[16]) {
    Md5Ctx c; md5_init(&c); md5_update(&c, data, len); md5_final(&c, out);
}

void sha256_init(Sha256Ctx* ctx) {
    static const uint32_t init[8] = {
        0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19
    };
    std::memcpy(ctx->state, init, sizeof(init));
    ctx->bitlen = 0; ctx->buf_len = 0;
}

void sha256_update(Sha256Ctx* ctx, const void* data, size_t len) {
    const uint8_t* p = static_cast<const uint8_t*>(data);
    ctx->bitlen += static_cast<uint64_t>(len) * 8u;
    if (ctx->buf_len != 0) {
        size_t need = 64 - ctx->buf_len;
        if (len < need) {
            std::memcpy(ctx->buf + ctx->buf_len, p, len);
            ctx->buf_len += len;
            return;
        }
        std::memcpy(ctx->buf + ctx->buf_len, p, need);
        sha256_compress_many(ctx, ctx->buf, 1);
        ctx->buf_len = 0;
        p += need;
        len -= need;
    }
    size_t nblocks = len / 64;
    if (nblocks != 0) {
        sha256_compress_many(ctx, p, nblocks);
        p += nblocks * 64;
        len -= nblocks * 64;
    }
    if (len != 0) {
        std::memcpy(ctx->buf, p, len);
        ctx->buf_len = len;
    }
}
void sha256_final(Sha256Ctx* ctx, uint8_t out[32]) {
    uint64_t saved_bits = ctx->bitlen;
    uint8_t pad[128] = {0x80};
    size_t pad_len = (ctx->buf_len < 56) ? (56 - ctx->buf_len) : (120 - ctx->buf_len);
    sha256_update(ctx, pad, pad_len);
    uint8_t lenb[8];
    for (int i = 0; i < 8; ++i) lenb[i] = uint8_t(saved_bits >> (56 - 8 * i));
    sha256_update(ctx, lenb, 8);
    for (int i = 0; i < 8; ++i) store_be32(out + 4 * i, ctx->state[i]);
}

void sha256_one(const void* data, size_t len, uint8_t out[32]) {
    Sha256Ctx c; sha256_init(&c); sha256_update(&c, data, len); sha256_final(&c, out);
}

void sha256_hex(const uint8_t digest[32], char out_hex[65]) {
    static const char h[] = "0123456789abcdef";
    for (int i = 0; i < 32; ++i) {
        out_hex[2 * i] = h[digest[i] >> 4];
        out_hex[2 * i + 1] = h[digest[i] & 15];
    }
    out_hex[64] = '\0';
}

}  // namespace rawjxl_detail
