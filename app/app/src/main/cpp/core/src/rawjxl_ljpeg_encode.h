// SPDX-License-Identifier: Apache-2.0
// Ported from this repository's rawmax_inverse_all.py LJPEG-92 tile encoder.
// The mobile writer supplies bounded parallelism and fixed 256x256 Bayer tiles.
#pragma once
#include <algorithm>
#include <cstdint>
#include <cstring>
#include <vector>

namespace rawjxl_ljpeg {
struct HuffNode {
    uint64_t freq;
    std::vector<int> syms;
    bool operator<(const HuffNode& o) const {
        if (freq != o.freq) return freq < o.freq;
        return syms < o.syms;
    }
};

static void lj92_build_huff(
    const uint32_t counts[17],
    uint8_t bits_out[16],
    uint8_t hval_out[17], int& n_hval,
    uint8_t hlen_out[17], uint32_t hcode_out[17])
{
    std::vector<HuffNode> items;
    items.reserve(18);
    for (int s = 0; s < 17; ++s) {
        if (counts[s] > 0) items.push_back(HuffNode{counts[s], {s}});
    }
    items.push_back(HuffNode{0, {17}});
    if (items.size() == 1) items.push_back(HuffNode{0, {0}});

    int lengths[18] = {};
    while (items.size() > 1) {
        auto it1 = std::min_element(items.begin(), items.end());
        HuffNode lo = std::move(*it1);
        items.erase(it1);
        auto it2 = std::min_element(items.begin(), items.end());
        HuffNode hi = std::move(*it2);
        items.erase(it2);
        for (int s : lo.syms) lengths[s]++;
        for (int s : hi.syms) lengths[s]++;
        HuffNode merged;
        merged.freq = lo.freq + hi.freq;
        merged.syms.reserve(lo.syms.size() + hi.syms.size());
        merged.syms.insert(merged.syms.end(), lo.syms.begin(), lo.syms.end());
        merged.syms.insert(merged.syms.end(), hi.syms.begin(), hi.syms.end());
        items.push_back(std::move(merged));
    }

    int bits[33] = {};
    for (int s = 0; s < 18; ++s) {
        if (lengths[s] > 0) bits[lengths[s]]++;
    }
    for (int i = 32; i > 16; --i) {
        while (bits[i] > 0) {
            int j = i - 2;
            while (bits[j] == 0) --j;
            bits[i] -= 2;
            bits[i - 1] += 1;
            bits[j + 1] += 2;
            bits[j] -= 1;
        }
    }
    int last_i = 16;
    while (last_i > 0 && bits[last_i] == 0) --last_i;
    if (last_i > 0) bits[last_i] -= 1;

    int active[17];
    int n_act = 0;
    for (int s = 0; s < 17; ++s) {
        if (counts[s] > 0) active[n_act++] = s;
    }
    std::sort(active, active + n_act, [&](int a, int b) {
        if (counts[a] != counts[b]) return counts[a] > counts[b];
        return a < b;
    });

    std::memset(hlen_out, 0, 17);
    std::memset(hcode_out, 0, 17 * sizeof(uint32_t));
    n_hval = 0;
    uint32_t code = 0;
    int idx = 0;
    for (int len = 1; len <= 16; ++len) {
        bits_out[len - 1] = uint8_t(bits[len]);
        for (int k = 0; k < bits[len]; ++k) {
            int sym = active[idx++];
            hlen_out[sym] = uint8_t(len);
            hcode_out[sym] = code;
            hval_out[n_hval++] = uint8_t(sym);
            code++;
        }
        code <<= 1;
    }
}

static inline void lj92_emit_u32_be(uint8_t*& dst, uint32_t w32) {
    uint32_t inv = ~w32;
    if (((inv - 0x01010101u) & ~inv & 0x80808080u) == 0u) {
        uint32_t be = __builtin_bswap32(w32);  // Android arm64 is little-endian
        std::memcpy(dst, &be, 4);
        dst += 4;
    } else {
        for (int s = 24; s >= 0; s -= 8) {
            uint8_t b = uint8_t(w32 >> s);
            *dst++ = b;
            if (b == 0xFF) *dst++ = 0x00;
        }
    }
}

// The DNG writer has already gathered, interleaved and edge-padded this tile.
static void encode(const uint16_t* tile, int tw, int th, std::vector<uint8_t>& out) {
    const int npx = th * tw;
    std::vector<int32_t> diff(npx);
    std::vector<uint8_t> ssss(npx);
    uint32_t counts0[17] = {}, counts1[17] = {};

    for (int r = 0; r < th; ++r) {
        const uint16_t* row = tile + size_t(r) * tw;
        const uint16_t* prev_row = (r > 0) ? (tile + size_t(r - 1) * tw) : nullptr;
        int32_t* drow = diff.data() + size_t(r) * tw;
        uint8_t* srow = ssss.data() + size_t(r) * tw;
        for (int c = 0; c < tw; ++c) {
            int32_t pred = (c >= 2) ? int32_t(row[c - 2]) : (prev_row ? int32_t(prev_row[c]) : 32768);
            int32_t d = (int32_t(row[c]) - pred) & 0xFFFF;
            if (d >= 32768) d -= 65536;
            drow[c] = d;
            uint32_t ad = uint32_t(d < 0 ? -d : d);
            uint8_t s = (ad == 0u) ? 0u : uint8_t(32 - __builtin_clz(ad));
            srow[c] = s;
            if (c & 1) counts1[s]++; else counts0[s]++;
        }
    }

    uint8_t bits0[16], bits1[16], hval0[17], hval1[17], hlen0[17], hlen1[17];
    uint32_t hcode0[17], hcode1[17];
    int nh0 = 0, nh1 = 0;
    lj92_build_huff(counts0, bits0, hval0, nh0, hlen0, hcode0);
    lj92_build_huff(counts1, bits1, hval1, nh1, hlen1, hcode1);

    // Worst-case size: header (~80B) + 4 bytes/px * 2 (0xFF stuffing) + EOI
    out.resize(size_t(npx) * 8 + 256);
    uint8_t* p = out.data();
    // SOI
    *p++ = 0xFF; *p++ = 0xD8;
    // SOF3 (16-bit, th, tw/2, 2 components)
    *p++ = 0xFF; *p++ = 0xC3;
    *p++ = 0x00; *p++ = 14;
    *p++ = 16;
    *p++ = uint8_t(th >> 8); *p++ = uint8_t(th & 0xFF);
    int w2 = tw >> 1;
    *p++ = uint8_t(w2 >> 8); *p++ = uint8_t(w2 & 0xFF);
    *p++ = 2;
    *p++ = 1; *p++ = 0x11; *p++ = 0;
    *p++ = 2; *p++ = 0x11; *p++ = 0;
    // DHT0
    uint16_t dht0_len = uint16_t(2 + 1 + 16 + nh0);
    *p++ = 0xFF; *p++ = 0xC4; *p++ = uint8_t(dht0_len >> 8); *p++ = uint8_t(dht0_len & 0xFF);
    *p++ = 0x00;
    std::memcpy(p, bits0, 16); p += 16;
    std::memcpy(p, hval0, nh0); p += nh0;
    // DHT1
    uint16_t dht1_len = uint16_t(2 + 1 + 16 + nh1);
    *p++ = 0xFF; *p++ = 0xC4; *p++ = uint8_t(dht1_len >> 8); *p++ = uint8_t(dht1_len & 0xFF);
    *p++ = 0x01;
    std::memcpy(p, bits1, 16); p += 16;
    std::memcpy(p, hval1, nh1); p += nh1;
    // SOS
    *p++ = 0xFF; *p++ = 0xDA;
    *p++ = 0x00; *p++ = 10;
    *p++ = 2;
    *p++ = 1; *p++ = 0x00;
    *p++ = 2; *p++ = 0x10;
    *p++ = 1; *p++ = 0; *p++ = 0;

    // Entropy bitstream
    uint64_t bitbuf = 0;
    int nbits = 0;
    for (int i = 0; i < npx; ++i) {
        uint8_t s = ssss[i];
        int32_t d = diff[i];
        uint8_t ex_len = (s == 16) ? 0 : s;
        uint32_t ex_val = (ex_len == 0) ? 0u : uint32_t(d < 0 ? (d + ((1 << ex_len) - 1)) : d);
        uint8_t hl = (i & 1) ? hlen1[s] : hlen0[s];
        uint32_t hc = (i & 1) ? hcode1[s] : hcode0[s];
        int tb = int(hl) + int(ex_len);
        uint64_t code = (uint64_t(hc) << ex_len) | uint64_t(ex_val);
        bitbuf = (bitbuf << tb) | code;
        nbits += tb;
        if (nbits >= 32) {
            nbits -= 32;
            uint32_t w32 = uint32_t(bitbuf >> nbits);
            lj92_emit_u32_be(p, w32);
        }
    }
    while (nbits >= 8) {
        nbits -= 8;
        uint8_t b = uint8_t((bitbuf >> nbits) & 0xFFu);
        *p++ = b;
        if (b == 0xFF) *p++ = 0x00;
    }
    if (nbits > 0) {
        int pad = 8 - nbits;
        uint8_t b = uint8_t(((bitbuf << pad) | ((1u << pad) - 1u)) & 0xFFu);
        *p++ = b;
        if (b == 0xFF) *p++ = 0x00;
    }
    // EOI
    *p++ = 0xFF; *p++ = 0xD9;
    out.resize(size_t(p - out.data()));
}
}  // namespace rawjxl_ljpeg
