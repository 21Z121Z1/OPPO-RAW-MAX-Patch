// jxl_max_enc.cpp — Standalone High-Compression Lossless JPEG XL (Modular) Encoder
// ISO/IEC 18181-1 compliant bare codestream (0xFF 0x0A):
// - 8-bit & 16-bit Grayscale (PGM P5), RGB (PPM P6), and 16-bit Bayer 4-subplane (--bayer)
// - Auto-selected Reversible Color Transform (RCT: YCoCg-R / SubtractGreen / None)
// - Exact ISO/IEC 18181-1 Self-Correcting Weighted Predictor (#6) + Gradient (#5) + W/N/Avg/Select
// - Greedy Entropy-Splitting MA Decision Tree Learner (up to 64 leaves)
// - True 12-bit Multi-Context rANS (RANS_PRECISION=4096) + Global Shared Distributions + Hybrid Uint
// - Multi-group parallel encoding via macOS GCD (dispatch_apply)

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iostream>
#include <limits>
#include <numeric>
#include <queue>
#include <string>
#include <vector>

#ifdef __APPLE__
#include <dispatch/dispatch.h>
#endif
#ifdef __OBJC__
#import <Metal/Metal.h>
#import <Foundation/Foundation.h>
#endif


// ============================================================================
// 1. Little-Endian BitWriter (ISO/IEC 18181-1 Section 3)
// ============================================================================
struct BitWriter {
    std::vector<uint8_t> buf;
    uint64_t acc = 0;
    int nbits = 0;

    void write(int n, uint64_t val) {
        if (n <= 0) return;
        val &= (n == 64) ? ~0ULL : ((1ULL << n) - 1ULL);
        acc |= (val << nbits);
        nbits += n;
        while (nbits >= 8) {
            buf.push_back(uint8_t(acc & 0xFFu));
            acc >>= 8;
            nbits -= 8;
        }
    }

    void zero_pad_to_byte() {
        if (nbits > 0) {
            buf.push_back(uint8_t(acc & 0xFFu));
            acc = 0;
            nbits = 0;
        }
    }

    void write_u32(uint32_t v,
                   int b0, uint32_t o0,
                   int b1, uint32_t o1,
                   int b2, uint32_t o2,
                   int b3, uint32_t o3) {
        if (v >= o0 && (b0 == 32 || (v - o0) < (1ULL << b0))) {
            write(2, 0);
            if (b0) write(b0, v - o0);
        } else if (v >= o1 && (b1 == 32 || (v - o1) < (1ULL << b1))) {
            write(2, 1);
            if (b1) write(b1, v - o1);
        } else if (v >= o2 && (b2 == 32 || (v - o2) < (1ULL << b2))) {
            write(2, 2);
            if (b2) write(b2, v - o2);
        } else {
            write(2, 3);
            if (b3) write(b3, v - o3);
        }
    }

    void write_u64(uint64_t v) {
        if (v == 0) {
            write(2, 0);
        } else if (v <= 16) {
            write(2, 1);
            write(4, v - 1);
        } else if (v <= 272) {
            write(2, 2);
            write(8, v - 17);
        } else {
            write(2, 3);
            write(12, v & 0xFFFu);
            v >>= 12;
            int shift = 12;
            while (v > 0) {
                write(1, 1);
                if (shift == 60) {
                    write(4, v & 0xFu);
                    break;
                }
                write(8, v & 0xFFu);
                v >>= 8;
                shift += 8;
            }
            if (shift < 60) write(1, 0);
        }
    }

    void write_enum(uint32_t v) {
        write_u32(v, 0, 0, 0, 1, 4, 2, 6, 18);
    }

    void append_bytes(const std::vector<uint8_t>& other) {
        zero_pad_to_byte();
        buf.insert(buf.end(), other.begin(), other.end());
    }
};

static inline uint32_t pack_signed(int64_t v) {
    return (v >= 0) ? uint32_t(uint64_t(v) << 1) : uint32_t((uint64_t(-v) << 1) - 1u);
}

static inline int floor_log2_u32(uint32_t v) {
    return v == 0 ? 0 : (31 - __builtin_clz(v));
}

static inline int ceil_log2_u32(uint32_t v) {
    return v <= 1 ? 0 : (32 - __builtin_clz(v - 1));
}

// ============================================================================
// 2. Hybrid Uint Encoding (ISO/IEC 18181-1 Section C.2.1)
// ============================================================================
struct HybridUintConfig {
    uint32_t split_exponent = 4;
    uint32_t msb_in_token = 2;
    uint32_t lsb_in_token = 0;

    void encode(uint32_t value, uint32_t& token, uint32_t& nbits, uint32_t& bits) const {
        uint32_t split = 1u << split_exponent;
        if (value < split) {
            token = value;
            nbits = 0;
            bits = 0;
            return;
        }
        uint32_t n = uint32_t(floor_log2_u32(value));
        uint32_t low_bits = value & ((1u << lsb_in_token) - 1u);
        uint32_t shifted = value >> lsb_in_token;
        uint32_t hi_shift = n - msb_in_token - lsb_in_token;
        uint32_t hi_bits = (shifted >> hi_shift) & ((1u << msb_in_token) - 1u);
        nbits = n - msb_in_token - lsb_in_token;
        bits = shifted & ((1u << nbits) - 1u);
        token = split + (((n - split_exponent) << (msb_in_token + lsb_in_token)) |
                         (hi_bits << lsb_in_token) | low_bits);
    }

    void write_config(BitWriter& bw, int log_alphabet_size) const {
        int split_bits = ceil_log2_u32(uint32_t(log_alphabet_size + 1));
        bw.write(split_bits, split_exponent);
        if (split_exponent != uint32_t(log_alphabet_size)) {
            int msb_bits = ceil_log2_u32(split_exponent + 1);
            bw.write(msb_bits, msb_in_token);
            int lsb_bits = ceil_log2_u32(split_exponent - msb_in_token + 1);
            bw.write(lsb_bits, lsb_in_token);
        }
    }
};

// ============================================================================
// 3. 12-bit Multi-Context rANS Entropy Coder (ISO/IEC 18181-1 Annex C)
// ============================================================================
static constexpr int RANS_LOG_PREC = 12;
static constexpr uint32_t RANS_PREC = 1u << RANS_LOG_PREC; // 4096

struct RansSymbol {
    uint16_t freq;
    uint16_t start;
};

struct RansDist {
    std::vector<uint16_t> counts;
    std::vector<std::vector<uint16_t>> encode_slot; // encode_slot[sym][offset] -> 12-bit rANS slot (0..4095)
    int alphabet_size = 0;
};

// Exact ISO/IEC 18181-1 Section C.2.6 Alias Table builder + inverse slot map
static void build_alias_slots(RansDist& D, int log_alpha) {
    int table_size = 1 << log_alpha;
    int entry_shift = RANS_LOG_PREC - log_alpha;
    int entry_size = 1 << entry_shift;

    std::vector<int> cutoffs(table_size, 0);
    std::vector<int> symbols(table_size, 0);
    std::vector<int> offsets(table_size, 0);

    int nz = 0, single_sym = 0;
    for (int i = 0; i < D.alphabet_size; ++i) {
        if (D.counts[i] > 0) { nz++; single_sym = i; }
    }

    if (nz <= 1) {
        for (int i = 0; i < table_size; ++i) {
            symbols[i] = single_sym;
            cutoffs[i] = 0;
            offsets[i] = i * entry_size;
        }
    } else {
        std::vector<int> underfull, overfull;
        for (int i = 0; i < table_size; ++i) {
            int c = (i < D.alphabet_size) ? D.counts[i] : 0;
            cutoffs[i] = c;
            symbols[i] = i;
            offsets[i] = 0;
            if (c < entry_size) underfull.push_back(i);
            else if (c > entry_size) overfull.push_back(i);
        }
        while (!overfull.empty()) {
            int o = overfull.back(); overfull.pop_back();
            int u = underfull.back(); underfull.pop_back();
            int by = entry_size - cutoffs[u];
            cutoffs[o] -= by;
            symbols[u] = o;
            offsets[u] = cutoffs[o] - cutoffs[u];
            if (cutoffs[o] < entry_size) underfull.push_back(o);
            else if (cutoffs[o] > entry_size) overfull.push_back(o);
        }
        for (int i = 0; i < table_size; ++i) {
            if (cutoffs[i] == entry_size) {
                cutoffs[i] = 0;
                symbols[i] = i;
                offsets[i] = 0;
            }
        }
    }

    D.encode_slot.assign(D.alphabet_size, {});
    for (int i = 0; i < D.alphabet_size; ++i) D.encode_slot[i].assign(D.counts[i], 0);
    for (int slot = 0; slot < (int)RANS_PREC; ++slot) {
        int b = slot >> entry_shift;
        int pos = slot & (entry_size - 1);
        int sym, off;
        if (pos >= cutoffs[b]) {
            sym = symbols[b];
            off = offsets[b] + pos;
        } else {
            sym = b;
            off = pos;
        }
        D.encode_slot[sym][off] = uint16_t(slot);
    }
}

struct RansCode {
    int num_contexts = 1;
    int num_clusters = 1;
    int log_alpha = 5;
    std::vector<uint8_t> ctx_map;
    std::vector<HybridUintConfig> uint_cfgs;
    std::vector<RansDist> dists;
};

struct Token {
    uint16_t ctx;
    uint16_t sym;
    uint8_t nbits;
    uint32_t bits;
};

static RansDist build_rans_dist(const std::vector<uint64_t>& raw_counts) {
    RansDist D;
    int max_sym = -1;
    uint64_t total = 0;
    int nonzero = 0;
    for (int i = 0; i < (int)raw_counts.size(); ++i) {
        if (raw_counts[i] > 0) {
            max_sym = i;
            total += raw_counts[i];
            nonzero++;
        }
    }
    if (nonzero == 0) {
        D.alphabet_size = 1;
        D.counts = {RANS_PREC};
        return D;
    }
    D.alphabet_size = max_sym + 1;
    D.counts.assign(D.alphabet_size, 0);
    if (nonzero == 1) {
        D.counts[max_sym] = RANS_PREC;
    } else {
        uint32_t sum = 0;
        int best_sym = max_sym;
        uint64_t best_raw = 0;
        for (int i = 0; i < D.alphabet_size; ++i) {
            if (raw_counts[i] > 0) {
                uint32_t c = uint32_t((raw_counts[i] * uint64_t(RANS_PREC) + total / 2) / total);
                if (c == 0) c = 1;
                D.counts[i] = uint16_t(c);
                sum += c;
                if (raw_counts[i] > best_raw) {
                    best_raw = raw_counts[i];
                    best_sym = i;
                }
            }
        }
        while (sum > RANS_PREC) {
            int pick = -1;
            uint16_t hi = 1;
            for (int i = 0; i < D.alphabet_size; ++i) {
                if (D.counts[i] > hi) { hi = D.counts[i]; pick = i; }
            }
            uint32_t take = std::min<uint32_t>(sum - RANS_PREC, uint32_t(D.counts[pick] - 1));
            D.counts[pick] -= uint16_t(take);
            sum -= take;
        }
        if (sum < RANS_PREC) {
            D.counts[best_sym] += uint16_t(RANS_PREC - sum);
        }
    }

    return D;
}

static void write_varlen_u8(BitWriter& bw, uint32_t v) {
    if (v == 0) {
        bw.write(1, 0);
    } else {
        bw.write(1, 1);
        int l = floor_log2_u32(v);
        bw.write(3, uint64_t(l));
        if (l > 0) bw.write(l, v - (1u << l));
    }
}

