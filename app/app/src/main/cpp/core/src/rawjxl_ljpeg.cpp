// SPDX-License-Identifier: Apache-2.0
#include "rawjxl_ljpeg.h"

#include <algorithm>
#include <cerrno>
#include <cstring>
#include <limits>
#include <new>
#include <sys/types.h>
#include <unistd.h>

namespace rawjxl_detail {

bool FdPosReader::read_at(uint64_t offset, void* dst, size_t size) const {
    uint8_t* p = static_cast<uint8_t*>(dst);
    size_t done = 0;
    while (done < size) {
        if (offset + done > uint64_t(std::numeric_limits<off_t>::max())) return false;
        ssize_t n = ::pread(fd_, p + done, size - done, static_cast<off_t>(offset + done));
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        done += static_cast<size_t>(n);
    }
    return true;
}

namespace {
uint64_t rd_u64_le(const uint8_t* p) {
    uint64_t v = 0;
    for (int i = 7; i >= 0; --i) v = (v << 8) | p[i];
    return v;
}
uint64_t rd_u64_be(const uint8_t* p) {
    uint64_t v = 0;
    for (int i = 0; i < 8; ++i) v = (v << 8) | p[i];
    return v;
}
}  // namespace

TiffFile::TiffFile(const PosReader& r) : r_(r) {
    uint8_t hdr[16];
    if (!r_.read_at(0, hdr, sizeof(hdr))) return;
    if (hdr[0] == 'I' && hdr[1] == 'I') le_ = true;
    else if (hdr[0] == 'M' && hdr[1] == 'M') le_ = false;
    else return;
    uint16_t magic = u16(hdr + 2);
    if (magic == 42) {
        big_tiff_ = false;
        first_ifd_ = u32(hdr + 4);
        ok_ = true;
    } else if (magic == 43) {
        if (u16(hdr + 4) != 8 || u16(hdr + 6) != 0) return;
        big_tiff_ = true;
        first_ifd_ = le_ ? rd_u64_le(hdr + 8) : rd_u64_be(hdr + 8);
        ok_ = true;
    }
}

uint64_t TiffFile::entry_u32_scalar(const TiffIfd& ifd, uint16_t tag, uint64_t def) const {
    const TiffEntry* e = ifd.find(tag);
    if (!e || e->count == 0) return def;
    uint32_t sz = TiffFile::type_size(e->type);
    if (sz == 0) return def;
    uint8_t tmp[8];
    if (!r_.read_at(e->value_offset, tmp, sz)) return def;
    if (sz == 1) return tmp[0];
    if (sz == 2) return u16(tmp);
    if (sz == 4) return u32(tmp);
    return def;
}

uint64_t TiffFile::entry_u16_at(const TiffEntry& e, size_t idx, uint64_t def) const {
    if (idx >= e.count) return def;
    uint32_t sz = TiffFile::type_size(e.type);
    if (sz == 0) return def;
    uint8_t tmp[8];
    if (!r_.read_at(e.value_offset + idx * sz, tmp, sz)) return def;
    if (sz == 1) return tmp[0];
    if (sz == 2) return u16(tmp);
    if (sz == 4) return u32(tmp);
    return def;
}

bool TiffFile::read_ifd(uint64_t offset, TiffIfd* out, uint64_t* next_ifd_out) const {
    out->entries.clear();
    out->offset = offset;
    out->next_ifd = 0;
    if (offset == 0) return false;

    uint64_t count = 0;
    uint64_t entries_start = 0;
    size_t entry_sz = big_tiff_ ? 20 : 12;
    uint64_t next_link_off = 0;

    if (big_tiff_) {
        uint8_t b[8];
        if (!r_.read_at(offset, b, 8)) return false;
        count = le_ ? rd_u64_le(b) : rd_u64_be(b);
        entries_start = offset + 8;
        next_link_off = entries_start + count * 20;
    } else {
        uint8_t b[2];
        if (!r_.read_at(offset, b, 2)) return false;
        count = u16(b);
        entries_start = offset + 2;
        next_link_off = entries_start + count * 12;
    }
    if (count > kMaxIfdEntries) return false;

    // Read whole IFD table into memory for speed
    size_t table_bytes = static_cast<size_t>(count) * entry_sz;
    if (table_bytes > 8u * 1024u * 1024u) return false;
    std::vector<uint8_t> raw(table_bytes);
    if (table_bytes > 0 && !r_.read_at(entries_start, raw.data(), table_bytes)) return false;

    out->entries.reserve(static_cast<size_t>(count));
    for (uint64_t i = 0; i < count; ++i) {
        const uint8_t* ep = raw.data() + i * entry_sz;
        TiffEntry e;
        e.tag = u16(ep);
        e.type = u16(ep + 2);
        uint32_t tsz = type_size(e.type);
        uint64_t inline_off = big_tiff_ ? 12 : 8;
        if (big_tiff_) {
            e.count = le_ ? rd_u64_le(ep + 4) : rd_u64_be(ep + 4);
            uint64_t slot_val = le_ ? rd_u64_le(ep + 12) : rd_u64_be(ep + 12);
            e.value_or_offset = slot_val;
        } else {
            e.count = u32(ep + 4);
            e.value_or_offset = u32(ep + 8);
        }
        if (tsz == 0 || e.count > (UINT64_MAX / tsz)) continue;
        uint64_t bytes = e.count * tsz;
        if (bytes > UINT32_MAX) continue;
        e.byte_size = static_cast<uint32_t>(bytes);
        uint64_t inline_cap = big_tiff_ ? 8 : 4;
        e.value_offset = (bytes <= inline_cap) ? (entries_start + i * entry_sz + inline_off)
                                               : e.value_or_offset;
        out->entries.push_back(e);
    }
    uint8_t nb[8];
    if (!r_.read_at(next_link_off, nb, big_tiff_ ? 8 : 4)) return false;
    uint64_t next = big_tiff_ ? (le_ ? rd_u64_le(nb) : rd_u64_be(nb))
                              : u32(nb);
    out->next_ifd = next;
    if (next_ifd_out) *next_ifd_out = next;
    return true;
}

bool TiffFile::entry_values_u32(const TiffEntry& e, std::vector<uint32_t>* out) const {
    uint32_t sz = type_size(e.type);
    if (sz == 0 || e.byte_size > (1u << 28)) return false;
    std::vector<uint8_t> b(e.byte_size);
    if (!b.empty() && !r_.read_at(e.value_offset, b.data(), b.size())) return false;
    out->clear();
    out->reserve(static_cast<size_t>(e.count));
    for (uint64_t i = 0; i < e.count; ++i) {
        const uint8_t* p = b.data() + i * sz;
        uint32_t v = (sz == 1) ? p[0] : (sz == 2 ? u16(p) : (sz == 4 ? u32(p) : 0));
        out->push_back(v);
    }
    return true;
}

bool TiffFile::entry_values_u64(const TiffEntry& e, std::vector<uint64_t>* out) const {
    uint32_t sz = type_size(e.type);
    if (sz == 0 || e.byte_size > (1u << 28)) return false;
    std::vector<uint8_t> b(e.byte_size);
    if (!b.empty() && !r_.read_at(e.value_offset, b.data(), b.size())) return false;
    out->clear();
    out->reserve(static_cast<size_t>(e.count));
    for (uint64_t i = 0; i < e.count; ++i) {
        const uint8_t* p = b.data() + i * sz;
        uint64_t v = 0;
        if (sz == 1) v = p[0];
        else if (sz == 2) v = u16(p);
        else if (sz == 4) v = u32(p);
        else v = le_ ? rd_u64_le(p) : rd_u64_be(p);
        out->push_back(v);
    }
    return true;
}

bool TiffFile::entry_bytes(const TiffEntry& e, std::vector<uint8_t>* out) const {
    out->assign(e.byte_size, 0);
    if (e.byte_size == 0) return true;
    return r_.read_at(e.value_offset, out->data(), e.byte_size);
}

bool TiffFile::read_bytes(uint64_t offset, size_t n, std::vector<uint8_t>* out) const {
    out->assign(n, 0);
    if (n == 0) return true;
    return r_.read_at(offset, out->data(), n);
}

// ---------------- LJPEG-92 (JPEG SOF3 lossless) ----------------

namespace {

struct HuffDcTable {
    bool valid = false;
    int32_t min_code[17];
    int32_t max_code[18];  // max_code[l] inclusive; max_code[17] = INT32_MAX sentinel
    int32_t val_offset[17];  // index into values for code of length l
    uint8_t values[256];
    int total_vals = 0;

