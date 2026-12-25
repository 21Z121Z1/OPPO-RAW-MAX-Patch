// Minimal zero-dependency MD5 (RFC 1321) and SHA-256 (FIPS 180-4) implementations.
// SPDX-License-Identifier: Apache-2.0
#pragma once
#include <stddef.h>
#include <stdint.h>

namespace rawjxl_detail {

struct Md5Ctx {
    uint32_t state[4];
    uint64_t bitlen;
    uint8_t buf[64];
    size_t buf_len;
};

void md5_init(Md5Ctx* ctx);
void md5_update(Md5Ctx* ctx, const void* data, size_t len);
void md5_final(Md5Ctx* ctx, uint8_t out[16]);
void md5_one(const void* data, size_t len, uint8_t out[16]);

struct Sha256Ctx {
    uint32_t state[8];
    uint64_t bitlen;
    uint8_t buf[64];
    size_t buf_len;
};

void sha256_init(Sha256Ctx* ctx);
void sha256_update(Sha256Ctx* ctx, const void* data, size_t len);
void sha256_final(Sha256Ctx* ctx, uint8_t out[32]);
void sha256_one(const void* data, size_t len, uint8_t out[32]);
void sha256_hex(const uint8_t digest[32], char out_hex[65]);

}  // namespace rawjxl_detail