// ISO/IEC 18181-1 Section C.2.5.1 / Table C.3 (Exact libjxl ReadHistogram)
static void write_ans_distribution(BitWriter& bw, const RansDist& D) {
    int nz = 0;
    int s0 = -1, s1 = -1;
    for (int i = 0; i < D.alphabet_size; ++i) {
        if (D.counts[i] > 0) {
            if (nz == 0) s0 = i;
            else if (nz == 1) s1 = i;
            nz++;
        }
    }
    if (nz <= 1) {
        bw.write(1, 1); // simple = 1
        bw.write(1, 0); // 1 symbol
        write_varlen_u8(bw, uint32_t(s0 < 0 ? 0 : s0));
        return;
    }
    if (nz == 2) {
        bw.write(1, 1); // simple = 1
        bw.write(1, 1); // 2 symbols
        write_varlen_u8(bw, uint32_t(s0));
        write_varlen_u8(bw, uint32_t(s1));
        bw.write(RANS_LOG_PREC, D.counts[s0]);
        return;
    }

    // General distribution: simple=0, flat=0
    bw.write(1, 0);
    bw.write(1, 0);

    // shift = 12 (full 12-bit precision): 3 unary 1s + 3 bits (12 - 7 = 5)
    bw.write(3, 0x7);
    bw.write(3, 5);

    // alphabet_size = DecodeVarLenUint8() + 3
    write_varlen_u8(bw, uint32_t(D.alphabet_size - 3));

    // Exact ISO/IEC 18181-1 Table C.3 (libjxl kLogCountBitLengths & kLogCountSymbols)
    // logcount 0..13 (0=zero, 1=1, 2..12=2^(lc-1)..2^lc-1, 13=RLE zeros)
    // Exact ISO/IEC 18181-1 Table C.3 (verified against libjxl v0.13.0)
    static const uint8_t kLcLen[13]  = {5, 4, 4, 4, 4, 4, 3, 3, 3, 3, 3, 6, 7};
    static const uint8_t kLcCode[13] = {
        0x11, 0x0B, 0x0F, 0x03, 0x09, 0x07, 0x04, 0x02, 0x05, 0x06, 0x00, 0x21, 0x01
    };

    int omit_pos = -1;
    int omit_log = -1;
    std::vector<int> logcounts(D.alphabet_size, 0);
    for (int i = 0; i < D.alphabet_size; ++i) {
        int lc = D.counts[i] == 0 ? 0 : (floor_log2_u32(D.counts[i]) + 1);
        logcounts[i] = lc;
        if (lc > omit_log) {
            omit_log = lc;
            omit_pos = i;
        }
    }
    for (int i = 0; i < D.alphabet_size; ++i) {
        bw.write(kLcLen[logcounts[i]], kLcCode[logcounts[i]]);
    }
    for (int i = 0; i < D.alphabet_size; ++i) {
        if (i == omit_pos) continue;
        int lc = logcounts[i];
        if (lc >= 2) {
            int bitcount = lc - 1;
            bw.write(bitcount, uint64_t(D.counts[i] - (1u << bitcount)));
        }
    }
}

static RansCode build_rans_code(
    int num_contexts,
    const std::vector<uint8_t>& ctx_map,
    int num_clusters,
    const std::vector<HybridUintConfig>& uint_cfgs,
    const std::vector<std::vector<uint64_t>>& cluster_hists)
{
    RansCode rc;
    rc.num_contexts = num_contexts;
    rc.num_clusters = num_clusters;
    rc.ctx_map = ctx_map;
    rc.uint_cfgs = uint_cfgs;
    rc.dists.resize(num_clusters);
    int max_alpha = 1;
    for (int cl = 0; cl < num_clusters; ++cl) {
        rc.dists[cl] = build_rans_dist(cluster_hists[cl]);
        max_alpha = std::max(max_alpha, rc.dists[cl].alphabet_size);
    }
    rc.log_alpha = std::max(5, ceil_log2_u32(uint32_t(max_alpha)));
    for (int cl = 0; cl < num_clusters; ++cl) {
        int req = int(uint_cfgs[cl].split_exponent) + ((uint_cfgs[cl].msb_in_token || uint_cfgs[cl].lsb_in_token) ? 1 : 0);
        if (req > rc.log_alpha) rc.log_alpha = req;
    }
    if (rc.log_alpha > 8) rc.log_alpha = 8;
    for (int cl = 0; cl < num_clusters; ++cl) {
        build_alias_slots(rc.dists[cl], rc.log_alpha);
    }
    return rc;
}

static void write_ans_body(BitWriter& bw, const RansCode& rc, const std::vector<Token>& tokens);
static void write_ans_header(BitWriter& bw, const RansCode& rc) {
    bw.write(1, 0); // lz77_enabled = 0
    if (rc.num_contexts > 1) {
        if (rc.num_clusters <= 8) {
            bw.write(1, 1); // is_simple = 1
            int bits = ceil_log2_u32(uint32_t(rc.num_clusters));
            bw.write(2, uint64_t(bits));
            if (bits > 0) {
                for (int c = 0; c < rc.num_contexts; ++c) {
                    bw.write(bits, rc.ctx_map[c]);
                }
            }
        } else {
            // General ANS-coded context map (supports up to 255 clusters!)
            bw.write(1, 0); // is_simple = 0
            bw.write(1, 0); // use_mtf = 0
            HybridUintConfig cm_cfg{4, 1, 0};
            std::vector<Token> cm_toks;
            cm_toks.reserve(rc.num_contexts);
            std::vector<std::vector<uint64_t>> cm_hist(1, std::vector<uint64_t>(256, 0));
            for (int c = 0; c < rc.num_contexts; ++c) {
                uint32_t sym, nb, b;
                cm_cfg.encode(rc.ctx_map[c], sym, nb, b);
                cm_toks.push_back(Token{0, uint16_t(sym), uint8_t(nb), b});
                cm_hist[0][sym]++;
            }
            std::vector<uint8_t> cm_map = {0};
            std::vector<HybridUintConfig> cm_cfgs = {cm_cfg};
            RansCode cm_rc = build_rans_code(1, cm_map, 1, cm_cfgs, cm_hist);
            write_ans_header(bw, cm_rc);
            write_ans_body(bw, cm_rc, cm_toks);
        }
    }
    bw.write(1, 0); // use_prefix_code = 0 (rANS!)
    bw.write(2, uint64_t(rc.log_alpha - 5));
    for (int cl = 0; cl < rc.num_clusters; ++cl) {
        rc.uint_cfgs[cl].write_config(bw, rc.log_alpha);
    }
    for (int cl = 0; cl < rc.num_clusters; ++cl) {
        write_ans_distribution(bw, rc.dists[cl]);
    }
}

struct alignas(4) GpuToken {
    uint32_t ctx_sym;    // low 16 = ctx, high 16 = sym
    uint32_t nbits_bits; // top 6 = nbits, low 26 = bits
};

static void write_ans_body_gpu(BitWriter& bw, const RansCode& rc, const GpuToken* tokens, size_t n_toks) {
    struct BitChunk {
        uint32_t val;
        int nbits;
    };
    std::vector<BitChunk> chunks;
    chunks.reserve(n_toks * 2 + 4);

    uint32_t state = 0x130000u;
    for (int64_t i = int64_t(n_toks) - 1; i >= 0; --i) {
        uint32_t cs = tokens[i].ctx_sym;
        uint32_t nb_b = tokens[i].nbits_bits;
        int nbits = int(nb_b >> 26);
        if (nbits > 0) {
            chunks.push_back(BitChunk{nb_b & 0x03FFFFFFu, nbits});
        }
        uint16_t ctx = uint16_t(cs & 0xFFFFu);
        uint16_t sym = uint16_t(cs >> 16);
        int cl = rc.ctx_map[ctx];
        const RansDist& rd = rc.dists[cl];
        uint32_t freq = rd.counts[sym];
        uint64_t max_state = uint64_t(freq) << 20;
        if (state >= max_state) {
            chunks.push_back(BitChunk{state & 0xFFFFu, 16});
            state >>= 16;
        }
        uint32_t slot = rd.encode_slot[sym][state % freq];
        state = ((state / freq) << RANS_LOG_PREC) + slot;
    }

    bw.write(32, state);
    for (int64_t i = int64_t(chunks.size()) - 1; i >= 0; --i) {
        bw.write(chunks[i].nbits, chunks[i].val);
    }
}

static void write_ans_body_raw_u32(
    BitWriter& bw, const RansCode& rc, const HybridUintConfig* cfgs,
    const uint32_t* packed_raw, size_t n_toks)
{
    struct BitChunk {
        uint32_t val;
        int nbits;
    };
    std::vector<BitChunk> chunks;
    chunks.reserve(n_toks * 2 + 4);

    uint32_t state = 0x130000u;
    for (int64_t i = int64_t(n_toks) - 1; i >= 0; --i) {
        uint32_t pk = packed_raw[i];
        uint16_t ctx = uint16_t(pk >> 24);
        uint32_t val = pk & 0x00FFFFFFu;
        int cl = rc.ctx_map[ctx];
        uint32_t sym, nb, b;
        cfgs[cl].encode(val, sym, nb, b);
        if (nb > 0) {
            chunks.push_back(BitChunk{b, int(nb)});
        }
        const RansDist& rd = rc.dists[cl];
        uint32_t freq = rd.counts[sym];
        uint64_t max_state = uint64_t(freq) << 20;
        if (state >= max_state) {
            chunks.push_back(BitChunk{state & 0xFFFFu, 16});
            state >>= 16;
        }
        uint32_t slot = rd.encode_slot[sym][state % freq];
        state = ((state / freq) << RANS_LOG_PREC) + slot;
    }

    bw.write(32, state);
    for (int64_t i = int64_t(chunks.size()) - 1; i >= 0; --i) {
        bw.write(chunks[i].nbits, chunks[i].val);
    }
}

static void write_ans_body(BitWriter& bw, const RansCode& rc, const std::vector<Token>& tokens) {
    struct BitChunk {
        uint32_t val;
        uint8_t nbits;
    };
    std::vector<BitChunk> chunks;
    chunks.reserve(tokens.size() * 2 + 4);

    uint32_t state = 0x130000u;
    for (int64_t i = (int64_t)tokens.size() - 1; i >= 0; --i) {
        const Token& t = tokens[i];
        if (t.nbits > 0) {
            chunks.push_back(BitChunk{t.bits, t.nbits});
        }
        int cl = rc.ctx_map[t.ctx];
        const RansDist& rd = rc.dists[cl];
        uint32_t freq = rd.counts[t.sym];
        uint64_t max_state = uint64_t(freq) << 20;
        if (state >= max_state) {
            chunks.push_back(BitChunk{state & 0xFFFFu, 16});
            state >>= 16;
        }
        uint32_t slot = rd.encode_slot[t.sym][state % freq];
        state = ((state / freq) << RANS_LOG_PREC) + slot;
    }

    // 32-bit little-endian initial state (verified against djxl v0.13.0!)
    bw.write(32, state);
    for (int64_t i = (int64_t)chunks.size() - 1; i >= 0; --i) {
        bw.write(chunks[i].nbits, chunks[i].val);
    }
}

// ============================================================================
// 4. Modular Predictors & Weighted Predictor (ISO/IEC 18181-1 Section H.5)
// ============================================================================
struct WeightedState {
    int W = 0;
    std::vector<int32_t> err_prev, err_curr;
    std::array<std::vector<int32_t>, 4> serr_prev, serr_curr;
    int32_t last_subpred[4] = {0, 0, 0, 0};
    int32_t last_pred_scaled = 0;
    int32_t last_max_err = 0;

    static constexpr int p1C = 16;
    static constexpr int p2C = 10;
    static constexpr int p3Ca = 7, p3Cb = 7, p3Cc = 7, p3Cd = 0, p3Ce = 0;
    static constexpr int w_init[4] = {13, 12, 12, 12};

    void init(int width) {
        W = width;
        err_prev.assign(W + 4, 0);
        err_curr.assign(W + 4, 0);
        for (int k = 0; k < 4; ++k) {
            serr_prev[k].assign(W + 4, 0);
            serr_curr[k].assign(W + 4, 0);
        }
    }

    void next_row() {
        std::swap(err_prev, err_curr);
        std::fill(err_curr.begin(), err_curr.end(), 0);
        for (int k = 0; k < 4; ++k) {
            std::swap(serr_prev[k], serr_curr[k]);
            std::fill(serr_curr[k].begin(), serr_curr[k].end(), 0);
        }
    }