    void build(const uint8_t counts[16], const uint8_t* vals, int nvals) {
        for (int i = 0; i < 17; ++i) { min_code[i] = -1; val_offset[i] = 0; }
        max_code[17] = std::numeric_limits<int32_t>::max();
        int code = 0, k = 0;
        for (int l = 1; l <= 16; ++l) {
            if (counts[l - 1] > 0) {
                min_code[l] = code;
                val_offset[l] = k;
                code += counts[l - 1];
                k += counts[l - 1];
                max_code[l] = code - 1;
            } else {
                max_code[l] = -1;
            }
            code <<= 1;
        }
        for (int i = 0; i < nvals && i < 256; ++i) values[i] = vals[i];
        total_vals = k;
        valid = (k == nvals);
    }
};

struct BitReader {
    const uint8_t* p = nullptr;
    size_t size = 0;
    size_t pos = 0;        // byte position in p
    uint64_t bitbuf = 0;   // left-aligned bits
    int bitcount = 0;      // number of valid bits in bitbuf (0..32)
    bool marker_hit = false;
    size_t marker_pos = 0; // byte index of the 0xFF that starts an unstuffed marker

    void init(const uint8_t* data, size_t n, size_t start_pos) {
        p = data; size = n; pos = start_pos;
        bitbuf = 0; bitcount = 0; marker_hit = false; marker_pos = n;
    }