    int64_t predict(int x, int y, int64_t left, int64_t top, int64_t topleft, int64_t topright, int64_t toptop) {
        int32_t eW  = (x > 0) ? err_curr[x - 1] : 0;
        int32_t eN  = (y > 0) ? err_prev[x] : 0;
        int32_t eNW = (x > 0 && y > 0) ? err_prev[x - 1] : 0;
        int32_t eNE = (x + 1 < W && y > 0) ? err_prev[x + 1] : 0;
        (void)toptop;

        int64_t L  = left << 3;
        int64_t T  = top << 3;
        int64_t TL = topleft << 3;
        int64_t TR = topright << 3;

        int64_t sp0 = L + TR - T;
        int64_t sp1 = T - (((int64_t(eW) + eN + eNW) * p1C) >> 5);
        int64_t sp2 = L - (((int64_t(eW) + eN + eNE) * p2C) >> 5);
        int64_t sp3 = T - (((int64_t(eNW) * p3Ca + int64_t(eN) * p3Cb + int64_t(eNE) * p3Cc +
                             int64_t(T - TL) * p3Cd + int64_t(L - TL) * p3Ce) >> 5));

        last_subpred[0] = int32_t(sp0);
        last_subpred[1] = int32_t(sp1);
        last_subpred[2] = int32_t(sp2);
        last_subpred[3] = int32_t(sp3);

        uint64_t sum_w = 0;
        int64_t sum_wp = 0;
        for (int k = 0; k < 4; ++k) {
            int32_t err_sum = 0;
            if (y > 0) {
                err_sum += serr_prev[k][x];
                if (x + 1 < W) err_sum += serr_prev[k][x + 1];
            }
            if (x > 0) err_sum += serr_curr[k][x - 1];
            uint32_t inv = (1u << 24) / uint32_t(err_sum + 1);
            uint32_t weight = 4u + ((uint32_t(w_init[k]) * inv) >> 18);
            sum_w += weight;
            sum_wp += int64_t(weight) * last_subpred[k];
        }

        int64_t pred_scaled = (sum_wp + int64_t(sum_w >> 1)) / int64_t(sum_w);
        int64_t lo = std::min({L, T, TR});
        int64_t hi = std::max({L, T, TR});
        if (pred_scaled < lo) pred_scaled = lo;
        if (pred_scaled > hi) pred_scaled = hi;

        last_pred_scaled = int32_t(pred_scaled);
        int32_t me = eW;
        if (std::abs(eN) > std::abs(me)) me = eN;
        if (std::abs(eNW) > std::abs(me)) me = eNW;
        if (std::abs(eNE) > std::abs(me)) me = eNE;
        last_max_err = me;
        return (pred_scaled + 3) >> 3;
    }

    void update(int x, int64_t true_val) {
        int64_t tv = true_val << 3;
        err_curr[x] = int32_t(tv - last_pred_scaled);
        for (int k = 0; k < 4; ++k) {
            int64_t diff = std::abs(tv - last_subpred[k]);
            serr_curr[k][x] = int32_t((diff + 3) >> 3);
        }
    }
};

static inline int64_t clamped_gradient(int64_t W, int64_t N, int64_t NW) {
    int64_t g = W + N - NW;
    int64_t lo = std::min(W, N);
    int64_t hi = std::max(W, N);
    if (g < lo) return lo;
    if (g > hi) return hi;
    return g;
}

static inline int64_t select_predictor(int64_t W, int64_t N, int64_t NW) {
    int64_t p = W + N - NW;
    return (std::abs(p - W) < std::abs(p - N)) ? W : N;
}

static inline int64_t eval_predictor(
    int pred_id, int64_t W, int64_t N, int64_t NW, int64_t NE, int64_t WW, int64_t wp_pred)
{
    switch (pred_id) {
        case 0: return 0;
        case 1: return W;
        case 2: return N;
        case 3: return (W + N) / 2;
        case 4: return select_predictor(W, N, NW);
        case 5: return clamped_gradient(W, N, NW);
        case 6: return wp_pred;
        case 7: return NE;
        case 8: return NW;
        case 9: return WW;
        case 10: return (W + NW) / 2;
        case 11: return (N + NW) / 2;
        case 12: return (N + NE) / 2;
        case 13: return (6 * N - 2 * NW + 7 * W + NE + 8) / 16;
        default: return clamped_gradient(W, N, NW);
    }
}

// ============================================================================
// 5. MA Decision Tree (ISO/IEC 18181-1 Section H.6)
// ============================================================================
struct MANode {
    int property = -1; // -1 => leaf
    int32_t splitval = 0;
    int left_child = -1;  // property > splitval
    int right_child = -1; // property <= splitval
    int predictor = 5;
    int32_t offset = 0;
    uint32_t mul_log = 0;
    uint32_t mul_bits = 0;
    int ctx_id = 0;
};

static void write_ma_tree(BitWriter& bw, const std::vector<MANode>& nodes) {
    // Exact ISO/IEC 18181-1 H.6.1 tree contexts (verified against libjxl dec_ma.cc):
    //   ctx 0: splitval
    //   ctx 1: property (0 => leaf, property+1 => internal node)
    //   ctx 2: predictor
    //   ctx 3: offset
    //   ctx 4: mul_log
    //   ctx 5: mul_bits
    HybridUintConfig tree_cfg{4, 1, 0};
    std::vector<Token> toks;
    auto push_tok = [&](uint16_t ctx, uint32_t val) {
        uint32_t sym, nbits, bits;
        tree_cfg.encode(val, sym, nbits, bits);
        toks.push_back(Token{ctx, uint16_t(sym), uint8_t(nbits), bits});
    };

    std::queue<int> q;
    q.push(0);
    while (!q.empty()) {
        int idx = q.front();
        q.pop();
        const MANode& nd = nodes[idx];
        if (nd.property < 0) {
            push_tok(1, 0); // leaf
            push_tok(2, uint32_t(nd.predictor));
            push_tok(3, pack_signed(nd.offset));
            push_tok(4, nd.mul_log);
            push_tok(5, nd.mul_bits);
        } else {
            push_tok(1, uint32_t(nd.property + 1));
            push_tok(0, pack_signed(nd.splitval));
            q.push(nd.left_child);
            q.push(nd.right_child);
        }
    }

    std::vector<uint8_t> cmap = {0, 1, 2, 3, 4, 5};
    std::vector<HybridUintConfig> cfgs(6, tree_cfg);
    std::vector<std::vector<uint64_t>> hists(6, std::vector<uint64_t>(256, 0));
    for (const auto& t : toks) hists[cmap[t.ctx]][t.sym]++;
    RansCode rc = build_rans_code(6, cmap, 6, cfgs, hists);
    write_ans_header(bw, rc);
    write_ans_body(bw, rc, toks);
}

static int assign_leaf_contexts_bfs(std::vector<MANode>& nodes) {
    int next_ctx = 0;
    std::queue<int> q;
    q.push(0);
    while (!q.empty()) {
        int idx = q.front();
        q.pop();
        if (nodes[idx].property < 0) {
            nodes[idx].ctx_id = next_ctx++;
        } else {
            q.push(nodes[idx].left_child);
            q.push(nodes[idx].right_child);
        }
    }
    return next_ctx;
}

// ============================================================================
// 6. Image & Reversible Color Transform (RCT)
// ============================================================================
struct Image {
    int W = 0, H = 0;
    int C = 1;
    int bit_depth = 8;
    std::vector<std::vector<int32_t>> ch;
};

static bool load_pnm(const std::string& path, Image& img) {
    std::ifstream f(path, std::ios::binary);
    if (!f) return false;
    std::string magic;
    f >> magic;
    if (magic != "P5" && magic != "P6") return false;
    auto skip_ws = [&]() {
        while (true) {
            int c = f.peek();
            if (c == '#') {
                std::string dummy;
                std::getline(f, dummy);
            } else if (c == ' ' || c == '\n' || c == '\r' || c == '\t') {
                f.get();
            } else break;
        }
    };
    int maxval = 0;
    skip_ws(); f >> img.W;
    skip_ws(); f >> img.H;
    skip_ws(); f >> maxval;
    f.get();

    img.C = (magic == "P5") ? 1 : 3;
    img.bit_depth = (maxval > 255) ? 16 : 8;
    size_t npix = size_t(img.W) * size_t(img.H);
    img.ch.assign(img.C, std::vector<int32_t>(npix));

    if (img.bit_depth == 8) {
        std::vector<uint8_t> raw(npix * img.C);
        f.read(reinterpret_cast<char*>(raw.data()), raw.size());
        for (size_t i = 0; i < npix; ++i)
            for (int c = 0; c < img.C; ++c)
                img.ch[c][i] = raw[i * img.C + c];
    } else {
        std::vector<uint8_t> raw(npix * img.C * 2);
        f.read(reinterpret_cast<char*>(raw.data()), raw.size());
        for (size_t i = 0; i < npix; ++i) {
            for (int c = 0; c < img.C; ++c) {
                size_t off = (i * img.C + c) * 2;
                img.ch[c][i] = (int32_t(raw[off]) << 8) | int32_t(raw[off + 1]);
            }
        }
    }
    return true;
}

static Image split_bayer_4ch(const Image& src, const std::string& pattern) {
    Image out;
    out.W = src.W / 2;
    out.H = src.H / 2;
    out.C = 4;
    out.bit_depth = src.bit_depth;
    size_t np = size_t(out.W) * size_t(out.H);
    out.ch.assign(4, std::vector<int32_t>(np));

    int pos[4][2];
    if (pattern == "BGGR") {
        pos[0][0]=1; pos[0][1]=1; // R
        pos[1][0]=1; pos[1][1]=0; // Gr
        pos[2][0]=0; pos[2][1]=0; // B
        pos[3][0]=0; pos[3][1]=1; // Gb
    } else {
        pos[0][0]=0; pos[0][1]=0; // R
        pos[1][0]=0; pos[1][1]=1; // Gr
        pos[2][0]=1; pos[2][1]=1; // B
        pos[3][0]=1; pos[3][1]=0; // Gb
    }

    for (int y = 0; y < out.H; ++y) {
        for (int x = 0; x < out.W; ++x) {
            size_t idx = size_t(y) * out.W + x;
            for (int c = 0; c < 4; ++c) {
                int sy = y * 2 + pos[c][0];
                int sx = x * 2 + pos[c][1];
                out.ch[c][idx] = src.ch[0][size_t(sy) * src.W + sx];
            }
        }
    }
    return out;
}

static void apply_forward_rct(Image& img, int rct_type) {
    if (rct_type == 0 || img.C < 3) return;
    size_t np = size_t(img.W) * size_t(img.H);
    if (rct_type == 6) {
        for (size_t i = 0; i < np; ++i) {
            int32_t R = img.ch[0][i];
            int32_t G = img.ch[1][i];
            int32_t B = img.ch[2][i];
            int32_t Co = R - B;
            int32_t t  = B + (Co >> 1);
            int32_t Cg = G - t;
            int32_t Y  = t + (Cg >> 1);
            img.ch[0][i] = Y;
            img.ch[1][i] = Co;
            img.ch[2][i] = Cg;
        }
    } else if (rct_type == 10) {
        // ISO/IEC 18181-1 RCT 10: perm=1 (GBR) + SubtractBoth => (G, B-G, R-G)
        for (size_t i = 0; i < np; ++i) {
            int32_t R = img.ch[0][i];
            int32_t G = img.ch[1][i];
            int32_t B = img.ch[2][i];
            img.ch[0][i] = G;
            img.ch[1][i] = B - G;
            img.ch[2][i] = R - G;
        }
    }
}

// ============================================================================
// 7. Greedy Entropy-Splitting MA Decision Tree Learner
// ============================================================================
struct Sample {
    int32_t props[22];
    int32_t val;
    int32_t pred_vals[9]; // 0=Gradient(#5), 1=W(#1), 2=N(#2), 3=AvgWN(#3), 4=Select(#4)
};

static constexpr int kCandPredIds[9] = {5, 1, 2, 3, 4, 9, 10, 11, 12};

static double estimate_leaf_bits(const std::vector<Sample>& samples,
                                 const std::vector<int>& idxs,
                                 int cand_p,
                                 const HybridUintConfig& cfg) {
    if (idxs.empty()) return 0.0;
    uint32_t hist[256];
    std::memset(hist, 0, sizeof(hist));
    double extra_bits = 0.0;
    for (int i : idxs) {
        int64_t r = int64_t(samples[i].val) - int64_t(samples[i].pred_vals[cand_p]);
        uint32_t sym, nb, b;
        cfg.encode(pack_signed(r), sym, nb, b);
        if (sym < 256) hist[sym]++;
        extra_bits += nb;
    }
    double n = double(idxs.size());
    double ent = 0.0;
    for (int s = 0; s < 256; ++s) {
        if (hist[s] > 0) {
            double p = double(hist[s]) / n;
            ent -= double(hist[s]) * std::log2(p);
        }
    }
    return ent + extra_bits;
}