    bool fill_bits(int need) {
        while (bitcount < need) {
            if (pos >= size) return false;
            uint8_t b = p[pos];
            if (b == 0xFF) {
                if (marker_hit) return false;
                size_t q = pos + 1;
                while (q < size && p[q] == 0xFF) ++q;  // skip 0xFF fill bytes
                if (q >= size) { marker_hit = true; marker_pos = pos; return false; }
                if (p[q] == 0x00) {
                    pos = q + 1;  // stuffed FF00 -> literal 0xFF byte
                } else {
                    marker_hit = true;
                    marker_pos = pos;
                    return false;
                }
            } else {
                ++pos;
            }
            bitbuf |= (uint64_t(b) << (64 - bitcount - 8));
            bitcount += 8;
        }
        return true;
    }

    uint32_t get_bits(int n) {
        if (n == 0) return 0;
        if (n < 0 || n > 16) return 0;
        if (!fill_bits(n)) return 0;
        uint32_t v = static_cast<uint32_t>(bitbuf >> (64 - n));
        bitbuf <<= n;
        bitcount -= n;
        return v;
    }

    bool align_and_read_marker(uint8_t* marker_out) {
        // Discard remaining bits in current partial byte. Any byte-aligned data left is skipped by scanning to FF.
        bitbuf = 0;
        bitcount = 0;
        size_t q = marker_hit ? marker_pos : pos;
        marker_hit = false;
        while (q < size && p[q] != 0xFF) ++q;
        if (q >= size) return false;
        while (q < size && p[q] == 0xFF) ++q;
        if (q >= size) return false;
        *marker_out = p[q];
        pos = q + 1;  // position after marker byte
        bitbuf = 0; bitcount = 0;
        return true;
    }
};

bool huff_decode(BitReader& br, const HuffDcTable& t, uint32_t* sym_out) {
    if (!t.valid) return false;
    uint32_t code = 0;
    for (int l = 1; l <= 16; ++l) {
        code = (code << 1) | br.get_bits(1);
        if (br.marker_hit && br.bitcount <= 0 && br.pos == 0) return false;
        if (t.max_code[l] >= 0 && static_cast<int32_t>(code) <= t.max_code[l] && static_cast<int32_t>(code) >= t.min_code[l]) {
            int idx = t.val_offset[l] + (static_cast<int32_t>(code) - t.min_code[l]);
            if (idx < 0 || idx >= t.total_vals) return false;
            *sym_out = t.values[idx];
            return true;
        }
    }
    return false;
}

inline int sar1(int64_t v) {
    // arithmetic right shift by 1 with floor semantics (negative odd rounds toward -inf)
    return static_cast<int>((v >= 0) ? (v >> 1) : -(((-v) + 1) >> 1));
}

}  // namespace

bool decode_ljpeg92(const uint8_t* data, size_t size, std::vector<uint16_t>* out,
                    uint32_t* out_w, uint32_t* out_h) {
    if (!data || size < 4) return false;
    if (data[0] != 0xFF || data[1] != 0xD8) return false;  // SOI

    struct FrameComp { uint8_t cs, hv, tq; };
    FrameComp frame[4];
    int nf = 0;
    uint32_t sof_h = 0, sof_w = 0;
    uint8_t prec = 0;
    bool have_sof = false;

    HuffDcTable dc_tables[4];
    uint32_t restart_interval = 0;  // in MCUs; lossless requires integer number of MCU rows

    struct ScanComp { uint8_t cs, td, ta; uint8_t comp_idx; };
    ScanComp scan[4];
    int ns = 0;
    uint8_t ss = 0, se = 0, pt = 0;
    size_t pos = 2;

    while (pos + 2 <= size) {
        if (data[pos] != 0xFF) { ++pos; continue; }
        while (pos < size && data[pos] == 0xFF) ++pos;
        if (pos >= size) return false;
        uint8_t m = data[pos++];
        if (m == 0x00) continue;          // stuffed byte outside scan (ignore)
        if (m == 0xD9) break;             // EOI
        if (m >= 0xD0 && m <= 0xD7) continue;  // stray RST

        if (pos + 2 > size) return false;
        uint16_t seg_len = uint16_t((data[pos] << 8) | data[pos + 1]);
        if (seg_len < 2 || pos + seg_len > size) return false;
        const uint8_t* seg = data + pos + 2;
        size_t seg_data_len = seg_len - 2;

        if (m == 0xC3) {  // SOF3 lossless
            if (seg_data_len < 6) return false;
            prec = seg[0];
            sof_h = uint32_t((seg[1] << 8) | seg[2]);
            sof_w = uint32_t((seg[3] << 8) | seg[4]);
            nf = seg[5];
            if (nf < 1 || nf > 4 || seg_data_len < 6u + size_t(nf) * 3u) return false;
            for (int i = 0; i < nf; ++i) {
                frame[i].cs = seg[6 + 3 * i];
                frame[i].hv = seg[7 + 3 * i];
                frame[i].tq = seg[8 + 3 * i];
            }
            have_sof = true;
            pos += seg_len;
            continue;
        } else if (m == 0xC4) {  // DHT
            size_t dpos = 0;
            while (dpos + 17 <= seg_data_len) {
                uint8_t tc_th = seg[dpos++];
                uint8_t tc = tc_th >> 4, th = tc_th & 0xF;
                uint8_t counts[16];
                int sum = 0;
                for (int i = 0; i < 16; ++i) { counts[i] = seg[dpos++]; sum += counts[i]; }
                if (dpos + sum > seg_data_len || th > 3 || tc != 0) return false;
                dc_tables[th].build(counts, seg + dpos, sum);
                dpos += sum;
            }
            pos += seg_len;
            continue;
        } else if (m == 0xDD) {  // DRI
            if (seg_data_len < 2) return false;
            restart_interval = uint32_t((seg[0] << 8) | seg[1]);
            pos += seg_len;
            continue;
        } else if (m == 0xDA) {  // SOS
            if (!have_sof || seg_data_len < 4) return false;
            ns = seg[0];
            if (ns < 1 || ns > 4 || seg_data_len < 1u + size_t(ns) * 2u + 3u) return false;
            for (int i = 0; i < ns; ++i) {
                uint8_t cs = seg[1 + 2 * i];
                uint8_t tda = seg[2 + 2 * i];
                int found = -1;
                for (int j = 0; j < nf; ++j) if (frame[j].cs == cs) { found = j; break; }
                if (found < 0) return false;
                if (frame[found].hv != 0x11) return false;  // require H=V=1 (DNG LJPEG)
                scan[i].cs = cs;
                scan[i].td = tda >> 4;
                scan[i].ta = tda & 0xF;
                scan[i].comp_idx = static_cast<uint8_t>(found);
            }
            ss = seg[1 + 2 * ns];
            se = seg[2 + 2 * ns];
            pt = seg[3 + 2 * ns] & 0x0F;
            (void)se;
            pos += seg_len;

            if (prec < 2 || prec > 16) return false;
            int p_prime = int(prec) - int(pt);
            if (p_prime < 1 || p_prime > 16 || ss > 7) return false;

            // Single interleaved scan covering all components (or Ns==1 non-interleaved).
            // Require all frame components covered in scan for single-scan decode.
            if (ns != nf) return false;
            if (sof_h == 0 || sof_w == 0 || sof_h > 65535 || sof_w > 65535) return false;

            uint32_t full_w = uint32_t(ns) * sof_w;
            uint32_t full_h = sof_h;
            if (uint64_t(full_w) * uint64_t(full_h) > (1ull << 28)) return false;

            uint32_t restart_in_rows = restart_interval ? (restart_interval / full_w) : 0;
            // Standard DNG LJPEG uses restartInterval = rows * full_w (or rows * sof_w for non-interleaved).
            if (restart_interval && restart_in_rows == 0) {
                restart_in_rows = restart_interval / sof_w;
            }
            uint32_t restart_rows_to_go = restart_in_rows;
            uint8_t next_rst = 0;

            out->assign(size_t(full_w) * full_h, 0);
            uint16_t* buf = out->data();

            BitReader br;
            br.init(data, size, pos);

            const uint32_t mod_mask = (p_prime >= 16) ? 0xFFFFu : ((1u << p_prime) - 1u);
            const uint32_t init_val = (1u << (p_prime - 1)) & mod_mask;

            auto decode_row_first_style = [&](uint32_t y) -> bool {
                uint32_t* dummy = nullptr; (void)dummy;
                uint16_t* cur = buf + size_t(y) * full_w;
                const uint16_t* prev = (y > 0) ? (buf + size_t(y - 1) * full_w) : nullptr;
                for (uint32_t mcu_x = 0; mcu_x < sof_w; ++mcu_x) {
                    for (int k = 0; k < ns; ++k) {
                        size_t x = size_t(mcu_x) * ns + k;
                        // first-row semantics after restart: col 0 uses init, col > 0 uses left
                        int32_t px = (mcu_x == 0) ? int32_t(init_val) : int32_t(cur[x - ns]);
                        (void)prev;
                        uint32_t s = 0;
                        if (!huff_decode(br, dc_tables[scan[k].td], &s)) return false;
                        int32_t diff = 0;
                        if (s == 16) diff = (1 << (p_prime - 1));
                        else if (s > 0) {
                            if (s > 16) return false;
                            uint32_t v = br.get_bits(static_cast<int>(s));
                            if (br.marker_hit) return false;
                            diff = (v < (1u << (s - 1))) ? (int32_t(v) - int32_t((1u << s) - 1u)) : int32_t(v);
                        }
                        uint32_t val = uint32_t(px + diff) & mod_mask;
                        cur[x] = static_cast<uint16_t>(val << pt);
                    }
                }
                return true;
            };

            // Row 0 (first row of scan): col 0 uses init, col >= 1 uses left predictor of same component.
            {
                uint16_t* cur = buf;
                for (uint32_t mcu_x = 0; mcu_x < sof_w; ++mcu_x) {
                    for (int k = 0; k < ns; ++k) {
                        size_t x = size_t(mcu_x) * ns + k;
                        int32_t px = (mcu_x == 0) ? int32_t(init_val) : int32_t(cur[x - ns]);
                        uint32_t s = 0;
                        if (!huff_decode(br, dc_tables[scan[k].td], &s)) return false;
                        int32_t diff = 0;
                        if (s == 16) diff = (1 << (p_prime - 1));
                        else if (s > 0) {
                            if (s > 16) return false;
                            uint32_t v = br.get_bits(static_cast<int>(s));
                            if (br.marker_hit) return false;
                            diff = (v < (1u << (s - 1))) ? (int32_t(v) - int32_t((1u << s) - 1u)) : int32_t(v);
                        }
                        cur[x] = static_cast<uint16_t>((uint32_t(px + diff) & mod_mask) << pt);
                    }
                }
            }

            for (uint32_t y = 1; y < full_h; ++y) {
                if (restart_in_rows) {
                    --restart_rows_to_go;
                    if (restart_rows_to_go == 0) {
                        uint8_t rm = 0;
                        if (!br.align_and_read_marker(&rm)) return false;
                        if (rm != uint8_t(0xD0 + next_rst)) return false;
                        next_rst = uint8_t((next_rst + 1) & 7);
                        if (!decode_row_first_style(y)) return false;
                        restart_rows_to_go = restart_in_rows;
                        continue;
                    }
                }

                uint16_t* cur = buf + size_t(y) * full_w;
                const uint16_t* prev = buf + size_t(y - 1) * full_w;
                for (uint32_t mcu_x = 0; mcu_x < sof_w; ++mcu_x) {
                    for (int k = 0; k < ns; ++k) {
                        size_t x = size_t(mcu_x) * ns + k;
                        int32_t px;
                        if (mcu_x == 0) {
                            px = int32_t(prev[x]);  // Rb (upper)
                        } else {
                            int32_t ra = cur[x - ns];       // left of same component
                            int32_t rb = prev[x];           // upper of same position
                            int32_t rc = prev[x - ns];      // diagonal
                            switch (ss) {
                                case 0: px = 0; break;
                                case 1: px = ra; break;
                                case 2: px = rb; break;
                                case 3: px = rc; break;
                                case 4: px = ra + rb - rc; break;
                                case 5: px = ra + sar1(int64_t(rb) - rc); break;
                                case 6: px = rb + sar1(int64_t(ra) - rc); break;
                                case 7: px = sar1(int64_t(ra) + rb); break;
                                default: return false;
                            }
                        }
                        uint32_t s = 0;
                        if (!huff_decode(br, dc_tables[scan[k].td], &s)) return false;
                        int32_t diff = 0;
                        if (s == 16) diff = (1 << (p_prime - 1));
                        else if (s > 0) {
                            if (s > 16) return false;
                            uint32_t v = br.get_bits(static_cast<int>(s));
                            if (br.marker_hit) return false;
                            diff = (v < (1u << (s - 1))) ? (int32_t(v) - int32_t((1u << s) - 1u)) : int32_t(v);
                        }
                        uint32_t val = uint32_t(px + diff) & mod_mask;
                        cur[x] = static_cast<uint16_t>(val << pt);
                    }
                }
            }

            if (out_w) *out_w = full_w;
            if (out_h) *out_h = full_h;
            return true;
        }

        pos += seg_len;
    }
    return false;
}

// ---------------- RAW IFD decoding ----------------

namespace {
inline size_t s_field_start(size_t field, size_t total, size_t factor) {
    return field * (total / factor) + std::min(field, total % factor);
}
inline size_t s_field_rows(size_t field, size_t total, size_t factor) {
    return total / factor + (field < (total % factor) ? 1 : 0);
}

// Maps logical (ly, lx) -> storage S (sy, sx). Bijection on [0,height) x [0,width).
inline void logical_to_s(size_t ly, size_t lx, uint32_t h, uint32_t w, uint32_t rif, uint32_t cif,
                         size_t* sy, size_t* sx) {
    if (rif <= 1 && cif <= 1) { *sy = ly; *sx = lx; return; }
    size_t rf = ly % rif, k = ly / rif;
    size_t cf = lx % cif, m = lx / cif;
    *sy = s_field_start(rf, h, rif) + k;
    *sx = s_field_start(cf, w, cif) + m;
}

}  // namespace

bool find_raw_ifd(const TiffFile& tf, TiffIfd* raw_ifd, TiffIfd* ifd0_out, bool* raw_is_ifd0, bool* is_subifd) {
    TiffIfd ifd0;
    if (!tf.read_ifd(tf.first_ifd(), &ifd0)) return false;
    if (ifd0_out) *ifd0_out = ifd0;

    auto looks_raw = [&](const TiffIfd& n) {
        uint64_t photo = tf.entry_u32_scalar(n, 262, 0);
        uint64_t comp = tf.entry_u32_scalar(n, 259, 1);
        (void)comp;
        if (photo == 32803) return true;  // CFA
        uint64_t subfile = tf.entry_u32_scalar(n, 254, 0);
        return subfile == 0 && (n.find(324) != nullptr) && (photo == 32803 || photo == 34892);
    };

    if (looks_raw(ifd0)) {
        *raw_ifd = ifd0;
        *raw_is_ifd0 = true;
        *is_subifd = false;
        return true;
    }
    // Check SubIFDs (330)
    const TiffEntry* sub = ifd0.find(330);
    if (sub) {
        std::vector<uint64_t> offs;
        if (tf.entry_values_u64(*sub, &offs)) {
            for (uint64_t o : offs) {
                TiffIfd cand;
                if (tf.read_ifd(o, &cand) && looks_raw(cand)) {
                    *raw_ifd = cand;
                    *raw_is_ifd0 = false;
                    *is_subifd = true;
                    return true;
                }
            }
        }
    }
    // Check next IFD chain
    uint64_t nx = ifd0.next_ifd;
    int guard = 0;
    while (nx != 0 && guard++ < 64) {
        TiffIfd cand;
        if (!tf.read_ifd(nx, &cand)) break;
        if (looks_raw(cand)) {
            *raw_ifd = cand;
            *raw_is_ifd0 = false;
            *is_subifd = false;
            return true;
        }
        nx = cand.next_ifd;
    }
    return false;
}

bool decode_raw_ifd_u16(const TiffFile& tf, const TiffIfd& raw_ifd, uint32_t width, uint32_t height,
                        std::vector<uint16_t>* out_logical) {
    uint64_t comp = tf.entry_u32_scalar(raw_ifd, 259, 1);
    uint64_t spp = tf.entry_u32_scalar(raw_ifd, 277, 1);
    uint64_t rif = tf.entry_u32_scalar(raw_ifd, 50975, 1);
    uint64_t cif = tf.entry_u32_scalar(raw_ifd, 52547, 1);
    if (spp == 0 || spp > 4) spp = 1;
    if (rif == 0) rif = 1;
    if (cif == 0) cif = 1;
    if (comp != 1 && comp != 7) return false;
    if (width == 0 || height == 0 || uint64_t(width) * height > (1ull << 28)) return false;

    uint64_t bps = 16;
    if (const TiffEntry* b = raw_ifd.find(258)) {
        bps = tf.entry_u16_at(*b, 0, 16);
    }
    if (bps != 8 && bps != 12 && bps != 14 && bps != 16) return false;

    out_logical->assign(size_t(width) * height, 0);
    uint16_t* dst = out_logical->data();

    const TiffEntry* offsets_e = raw_ifd.find(273);
    if (!offsets_e) offsets_e = raw_ifd.find(324);
    const TiffEntry* counts_e = raw_ifd.find(279);
    if (!counts_e) counts_e = raw_ifd.find(325);
    if (!offsets_e || !counts_e) return false;

    std::vector<uint64_t> offsets, counts;
    if (!tf.entry_values_u64(*offsets_e, &offsets)) return false;
    if (!tf.entry_values_u64(*counts_e, &counts)) return false;
    if (offsets.empty() || offsets.size() != counts.size()) return false;

    bool has_tiles = (raw_ifd.find(324) != nullptr && raw_ifd.find(322) != nullptr);
    uint32_t tw = static_cast<uint32_t>(tf.entry_u32_scalar(raw_ifd, 322, width));
    uint32_t th = static_cast<uint32_t>(tf.entry_u32_scalar(raw_ifd, 323, height));
    if (has_tiles) {
        if (tw == 0 || th == 0) return false;
    }

    uint32_t samples_per_segment_row = has_tiles ? tw : width;
    uint32_t max_rows_per_seg = has_tiles ? th
                                              : static_cast<uint32_t>(tf.entry_u32_scalar(raw_ifd, 278, height));
    if (max_rows_per_seg == 0) max_rows_per_seg = height;
    uint64_t rows_per_seg_bytes = (uint64_t(samples_per_segment_row) * bps * spp + 7u) / 8u;

    size_t tiles_across = has_tiles ? (size_t(width) + tw - 1) / tw : 1;
    size_t tiles_down = has_tiles ? (size_t(height) + th - 1) / th : (size_t(height) + max_rows_per_seg - 1) / max_rows_per_seg;
    size_t expected_segs = has_tiles ? (tiles_across * tiles_down) : ((size_t(height) + max_rows_per_seg - 1) / max_rows_per_seg);
    if (offsets.size() < expected_segs) {
        // Some encoders tile in S-space dimensions: for strips compute expected from ceil(height/rowsPerSeg)
        if (!has_tiles) expected_segs = (size_t(height) + max_rows_per_seg - 1) / max_rows_per_seg;
        if (offsets.size() < expected_segs) return false;
    }

    std::vector<uint16_t> scratch;
    for (size_t seg = 0; seg < expected_segs; ++seg) {
        std::vector<uint8_t> bytes;
        if (!tf.read_bytes(offsets[seg], static_cast<size_t>(counts[seg]), &bytes)) return false;

        uint32_t seg_w = tw;
        uint32_t seg_h = max_rows_per_seg;
        if (has_tiles) {
            size_t tx = seg % tiles_across;
            size_t ty = seg / tiles_across;
            seg_h = th;
            (void)tx; (void)ty;
        } else {
            seg_w = width;
            size_t first_row = seg * max_rows_per_seg;
            seg_h = static_cast<uint32_t>(std::min<size_t>(max_rows_per_seg, height - first_row));
            if (seg < expected_segs - 1 && counts[seg] >= rows_per_seg_bytes * max_rows_per_seg) {
                seg_h = max_rows_per_seg;
            }
        }

        std::vector<uint16_t> decoded;
        uint32_t dw = 0, dh = 0;
        if (comp == 7) {
            if (!decode_ljpeg92(bytes.data(), bytes.size(), &decoded, &dw, &dh)) return false;
            if (dw == 0 || dh == 0) return false;
        } else {
            // Uncompressed
            dw = has_tiles ? tw : width;
            uint64_t packed_bytes = (uint64_t(dw) * seg_h * bps + 7u) / 8u;
            uint64_t u16_bytes = uint64_t(dw) * seg_h * 2u;
            bool use_u16 = (bps == 16) || (bytes.size() >= u16_bytes && (bps == 12 || bps == 14));
            size_t avail_rows = (dw > 0) ? (bytes.size() / (dw * (use_u16 ? 2 : (bps == 8 ? 1 : 2)))) : 0;
            uint32_t rows_to_decode = static_cast<uint32_t>(std::min<uint64_t>(seg_h, std::max<uint64_t>(avail_rows, seg_h)));
            if (avail_rows == 0) return false;
            rows_to_decode = std::min(seg_h, static_cast<uint32_t>(avail_rows));
            dh = rows_to_decode;
            decoded.resize(size_t(dw) * dh);
            if (use_u16) {
                if (bytes.size() < size_t(dw) * dh * 2u) return false;
                for (size_t i = 0; i < size_t(dw) * dh; ++i) {
                    const uint8_t* p = &bytes[2 * i];
                    decoded[i] = tf.little_endian() ? uint16_t(p[0] | (p[1] << 8)) : uint16_t((p[0] << 8) | p[1]);
                }
            } else if (bps == 8) {
                if (bytes.size() < size_t(dw) * dh) return false;
                for (size_t i = 0; i < size_t(dw) * dh; ++i) decoded[i] = bytes[i];
            } else {
                // 12-bit packed: big-endian nibble pairs per TIFF FillOrder=1 convention (12 bits left to right, MSB first)
                size_t bitpos = 0;
                for (size_t i = 0; i < size_t(dw) * dh; ++i) {
                    uint32_t v = 0;
                    for (int b = 0; b < 12; ++b) {
                        size_t byte_idx = (bitpos >> 3);
                        if (byte_idx >= bytes.size()) { v = 0; bitpos = (i + 1) * 12; break; }
                        int bit = 7 - int(bitpos & 7);
                        v = (v << 1) | ((bytes[byte_idx] >> bit) & 1u);
                        ++bitpos;
                    }
                    decoded[i] = uint16_t(v);
                }
            }
            (void)packed_bytes;
        }

        // Place decoded S-segment pixels into logical canvas by mapping S coordinates back to logical (ly, lx).
        uint32_t copy_rows = std::min<uint32_t>(seg_h, dh);
        uint32_t copy_cols = std::min<uint32_t>(seg_w, dw);
        size_t seg_s_x0 = has_tiles ? (seg % tiles_across) * size_t(tw) : 0;
        size_t seg_s_y0 = 0;
        if (has_tiles) {
            seg_s_y0 = (seg / tiles_across) * size_t(th);
        } else {
            seg_s_y0 = seg * size_t(max_rows_per_seg);
        }

        if (seg_s_x0 + copy_cols > width || seg_s_y0 + copy_rows > height) {
            copy_cols = static_cast<uint32_t>(seg_s_x0 < width ? std::min<size_t>(copy_cols, width - seg_s_x0) : 0);
            copy_rows = static_cast<uint32_t>(seg_s_y0 < height ? std::min<size_t>(copy_rows, height - seg_s_y0) : 0);
        }
        for (uint32_t r = 0; r < copy_rows; ++r) {
            size_t sy = seg_s_y0 + r;
            for (uint32_t c = 0; c < copy_cols; ++c) {
                size_t sx = seg_s_x0 + c;
                // Invert S -> logical (using field intervals)
                size_t ly = sy, lx = sx;
                if (rif > 1) {
                    size_t rem = sy;
                    for (size_t f = 0; f < rif; ++f) {
                        size_t rf_rows = s_field_rows(f, height, rif);
                        if (rem < rf_rows) { ly = f + rem * rif; break; }
                        rem -= rf_rows;
                    }
                }
                if (cif > 1) {
                    size_t rem = sx;
                    for (size_t f = 0; f < cif; ++f) {
                        size_t cf_cols = s_field_rows(f, width, cif);
                        if (rem < cf_cols) { lx = f + rem * cif; break; }
                        rem -= cf_cols;
                    }
                }
                if (ly < height && lx < width) {
                    dst[size_t(ly) * width + lx] = decoded[size_t(r) * dw + c];
                }
            }
        }
        (void)samples_per_segment_row;
    }
    (void)logical_to_s;
    return true;
}

}  // namespace rawjxl_detail