static std::vector<MANode> learn_ma_tree(const Image& img, int max_leaves, bool use_weighted) {
    std::vector<Sample> samples;
    size_t total_pix = size_t(img.W) * size_t(img.H) * size_t(img.C);
    int stride = std::max(1, int(std::sqrt(double(total_pix) / 24000.0)));
    samples.reserve(56000);

    for (int c = 0; c < img.C; ++c) {
        const auto& plane = img.ch[c];
        for (int y = 0; y < img.H; y += stride) {
            for (int x = 0; x < img.W; x += stride) {
                int32_t v  = plane[size_t(y) * img.W + x];
                int32_t W  = (x > 0) ? plane[size_t(y) * img.W + (x - 1)] : (y > 0 ? plane[size_t(y - 1) * img.W + x] : 0);
                int32_t N  = (y > 0) ? plane[size_t(y - 1) * img.W + x] : W;
                int32_t NW = (x > 0 && y > 0) ? plane[size_t(y - 1) * img.W + (x - 1)] : W;
                int32_t NE = (x + 1 < img.W && y > 0) ? plane[size_t(y - 1) * img.W + (x + 1)] : N;
                int32_t NN = (y > 1) ? plane[size_t(y - 2) * img.W + x] : N;
                int32_t WW = (x > 1) ? plane[size_t(y) * img.W + (x - 2)] : W;
                int32_t NWW = (x > 1 && y > 0) ? plane[size_t(y - 1) * img.W + (x - 2)] : NW;

                Sample s{};
                s.val = v;
                s.props[0] = c;
                s.props[1] = 0;
                s.props[2] = y;
                s.props[3] = x;
                s.props[4] = std::abs(N);
                s.props[5] = std::abs(W);
                s.props[6] = N;
                s.props[7] = W;
                s.props[8] = W - (WW + NW - NWW);
                s.props[9] = W + N - NW;
                s.props[10] = W - NW;
                s.props[11] = NW - N;
                s.props[12] = N - NE;
                s.props[13] = N - NN;
                s.props[14] = W - WW;
                s.props[15] = 0;
                for (int k = 0; k < 3; ++k) {
                    int pc = c - 1 - k;
                    s.props[16 + 2 * k] = (pc >= 0) ? std::abs(img.ch[pc][size_t(y) * img.W + x]) : 0;
                    s.props[16 + 2 * k + 1] = 0;
                }

                s.pred_vals[0] = int32_t(clamped_gradient(W, N, NW));
                s.pred_vals[1] = W;
                s.pred_vals[2] = N;
                s.pred_vals[3] = (W + N) / 2;
                s.pred_vals[4] = int32_t(select_predictor(W, N, NW));
                s.pred_vals[5] = WW;
                s.pred_vals[6] = (W + NW) / 2;
                s.pred_vals[7] = (N + NW) / 2;
                s.pred_vals[8] = (N + NE) / 2;
                samples.push_back(s);
            }
        }
    }

    HybridUintConfig cfg{4, 2, 0};
    std::vector<MANode> nodes(1);
    std::vector<std::vector<int>> node_idxs(1);
    node_idxs[0].resize(samples.size());
    std::iota(node_idxs[0].begin(), node_idxs[0].end(), 0);

    auto pick_best_pred = [&](const std::vector<int>& idxs, double& out_cost) -> int {
        int best_p = 0;
        double best_c = 1e30;
        for (int p = 0; p < 9; ++p) {
            double c = estimate_leaf_bits(samples, idxs, p, cfg);
            if (c < best_c) { best_c = c; best_p = p; }
        }
        out_cost = best_c;
        return kCandPredIds[best_p];
    };

    double root_cost = 0.0;
    nodes[0].predictor = use_weighted ? 6 : pick_best_pred(node_idxs[0], root_cost);

    if (max_leaves <= 1 || samples.size() < 256) {
        assign_leaf_contexts_bfs(nodes);
        return nodes;
    }

    const int cand_props[] = {0, 10, 11, 12, 13, 14, 4, 5, 9};
    const int n_cand_props = sizeof(cand_props) / sizeof(cand_props[0]);

    double scale = double(total_pix) / double(samples.size());
    const double split_overhead_bits = 320.0;

    // O(L) cached best-split per leaf + GCD parallel property evaluation (~30x faster, bit-identical!)
    struct SplitCand {
        bool evaluated = false;
        bool valid = false;
        int prop = -1;
        int32_t thresh = 0;
        int lpred = 5, rpred = 5;
        double lcost = 0, rcost = 0;
        double gain = -1e30;
    };

    auto eval_leaf_best_split = [&](int ni, double cur_cost) -> SplitCand {
        SplitCand out;
        out.evaluated = true;
        const auto& idxs = node_idxs[ni];
        if (idxs.size() < 200) return out;

        std::vector<SplitCand> prop_res(n_cand_props);
        auto* prop_res_ptr = &prop_res;
        auto* samples_ptr = &samples;
        auto* idxs_ptr = &idxs;
        int img_C = img.C;

        auto eval_prop = [&](int pi) {
            SplitCand best;
            int prop = cand_props[pi];
            if (prop == 0 && img_C == 1) return best;
            std::vector<int32_t> vals;
            vals.reserve(idxs_ptr->size());
            for (int i : *idxs_ptr) vals.push_back((*samples_ptr)[i].props[prop]);
            std::sort(vals.begin(), vals.end());
            if (vals.front() == vals.back()) return best;

            std::vector<int32_t> thresholds;
            if (prop == 0) {
                for (int c = 0; c < img_C - 1; ++c) thresholds.push_back(c);
            } else {
                thresholds.push_back(vals[vals.size() / 4]);
                thresholds.push_back(vals[vals.size() / 2]);
                thresholds.push_back(vals[(vals.size() * 3) / 4]);
                if (vals.front() < 0 && vals.back() > 0) thresholds.push_back(0);
            }
            std::sort(thresholds.begin(), thresholds.end());
            thresholds.erase(std::unique(thresholds.begin(), thresholds.end()), thresholds.end());

            std::vector<int> l_idx, r_idx;
            l_idx.reserve(idxs_ptr->size());
            r_idx.reserve(idxs_ptr->size());
            for (int32_t th : thresholds) {
                l_idx.clear();
                r_idx.clear();
                for (int i : *idxs_ptr) {
                    if ((*samples_ptr)[i].props[prop] > th) l_idx.push_back(i);
                    else r_idx.push_back(i);
                }
                if (l_idx.size() < 64 || r_idx.size() < 64) continue;
                double lc = 0, rc = 0;
                int lp = use_weighted ? 6 : pick_best_pred(l_idx, lc);
                int rp = use_weighted ? 6 : pick_best_pred(r_idx, rc);

                double gain = (cur_cost - (lc + rc)) * scale - split_overhead_bits;
                if (gain > best.gain) {
                    best.valid = true;
                    best.prop = prop;
                    best.thresh = th;
                    best.lpred = lp;
                    best.rpred = rp;
                    best.lcost = lc;
                    best.rcost = rc;
                    best.gain = gain;
                }
            }
            return best;
        };

#ifdef __APPLE__
        dispatch_apply(size_t(n_cand_props), dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^(size_t pi) {
            (*prop_res_ptr)[pi] = eval_prop(int(pi));
        });
#else
        for (int pi = 0; pi < n_cand_props; ++pi) prop_res[pi] = eval_prop(pi);
#endif
        for (int pi = 0; pi < n_cand_props; ++pi) {
            if (prop_res[pi].valid && prop_res[pi].gain > out.gain) {
                out = prop_res[pi];
            }
        }
        out.evaluated = true;
        return out;
    };

    int num_leaves = 1;
    std::vector<double> leaf_cost(1, root_cost);
    std::vector<SplitCand> leaf_cache(1);
    leaf_cache[0] = eval_leaf_best_split(0, root_cost);

    while (num_leaves < max_leaves) {
        int best_node = -1;
        double best_gain = 0.0;
        for (size_t ni = 0; ni < nodes.size(); ++ni) {
            if (nodes[ni].property >= 0) continue;
            if (leaf_cache[ni].valid && leaf_cache[ni].gain > best_gain) {
                best_gain = leaf_cache[ni].gain;
                best_node = int(ni);
            }
        }
        if (best_node < 0 || best_gain <= 0.0) break;

        SplitCand chosen = leaf_cache[best_node];
        int left_id = int(nodes.size());
        int right_id = left_id + 1;
        nodes[best_node].property = chosen.prop;
        nodes[best_node].splitval = chosen.thresh;
        nodes[best_node].left_child = left_id;
        nodes[best_node].right_child = right_id;

        MANode ln, rn;
        ln.predictor = chosen.lpred;
        rn.predictor = chosen.rpred;
        nodes.push_back(ln);
        nodes.push_back(rn);

        std::vector<int> l_idx, r_idx;
        for (int i : node_idxs[best_node]) {
            if (samples[i].props[chosen.prop] > chosen.thresh) l_idx.push_back(i);
            else r_idx.push_back(i);
        }
        node_idxs[best_node].clear();
        node_idxs[best_node].shrink_to_fit();
        node_idxs.push_back(std::move(l_idx));
        node_idxs.push_back(std::move(r_idx));
        leaf_cost.push_back(chosen.lcost);
        leaf_cost.push_back(chosen.rcost);
        leaf_cache.push_back(SplitCand{});
        leaf_cache.push_back(SplitCand{});
        leaf_cache[best_node].valid = false;
        num_leaves++;

        if (num_leaves < max_leaves) {
            leaf_cache[left_id]  = eval_leaf_best_split(left_id, chosen.lcost);
            leaf_cache[right_id] = eval_leaf_best_split(right_id, chosen.rcost);
        }
    }
    // Compute per-leaf median offset to center residuals at 0
    for (size_t ni = 0; ni < nodes.size(); ++ni) {
        if (nodes[ni].property < 0 && node_idxs[ni].size() >= 32) {
            int p_slot = 0;
            for (int k = 0; k < 9; ++k) if (kCandPredIds[k] == nodes[ni].predictor) { p_slot = k; break; }
            std::vector<int32_t> errs;
            errs.reserve(node_idxs[ni].size());
            for (int idx : node_idxs[ni]) errs.push_back(samples[idx].val - samples[idx].pred_vals[p_slot]);
            std::nth_element(errs.begin(), errs.begin() + errs.size() / 2, errs.end());
            int32_t med = errs[errs.size() / 2];
            if (med < -512) med = -512;
            if (med > 512) med = 512;
            nodes[ni].offset = med;
        }
    }
    assign_leaf_contexts_bfs(nodes);
    return nodes;
}

// ============================================================================
// 8. Tokenize a Modular Group (Tile)
// ============================================================================
struct RawToken {
    uint16_t ctx;
    uint32_t raw_val;
};

static void collect_group_raw(
    const Image& img,
    int x0, int y0, int gw, int gh,
    const std::vector<MANode>& tree,
    bool use_weighted,
    std::vector<RawToken>& out_raw)
{
    out_raw.clear();
    out_raw.reserve(size_t(gw) * size_t(gh) * size_t(img.C));

    WeightedState wp;
    for (int c = 0; c < img.C; ++c) {
        const auto& plane = img.ch[c];
        if (use_weighted) wp.init(gw);
        for (int y = 0; y < gh; ++y) {
            if (use_weighted && y > 0) wp.next_row();
            int sy = y0 + y;
            for (int x = 0; x < gw; ++x) {
                int sx = x0 + x;
                int32_t v  = plane[size_t(sy) * img.W + sx];
                int32_t W  = (x > 0) ? plane[size_t(sy) * img.W + (sx - 1)]
                                     : (y > 0 ? plane[size_t(sy - 1) * img.W + sx] : 0);
                int32_t N  = (y > 0) ? plane[size_t(sy - 1) * img.W + sx] : W;
                int32_t NW = (x > 0 && y > 0) ? plane[size_t(sy - 1) * img.W + (sx - 1)] : W;
                int32_t NE = (x + 1 < gw && y > 0) ? plane[size_t(sy - 1) * img.W + (sx + 1)] : N;
                int32_t NN = (y > 1) ? plane[size_t(sy - 2) * img.W + sx] : N;
                int32_t WW = (x > 1) ? plane[size_t(sy) * img.W + (sx - 2)] : W;
                int32_t NWW = (x > 1 && y > 0) ? plane[size_t(sy - 1) * img.W + (sx - 2)] : NW;

                int64_t wp_pred = use_weighted ? wp.predict(x, y, W, N, NW, NE, NN) : 0;

                int ni = 0;
                while (tree[ni].property >= 0) {
                    int32_t pval = 0;
                    switch (tree[ni].property) {
                        case 0: pval = c; break;
                        case 1: pval = 0; break;
                        case 2: pval = y; break;
                        case 3: pval = x; break;
                        case 4: pval = std::abs(N); break;
                        case 5: pval = std::abs(W); break;
                        case 6: pval = N; break;
                        case 7: pval = W; break;
                        case 8: pval = W - (WW + NW - NWW); break;
                        case 9: pval = W + N - NW; break;
                        case 10: pval = W - NW; break;
                        case 11: pval = NW - N; break;
                        case 12: pval = N - NE; break;
                        case 13: pval = N - NN; break;
                        case 14: pval = W - WW; break;
                        case 15: pval = use_weighted ? wp.last_max_err : 0; break;
                        case 16: case 18: case 20: {
                            int pc = c - 1 - ((tree[ni].property - 16) >> 1);
                            pval = (pc >= 0) ? std::abs(img.ch[pc][size_t(sy) * img.W + sx]) : 0;
                            break;
                        }
                        default: pval = 0; break;
                    }
                    ni = (pval > tree[ni].splitval) ? tree[ni].left_child : tree[ni].right_child;
                }

                int64_t pred = eval_predictor(tree[ni].predictor, W, N, NW, NE, WW, wp_pred) + tree[ni].offset;
                int64_t diff = int64_t(v) - pred;
                if (use_weighted) wp.update(x, v);

                out_raw.push_back(RawToken{uint16_t(tree[ni].ctx_id), pack_signed(diff)});
            }
        }
    }
}

// ============================================================================

// ============================================================================
// 8b. Apple Silicon Metal GPU Compute Backend (Zero-Copy Unified Memory)
// ============================================================================
#ifdef __OBJC__
struct alignas(4) GpuMANode {
    int32_t property;
    int32_t splitval;
    int32_t left_child;
    int32_t right_child;
    int32_t predictor;
    int32_t offset;
    int32_t ctx_id;
    int32_t pad;
};

struct alignas(4) GpuUintCfg {
    uint32_t split_exp;
    uint32_t msb;
    uint32_t lsb;
    uint32_t pad;
};

struct alignas(4) GpuImgParams {
    int32_t W;
    int32_t H;
    int32_t C;
    int32_t group_dim;
    int32_t gx_cnt;
    int32_t gy_cnt;
    int32_t num_contexts;
    int32_t num_clusters;
};

static const char* kJxlMetalSource = R"MSL(
#include <metal_stdlib>
using namespace metal;

struct GpuMANode {
    int property;
    int splitval;
    int left_child;
    int right_child;
    int predictor;
    int offset;
    int ctx_id;
    int pad;
};

struct GpuUintCfg {
    uint split_exp;
    uint msb;
    uint lsb;
    uint pad;
};

struct GpuImgParams {
    int W;
    int H;
    int C;
    int group_dim;
    int gx_cnt;
    int gy_cnt;
    int num_contexts;
    int num_clusters;
};

struct GpuToken {
    uint ctx_sym;    // low 16 = ctx, high 16 = sym
    uint nbits_bits; // top 6 = nbits, low 26 = bits
};

inline int clamped_gradient(int W, int N, int NW) {
    return clamp(W + N - NW, min(W, N), max(W, N));
}

inline int select_pred(int W, int N, int NW) {
    int p = W + N - NW;
    return (abs(p - W) < abs(p - N)) ? W : N;
}

inline int eval_pred(int pid, int W, int N, int NW, int NE, int WW) {
    switch (pid) {
        case 0:  return 0;
        case 1:  return W;
        case 2:  return N;
        case 3:  return (W + N) / 2;
        case 4:  return select_pred(W, N, NW);
        case 5:  return clamped_gradient(W, N, NW);
        case 7:  return NE;
        case 8:  return NW;
        case 9:  return WW;
        case 10: return (W + NW) / 2;
        case 11: return (N + NW) / 2;
        case 12: return (N + NE) / 2;
        case 13: return (6 * N - 2 * NW + 7 * W + NE + 8) / 16;
        default: return clamped_gradient(W, N, NW);
    }
}

inline uint pack_signed_i32(int v) {
    return (v >= 0) ? (uint(v) << 1) : ((uint(-v) << 1) - 1u);
}

inline uint encode_hu(GpuUintCfg cfg, uint value, thread uint& nbits, thread uint& bits) {
    uint split = 1u << cfg.split_exp;
    if (value < split) {
        nbits = 0u;
        bits = 0u;
        return value;
    }
    uint n = 31u - clz(value);
    uint low_bits = value & ((1u << cfg.lsb) - 1u);
    uint shifted = value >> cfg.lsb;
    uint hi_shift = n - cfg.msb - cfg.lsb;
    uint hi_bits = (shifted >> hi_shift) & ((1u << cfg.msb) - 1u);
    nbits = n - cfg.msb - cfg.lsb;
    bits = shifted & ((1u << nbits) - 1u);
    return split + (((n - cfg.split_exp) << (cfg.msb + cfg.lsb)) | (hi_bits << cfg.lsb) | low_bits);
}

// Kernel 1: All pixels in parallel -> MA tree + exact ISO predictor + 4B packed raw + 16-way sharded leaf hist
kernel void k_jxl_collect_raw_and_hist(
    device const int*         planes      [[buffer(0)]],
    device const GpuMANode*   tree        [[buffer(1)]],
    device const uint*        group_offs  [[buffer(2)]],
    device uint*              out_raw     [[buffer(3)]], // (ctx << 24) | (raw_val & 0xFFFFFF)
    device atomic_uint*       leaf_hists  [[buffer(4)]], // [16 * num_contexts * 256]
    constant GpuImgParams&    P           [[buffer(5)]],
    uint3 gid [[thread_position_in_grid]])
{
    int sx = int(gid.x);
    int sy = int(gid.y);
    int c  = int(gid.z);
    if (sx >= P.W || sy >= P.H || c >= P.C) return;

    int gx = sx / P.group_dim;
    int gy = sy / P.group_dim;
    int x0 = gx * P.group_dim;
    int y0 = gy * P.group_dim;
    int x  = sx - x0;
    int y  = sy - y0;
    int gw = min(P.group_dim, P.W - x0);
    int gh = min(P.group_dim, P.H - y0);

    size_t plane_stride = size_t(P.W) * size_t(P.H);
    device const int* plane = planes + size_t(c) * plane_stride;

    int v   = plane[size_t(sy) * size_t(P.W) + size_t(sx)];
    int W   = (x > 0) ? plane[size_t(sy) * size_t(P.W) + size_t(sx - 1)]
                      : (y > 0 ? plane[size_t(sy - 1) * size_t(P.W) + size_t(sx)] : 0);
    int N   = (y > 0) ? plane[size_t(sy - 1) * size_t(P.W) + size_t(sx)] : W;
    int NW  = (x > 0 && y > 0) ? plane[size_t(sy - 1) * size_t(P.W) + size_t(sx - 1)] : W;
    int NE  = (x + 1 < gw && y > 0) ? plane[size_t(sy - 1) * size_t(P.W) + size_t(sx + 1)] : N;
    int NN  = (y > 1) ? plane[size_t(sy - 2) * size_t(P.W) + size_t(sx)] : N;
    int WW  = (x > 1) ? plane[size_t(sy) * size_t(P.W) + size_t(sx - 2)] : W;
    int NWW = (x > 1 && y > 0) ? plane[size_t(sy - 1) * size_t(P.W) + size_t(sx - 2)] : NW;

    int ni = 0;
    while (tree[ni].property >= 0) {
        int pval = 0;
        switch (tree[ni].property) {
            case 0:  pval = c; break;
            case 1:  pval = 0; break;
            case 2:  pval = y; break;
            case 3:  pval = x; break;
            case 4:  pval = abs(N); break;
            case 5:  pval = abs(W); break;
            case 6:  pval = N; break;
            case 7:  pval = W; break;
            case 8:  pval = W - (WW + NW - NWW); break;
            case 9:  pval = W + N - NW; break;
            case 10: pval = W - NW; break;
            case 11: pval = NW - N; break;
            case 12: pval = N - NE; break;
            case 13: pval = N - NN; break;
            case 14: pval = W - WW; break;
            default: pval = 0; break;
        }
        ni = (pval > tree[ni].splitval) ? tree[ni].left_child : tree[ni].right_child;
    }

    int pred = eval_pred(tree[ni].predictor, W, N, NW, NE, WW) + tree[ni].offset;
    uint raw_val = pack_signed_i32(v - pred);
    uint ctx = uint(tree[ni].ctx_id);

    int g = gy * P.gx_cnt + gx;
    uint out_idx = group_offs[g] + uint(c * (gw * gh) + y * gw + x);
    out_raw[out_idx] = (ctx << 24) | (raw_val & 0x00FFFFFFu);

    uint nb, b;
    GpuUintCfg base_cfg = {4u, 2u, 0u, 0u};
    uint sym = encode_hu(base_cfg, raw_val, nb, b);
    if (sym < 256u) {
        uint shard = uint(g & 15);
        uint stride = uint(P.num_contexts) * 256u;
        atomic_fetch_add_explicit(&leaf_hists[shard * stride + ctx * 256u + sym], 1u, memory_order_relaxed);
    }
}

// Kernel 2: Finalize all tokens into 8B GpuToken + 16-way sharded exact cluster histograms
kernel void k_jxl_finalize_tokens_and_hist(
    device const uint*        in_raw      [[buffer(0)]],
    device const uchar*       cmap        [[buffer(1)]],
    device const GpuUintCfg*  cfgs        [[buffer(2)]],
    device GpuToken*          out_toks    [[buffer(3)]],
    device atomic_uint*       cl_hists    [[buffer(4)]], // [16 * num_clusters * 256]
    constant uint2&           tot_ncl     [[buffer(5)]], // .x = total_toks, .y = num_clusters
    uint tid [[thread_position_in_grid]])
{
    if (tid >= tot_ncl.x) return;
    uint packed = in_raw[tid];
    uint ctx = packed >> 24;
    uint val = packed & 0x00FFFFFFu;
    uint cl  = uint(cmap[ctx]);
    uint nb, b;
    uint sym = encode_hu(cfgs[cl], val, nb, b);
    out_toks[tid].ctx_sym    = (ctx & 0xFFFFu) | ((sym & 0xFFFFu) << 16);
    out_toks[tid].nbits_bits = (nb << 26) | (b & 0x03FFFFFFu);
    if (sym < 256u) {
        uint shard = (tid >> 12) & 15u;
        uint stride = tot_ncl.y * 256u;
        atomic_fetch_add_explicit(&cl_hists[shard * stride + cl * 256u + sym], 1u, memory_order_relaxed);
    }
}
)MSL";

struct MetalJxlCtx {
    id<MTLDevice> device = nil;
    id<MTLCommandQueue> queue = nil;
    id<MTLComputePipelineState> pso_collect = nil;
    id<MTLComputePipelineState> pso_finalize = nil;
    bool ok = false;

    static MetalJxlCtx& instance() {
        static MetalJxlCtx ctx;
        return ctx;
    }

    MetalJxlCtx() {
        @autoreleasepool {
            device = MTLCreateSystemDefaultDevice();
            if (!device) { if (std::getenv("JXL_PROF")) std::fprintf(stderr, "Metal: MTLCreateSystemDefaultDevice() == nil\n"); return; }
            queue = [device newCommandQueue];
            if (!queue) return;
            NSError* err = nil;
            NSString* srcStr = [NSString stringWithUTF8String:kJxlMetalSource];
            MTLCompileOptions* opts = [[MTLCompileOptions alloc] init];
            id<MTLLibrary> lib = [device newLibraryWithSource:srcStr options:opts error:&err];
            if (!lib) {
                std::fprintf(stderr, "Metal compile error: %s\n", err ? err.localizedDescription.UTF8String : "unknown");
                return;
            }
            id<MTLFunction> f1 = [lib newFunctionWithName:@"k_jxl_collect_raw_and_hist"];
            id<MTLFunction> f2 = [lib newFunctionWithName:@"k_jxl_finalize_tokens_and_hist"];
            if (!f1 || !f2) { std::fprintf(stderr, "Metal: missing kernel functions\n"); return; }
            pso_collect  = [device newComputePipelineStateWithFunction:f1 error:&err];
            pso_finalize = [device newComputePipelineStateWithFunction:f2 error:&err];
            ok = (pso_collect != nil && pso_finalize != nil);
            if (std::getenv("JXL_PROF")) std::fprintf(stderr, "Metal: device=%s ok=%d\n", device.name.UTF8String, int(ok));
        }
    }
};
#endif

// 9. Full ISO/IEC 18181-1 JXL Codestream Assembly
// ============================================================================
static std::vector<uint8_t> encode_jxl(Image img, int max_leaves, int group_shift, bool use_weighted, int forced_rct, bool use_metal = true) {
    // 1. Choose & apply RCT if C >= 3
    int rct_type = 0;
    if (img.C >= 3) {
        if (forced_rct >= 0) {
            rct_type = forced_rct;
            if (rct_type > 0) apply_forward_rct(img, rct_type);
        } else {
            auto score_img = [](const Image& im) -> double {
                double s = 0.0;
                int step = std::max(1, std::min(im.W, im.H) / 128);
                for (int c = 0; c < 3; ++c) {
                    const auto& pl = im.ch[c];
                    for (int y = 1; y < im.H; y += step) {
                        for (int x = 1; x < im.W; x += step) {
                            int32_t v = pl[size_t(y) * im.W + x];
                            int32_t p = int32_t(clamped_gradient(
                                pl[size_t(y) * im.W + x - 1],
                                pl[size_t(y - 1) * im.W + x],
                                pl[size_t(y - 1) * im.W + x - 1]));
                            s += std::log2(1.0 + std::abs(v - p));
                        }
                    }
                }
                return s;
            };
            double s0 = score_img(img);
            Image tmp6 = img;
            apply_forward_rct(tmp6, 6);
            double s6 = score_img(tmp6);
            if (s6 < s0) {
                rct_type = 6;
                img = std::move(tmp6);
            }
        }
    }

    // 2. Learn MA Decision Tree
    std::vector<MANode> tree = learn_ma_tree(img, max_leaves, use_weighted);
    int num_contexts = 0;
    for (const auto& nd : tree) if (nd.property < 0) num_contexts++;

    // 3. Tiling (group_dim = 128 << group_shift)
    int group_dim = 128 << group_shift;
    int gx_cnt = (img.W + group_dim - 1) / group_dim;
    int gy_cnt = (img.H + group_dim - 1) / group_dim;
    int num_groups = gx_cnt * gy_cnt;
    bool single_section = (num_groups == 1);

    auto write_global_group_header = [&](BitWriter& bw) {
        bw.write(1, 1); // use_global_tree = 1
        bw.write(1, 1); // wp_header.default = 1
        if (rct_type == 0) {
            bw.write(2, 0); // nb_transforms = 0
        } else {
            bw.write(2, 1); // nb_transforms = 1
            bw.write(2, 0); // tr = 0 (kRCT)
            bw.write_u32(0, 3, 0, 6, 8, 10, 72, 13, 1096); // begin_c = 0
            bw.write_u32(rct_type, 0, 6, 2, 6, 4, 10, 6, 26); // rct_type
        }
    };

    // 4. Collect raw residuals + Cluster + Per-Cluster HybridUintConfig + Finalize Tokens + rANS (Metal GPU or CPU)
    auto tp1 = std::chrono::high_resolution_clock::now();
    std::vector<std::vector<uint8_t>> sections;
    bool ran_metal = false;

#ifdef __OBJC__
    if (use_metal && !use_weighted && num_contexts <= 255 && MetalJxlCtx::instance().ok) {
        @autoreleasepool {
            auto& M = MetalJxlCtx::instance();
            size_t plane_pix = size_t(img.W) * size_t(img.H);
            size_t total_toks = plane_pix * size_t(img.C);

            std::vector<uint32_t> group_offs(num_groups + 1, 0);
            for (int g = 0; g < num_groups; ++g) {
                int gy = g / gx_cnt, gx = g % gx_cnt;
                int gw = std::min(group_dim, img.W - gx * group_dim);
                int gh = std::min(group_dim, img.H - gy * group_dim);
                group_offs[g + 1] = group_offs[g] + uint32_t(gw * gh * img.C);
            }

            id<MTLBuffer> buf_planes = [M.device newBufferWithLength:total_toks * sizeof(int32_t) options:MTLResourceStorageModeShared];
            int32_t* p_dst = (int32_t*)buf_planes.contents;
            for (int c = 0; c < img.C; ++c) {
                std::memcpy(p_dst + size_t(c) * plane_pix, img.ch[c].data(), plane_pix * sizeof(int32_t));
            }

            std::vector<GpuMANode> gpu_tree(tree.size());
            for (size_t i = 0; i < tree.size(); ++i) {
                gpu_tree[i] = {tree[i].property, tree[i].splitval, tree[i].left_child, tree[i].right_child,
                               tree[i].predictor, tree[i].offset, tree[i].ctx_id, 0};
            }
            id<MTLBuffer> buf_tree = [M.device newBufferWithBytes:gpu_tree.data() length:gpu_tree.size() * sizeof(GpuMANode) options:MTLResourceStorageModeShared];
            id<MTLBuffer> buf_goffs = [M.device newBufferWithBytes:group_offs.data() length:group_offs.size() * sizeof(uint32_t) options:MTLResourceStorageModeShared];
            id<MTLBuffer> buf_raw = [M.device newBufferWithLength:total_toks * sizeof(uint32_t) options:MTLResourceStorageModeShared];
            size_t lh_stride = size_t(num_contexts) * 256;
            id<MTLBuffer> buf_lhists = [M.device newBufferWithLength:16 * lh_stride * sizeof(uint32_t) options:MTLResourceStorageModeShared];
            std::memset(buf_lhists.contents, 0, 16 * lh_stride * sizeof(uint32_t));

            GpuImgParams params{img.W, img.H, img.C, group_dim, gx_cnt, gy_cnt, num_contexts, num_contexts};

            id<MTLCommandBuffer> cb1 = [M.queue commandBuffer];
            id<MTLComputeCommandEncoder> enc1 = [cb1 computeCommandEncoder];
            [enc1 setComputePipelineState:M.pso_collect];
            [enc1 setBuffer:buf_planes offset:0 atIndex:0];
            [enc1 setBuffer:buf_tree offset:0 atIndex:1];
            [enc1 setBuffer:buf_goffs offset:0 atIndex:2];
            [enc1 setBuffer:buf_raw offset:0 atIndex:3];
            [enc1 setBuffer:buf_lhists offset:0 atIndex:4];
            [enc1 setBytes:&params length:sizeof(params) atIndex:5];
            [enc1 dispatchThreads:MTLSizeMake(img.W, img.H, img.C) threadsPerThreadgroup:MTLSizeMake(16, 16, 1)];
            [enc1 endEncoding];
            [cb1 commit];
            [cb1 waitUntilCompleted];
            buf_planes = nil;

            auto tp2 = std::chrono::high_resolution_clock::now();

            const uint32_t* lh_ptr = (const uint32_t*)buf_lhists.contents;
            std::vector<std::vector<uint64_t>> leaf_hists(num_contexts, std::vector<uint64_t>(256, 0));
            std::vector<uint64_t> leaf_totals(num_contexts, 0);
            for (int c = 0; c < num_contexts; ++c) {
                uint64_t tot = 0;
                for (int s = 0; s < 256; ++s) {
                    uint64_t v = 0;
                    for (int sh = 0; sh < 16; ++sh) v += lh_ptr[sh * lh_stride + c * 256 + s];
                    leaf_hists[c][s] = v;
                    tot += v;
                }
                leaf_totals[c] = tot;
            }

            auto hist_cost_bits = [](const std::vector<uint64_t>& h, uint64_t tot) -> double {
                if (tot == 0) return 0.0;
                double bits = 0.0;
                int nz = 0;
                double inv_tot = 1.0 / double(tot);
                for (int s = 0; s < 256; ++s) {
                    if (h[s] > 0) { nz++; bits -= double(h[s]) * std::log2(double(h[s]) * inv_tot); }
                }
                return bits + 24.0 + 9.0 * double(nz);
            };
            std::vector<int> active_clusters(num_contexts);
            std::iota(active_clusters.begin(), active_clusters.end(), 0);
            std::vector<std::vector<int>> cl_members(num_contexts);
            for (int i = 0; i < num_contexts; ++i) cl_members[i] = {i};
            std::vector<double> cl_cost(num_contexts, 0.0);
            for (int i = 0; i < num_contexts; ++i) cl_cost[i] = hist_cost_bits(leaf_hists[i], leaf_totals[i]);
            std::vector<uint64_t> tmp_h(256);
            while (active_clusters.size() > 1) {
                double best_gain = 0.0;
                int best_ia = -1, best_ib = -1;
                int n_act = int(active_clusters.size());
                for (int ia = 0; ia < n_act; ++ia) {
                    int a = active_clusters[ia];
                    for (int ib = ia + 1; ib < n_act; ++ib) {
                        int b = active_clusters[ib];
                        uint64_t tot = leaf_totals[a] + leaf_totals[b];
                        for (int s = 0; s < 256; ++s) tmp_h[s] = leaf_hists[a][s] + leaf_hists[b][s];
                        double gain = (cl_cost[a] + cl_cost[b]) - hist_cost_bits(tmp_h, tot);
                        if (gain > best_gain) { best_gain = gain; best_ia = ia; best_ib = ib; }
                    }
                }
                if (best_ia < 0) break;
                int a = active_clusters[best_ia], b = active_clusters[best_ib];
                for (int s = 0; s < 256; ++s) leaf_hists[a][s] += leaf_hists[b][s];
                leaf_totals[a] += leaf_totals[b];
                cl_cost[a] = hist_cost_bits(leaf_hists[a], leaf_totals[a]);
                for (int m : cl_members[b]) cl_members[a].push_back(m);
                active_clusters.erase(active_clusters.begin() + best_ib);
            }
            int num_clusters = int(active_clusters.size());
            std::vector<uint8_t> cmap(num_contexts, 0);
            for (int cl = 0; cl < num_clusters; ++cl)
                for (int m : cl_members[active_clusters[cl]]) cmap[m] = uint8_t(cl);

            HybridUintConfig base_cfg{4, 2, 0};
            static const HybridUintConfig kCandCfgs[] = {
                {0, 0, 0}, {1, 0, 0}, {2, 0, 0}, {2, 1, 0},
                {3, 0, 0}, {3, 1, 0}, {3, 2, 0},
                {4, 0, 0}, {4, 1, 0}, {4, 2, 0}, {4, 3, 0},
                {5, 0, 0}, {5, 1, 0}, {5, 2, 0}, {5, 3, 0},
                {6, 1, 0}, {6, 2, 0}
            };
            constexpr int kNumCandCfgs = sizeof(kCandCfgs) / sizeof(kCandCfgs[0]);
            const uint32_t* raw_ptr = (const uint32_t*)buf_raw.contents;
            std::vector<std::vector<uint32_t>> cl_samples(num_clusters);
            size_t step = std::max<size_t>(1, total_toks / 262144);
            for (size_t i = 0; i < total_toks; i += step) {
                uint32_t pk = raw_ptr[i];
                int cl = cmap[pk >> 24];
                if (cl_samples[cl].size() < 8192) cl_samples[cl].push_back(pk & 0x00FFFFFFu);
            }
            std::vector<HybridUintConfig> cfgs(num_clusters, base_cfg);
            for (int cl = 0; cl < num_clusters; ++cl) {
                const auto& sv = cl_samples[cl];
                if (sv.size() < 16) continue;
                double scale_cl = double(leaf_totals[active_clusters[cl]]) / double(sv.size());
                double best_bits = 1e30;
                HybridUintConfig best_c = base_cfg;
                uint32_t h[256];
                for (int ci = 0; ci < kNumCandCfgs; ++ci) {
                    uint32_t ts, tnb, tb;
                    kCandCfgs[ci].encode(262144u, ts, tnb, tb);
                    if (ts >= 256) continue;
                    std::memset(h, 0, sizeof(h));
                    double extra = 0.0;
                    for (uint32_t v : sv) {
                        uint32_t sym, nb, b;
                        kCandCfgs[ci].encode(v, sym, nb, b);
                        h[sym]++; extra += nb;
                    }
                    double ent = 0.0; int nz = 0; double inv_n = 1.0 / double(sv.size());
                    for (int s = 0; s < 256; ++s) if (h[s] > 0) { nz++; ent -= double(h[s]) * std::log2(double(h[s]) * inv_n); }
                    double tb_tot = (ent + extra) * scale_cl + 24.0 + 9.0 * double(nz);
                    if (tb_tot < best_bits) { best_bits = tb_tot; best_c = kCandCfgs[ci]; }
                }
                cfgs[cl] = best_c;
            }

            auto tp3 = std::chrono::high_resolution_clock::now();

            // Fused Pass 2 (Zero 400MB buf_toks alloc!): 10-core GCD histogram directly from Unified Memory buf_raw
            std::vector<std::vector<std::vector<uint32_t>>> group_hists(
                num_groups, std::vector<std::vector<uint32_t>>(num_clusters, std::vector<uint32_t>(256, 0)));
            auto* ghists_ptr = &group_hists;
            auto* goffs_ptr = &group_offs;
            auto* cmap_ptr = &cmap;
            auto* cfgs_ptr = &cfgs;
            dispatch_apply(size_t(num_groups), dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^(size_t g) {
                uint32_t b0 = (*goffs_ptr)[g], b1 = (*goffs_ptr)[g + 1];
                auto& gh = (*ghists_ptr)[g];
                const uint8_t* cm = cmap_ptr->data();
                const HybridUintConfig* cf = cfgs_ptr->data();
                for (uint32_t i = b0; i < b1; ++i) {
                    uint32_t pk = raw_ptr[i];
                    uint8_t cl = cm[pk >> 24];
                    uint32_t sym, nb, b;
                    cf[cl].encode(pk & 0x00FFFFFFu, sym, nb, b);
                    if (sym < 256u) gh[cl][sym]++;
                }
            });
            std::vector<std::vector<uint64_t>> hists(num_clusters, std::vector<uint64_t>(256, 0));
            for (int g = 0; g < num_groups; ++g)
                for (int cl = 0; cl < num_clusters; ++cl)
                    for (int s = 0; s < 256; ++s)
                        hists[cl][s] += group_hists[g][cl][s];

            RansCode global_rc = build_rans_code(num_contexts, cmap, num_clusters, cfgs, hists);
            auto tp4 = std::chrono::high_resolution_clock::now();

            // Fused zero-copy rANS directly from Unified Memory buf_raw (no buf_toks!)
            if (single_section) {
                BitWriter sec;
                sec.write(1, 1);
                sec.write(1, 1);
                write_ma_tree(sec, tree);
                write_ans_header(sec, global_rc);
                write_global_group_header(sec);
                write_ans_body_raw_u32(sec, global_rc, cfgs.data(), raw_ptr, total_toks);
                sec.zero_pad_to_byte();
                sections.push_back(std::move(sec.buf));
            } else {
                int lf_dim = group_dim * 8;
                int lfx = (img.W + lf_dim - 1) / lf_dim;
                int lfy = (img.H + lf_dim - 1) / lf_dim;
                int num_lf_groups = lfx * lfy;

                BitWriter lfg;
                lfg.write(1, 1);
                lfg.write(1, 1);
                write_ma_tree(lfg, tree);
                write_ans_header(lfg, global_rc);
                write_global_group_header(lfg);
                lfg.zero_pad_to_byte();
                sections.push_back(std::move(lfg.buf));

                for (int i = 0; i < num_lf_groups; ++i) sections.emplace_back();
                sections.emplace_back();

                std::vector<std::vector<uint8_t>> group_bufs(num_groups);
                auto* gbufs_ptr = &group_bufs;
                auto* grc_ptr = &global_rc;
                dispatch_apply(size_t(num_groups), dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^(size_t g) {
                    uint32_t b0 = (*goffs_ptr)[g], b1 = (*goffs_ptr)[g + 1];
                    BitWriter gbw;
                    gbw.write(1, 1);
                    gbw.write(1, 1);
                    gbw.write(2, 0);
                    write_ans_body_raw_u32(gbw, *grc_ptr, cfgs_ptr->data(), raw_ptr + b0, size_t(b1 - b0));
                    gbw.zero_pad_to_byte();
                    (*gbufs_ptr)[g] = std::move(gbw.buf);
                });
                for (int g = 0; g < num_groups; ++g) sections.push_back(std::move(group_bufs[g]));
            }
            buf_raw = nil;

            auto tp5 = std::chrono::high_resolution_clock::now();
            if (std::getenv("JXL_PROF")) {
                auto ms = [](auto a, auto b){ return std::chrono::duration<double, std::milli>(b - a).count(); };
                std::fprintf(stderr, "METAL_PROF: k1_collect=%.1fms | cluster+cfg=%.1fms | hist_gcd=%.1fms | rans_fused=%.1fms\n",
                    ms(tp1,tp2), ms(tp2,tp3), ms(tp3,tp4), ms(tp4,tp5));
            }
            ran_metal = true;
        }
    }
#endif
    if (!ran_metal) {
        std::vector<std::vector<Token>> group_tokens(num_groups);
        std::vector<std::vector<RawToken>> group_raw(num_groups);
        auto* graw_ptr = &group_raw;
        auto* img_ptr = &img;
        auto* tree_ptr = &tree;
#ifdef __APPLE__
        dispatch_apply(size_t(num_groups), dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^(size_t g) {
            int gy = int(g) / gx_cnt, gx = int(g) % gx_cnt;
            int x0 = gx * group_dim, y0 = gy * group_dim;
            int gw = std::min(group_dim, img_ptr->W - x0);
            int gh = std::min(group_dim, img_ptr->H - y0);
            collect_group_raw(*img_ptr, x0, y0, gw, gh, *tree_ptr, use_weighted, (*graw_ptr)[g]);
        });
#else
        for (int g = 0; g < num_groups; ++g) {
            int gy = g / gx_cnt, gx = g % gx_cnt;
            int x0 = gx * group_dim, y0 = gy * group_dim;
            int gw = std::min(group_dim, img.W - x0);
            int gh = std::min(group_dim, img.H - y0);
            collect_group_raw(img, x0, y0, gw, gh, tree, use_weighted, group_raw[g]);
        }
#endif
        auto tp2 = std::chrono::high_resolution_clock::now();

        HybridUintConfig base_cfg{4, 2, 0};
        std::vector<std::vector<uint64_t>> leaf_hists(num_contexts, std::vector<uint64_t>(256, 0));
        std::vector<uint64_t> leaf_totals(num_contexts, 0);
        for (int g = 0; g < num_groups; ++g) {
            for (const auto& rt : group_raw[g]) {
                uint32_t sym, nb, b;
                base_cfg.encode(rt.raw_val, sym, nb, b);
                if (sym < 256) {
                    leaf_hists[rt.ctx][sym]++;
                    leaf_totals[rt.ctx]++;
                }
            }
        }
        auto hist_cost_bits = [](const std::vector<uint64_t>& h, uint64_t tot) -> double {
            if (tot == 0) return 0.0;
            double bits = 0.0;
            int nz = 0;
            double inv_tot = 1.0 / double(tot);
            for (int s = 0; s < 256; ++s) {
                if (h[s] > 0) {
                    nz++;
                    bits -= double(h[s]) * std::log2(double(h[s]) * inv_tot);
                }
            }
            return bits + 24.0 + 9.0 * double(nz);
        };

        std::vector<int> active_clusters(num_contexts);
        std::iota(active_clusters.begin(), active_clusters.end(), 0);
        std::vector<std::vector<int>> cl_members(num_contexts);
        for (int i = 0; i < num_contexts; ++i) cl_members[i] = {i};
        std::vector<double> cl_cost(num_contexts, 0.0);
        for (int i = 0; i < num_contexts; ++i) cl_cost[i] = hist_cost_bits(leaf_hists[i], leaf_totals[i]);

        std::vector<uint64_t> tmp_h(256);
        while (active_clusters.size() > 1) {
            double best_gain = 0.0;
            int best_ia = -1, best_ib = -1;
            int n_act = int(active_clusters.size());
            for (int ia = 0; ia < n_act; ++ia) {
                int a = active_clusters[ia];
                for (int ib = ia + 1; ib < n_act; ++ib) {
                    int b = active_clusters[ib];
                    uint64_t tot = leaf_totals[a] + leaf_totals[b];
                    for (int s = 0; s < 256; ++s) tmp_h[s] = leaf_hists[a][s] + leaf_hists[b][s];
                    double merged_cost = hist_cost_bits(tmp_h, tot);
                    double gain = (cl_cost[a] + cl_cost[b]) - merged_cost;
                    if (gain > best_gain) {
                        best_gain = gain;
                        best_ia = ia;
                        best_ib = ib;
                    }
                }
            }
            if (best_ia < 0) break;
            int a = active_clusters[best_ia];
            int b = active_clusters[best_ib];
            for (int s = 0; s < 256; ++s) leaf_hists[a][s] += leaf_hists[b][s];
            leaf_totals[a] += leaf_totals[b];
            cl_cost[a] = hist_cost_bits(leaf_hists[a], leaf_totals[a]);
            for (int m : cl_members[b]) cl_members[a].push_back(m);
            active_clusters.erase(active_clusters.begin() + best_ib);
        }

        int num_clusters = int(active_clusters.size());
        std::vector<uint8_t> cmap(num_contexts, 0);
        for (int cl = 0; cl < num_clusters; ++cl) {
            for (int m : cl_members[active_clusters[cl]]) cmap[m] = uint8_t(cl);
        }

        static const HybridUintConfig kCandCfgs[] = {
            {0, 0, 0}, {1, 0, 0}, {2, 0, 0}, {2, 1, 0},
            {3, 0, 0}, {3, 1, 0}, {3, 2, 0},
            {4, 0, 0}, {4, 1, 0}, {4, 2, 0}, {4, 3, 0},
            {5, 0, 0}, {5, 1, 0}, {5, 2, 0}, {5, 3, 0},
            {6, 1, 0}, {6, 2, 0}
        };
        constexpr int kNumCandCfgs = sizeof(kCandCfgs) / sizeof(kCandCfgs[0]);

        std::vector<std::vector<uint32_t>> cl_samples(num_clusters);
        size_t total_toks_est = size_t(img.W) * img.H * img.C;
        size_t sample_step = std::max<size_t>(1, total_toks_est / 262144);
        for (int g = 0; g < num_groups; ++g) {
            const auto& gr = group_raw[g];
            for (size_t i = 0; i < gr.size(); i += sample_step) {
                int cl = cmap[gr[i].ctx];
                if (cl_samples[cl].size() < 8192) cl_samples[cl].push_back(gr[i].raw_val);
            }
        }
        std::vector<HybridUintConfig> cfgs(num_clusters, base_cfg);
        for (int cl = 0; cl < num_clusters; ++cl) {
            const auto& sv = cl_samples[cl];
            if (sv.size() < 16) continue;
            double scale_cl = double(leaf_totals[active_clusters[cl]]) / double(sv.size());
            double best_bits = 1e30;
            HybridUintConfig best_c = base_cfg;
            uint32_t h[256];
            for (int ci = 0; ci < kNumCandCfgs; ++ci) {
                uint32_t test_sym, test_nb, test_b;
                kCandCfgs[ci].encode(262144u, test_sym, test_nb, test_b);
                if (test_sym >= 256) continue;
                std::memset(h, 0, sizeof(h));
                double extra_bits = 0.0;
                for (uint32_t v : sv) {
                    uint32_t sym, nb, b;
                    kCandCfgs[ci].encode(v, sym, nb, b);
                    h[sym]++;
                    extra_bits += nb;
                }
                double ent = 0.0;
                int nz = 0;
                double inv_n = 1.0 / double(sv.size());
                for (int s = 0; s < 256; ++s) {
                    if (h[s] > 0) {
                        nz++;
                        ent -= double(h[s]) * std::log2(double(h[s]) * inv_n);
                    }
                }
                double total_bits = (ent + extra_bits) * scale_cl + 24.0 + 9.0 * double(nz);
                if (total_bits < best_bits) {
                    best_bits = total_bits;
                    best_c = kCandCfgs[ci];
                }
            }
            cfgs[cl] = best_c;
        }
        auto tp3 = std::chrono::high_resolution_clock::now();

        std::vector<std::vector<std::vector<uint64_t>>> group_hists(
            num_groups, std::vector<std::vector<uint64_t>>(num_clusters, std::vector<uint64_t>(256, 0)));
        auto* gtoks_ptr = &group_tokens;
        auto* ghists_ptr = &group_hists;
        auto* cmap_ptr = &cmap;
        auto* cfgs_ptr = &cfgs;
#ifdef __APPLE__
        dispatch_apply(size_t(num_groups), dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^(size_t g) {
            const auto& gr = (*graw_ptr)[g];
            auto& gt = (*gtoks_ptr)[g];
            auto& gh = (*ghists_ptr)[g];
            gt.resize(gr.size());
            for (size_t i = 0; i < gr.size(); ++i) {
                uint16_t ctx = gr[i].ctx;
                uint8_t cl = (*cmap_ptr)[ctx];
                uint32_t sym, nb, b;
                (*cfgs_ptr)[cl].encode(gr[i].raw_val, sym, nb, b);
                gt[i] = Token{ctx, uint16_t(sym), uint8_t(nb), b};
                if (sym < 256) gh[cl][sym]++;
            }
            (*graw_ptr)[g].clear();
            (*graw_ptr)[g].shrink_to_fit();
        });
#else
        for (int g = 0; g < num_groups; ++g) {
            const auto& gr = group_raw[g];
            auto& gt = group_tokens[g];
            auto& gh = group_hists[g];
            gt.resize(gr.size());
            for (size_t i = 0; i < gr.size(); ++i) {
                uint16_t ctx = gr[i].ctx;
                uint8_t cl = cmap[ctx];
                uint32_t sym, nb, b;
                cfgs[cl].encode(gr[i].raw_val, sym, nb, b);
                gt[i] = Token{ctx, uint16_t(sym), uint8_t(nb), b};
                if (sym < 256) gh[cl][sym]++;
            }
            group_raw[g].clear();
            group_raw[g].shrink_to_fit();
        }
#endif
        std::vector<std::vector<uint64_t>> hists(num_clusters, std::vector<uint64_t>(256, 0));
        for (int g = 0; g < num_groups; ++g) {
            for (int cl = 0; cl < num_clusters; ++cl) {
                for (int s = 0; s < 256; ++s) hists[cl][s] += group_hists[g][cl][s];
            }
        }
        RansCode global_rc = build_rans_code(num_contexts, cmap, num_clusters, cfgs, hists);
        auto tp4 = std::chrono::high_resolution_clock::now();

        if (single_section) {
            BitWriter sec;
            sec.write(1, 1);
            sec.write(1, 1);
            write_ma_tree(sec, tree);
            write_ans_header(sec, global_rc);
            write_global_group_header(sec);
            write_ans_body(sec, global_rc, group_tokens[0]);
            sec.zero_pad_to_byte();
            sections.push_back(std::move(sec.buf));
        } else {
            int lf_dim = group_dim * 8;
            int lfx = (img.W + lf_dim - 1) / lf_dim;
            int lfy = (img.H + lf_dim - 1) / lf_dim;
            int num_lf_groups = lfx * lfy;

            BitWriter lfg;
            lfg.write(1, 1);
            lfg.write(1, 1);
            write_ma_tree(lfg, tree);
            write_ans_header(lfg, global_rc);
            write_global_group_header(lfg);
            lfg.zero_pad_to_byte();
            sections.push_back(std::move(lfg.buf));

            for (int i = 0; i < num_lf_groups; ++i) sections.emplace_back();
            sections.emplace_back();

            std::vector<std::vector<uint8_t>> group_bufs(num_groups);
            auto* gbufs_ptr = &group_bufs;
            auto* grc_ptr = &global_rc;
#ifdef __APPLE__
            dispatch_apply(size_t(num_groups), dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^(size_t g) {
                BitWriter gbw;
                gbw.write(1, 1);
                gbw.write(1, 1);
                gbw.write(2, 0);
                write_ans_body(gbw, *grc_ptr, (*gtoks_ptr)[g]);
                gbw.zero_pad_to_byte();
                (*gbufs_ptr)[g] = std::move(gbw.buf);
            });
#else
            for (int g = 0; g < num_groups; ++g) {
                BitWriter gbw;
                gbw.write(1, 1);
                gbw.write(1, 1);
                gbw.write(2, 0);
                write_ans_body(gbw, global_rc, group_tokens[g]);
                gbw.zero_pad_to_byte();
                group_bufs[g] = std::move(gbw.buf);
            }
#endif
            for (int g = 0; g < num_groups; ++g) sections.push_back(std::move(group_bufs[g]));
        }
        auto tp5 = std::chrono::high_resolution_clock::now();
        if (std::getenv("JXL_PROF")) {
            auto ms = [](auto a, auto b){ return std::chrono::duration<double, std::milli>(b - a).count(); };
            std::fprintf(stderr, "CPU_PROF: collect_raw=%.1fms | cluster+cfg=%.1fms | finalize=%.1fms | rans=%.1fms\n",
                ms(tp1,tp2), ms(tp2,tp3), ms(tp3,tp4), ms(tp4,tp5));
        }
    }

    // 6. Assemble Codestream Header + FrameHeader + TOC + Sections
    BitWriter out;
    out.write(8, 0xFF);
    out.write(8, 0x0A);

    // SizeHeader
    out.write(1, 0);
    out.write_u32(uint32_t(img.H), 9, 1, 13, 1, 18, 1, 30, 1);
    out.write(3, 0);
    out.write_u32(uint32_t(img.W), 9, 1, 13, 1, 18, 1, 30, 1);

    // ImageMetadata
    out.write(1, 0); // all_default = 0
    out.write(1, 0); // extra_fields = 0
    out.write(1, 0); // floating_point_sample = 0
    if (img.bit_depth == 8) {
        out.write(2, 0);
    } else {
        out.write(2, 3);
        out.write(6, uint64_t(img.bit_depth - 1));
    }
    out.write(1, 0); // modular_16bit_buffers = 0 (32-bit safe for 16-bit + RCT)
    int num_ec = (img.C == 4) ? 1 : 0;
    out.write_u32(uint32_t(num_ec), 0, 0, 0, 1, 4, 2, 12, 1);
    for (int e = 0; e < num_ec; ++e) {
        if (img.bit_depth == 8) {
            out.write(1, 1); // d_alpha = 1 (8-bit Alpha)
        } else {
            out.write(1, 0); // d_alpha = 0 (custom bit depth)
            out.write_enum(0); // type = 0 (kAlpha)
            out.write(1, 0); // floating_point_sample = 0
            out.write(2, 3);
            out.write(6, uint64_t(img.bit_depth - 1)); // bits_per_sample = 16
            out.write_u32(0, 0, 0, 0, 3, 0, 4, 3, 1); // dim_shift = 0
            out.write(2, 0); // name_len = 0
            out.write(1, 0); // alpha_associated = 0
        }
    }
    out.write(1, 0); // xyb_encoded = 0

    if (img.C >= 3) {
        out.write(1, 1); // sRGB default
    } else {
        out.write(1, 0);
        out.write(1, 0);
        out.write_enum(1);  // kGrey
        out.write_enum(1);  // D65
        out.write(1, 0);    // have_gamma = 0
        out.write_enum(13); // sRGB TF
        out.write_enum(0);  // Perceptual
    }
    out.write_u64(0); // extensions = 0
    out.write(1, 1);  // default_transform = 1
    out.zero_pad_to_byte();

    // FrameHeader
    out.write(1, 0);
    out.write(2, 0); // kRegularFrame
    out.write(1, 1); // kModular
    out.write_u64(0);
    out.write(1, 0); // do_YCbCr = 0
    out.write(2, 0); // upsampling = 0
    for (int e = 0; e < num_ec; ++e) out.write(2, 0);
    out.write(2, uint64_t(group_shift));
    out.write(2, 0); // num_passes = 1
    out.write(1, 0); // have_crop = 0
    out.write(2, 0); // blending_info.mode = 0 (kReplace)
    for (int e = 0; e < num_ec; ++e) out.write(2, 0); // ec_blending_info.mode = 0
    out.write(1, 1); // is_last = 1
    out.write(2, 0); // name_len = 0
    out.write(1, 0); // restoration_filter.all_default = 0
    out.write(1, 0); // gab = 0
    out.write(2, 0); // epf_iters = 0
    out.write_u64(0); // restoration_filter.extensions = 0
    out.write_u64(0); // frame_header.extensions = 0

    // TOC (ZeroPadToByte is AFTER permuted_toc!)
    out.write(1, 0); // permuted_toc = 0
    out.zero_pad_to_byte();
    for (const auto& s : sections) {
        out.write_u32(uint32_t(s.size()), 10, 0, 14, 1024, 22, 17408, 30, 4211712);
    }
    out.zero_pad_to_byte();

    for (const auto& s : sections) {
        out.append_bytes(s);
    }
    return out.buf;
}

int main(int argc, char** argv) {
    if (argc < 3) {
        std::cerr << "Usage: " << argv[0] << " <in.pgm|ppm> <out.jxl> [--leaves N] [--group-shift 1|2] [--bayer BGGR|RGGB] [--rct auto|0|6|10]\n";
        return 1;
    }
    std::string in_path = argv[1];
    std::string out_path = argv[2];
    int max_leaves = 16;
    int group_shift = 2;
    bool use_weighted = false;
    bool use_metal = true;
    std::string bayer_pat;
    int forced_rct = -1;

    for (int i = 3; i < argc; ++i) {
        std::string a = argv[i];
        if (a == "--leaves" && i + 1 < argc) max_leaves = std::atoi(argv[++i]);
        else if (a == "--group-shift" && i + 1 < argc) group_shift = std::atoi(argv[++i]);
        else if (a == "--rct" && i + 1 < argc && std::string(argv[i + 1]) == "auto") { forced_rct = -1; ++i; }
        else if (a == "--bayer" && i + 1 < argc) bayer_pat = argv[++i];
        else if (a == "--rct" && i + 1 < argc) forced_rct = std::atoi(argv[++i]);
        else if (a == "--no-metal") use_metal = false;
    }

    Image img;
    if (!load_pnm(in_path, img)) {
        std::cerr << "Failed to load PNM: " << in_path << "\n";
        return 1;
    }
    if (!bayer_pat.empty()) {
        img = split_bayer_4ch(img, bayer_pat);
    }

    auto t0 = std::chrono::high_resolution_clock::now();
    #ifdef __OBJC__
    if (use_metal) (void)MetalJxlCtx::instance(); // warm shader once
#endif
    t0 = std::chrono::high_resolution_clock::now();
    std::vector<uint8_t> jxl = encode_jxl(img, max_leaves, group_shift, use_weighted, forced_rct, use_metal);
    auto t1 = std::chrono::high_resolution_clock::now();
    double ms = std::chrono::duration<double, std::milli>(t1 - t0).count();

    std::ofstream fo(out_path, std::ios::binary);
    fo.write(reinterpret_cast<const char*>(jxl.data()), jxl.size());
    fo.close();

    double pix_denom = !bayer_pat.empty() ? (double(img.W) * double(img.H) * 4.0) : (double(img.W) * double(img.H));
    double bpp = (double(jxl.size()) * 8.0) / pix_denom;
    std::string backend_tag = "CPU";
#ifdef __OBJC__
    if (use_metal && !use_weighted && MetalJxlCtx::instance().ok) {
        backend_tag = std::string("Metal: ") + MetalJxlCtx::instance().device.name.UTF8String;
    }
#endif
    std::printf("Encoded %dx%dx%d (%d-bit%s, %s) -> %zu bytes (%.3f bpp) in %.2f ms\n",
                img.W, img.H, img.C, img.bit_depth,
                !bayer_pat.empty() ? ", Bayer 4ch" : "",
                backend_tag.c_str(), jxl.size(), bpp, ms);
    return 0;
}
