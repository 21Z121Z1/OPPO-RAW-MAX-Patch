// DNG 1.7.1 streaming writer, repack, and TIFF reader helpers for rawjxl-android-core.
// SPDX-License-Identifier: Apache-2.0

#include "rawjxl/rawjxl.h"

#include <algorithm>
#include <cerrno>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <limits>
#include <map>
#include <mutex>
#include <set>
#include <string>
#include <sys/stat.h>
#include <sys/types.h>
#include <thread>
#include <unistd.h>
#include <utility>
#include <vector>

#include "rawjxl_hash.h"
#include "rawjxl_jxl_fp16.h"
#include "rawjxl_ljpeg.h"
#include "rawjxl_ljpeg_encode.h"
#include "rawjxl_parallel.h"

extern "C" {
int jxl_max_encode_u16_gray_ex(const uint16_t* pixels, int width, int height,
                               int max_leaves, int group_shift, int use_metal,
                               int effort, int cfa_interleave,
                               uint8_t** out_data, size_t* out_size);
int jxl_max_encode_fp16_gray_ex(const uint16_t* fp16_bits, int width, int height,
                                int max_leaves, int group_shift, int use_metal,
                                int effort, int cfa_interleave,
                                uint8_t** out_data, size_t* out_size);
void jxl_max_free(uint8_t* ptr);
}

namespace {

using rawjxl_detail::Md5Ctx;
using rawjxl_detail::TiffEntry;
using rawjxl_detail::TiffFile;
using rawjxl_detail::TiffIfd;

thread_local std::string g_last_error;

void set_err(const std::string& msg) {
    g_last_error = msg;
}

void clear_err() {
    g_last_error.clear();
}

constexpr uint16_t TAG_SUBFILE_TYPE = 254;
constexpr uint16_t TAG_IMAGE_WIDTH = 256;
constexpr uint16_t TAG_IMAGE_LENGTH = 257;
constexpr uint16_t TAG_BITS_PER_SAMPLE = 258;
constexpr uint16_t TAG_COMPRESSION = 259;
constexpr uint16_t TAG_PHOTOMETRIC = 262;
constexpr uint16_t TAG_STRIP_OFFSETS = 273;
constexpr uint16_t TAG_SAMPLES_PER_PIXEL = 277;
constexpr uint16_t TAG_ROWS_PER_STRIP = 278;
constexpr uint16_t TAG_STRIP_BYTE_COUNTS = 279;
constexpr uint16_t TAG_PLANAR_CONFIG = 284;
constexpr uint16_t TAG_TILE_WIDTH = 322;
constexpr uint16_t TAG_TILE_LENGTH = 323;
constexpr uint16_t TAG_TILE_OFFSETS = 324;
constexpr uint16_t TAG_TILE_BYTE_COUNTS = 325;
constexpr uint16_t TAG_SUB_IFDS = 330;
constexpr uint16_t TAG_SAMPLE_FORMAT = 339;
constexpr uint16_t TAG_EXIF_IFD = 34665;
constexpr uint16_t TAG_DNG_VERSION = 50706;
constexpr uint16_t TAG_DNG_BACKWARD_VERSION = 50707;
constexpr uint16_t TAG_LINEARIZATION_TABLE = 50712;
constexpr uint16_t TAG_WHITE_LEVEL = 50717;
constexpr uint16_t TAG_DEFAULT_CROP_ORIGIN = 50719;
constexpr uint16_t TAG_DEFAULT_CROP_SIZE = 50720;
constexpr uint16_t TAG_DNG_PRIVATE_DATA = 50740;
constexpr uint16_t TAG_RAW_DATA_UNIQUE_ID = 50781;
constexpr uint16_t TAG_ACTIVE_AREA = 50829;
constexpr uint16_t TAG_RAW_IMAGE_DIGEST = 50972;
constexpr uint16_t TAG_ROW_INTERLEAVE = 50975;
constexpr uint16_t TAG_NEW_RAW_IMAGE_DIGEST = 51111;
constexpr uint16_t TAG_COL_INTERLEAVE = 52547;
constexpr uint16_t TAG_JXL_DISTANCE = 52553;
constexpr uint16_t TAG_JXL_EFFORT = 52554;
constexpr uint16_t TAG_JXL_DECODE_SPEED = 52555;

constexpr uint32_t COMP_JXL = 52546;
constexpr uint16_t PHOTO_CFA = 32803;

uint64_t align4(uint64_t v) { return (v + 3ull) & ~3ull; }

void put_u16_le(uint8_t* p, uint16_t v) {
    p[0] = static_cast<uint8_t>(v & 0xFF);
    p[1] = static_cast<uint8_t>((v >> 8) & 0xFF);
}

void put_u32_le(uint8_t* p, uint32_t v) {
    p[0] = static_cast<uint8_t>(v & 0xFF);
    p[1] = static_cast<uint8_t>((v >> 8) & 0xFF);
    p[2] = static_cast<uint8_t>((v >> 16) & 0xFF);
    p[3] = static_cast<uint8_t>((v >> 24) & 0xFF);
}

std::vector<uint8_t> bytes_u32(uint32_t v) {
    std::vector<uint8_t> b(4);
    put_u32_le(b.data(), v);
    return b;
}

std::vector<uint8_t> bytes_u16(uint16_t v) {
    std::vector<uint8_t> b(2);
    put_u16_le(b.data(), v);
    return b;
}

std::vector<uint8_t> bytes_u32_list(const std::vector<uint32_t>& vals) {
    std::vector<uint8_t> b(vals.size() * 4);
    for (size_t i = 0; i < vals.size(); ++i) put_u32_le(b.data() + i * 4, vals[i]);
    return b;
}

std::vector<uint8_t> bytes_u16_list(const std::vector<uint16_t>& vals) {
    std::vector<uint8_t> b(vals.size() * 2);
    for (size_t i = 0; i < vals.size(); ++i) put_u16_le(b.data() + i * 2, vals[i]);
    return b;
}

bool pwrite_exact(int fd, uint64_t offset, const uint8_t* data, size_t size) {
    size_t done = 0;
    while (done < size) {
        ssize_t w = ::pwrite(fd, data + done, size - done, static_cast<off_t>(offset + done));
        if (w < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (w == 0) return false;
        done += static_cast<size_t>(w);
    }
    return true;
}

struct VectorSinkState {
    std::vector<uint8_t> buf;
};

int32_t vec_write_at_cb(void* user, uint64_t offset, const uint8_t* data, size_t size) {
    auto* st = static_cast<VectorSinkState*>(user);
    if (offset > (1ull << 31) || size > (1ull << 31) || offset + size > (1ull << 31)) return 1;
    uint64_t end = offset + size;
    if (st->buf.size() < end) st->buf.resize(static_cast<size_t>(end), 0);
    if (size) std::memcpy(st->buf.data() + offset, data, size);
    return 0;
}

// Converts a TIFF entry's raw value bytes from input endianness into little-endian bytes.
// Returns false if type is unsupported (e.g., BigTIFF LONG8) or read fails.
bool entry_bytes_le(const TiffFile& tf, const TiffEntry& e, std::vector<uint8_t>* out) {
    uint32_t tsz = TiffFile::type_size(e.type);
    if (tsz == 0 || e.count == 0 || e.byte_size == 0) return false;
    std::vector<uint8_t> raw;
    if (!tf.entry_bytes(e, &raw)) return false;
    out->assign(raw.size(), 0);
    if (tsz == 1 || tf.little_endian()) {
        *out = std::move(raw);
        return true;
    }
    if (tsz == 2) {
        for (size_t i = 0; i < raw.size(); i += 2) {
            (*out)[i] = raw[i + 1];
            (*out)[i + 1] = raw[i];
        }
    } else if (tsz == 4) {
        for (size_t i = 0; i < raw.size(); i += 4) {
            (*out)[i] = raw[i + 3];
            (*out)[i + 1] = raw[i + 2];
            (*out)[i + 2] = raw[i + 1];
            (*out)[i + 3] = raw[i];
        }
    } else if (tsz == 8) {
        if (e.type == RAWJXL_TT_RATIONAL || e.type == RAWJXL_TT_SRATIONAL) {
            // Two 32-bit integers, swap each separately.
            for (size_t i = 0; i < raw.size(); i += 8) {
                for (int half = 0; half < 2; ++half) {
                    size_t p = i + half * 4;
                    (*out)[p] = raw[p + 3];
                    (*out)[p + 1] = raw[p + 2];
                    (*out)[p + 2] = raw[p + 1];
                    (*out)[p + 3] = raw[p];
                }
            }
        } else {
            for (size_t i = 0; i < raw.size(); i += 8) {
                for (int k = 0; k < 8; ++k) (*out)[i + k] = raw[i + 7 - k];
            }
        }
    } else {
        return false;
    }
    return true;
}

// Tags that are owned by the writer or have structural offsets (never copied via extra_tags).
bool is_writer_owned_tag(uint16_t tag) {
    switch (tag) {
        case TAG_SUBFILE_TYPE:
        case TAG_IMAGE_WIDTH:
        case TAG_IMAGE_LENGTH:
        case TAG_BITS_PER_SAMPLE:
        case TAG_COMPRESSION:
        case TAG_PHOTOMETRIC:
        case TAG_STRIP_OFFSETS:
        case TAG_SAMPLES_PER_PIXEL:
        case TAG_ROWS_PER_STRIP:
        case TAG_STRIP_BYTE_COUNTS:
        case TAG_PLANAR_CONFIG:
        case TAG_TILE_WIDTH:
        case TAG_TILE_LENGTH:
        case TAG_TILE_OFFSETS:
        case TAG_TILE_BYTE_COUNTS:
        case TAG_SUB_IFDS:
        case TAG_EXIF_IFD:
        // Other sub-IFD pointers (GPSInfo 34853, InteroperabilityIFD 40965, Kodak private IFDs 33424/65024)
        // point to absolute byte offsets in the OLD file. Never copy them verbatim; doing so makes readers
        // chase stale pointers into pixel data. ExifIFD is supported explicitly via exif_ifd_tags (writer re-points it).
        case 34853:
        case 40965:
        case 33424:
        case 65024:
        case TAG_DNG_VERSION:
        case TAG_DNG_BACKWARD_VERSION:
        case TAG_DNG_PRIVATE_DATA:
        case TAG_RAW_IMAGE_DIGEST:
        case TAG_NEW_RAW_IMAGE_DIGEST:
        case TAG_ROW_INTERLEAVE:
        case TAG_COL_INTERLEAVE:
        case TAG_JXL_DISTANCE:
        case TAG_JXL_EFFORT:
        case TAG_JXL_DECODE_SPEED:
            return true;
        default:
            return false;
    }
}

// Tags never collected by rawjxl_dng_collect_tags_fd / repack (structural tags owned by writer).
bool is_collect_excluded_tag(uint16_t tag, bool is_ifd0) {
    (void)is_ifd0;
    return is_writer_owned_tag(tag);
}

// Normalized tag collection where key = tag ID; later merges overwrite earlier ones on merge.
struct TagMap {
    std::map<uint16_t, std::pair<uint16_t, std::vector<uint8_t>>> items;

    void put(uint16_t tag, uint16_t type, const uint8_t* data, size_t n) {
        if (is_writer_owned_tag(tag)) return;
        uint32_t tsz = TiffFile::type_size(type);
        if (tsz == 0 || tsz * (n / tsz) != n) return;
        if (n / tsz > UINT32_MAX || n > (64u << 20)) return;
        std::vector<uint8_t> v(data, data + n);
        items[tag] = {type, std::move(v)};
    }

    void erase(uint16_t tag) { items.erase(tag); }
};

TagMap sanitize_c_tags(const rawjxl_tag* tags, uint32_t count) {
    TagMap m;
    if (!tags) return m;
    for (uint32_t i = 0; i < count; ++i) {
        const rawjxl_tag& t = tags[i];
        uint32_t tsz = TiffFile::type_size(t.type);
        if (tsz == 0 || t.count == 0 || t.data == nullptr) continue;
        uint64_t bytes = uint64_t(t.count) * tsz;
        if (bytes > (64ull << 20)) continue;
        m.put(t.tag, t.type, t.data, static_cast<size_t>(bytes));
    }
    return m;
}

TagMap collect_ifd_tags_map(const TiffFile& tf, const TiffIfd& ifd, bool is_ifd0) {
    TagMap m;
    for (const auto& e : ifd.entries) {
        if (is_collect_excluded_tag(e.tag, is_ifd0)) continue;
        std::vector<uint8_t> v;
        if (entry_bytes_le(tf, e, &v)) {
            m.put(e.tag, e.type, v.data(), v.size());
        }
    }
    return m;
}

// ---------------- IFD layout planner (classic little-endian TIFF, 4-byte aligned) ----------------

struct PlannedEntry {
    uint16_t tag = 0;
    uint16_t type = 0;
    uint32_t count = 0;
    uint32_t byte_size = 0;
    std::vector<uint8_t> val;  // always byte_size bytes (LE)
    uint64_t value_offset = 0; // computed by planner (absolute file offset)
    uint64_t inline_slot_offset = 0; // absolute file offset of the 4-byte slot in IFD
};

struct PlannedIfd {
    std::vector<PlannedEntry> entries;
    uint64_t ifd_offset = 0;
    uint64_t block_end = 0;
    uint64_t next_ifd_offset = 0;
    bool next_ifd_is_raw = false;

    void sort_and_dedup() {
        // Stable sort by tag keeps insertion order for equal tags; keep last occurrence per tag.
        std::stable_sort(entries.begin(), entries.end(),
                         [](const PlannedEntry& a, const PlannedEntry& b) { return a.tag < b.tag; });
        std::vector<PlannedEntry> out;
        out.reserve(entries.size());
        for (size_t i = 0; i < entries.size();) {
            size_t j = i + 1;
            while (j < entries.size() && entries[j].tag == entries[i].tag) ++j;
            out.push_back(entries[j - 1]);
            i = j;
        }
        entries = std::move(out);
    }

    void add(uint16_t tag, uint16_t type, std::vector<uint8_t> val, uint32_t count) {
        PlannedEntry e;
        e.tag = tag;
        e.type = type;
        e.count = count;
        e.byte_size = static_cast<uint32_t>(val.size());
        e.val = std::move(val);
        entries.push_back(std::move(e));
    }

    void add_u32(uint16_t tag, uint32_t v) {
        add(tag, RAWJXL_TT_LONG, bytes_u32(v), 1);
    }

    void add_u16(uint16_t tag, uint16_t v) {
        add(tag, RAWJXL_TT_SHORT, bytes_u16(v), 1);
    }

    PlannedEntry* find(uint16_t tag) {
        for (auto& e : entries) if (e.tag == tag) return &e;
        return nullptr;
    }

    void erase(uint16_t tag) {
        entries.erase(std::remove_if(entries.begin(), entries.end(),
                                     [tag](const PlannedEntry& e) { return e.tag == tag; }),
                      entries.end());
    }

    void merge_tags(const TagMap& m) {
        for (const auto& kv : m.items) {
            if (is_writer_owned_tag(kv.first)) continue;
            PlannedEntry e;
            e.tag = kv.first;
            e.type = kv.second.first;
            e.byte_size = static_cast<uint32_t>(kv.second.second.size());
            e.count = e.byte_size / TiffFile::type_size(e.type);
            e.val = kv.second.second;
            entries.push_back(std::move(e));
        }
        sort_and_dedup();
    }
};

// Computes absolute offsets for all IFD blocks and external value blobs, without writing anything.
// Pixel data cursor starts at the returned pos (4-byte aligned).
uint64_t layout_ifd_blocks(std::vector<PlannedIfd*> ifds) {
    uint64_t pos = 8;  // after 8-byte TIFF header
    for (PlannedIfd* ifd : ifds) {
        ifd->sort_and_dedup();
        pos = align4(pos);
        ifd->ifd_offset = pos;
        size_t n = ifd->entries.size();
        uint64_t ext_cur = align4(pos + 2 + 12 * n + 4);
        for (size_t i = 0; i < n; ++i) {
            PlannedEntry& e = ifd->entries[i];
            e.inline_slot_offset = pos + 2 + 12 * i + 8;
            if (e.byte_size <= 4) {
                e.value_offset = e.inline_slot_offset;
            } else {
                ext_cur = align4(ext_cur);
                e.value_offset = ext_cur;
                ext_cur += e.byte_size;
            }
        }
        uint64_t end = align4(ext_cur);
        // Account for the next-IFD link bytes if last external blob ended before it (always >= 2+12n+4 by construction).
        ifd->block_end = end;
        pos = end;
    }
    return align4(pos);
}

std::vector<uint8_t> serialize_ifd_block(const PlannedIfd& ifd) {
    size_t n = ifd.entries.size();
    size_t total = static_cast<size_t>(ifd.block_end - ifd.ifd_offset);
    std::vector<uint8_t> out(total, 0);
    put_u16_le(out.data(), static_cast<uint16_t>(n));
    for (size_t i = 0; i < n; ++i) {
        const PlannedEntry& e = ifd.entries[i];
        uint8_t* ep = out.data() + 2 + 12 * i;
        put_u16_le(ep, e.tag);
        put_u16_le(ep + 2, e.type);
        put_u32_le(ep + 4, e.count);
        if (e.byte_size <= 4) {
            std::memcpy(ep + 8, e.val.data(), e.byte_size);
        } else {
            if (e.value_offset > 0xFFFFFFFFull) return {};
            put_u32_le(ep + 8, static_cast<uint32_t>(e.value_offset));
        }
        // If external, write value bytes into its absolute location within this block.
        if (e.byte_size > 4) {
            uint64_t rel = e.value_offset - ifd.ifd_offset;
            if (rel + e.byte_size > out.size()) return {};
            std::memcpy(out.data() + rel, e.val.data(), e.byte_size);
        }
    }
    put_u32_le(out.data() + 2 + 12 * n, static_cast<uint32_t>(ifd.next_ifd_offset));
    return out;
}

bool write_zeros(rawjxl_sink sink, uint64_t& cursor, uint64_t target) {
    static const uint8_t zeros[4096] = {0};
    if (target < cursor) return false;
    uint64_t len = target - cursor;
    while (len > 0) {
        size_t chunk = static_cast<size_t>(std::min<uint64_t>(len, sizeof(zeros)));
        if (sink.write_at(sink.user, cursor, zeros, chunk) != 0) return false;
        cursor += chunk;
        len -= chunk;
    }
    return true;
}

bool write_sink_bytes(rawjxl_sink sink, uint64_t offset, const void* data, size_t size) {
    return sink.write_at(sink.user, offset, static_cast<const uint8_t*>(data), size) == 0;
}

// ---------------- JXL S-raster mapping ----------------

struct InterleaveMapper {
    uint32_t w = 0, h = 0;
    uint32_t rif = 1, cif = 1;
    std::vector<uint32_t> sy_to_ly;  // size h: for S row sy -> logical row ly
    std::vector<uint32_t> sx_to_lx;  // size w: for S col sx -> logical col lx

    void build(uint32_t width, uint32_t height, uint32_t r_if, uint32_t c_if) {
        w = width; h = height;
        rif = r_if ? r_if : 1;
        cif = c_if ? c_if : 1;
        sy_to_ly.resize(h);
        sx_to_lx.resize(w);
        for (uint32_t rf = 0; rf < rif; ++rf) {
            uint32_t sy0 = rf * (h / rif) + std::min(rf, h % rif);
            uint32_t rows_f = h / rif + (rf < (h % rif) ? 1u : 0u);
            for (uint32_t dy = 0; dy < rows_f && sy0 + dy < h; ++dy) {
                sy_to_ly[sy0 + dy] = rf + dy * rif;
            }
        }
        for (uint32_t cf = 0; cf < cif; ++cf) {
            uint32_t sx0 = cf * (w / cif) + std::min(cf, w % cif);
            uint32_t cols_f = w / cif + (cf < (w % cif) ? 1u : 0u);
            for (uint32_t dx = 0; dx < cols_f && sx0 + dx < w; ++dx) {
                sx_to_lx[sx0 + dx] = cf + dx * cif;
            }
        }
    }

    // Builds a tw x th S-tile from logical pixels, applying edge padding.
    void build_tile(const uint16_t* logical, uint32_t /*width*/, uint32_t /*height*/, size_t stride,
                    uint32_t sy_start, uint32_t sx_start, uint32_t tw, uint32_t th,
                    int edge_mode, std::vector<uint16_t>* out) const {
        out->assign(size_t(tw) * th, 0);
        for (uint32_t dy = 0; dy < th; ++dy) {
            uint32_t sy = sy_start + dy;
            uint16_t* drow = out->data() + size_t(dy) * tw;
            if (sy >= h && edge_mode == RAWJXL_EDGE_ZERO) {
                std::memset(drow, 0, size_t(tw) * sizeof(uint16_t));
                continue;
            }
            uint32_t sy_eff = sy < h ? sy : (h - 1);
            uint32_t ly = sy_to_ly[sy_eff];
            const uint16_t* lrow = logical + size_t(ly) * stride;
            for (uint32_t dx = 0; dx < tw; ++dx) {
                uint32_t sx = sx_start + dx;
                if (sx >= w && edge_mode == RAWJXL_EDGE_ZERO) {
                    drow[dx] = 0;
                } else {
                    uint32_t sx_eff = sx < w ? sx : (w - 1);
                    drow[dx] = lrow[sx_to_lx[sx_eff]];
                }
            }
        }
    }
};

struct ScopedThreadLimit {
    int saved;
    explicit ScopedThreadLimit(int requested) {
        saved = rawjxl_detail::global_thread_limit_slot().load(std::memory_order_relaxed);
        if (requested != 0) rawjxl_detail::set_thread_limit(requested);
    }
    ~ScopedThreadLimit() { rawjxl_detail::global_thread_limit_slot().store(saved, std::memory_order_relaxed); }
};

struct NormalizedWriteOpts {
    uint32_t width = 0, height = 0;
    uint32_t tile_width = 1024, tile_length = 1024;
    uint32_t rif = 1, cif = 1;
    uint16_t bps_tag = 16;
    uint16_t photometric = PHOTO_CFA;
    bool raw_in_ifd0 = false;
    int effort = 2, max_leaves = 0, group_shift = 1, edge_mode = 0, num_threads = 0;
    int digest_policy = RAWJXL_DIGEST_JXL_TILE_MD5;
    bool include_jxl_meta_tags = false;
    int include_exif_subifd = 0;

    static int32_t from_c(const rawjxl_dng_write_options* opt, NormalizedWriteOpts* out) {
        if (!opt) {
            set_err("options pointer is NULL");
            return RAWJXL_ERR_INVALID_ARG;
        }
        if (opt->width == 0 || opt->height == 0) {
            set_err("width/height must be non-zero");
            return RAWJXL_ERR_INVALID_ARG;
        }
        uint64_t wh = uint64_t(opt->width) * opt->height;
        if (wh > (1ull << 28)) {
            set_err("image dimensions exceed maximum supported pixel count (2^28)");
            return RAWJXL_ERR_TOO_LARGE;
        }
        out->width = opt->width;
        out->height = opt->height;
        // Default (tile_width == 0 && tile_length == 0): Adobe dng_negative.cpp FindTileSize(1024*1024, 16, 16)
        // on a 16-bit single-sample RAW. Keeps typical compressed JXL tiles well under Adobe's 1 MiB
        // multi-threaded tile decode limit (dng_read_image.cpp requires maxTileByteCount <= 1024*1024).
        uint32_t tw = opt->tile_width, tl = opt->tile_length;
        if (tw == 0 && tl == 0) {
            const uint32_t samplesPerTile = (1024u * 1024u) / 2u;  // 524288 samples
            uint32_t tileSide = static_cast<uint32_t>(std::floor(std::sqrt(static_cast<double>(samplesPerTile)) + 0.5));
            tileSide = std::min(opt->width, std::min(tileSide, 32u * 1024u));
            uint32_t across = (opt->width + tileSide - 1) / tileSide;
            uint32_t w_est = (opt->width + across - 1) / across;
            tw = std::min(opt->width, ((w_est + 15u) / 16u) * 16u);
            uint32_t th_est = samplesPerTile / std::max(1u, tw);
            th_est = std::min(th_est, opt->height);
            th_est = std::min(th_est, 32u * 1024u);
            uint32_t down = (opt->height + th_est - 1) / th_est;
            uint32_t h_est = (opt->height + down - 1) / down;
            tl = std::min(opt->height, ((h_est + 15u) / 16u) * 16u);
            // If clamping to non-multiple-of-16 ImageWidth/Height would break TIFF multiple-of-16 rule, round up to 16.
            if (tw % 16 != 0) tw = ((tw + 15u) / 16u) * 16u;
            if (tl % 16 != 0) tl = ((tl + 15u) / 16u) * 16u;
        } else {
            if (tw == 0) tw = tl;
            if (tl == 0) tl = tw;
        }
        if (tw < 16 || tl < 16 || tw > (1u << 20) || tl > (1u << 20)) {
            set_err("tile_width/tile_length must be in [16, 1048576]");
            return RAWJXL_ERR_INVALID_ARG;
        }
        // DNG/TIFF requires tile dimensions be a multiple of 16; round up silently to nearest valid multiple.
        out->tile_width = (tw + 15u) & ~15u;
        out->tile_length = (tl + 15u) & ~15u;
        out->rif = opt->row_interleave ? opt->row_interleave : 1;
        out->cif = opt->col_interleave ? opt->col_interleave : 1;
        if (out->rif > 65535 || out->cif > 65535 || out->rif == 0 || out->cif == 0) {
            set_err("row_interleave/col_interleave out of range (1..65535)");
            return RAWJXL_ERR_INVALID_ARG;
        }
        // JXL group width / DNG interleave sanity: non-power-of-two factors also work with our general mapper.
        out->bps_tag = opt->bits_per_sample_tag ? opt->bits_per_sample_tag : 16;
        if (out->bps_tag < 8 || out->bps_tag > 16) {
            set_err("bits_per_sample_tag must be 8..16 for JXL DNG");
            return RAWJXL_ERR_INVALID_ARG;
        }
        out->photometric = opt->photometric ? opt->photometric : PHOTO_CFA;
        switch (out->photometric) {
            case 1:      // BlackIsZero
            case 2:      // RGB
            case 4:      // TransparencyMask
            case 32803:  // CFA
            case 34892:  // LinearRaw
            case 51177:  // Depth
            case 52527:  // PhotometricMask
            case 52553:  // GainMap
                break;
            default:
                set_err("photometric not allowed for JXL per Adobe DNG SDK (use 1, 2, 32803, 34892, 51177, 52527, 52553, or 4)");
                return RAWJXL_ERR_INVALID_ARG;
        }
        // Pixel-less IFD0 is invalid per DNG 1.7.1 / Adobe dng_ifd::IsValidDNG, so without an IFD0 image blob
        // RAW must live in IFD0. Decide once up front so raw_ifd_index and all branches share one invariant.
        out->raw_in_ifd0 = (opt->raw_in_ifd0 != 0 || opt->ifd0_image == nullptr);
        out->effort = opt->effort;
        if (out->effort < 0 || out->effort > 4) out->effort = 2;
        out->max_leaves = opt->max_leaves < 0 ? 0 : opt->max_leaves;
        out->group_shift = (opt->group_shift < 0 || opt->group_shift > 3) ? 1 : opt->group_shift;
        // When caller zero-initialized struct_size full, group_shift=0 is a valid explicit setting (128px groups).
        out->edge_mode = (opt->edge_mode == RAWJXL_EDGE_ZERO) ? RAWJXL_EDGE_ZERO : RAWJXL_EDGE_REPEAT;
        out->num_threads = opt->num_threads;
        out->digest_policy = (opt->digest_policy == RAWJXL_DIGEST_OMIT) ? RAWJXL_DIGEST_OMIT : RAWJXL_DIGEST_JXL_TILE_MD5;
        out->include_jxl_meta_tags = (opt->include_jxl_meta_tags != 0);
        out->include_exif_subifd = opt->include_exif_subifd;
        return RAWJXL_OK;
    }
};

struct FdSinkCtx {
    int fd;
    uint64_t max_end;
};

int32_t fd_sink_track_cb(void* user, uint64_t offset, const uint8_t* data, size_t size) {
    auto* ctx = static_cast<FdSinkCtx*>(user);
    if (!pwrite_exact(ctx->fd, offset, data, size)) return 1;
    uint64_t end = offset + size;
    if (end > ctx->max_end) ctx->max_end = end;
    return 0;
}

bool prepare_preview_ifd_entries(PlannedIfd* ifd, const rawjxl_image_blob& b, bool is_ifd0_raw) {
    uint32_t spp = b.samples_per_pixel ? b.samples_per_pixel : 3;
    uint16_t bps = b.bits_per_sample ? b.bits_per_sample : 8;
    uint16_t comp = b.compression;
    if (comp == 6) comp = 7;  // normalize legacy JPEG tag to DNG ccJPEG=7
    if (comp == 0) comp = (b.size >= 2 && b.data[0] == 0xFF && b.data[1] == 0xD8) ? 7 : 1;
    uint16_t photo = b.photometric;
    if (photo == 0) photo = (comp == 7) ? 6 : (spp == 3 ? 2 : 1);

    uint32_t nst = b.new_subfile_type;
    if (nst == 0 && !is_ifd0_raw) nst = 1;

    ifd->add_u32(TAG_SUBFILE_TYPE, nst);
    ifd->add_u32(TAG_IMAGE_WIDTH, b.width);
    ifd->add_u32(TAG_IMAGE_LENGTH, b.height);
    std::vector<uint16_t> bps_list(spp, bps);
    ifd->add(TAG_BITS_PER_SAMPLE, RAWJXL_TT_SHORT, bytes_u16_list(bps_list), spp);
    ifd->add_u16(TAG_COMPRESSION, comp);
    ifd->add_u16(TAG_PHOTOMETRIC, photo);
    ifd->add_u16(TAG_SAMPLES_PER_PIXEL, static_cast<uint16_t>(spp));
    ifd->add_u16(TAG_PLANAR_CONFIG, 1);

    if (comp == 1 || comp == 7) {
        ifd->add_u32(TAG_STRIP_OFFSETS, 0);       // placeholder
        ifd->add_u32(TAG_STRIP_BYTE_COUNTS, 0);   // placeholder
        ifd->add_u32(TAG_ROWS_PER_STRIP, b.height);
        // Note: YCBCRSubSampling (530) is intentionally NOT emitted for JPEG strips. JPEG SOF carries chroma
        // subsampling and Adobe DNG SDK never reads/writes tag 530. Callers may still pass tag 530 via preview_extra_tags.
    } else if (comp == 52546) {
        ifd->add_u32(TAG_TILE_WIDTH, b.width);
        ifd->add_u32(TAG_TILE_LENGTH, b.height);
        ifd->add_u32(TAG_TILE_OFFSETS, 0);       // placeholder
        ifd->add_u32(TAG_TILE_BYTE_COUNTS, 0);   // placeholder
        ifd->add(TAG_JXL_DISTANCE, RAWJXL_TT_FLOAT, bytes_u32(0), 1);
    } else {
        set_err("unsupported preview compression code");
        return false;
    }
    if (!b.data || b.size == 0 || b.width == 0 || b.height == 0) {
        set_err("preview blob has invalid data/size/dimensions");
        return false;
    }
    return true;
}

// Core streaming write implementation (used by fd, buffer, repack, and public custom sink entry point).
int32_t dng_write_impl(const rawjxl_dng_write_options* opt,
                       const uint16_t* pixels, size_t stride_pixels,
                       rawjxl_sink sink,
                       bool is_fp16 = false, bool ljpeg = false) {
    clear_err();
    NormalizedWriteOpts w;
    int32_t rc = NormalizedWriteOpts::from_c(opt, &w);
    if (rc != RAWJXL_OK) return rc;
    if (ljpeg) {
        if (is_fp16 || w.photometric != PHOTO_CFA || uint64_t(w.width) * w.height > (1ull << 26)) {
            set_err("LJPEG output requires integer Bayer data");
            return RAWJXL_ERR_INVALID_ARG;
        }
        w.tile_width = w.tile_length = 256;
        w.rif = w.cif = 1;
        w.bps_tag = 16;
        w.digest_policy = RAWJXL_DIGEST_OMIT;
    }
    if (!sink.write_at) {
        set_err("sink.write_at is NULL");
        return RAWJXL_ERR_INVALID_ARG;
    }
    if (!pixels && !opt->transform_bayer) {
        set_err("pixels is NULL and transform_bayer is not set");
        return RAWJXL_ERR_INVALID_ARG;
    }
    if (stride_pixels < w.width && pixels) {
        set_err("stride_pixels must be >= width");
        return RAWJXL_ERR_INVALID_ARG;
    }

    // Optional pre-transform runs before any output bytes are written (all-or-nothing).
    std::vector<uint16_t> transformed;
    const uint16_t* src_pixels = pixels;
    size_t src_stride = stride_pixels;
    if (opt->transform_bayer) {
        try {
            transformed.assign(size_t(w.width) * w.height, 0);
        } catch (...) {
            set_err("allocation failed for transformed buffer");
            return RAWJXL_ERR_NOMEM;
        }
        int32_t trc = opt->transform_bayer(opt->transform_user, pixels, transformed.data(), w.width, w.height);
        if (trc != 0) {
            set_err("transform_bayer callback returned error");
            return RAWJXL_ERR_TRANSFORM;
        }
        src_pixels = transformed.data();
        src_stride = w.width;
    }

    // Build tag maps from caller extra_tags.
    TagMap ifd0_extra = sanitize_c_tags(opt->ifd0_extra_tags, opt->ifd0_extra_count);
    TagMap raw_extra = sanitize_c_tags(opt->raw_extra_tags, opt->raw_extra_count);
    TagMap preview_extra = sanitize_c_tags(opt->preview_extra_tags, opt->preview_extra_count);
    TagMap exif_extra = sanitize_c_tags(opt->exif_ifd_tags, opt->exif_ifd_count);

    // Determine IFD placement plan. `ifds` index 0 is always IFD0.
    std::vector<PlannedIfd> ifds(1);  // index 0 = IFD0
    std::vector<int> sub_ifd_indices; // indices into ifds that belong to IFD0 SubIFDs (in SubIFDs order)
    std::vector<int> preview_subifds; // indices into ifds for preview SubIFDs (same relative order as sub_ifd_indices entries that are previews)
    std::vector<rawjxl_image_blob> preview_sub_blobs; // parallel to preview_subifds
    int raw_ifd_index = -1;

    // Track the image-blob descriptors by value so pointers stay valid.
    rawjxl_image_blob ifd0_blob_copy{};
    const rawjxl_image_blob* ifd0_img = opt->ifd0_image;
    const rawjxl_image_blob* extra_prev = opt->extra_preview;

    if (!w.raw_in_ifd0) {
        // IFD0 is thumbnail/preview; RAW is a SubIFD (ifd0_img is guaranteed non-null here).
        if (ifd0_img == nullptr && extra_prev != nullptr) {
            ifd0_img = extra_prev;
            extra_prev = nullptr;  // consumed as IFD0 preview
        }
        if (ifd0_img == nullptr) {
            set_err("internal error: pixel-less IFD0 plan reached");
            return RAWJXL_ERR_INVALID_ARG;
        }
        if (ifd0_img != nullptr) {
            ifd0_blob_copy = *ifd0_img;
            if (!prepare_preview_ifd_entries(&ifds[0], ifd0_blob_copy, false)) return RAWJXL_ERR_INVALID_ARG;
        }
        ifds[0].add(TAG_DNG_VERSION, RAWJXL_TT_BYTE, std::vector<uint8_t>{1, 7, 1, 0}, 4);
        std::vector<uint8_t> bver = (is_fp16 || w.rif != 1 || w.cif != 1) ? std::vector<uint8_t>{1, 7, 1, 0} : std::vector<uint8_t>{1, 7, 0, 0};
        if (ljpeg && (!ifd0_img || ifd0_img->compression != COMP_JXL)) bver = {1, 4, 0, 0};
        ifds[0].add(TAG_DNG_BACKWARD_VERSION, RAWJXL_TT_BYTE, bver, 4);

        ifds.push_back(PlannedIfd{});
        raw_ifd_index = static_cast<int>(ifds.size()) - 1;
        sub_ifd_indices.push_back(raw_ifd_index);
    } else {
        // RAW is IFD0. Optional ifd0_image is placed into a preview SubIFD per header documentation.
        ifds[0].add(TAG_DNG_VERSION, RAWJXL_TT_BYTE, std::vector<uint8_t>{1, 7, 1, 0}, 4);
        std::vector<uint8_t> bver = (is_fp16 || w.rif != 1 || w.cif != 1) ? std::vector<uint8_t>{1, 7, 1, 0} : std::vector<uint8_t>{1, 7, 0, 0};
        if (ljpeg && (!ifd0_img || ifd0_img->compression != COMP_JXL)) bver = {1, 4, 0, 0};
        ifds[0].add(TAG_DNG_BACKWARD_VERSION, RAWJXL_TT_BYTE, bver, 4);
        raw_ifd_index = 0;
    }

    // Build preview SubIFD blocks and record exact (ifd_index, blob) pairs.
    auto add_preview_subifd = [&](const rawjxl_image_blob& b) -> bool {
        rawjxl_image_blob copy = b;
        ifds.push_back(PlannedIfd{});
        int idx = static_cast<int>(ifds.size()) - 1;
        if (!prepare_preview_ifd_entries(&ifds[idx], copy, false)) return false;
        preview_subifds.push_back(idx);
        preview_sub_blobs.push_back(copy);
        sub_ifd_indices.push_back(idx);
        return true;
    };
    if (w.raw_in_ifd0) {
        if (ifd0_img != nullptr && !add_preview_subifd(*ifd0_img)) return RAWJXL_ERR_INVALID_ARG;
        if (extra_prev != nullptr && !add_preview_subifd(*extra_prev)) return RAWJXL_ERR_INVALID_ARG;
    } else {
        if (extra_prev != nullptr && !add_preview_subifd(*extra_prev)) return RAWJXL_ERR_INVALID_ARG;
    }

    // Build RAW IFD entries into raw_ifd_index.
    {
        PlannedIfd tmp;
        tmp.add_u32(TAG_SUBFILE_TYPE, 0);
        tmp.add_u32(TAG_IMAGE_WIDTH, w.width);
        tmp.add_u32(TAG_IMAGE_LENGTH, w.height);
        tmp.add_u16(TAG_BITS_PER_SAMPLE, w.bps_tag);
        tmp.add_u16(TAG_COMPRESSION, ljpeg ? 7 : COMP_JXL);
        tmp.add_u16(TAG_PHOTOMETRIC, w.photometric);
        tmp.add_u16(TAG_SAMPLES_PER_PIXEL, 1);
        tmp.add_u16(TAG_PLANAR_CONFIG, 1);
        tmp.add_u32(TAG_TILE_WIDTH, w.tile_width);
        tmp.add_u32(TAG_TILE_LENGTH, w.tile_length);

        uint32_t tiles_x = (w.width + w.tile_width - 1) / w.tile_width;
        uint32_t tiles_y = (w.height + w.tile_length - 1) / w.tile_length;
        uint64_t tile_count64 = uint64_t(tiles_x) * tiles_y;
        if (tile_count64 == 0 || tile_count64 > 1000000ull) {
            set_err("tile count out of range");
            return RAWJXL_ERR_INVALID_ARG;
        }
        uint32_t tile_count = static_cast<uint32_t>(tile_count64);
        tmp.add(TAG_TILE_OFFSETS, RAWJXL_TT_LONG, std::vector<uint8_t>(size_t(tile_count) * 4, 0), tile_count);
        tmp.add(TAG_TILE_BYTE_COUNTS, RAWJXL_TT_LONG, std::vector<uint8_t>(size_t(tile_count) * 4, 0), tile_count);

        if (w.rif != 1) tmp.add_u16(TAG_ROW_INTERLEAVE, static_cast<uint16_t>(w.rif));
        if (w.cif != 1) tmp.add_u16(TAG_COL_INTERLEAVE, static_cast<uint16_t>(w.cif));

        // JXLDistance=0.0 (FLOAT 11) explicitly marks lossless JXL to Adobe (default is -1.0f when absent).
        if (!ljpeg) tmp.add(TAG_JXL_DISTANCE, RAWJXL_TT_FLOAT, bytes_u32(0), 1);
        if (!ljpeg && w.include_jxl_meta_tags) {
            uint32_t eff = (w.effort <= 0) ? 1 : (w.effort == 1 ? 3 : (w.effort == 2 ? 5 : (w.effort == 3 ? 7 : 9)));
            tmp.add_u32(TAG_JXL_EFFORT, eff);
        }

        tmp.merge_tags(raw_extra);  // sanitized (writer-owned tags excluded), sorted & deduped

        if (is_fp16) {
            // DNG 1.7.1 floating-point JXL CFA requires BitsPerSample=16, SampleFormat=3 (IEEE float),
            // and WhiteLevel=1 for [0.0, 1.0] normalized samples (overriding source WhiteLevel=65535).
            tmp.add_u16(TAG_BITS_PER_SAMPLE, 16);
            tmp.add_u16(TAG_SAMPLE_FORMAT, 3);
            tmp.add_u32(TAG_WHITE_LEVEL, 1);
            tmp.sort_and_dedup();
        }

        // Move entries into target slot (preserving indices).
        if (w.raw_in_ifd0) {
            // ifds[0] already has DNGVersion & BackwardVersion & optional other tags: merge carefully.
            for (auto& e : tmp.entries) ifds[0].entries.push_back(std::move(e));
            ifds[0].sort_and_dedup();
        } else {
            ifds[raw_ifd_index].entries = std::move(tmp.entries);
            ifds[raw_ifd_index].sort_and_dedup();
        }
    }

    // Apply preview_extra to preview IFDs (IFD0 image too if present).
    if (!preview_extra.items.empty()) {
        if (!w.raw_in_ifd0 && ifd0_img != nullptr) ifds[0].merge_tags(preview_extra);
        for (int idx : preview_subifds) ifds[idx].merge_tags(preview_extra);
    }

    // Exif IFD
    int exif_ifd_index = -1;
    if (w.include_exif_subifd && !exif_extra.items.empty()) {
        ifds.push_back(PlannedIfd{});
        exif_ifd_index = static_cast<int>(ifds.size()) - 1;
        ifds[exif_ifd_index].merge_tags(exif_extra);
    }

    // IFD0 SubIFDs entry + ExifIFD pointer
    if (!sub_ifd_indices.empty()) {
        std::vector<uint8_t> zeros(size_t(sub_ifd_indices.size()) * 4, 0);
        ifds[0].add(TAG_SUB_IFDS, RAWJXL_TT_LONG, zeros, static_cast<uint32_t>(sub_ifd_indices.size()));
    }
    if (exif_ifd_index >= 0) {
        ifds[0].add_u32(TAG_EXIF_IFD, 0);  // patched after layout
    }

    // IFD0 extra tags and private data & digest
    ifds[0].merge_tags(ifd0_extra);
    if (ljpeg) {
        // The restored Bayer no longer has the compressed image's cache identity.
        ifds[0].erase(TAG_RAW_DATA_UNIQUE_ID);
        ifds[raw_ifd_index].erase(317);  // Predictor
    }

    if (is_fp16) {
        // Ensure FP16 RAW tags are never overwritten by ifd0_extra when raw_in_ifd0 == true.
        ifds[raw_ifd_index].add_u16(TAG_BITS_PER_SAMPLE, 16);
        ifds[raw_ifd_index].add_u16(TAG_SAMPLE_FORMAT, 3);
        ifds[raw_ifd_index].add_u32(TAG_WHITE_LEVEL, 1);
        ifds[raw_ifd_index].sort_and_dedup();
        // Refresh RawDataUniqueID so Adobe Camera Raw never reuses a uint16 preview/raw cache entry.
        // Fast cryptographic derivation (<0.1ms vs ~350ms for single-threaded 100MB MD5): hashes dimensions,
        // FP16 domain tag, existing RawDataUniqueID, recovery payload digest (which commits to full FP16 SHA-256),
        // and 16 strided image rows.
        uint8_t uid[16];
        Md5Ctx uctx;
        rawjxl_detail::md5_init(&uctx);
        const char kFp16Domain[8] = {'R','A','W','F','P','1','6','!'};
        rawjxl_detail::md5_update(&uctx, reinterpret_cast<const uint8_t*>(kFp16Domain), sizeof(kFp16Domain));
        uint32_t dims[2] = {w.width, w.height};
        rawjxl_detail::md5_update(&uctx, reinterpret_cast<const uint8_t*>(dims), sizeof(dims));
        if (const PlannedEntry* prev_uid = ifds[0].find(TAG_RAW_DATA_UNIQUE_ID)) {
            if (!prev_uid->val.empty()) rawjxl_detail::md5_update(&uctx, prev_uid->val.data(), prev_uid->val.size());
        }
        if (opt->private_data && opt->private_data_size >= 32) {
            rawjxl_detail::md5_update(&uctx, opt->private_data + (opt->private_data_size - 32), 32);
        }
        const uint32_t row_step = std::max(1u, w.height / 16u);
        for (uint32_t y = 0; y < w.height; y += row_step) {
            rawjxl_detail::md5_update(&uctx, reinterpret_cast<const uint8_t*>(src_pixels + size_t(y) * src_stride),
                                      size_t(w.width) * sizeof(uint16_t));
        }
        rawjxl_detail::md5_final(&uctx, uid);
        ifds[0].add(TAG_RAW_DATA_UNIQUE_ID, RAWJXL_TT_BYTE, std::vector<uint8_t>(uid, uid + 16), 16);
    }

    if (opt->private_data && opt->private_data_size > 0) {
        std::vector<uint8_t> pv;
        const uint8_t* pd = opt->private_data;
        size_t pn = opt->private_data_size;
        if (opt->private_owner && opt->private_owner[0] != '\0') {
            size_t on = std::strlen(opt->private_owner);
            // Avoid double owner prefix: if private_data already starts with "<owner>\0", write verbatim.
            bool already_prefixed = (pn > on && std::memcmp(pd, opt->private_owner, on) == 0 && pd[on] == 0);
            if (!already_prefixed) {
                pv.insert(pv.end(), reinterpret_cast<const uint8_t*>(opt->private_owner),
                          reinterpret_cast<const uint8_t*>(opt->private_owner) + on);
                pv.push_back(0);
            }
        }
        pv.insert(pv.end(), pd, pd + pn);
        if (pv.size() > 280u * 1024u * 1024u) {
            set_err("private_data too large");
            return RAWJXL_ERR_TOO_LARGE;
        }
        ifds[0].add(TAG_DNG_PRIVATE_DATA, RAWJXL_TT_BYTE, pv, static_cast<uint32_t>(pv.size()));
    }

    if (w.digest_policy == RAWJXL_DIGEST_JXL_TILE_MD5) {
        ifds[0].add(TAG_NEW_RAW_IMAGE_DIGEST, RAWJXL_TT_BYTE, std::vector<uint8_t>(16, 0), 16);
    } else {
        ifds[0].erase(TAG_NEW_RAW_IMAGE_DIGEST);
    }

    // Layout all IFD blocks (including external values) before pixel data.
    std::vector<PlannedIfd*> layout_ptrs;
    layout_ptrs.reserve(ifds.size());
    for (auto& b : ifds) layout_ptrs.push_back(&b);
    uint64_t pixel_cursor = layout_ifd_blocks(layout_ptrs);
    if (pixel_cursor >= (1ull << 32) - (1ull << 26)) {
        set_err("metadata offsets exceed classic TIFF 4GB limit");
        return RAWJXL_ERR_TOO_LARGE;
    }

    // Patch SubIFDs and ExifIFD pointers now that IFD offsets are known.
    if (!sub_ifd_indices.empty()) {
        PlannedEntry* se = ifds[0].find(TAG_SUB_IFDS);
        std::vector<uint32_t> offs;
        for (int idx : sub_ifd_indices) offs.push_back(static_cast<uint32_t>(ifds[idx].ifd_offset));
        se->val = bytes_u32_list(offs);
    }
    if (exif_ifd_index >= 0) {
        PlannedEntry* ee = ifds[0].find(TAG_EXIF_IFD);
        ee->val = bytes_u32( static_cast<uint32_t>(ifds[exif_ifd_index].ifd_offset) );
    }

    ScopedThreadLimit thread_guard(w.num_threads);

    // Write preview blobs to pixel_cursor, patch their StripOffsets/ByteCounts or TileOffsets/ByteCounts.
    auto write_preview_for_ifd = [&](int idx, const rawjxl_image_blob& b) -> bool {
        uint64_t aligned = align4(pixel_cursor);
        if (!write_zeros(sink, pixel_cursor, aligned)) return false;
        if (pixel_cursor > 0xFFFFFFFFull || b.size > 0xFFFFFFFFull - pixel_cursor) return false;
        uint32_t data_off = static_cast<uint32_t>(pixel_cursor);
        uint32_t byte_cnt = static_cast<uint32_t>(b.size);
        if (!write_sink_bytes(sink, pixel_cursor, b.data, b.size)) return false;
        pixel_cursor = aligned + byte_cnt;  // update cursor monotonically

        PlannedIfd& pif = ifds[idx];
        bool is_tiles = (pif.find(TAG_TILE_OFFSETS) != nullptr);
        if (is_tiles) {
            if (pif.find(TAG_TILE_OFFSETS)) pif.find(TAG_TILE_OFFSETS)->val = bytes_u32(data_off);
            if (pif.find(TAG_TILE_BYTE_COUNTS)) pif.find(TAG_TILE_BYTE_COUNTS)->val = bytes_u32(byte_cnt);
        } else {
            if (pif.find(TAG_STRIP_OFFSETS)) pif.find(TAG_STRIP_OFFSETS)->val = bytes_u32(data_off);
            if (pif.find(TAG_STRIP_BYTE_COUNTS)) pif.find(TAG_STRIP_BYTE_COUNTS)->val = bytes_u32(byte_cnt);
        }
        (void)b;
        return true;
    };

    if (!w.raw_in_ifd0 && ifd0_img != nullptr) {
        if (!write_preview_for_ifd(0, ifd0_blob_copy)) {
            set_err("failed to write IFD0 preview via sink");
            return RAWJXL_ERR_IO;
        }
    }
    for (size_t i = 0; i < preview_subifds.size(); ++i) {
        if (!write_preview_for_ifd(preview_subifds[i], preview_sub_blobs[i])) {
            set_err("failed to write preview SubIFD via sink");
            return RAWJXL_ERR_IO;
        }
    }

    // RAW tile encoding loop (bounded-window parallel encode, sequential deterministic write).
    // Each window encodes at most W independent tiles concurrently (inner parallel_for calls inside
    // tile workers run inline thanks to tls_in_parallel_flag(), avoiding oversubscription), then
    // writes tiles and folds MD5 digests strictly in original tile index order. Output bytes are
    // therefore identical to a serial loop for any thread count, and peak extra memory stays bounded.
    uint32_t tiles_x = (w.width + w.tile_width - 1) / w.tile_width;
    uint32_t tiles_y = (w.height + w.tile_length - 1) / w.tile_length;
    uint32_t tile_count = tiles_x * tiles_y;
    std::vector<uint32_t> tile_offsets(tile_count, 0);
    std::vector<uint32_t> tile_counts(tile_count, 0);

    InterleaveMapper mapper;
    mapper.build(w.width, w.height, w.rif, w.cif);

    Md5Ctx outer_md5;
    rawjxl_detail::md5_init(&outer_md5);

    uint64_t tile_cursor = align4(pixel_cursor);
    if (!write_zeros(sink, pixel_cursor, tile_cursor)) {
        set_err("sink write failed while aligning tile data");
        return RAWJXL_ERR_IO;
    }

    rawjxl_detail::ScopedParallelScope tile_scope;
    const uint32_t window_cap = std::max(8u, std::min(16u, 2u * static_cast<uint32_t>(rawjxl_detail::effective_thread_count())));

    for (uint32_t base = 0; base < tile_count; base += window_cap) {
        const uint32_t nw = std::min(window_cap, tile_count - base);
        std::vector<std::vector<uint8_t>> tile_jxl(nw);
        std::vector<int> tile_err(nw, 0);

        rawjxl_detail::parallel_for(static_cast<int>(nw), [&](int k) {
            const uint32_t idx = base + static_cast<uint32_t>(k);
            const uint32_t ty = idx / tiles_x;
            const uint32_t tx = idx % tiles_x;
            const uint32_t sy0 = ty * w.tile_length;
            const uint32_t sx0 = tx * w.tile_width;

            std::vector<uint16_t> tbuf;
            mapper.build_tile(src_pixels, w.width, w.height, src_stride,
                              sy0, sx0, w.tile_width, w.tile_length, w.edge_mode, &tbuf);

            if (ljpeg) {
                try {
                    rawjxl_ljpeg::encode(tbuf.data(), w.tile_width, w.tile_length, tile_jxl[k]);
                } catch (...) {
                    tile_err[k] = RAWJXL_ERR_NOMEM;
                }
                return;
            }

            uint8_t* jxl_bytes = nullptr;
            size_t jxl_size = 0;
            int erc = is_fp16
                ? jxl_max_encode_fp16_gray_ex(
                      tbuf.data(), static_cast<int>(w.tile_width), static_cast<int>(w.tile_length),
                      w.max_leaves, w.group_shift, /*use_metal=*/0, w.effort,
                      /*cfa_interleave=*/0, &jxl_bytes, &jxl_size)
                : jxl_max_encode_u16_gray_ex(
                      tbuf.data(), static_cast<int>(w.tile_width), static_cast<int>(w.tile_length),
                      w.max_leaves, w.group_shift, /*use_metal=*/0, w.effort,
                      /*cfa_interleave=*/0, &jxl_bytes, &jxl_size);
            if (erc != 0 || !jxl_bytes || jxl_size == 0) {
                if (jxl_bytes) jxl_max_free(jxl_bytes);
                tile_err[k] = (erc != 0) ? erc : -1;
                return;
            }
            try {
                tile_jxl[k].assign(jxl_bytes, jxl_bytes + jxl_size);
            } catch (...) {
                jxl_max_free(jxl_bytes);
                tile_err[k] = -2;
                return;
            }
            jxl_max_free(jxl_bytes);
        });

        for (uint32_t k = 0; k < nw; ++k) {
            const uint32_t idx = base + k;
            if (tile_err[k] != 0 || tile_jxl[k].empty()) {
                set_err((ljpeg ? "LJPEG encode failed for tile " : "JPEG XL encode failed for tile ") + std::to_string(idx));
                return RAWJXL_ERR_ENCODE;
            }
            const uint8_t* jxl_bytes = tile_jxl[k].data();
            const size_t jxl_size = tile_jxl[k].size();

            uint64_t next_aligned = align4(tile_cursor);
            if (!write_zeros(sink, tile_cursor, next_aligned) ||
                next_aligned > 0xFFFFFFFFull || jxl_size > 0xFFFFFFFFull - next_aligned) {
                set_err("output exceeds classic TIFF 4GB offset limit");
                return RAWJXL_ERR_TOO_LARGE;
            }
            tile_offsets[idx] = static_cast<uint32_t>(next_aligned);
            tile_counts[idx] = static_cast<uint32_t>(jxl_size);

            if (!write_sink_bytes(sink, next_aligned, jxl_bytes, jxl_size)) {
                set_err("sink write failed for tile data");
                return RAWJXL_ERR_IO;
            }
            if (w.digest_policy == RAWJXL_DIGEST_JXL_TILE_MD5) {
                uint8_t tile_md5[16];
                rawjxl_detail::md5_one(jxl_bytes, jxl_size, tile_md5);
                rawjxl_detail::md5_update(&outer_md5, tile_md5, 16);
            }
            tile_cursor = next_aligned + jxl_size;
        }
    }

    // Patch RAW TileOffsets / TileByteCounts in RAW IFD plan
    PlannedIfd& raw_ifd_block = ifds[raw_ifd_index];
    raw_ifd_block.find(TAG_TILE_OFFSETS)->val = bytes_u32_list(tile_offsets);
    raw_ifd_block.find(TAG_TILE_BYTE_COUNTS)->val = bytes_u32_list(tile_counts);

    if (w.digest_policy == RAWJXL_DIGEST_JXL_TILE_MD5) {
        uint8_t digest[16];
        rawjxl_detail::md5_final(&outer_md5, digest);
        PlannedEntry* de = ifds[0].find(TAG_NEW_RAW_IMAGE_DIGEST);
        if (de) de->val.assign(digest, digest + 16);
    }

    // Serialize and write all IFD blocks (metadata header/entries/external values).
    for (size_t i = 0; i < ifds.size(); ++i) {
        std::vector<uint8_t> blk = serialize_ifd_block(ifds[i]);
        if (blk.empty() || !write_sink_bytes(sink, ifds[i].ifd_offset, blk.data(), blk.size())) {
            set_err("sink write failed for IFD block");
            return RAWJXL_ERR_IO;
        }
    }

    // Write classic little-endian TIFF header: 'I' 'I' 42 0 first_ifd=8.
    uint8_t hdr[8] = {'I', 'I', 42, 0, 8, 0, 0, 0};
    if (!write_sink_bytes(sink, 0, hdr, 8)) {
        set_err("sink write failed for TIFF header");
        return RAWJXL_ERR_IO;
    }

    clear_err();
    return RAWJXL_OK;
}

}  // namespace

// =============================================================================
// Public C API implementation
// =============================================================================

namespace rawjxl_detail {
void set_core_error(const std::string& msg) { set_err(msg); }
}  // namespace rawjxl_detail

extern "C" {

const char* rawjxl_version_string(void) {
    return "0.2.0-rawjxl-android-core (jxl_max v7-fast + DNG 1.7.1 + OPPO restore)";
}

const char* rawjxl_last_error(void) {
    return g_last_error.c_str();
}

void rawjxl_set_num_threads(int num_threads) {
    rawjxl_detail::set_thread_limit(num_threads);
}

int32_t rawjxl_get_num_threads(void) {
    return rawjxl_detail::effective_thread_count();
}

void rawjxl_free(void* ptr) {
    std::free(ptr);
}

int32_t rawjxl_encode_u16_pad(const uint16_t* src, size_t src_stride_pixels,
                              uint32_t src_w, uint32_t src_h,
                              uint32_t out_w, uint32_t out_h,
                              const rawjxl_encode_options* opt,
                              uint8_t** out_data, size_t* out_size) {
    clear_err();
    if (out_data) *out_data = nullptr;
    if (out_size) *out_size = 0;
    if (!src || !out_data || !out_size || src_w == 0 || src_h == 0 || out_w < src_w || out_h < src_h ||
        out_w == 0 || out_h == 0 || src_stride_pixels < src_w || out_w > 65535 || out_h > 65535 ||
        uint64_t(out_w) * out_h > (1ull << 28)) {
        set_err("invalid arguments to rawjxl_encode_u16_pad");
        return RAWJXL_ERR_INVALID_ARG;
    }
    int effort = 2, max_leaves = 0, group_shift = 1, edge_mode = RAWJXL_EDGE_REPEAT;
    if (opt) {
        if (opt->effort >= 0 && opt->effort <= 4) effort = opt->effort;
        if (opt->max_leaves >= 0) max_leaves = opt->max_leaves;
        if (opt->group_shift >= 0 && opt->group_shift <= 3) group_shift = opt->group_shift;
        edge_mode = (opt->edge_mode == RAWJXL_EDGE_ZERO) ? RAWJXL_EDGE_ZERO : RAWJXL_EDGE_REPEAT;
    }

    std::vector<uint16_t> padded;
    const uint16_t* px = src;
    if (out_w != src_w || out_h != src_h || src_stride_pixels != out_w) {
        try {
            padded.assign(size_t(out_w) * out_h, 0);
        } catch (...) {
            set_err("allocation failed for padded image");
            return RAWJXL_ERR_NOMEM;
        }
        for (uint32_t y = 0; y < out_h; ++y) {
            uint16_t* drow = padded.data() + size_t(y) * out_w;
            if (y < src_h) {
                const uint16_t* srow = src + size_t(y) * src_stride_pixels;
                std::memcpy(drow, srow, size_t(src_w) * sizeof(uint16_t));
                if (out_w > src_w) {
                    if (edge_mode == RAWJXL_EDGE_ZERO) std::memset(drow + src_w, 0, size_t(out_w - src_w) * 2);
                    else for (uint32_t x = src_w; x < out_w; ++x) drow[x] = srow[src_w - 1];
                }
            } else if (edge_mode == RAWJXL_EDGE_REPEAT) {
                std::memcpy(drow, padded.data() + size_t(src_h - 1) * out_w, size_t(out_w) * 2);
            }
        }
        px = padded.data();
    }

    uint8_t* enc = nullptr;
    size_t enc_size = 0;
    int erc = jxl_max_encode_u16_gray_ex(px, static_cast<int>(out_w), static_cast<int>(out_h),
                                         max_leaves, group_shift, /*use_metal=*/0, effort,
                                         /*cfa_interleave=*/0, &enc, &enc_size);
    if (erc != 0 || !enc || enc_size == 0) {
        if (enc) jxl_max_free(enc);
        set_err("jxl_max_encode_u16_gray_ex failed");
        return RAWJXL_ERR_ENCODE;
    }
    *out_data = enc;  // freed by caller via rawjxl_free() (free/malloc compatible) or jxl_max_free
    *out_size = enc_size;
    clear_err();
    return RAWJXL_OK;
}

int32_t rawjxl_dng_write_u16(const rawjxl_dng_write_options* opt,
                             const uint16_t* pixels, size_t stride_pixels,
                             rawjxl_sink sink) {
    return dng_write_impl(opt, pixels, stride_pixels, sink);
}

int32_t rawjxl_dng_write_fd(const rawjxl_dng_write_options* opt,
                            const uint16_t* pixels, size_t stride_pixels, int out_fd) {
    if (out_fd < 0) {
        set_err("invalid out_fd");
        return RAWJXL_ERR_INVALID_ARG;
    }
    FdSinkCtx ctx{out_fd, 0};
    rawjxl_sink sink{&ctx, fd_sink_track_cb};
    int32_t rc = rawjxl_dng_write_u16(opt, pixels, stride_pixels, sink);
    if (rc != RAWJXL_OK) return rc;
    if (::ftruncate(out_fd, static_cast<off_t>(ctx.max_end)) != 0) {
        set_err("ftruncate failed on out_fd");
        return RAWJXL_ERR_IO;
    }
    clear_err();
    return RAWJXL_OK;
}

int32_t rawjxl_dng_write_ljpeg_fd(const rawjxl_dng_write_options* opt,
                                  const uint16_t* pixels, size_t stride_pixels, int out_fd) {
    if (out_fd < 0) return RAWJXL_ERR_INVALID_ARG;
    FdSinkCtx ctx{out_fd, 0};
    rawjxl_sink sink{&ctx, fd_sink_track_cb};
    int32_t rc = dng_write_impl(opt, pixels, stride_pixels, sink, false, true);
    if (rc != RAWJXL_OK) return rc;
    if (::ftruncate(out_fd, static_cast<off_t>(ctx.max_end)) != 0) {
        set_err("ftruncate failed on LJPEG output");
        return RAWJXL_ERR_IO;
    }
    return RAWJXL_OK;
}

int32_t rawjxl_dng_write_fp16_fd(const rawjxl_dng_write_options* opt,
                                 const uint16_t* fp16_bits, size_t stride_pixels, int out_fd) {
    if (out_fd < 0) {
        set_err("invalid out_fd");
        return RAWJXL_ERR_INVALID_ARG;
    }
    FdSinkCtx ctx{out_fd, 0};
    rawjxl_sink sink{&ctx, fd_sink_track_cb};
    int32_t rc = dng_write_impl(opt, fp16_bits, stride_pixels, sink, /*is_fp16=*/true);
    if (rc != RAWJXL_OK) return rc;
    if (::ftruncate(out_fd, static_cast<off_t>(ctx.max_end)) != 0) {
        set_err("ftruncate failed on out_fd");
        return RAWJXL_ERR_IO;
    }
    clear_err();
    return RAWJXL_OK;
}

int32_t rawjxl_dng_write_buffer(const rawjxl_dng_write_options* opt,
                                const uint16_t* pixels, size_t stride_pixels,
                                uint8_t** out_data, size_t* out_size) {
    if (out_data) *out_data = nullptr;
    if (out_size) *out_size = 0;
    if (!out_data || !out_size) {
        set_err("out_data/out_size NULL");
        return RAWJXL_ERR_INVALID_ARG;
    }
    VectorSinkState st;
    rawjxl_sink sink{&st, vec_write_at_cb};
    int32_t rc = rawjxl_dng_write_u16(opt, pixels, stride_pixels, sink);
    if (rc != RAWJXL_OK) return rc;
    void* mem = std::malloc(st.buf.size() ? st.buf.size() : 1);
    if (!mem) {
        set_err("malloc failed for output buffer");
        return RAWJXL_ERR_NOMEM;
    }
    if (!st.buf.empty()) std::memcpy(mem, st.buf.data(), st.buf.size());
    *out_data = static_cast<uint8_t*>(mem);
    *out_size = st.buf.size();
    clear_err();
    return RAWJXL_OK;
}

int32_t rawjxl_dng_inspect_fd(int fd, rawjxl_dng_info* info) {
    clear_err();
    if (fd < 0 || !info) {
        set_err("invalid arguments to rawjxl_dng_inspect_fd");
        return RAWJXL_ERR_INVALID_ARG;
    }
    std::memset(info, 0, sizeof(*info));
    rawjxl_detail::FdPosReader reader(fd);
    TiffFile tf(reader);
    if (!tf.ok()) {
        set_err("not a valid TIFF/DNG file");
        return RAWJXL_ERR_FORMAT;
    }
    TiffIfd raw_ifd, ifd0;
    bool is_ifd0 = false, is_sub = false;
    if (!rawjxl_detail::find_raw_ifd(tf, &raw_ifd, &ifd0, &is_ifd0, &is_sub)) {
        set_err("RAW IFD not found");
        return RAWJXL_ERR_FORMAT;
    }
    info->width = static_cast<uint32_t>(tf.entry_u32_scalar(raw_ifd, 256, 0));
    info->height = static_cast<uint32_t>(tf.entry_u32_scalar(raw_ifd, 257, 0));
    info->compression = static_cast<uint32_t>(tf.entry_u32_scalar(raw_ifd, 259, 1));
    info->photometric = static_cast<uint32_t>(tf.entry_u32_scalar(raw_ifd, 262, 0));
    if (const TiffEntry* b = raw_ifd.find(258)) info->bits_per_sample = static_cast<uint32_t>(tf.entry_u16_at(*b, 0, 16));
    else info->bits_per_sample = 16;
    info->tile_width = static_cast<uint32_t>(tf.entry_u32_scalar(raw_ifd, 322, 0));
    info->tile_length = static_cast<uint32_t>(tf.entry_u32_scalar(raw_ifd, 323, 0));
    info->row_interleave = static_cast<uint32_t>(tf.entry_u32_scalar(raw_ifd, 50975, 1));
    info->col_interleave = static_cast<uint32_t>(tf.entry_u32_scalar(raw_ifd, 52547, 1));
    info->raw_is_ifd0 = is_ifd0 ? 1 : 0;
    info->has_private_data = ifd0.find(50740) ? 1 : 0;
    info->has_new_raw_digest = ifd0.find(51111) ? 1 : 0;
    info->has_linearization_table = raw_ifd.find(50712) ? 1 : 0;
    info->sample_format = static_cast<uint32_t>(tf.entry_u32_scalar(raw_ifd, 339, 1));
    clear_err();
    return RAWJXL_OK;
}

int32_t rawjxl_dng_read_raw_u16_fd(int fd, uint16_t** out_pixels, uint32_t* out_w, uint32_t* out_h) {
    clear_err();
    if (out_pixels) *out_pixels = nullptr;
    if (fd < 0 || !out_pixels || !out_w || !out_h) {
        set_err("invalid arguments to rawjxl_dng_read_raw_u16_fd");
        return RAWJXL_ERR_INVALID_ARG;
    }
    rawjxl_detail::FdPosReader reader(fd);
    TiffFile tf(reader);
    if (!tf.ok()) {
        set_err("not a valid TIFF/DNG file");
        return RAWJXL_ERR_FORMAT;
    }
    TiffIfd raw_ifd, ifd0;
    bool is_ifd0 = false, is_sub = false;
    if (!rawjxl_detail::find_raw_ifd(tf, &raw_ifd, &ifd0, &is_ifd0, &is_sub)) {
        set_err("RAW IFD not found");
        return RAWJXL_ERR_FORMAT;
    }
    uint32_t w = static_cast<uint32_t>(tf.entry_u32_scalar(raw_ifd, 256, 0));
    uint32_t h = static_cast<uint32_t>(tf.entry_u32_scalar(raw_ifd, 257, 0));
    uint32_t comp = static_cast<uint32_t>(tf.entry_u32_scalar(raw_ifd, 259, 1));
    if (comp != 1 && comp != 7) {
        set_err("unsupported RAW compression for built-in decoder (supported: 1 uncompressed, 7 LJPEG-92); got " + std::to_string(comp));
        return RAWJXL_ERR_UNSUPPORTED;
    }
    std::vector<uint16_t> logical;
    if (!rawjxl_detail::decode_raw_ifd_u16(tf, raw_ifd, w, h, &logical)) {
        set_err("failed to decode RAW IFD pixels");
        return RAWJXL_ERR_FORMAT;
    }
    uint16_t* mem = static_cast<uint16_t*>(std::malloc(logical.size() * sizeof(uint16_t)));
    if (!mem) {
        set_err("malloc failed");
        return RAWJXL_ERR_NOMEM;
    }
    std::memcpy(mem, logical.data(), logical.size() * sizeof(uint16_t));
    *out_pixels = mem;
    *out_w = w;
    *out_h = h;
    clear_err();
    return RAWJXL_OK;
}

int32_t rawjxl_dng_read_raw_any_fd(int fd, uint16_t** out_pixels, uint32_t* out_w, uint32_t* out_h,
                                   uint32_t* out_sample_format) {
    clear_err();
    if (out_pixels) *out_pixels = nullptr;
    if (out_sample_format) *out_sample_format = 1;
    if (fd < 0 || !out_pixels || !out_w || !out_h) {
        set_err("invalid arguments to rawjxl_dng_read_raw_any_fd");
        return RAWJXL_ERR_INVALID_ARG;
    }
    rawjxl_detail::FdPosReader reader(fd);
    TiffFile tf(reader);
    if (!tf.ok()) {
        set_err("not a valid TIFF/DNG file");
        return RAWJXL_ERR_FORMAT;
    }
    TiffIfd raw_ifd, ifd0;
    bool is_ifd0 = false, is_sub = false;
    if (!rawjxl_detail::find_raw_ifd(tf, &raw_ifd, &ifd0, &is_ifd0, &is_sub)) {
        set_err("RAW IFD not found");
        return RAWJXL_ERR_FORMAT;
    }
    uint32_t w = static_cast<uint32_t>(tf.entry_u32_scalar(raw_ifd, 256, 0));
    uint32_t h = static_cast<uint32_t>(tf.entry_u32_scalar(raw_ifd, 257, 0));
    uint32_t comp = static_cast<uint32_t>(tf.entry_u32_scalar(raw_ifd, 259, 1));
    uint32_t sf = static_cast<uint32_t>(tf.entry_u32_scalar(raw_ifd, 339, 1));
    if (w == 0 || h == 0 || uint64_t(w) * h > (1ull << 26)) {
        set_err("RAW dimensions out of range");
        return RAWJXL_ERR_FORMAT;
    }

    if (comp == 1 || comp == 7) {
        if (sf != 1) {
            set_err("unsupported SampleFormat for non-JXL RAW: " + std::to_string(sf));
            return RAWJXL_ERR_UNSUPPORTED;
        }
        std::vector<uint16_t> logical;
        if (!rawjxl_detail::decode_raw_ifd_u16(tf, raw_ifd, w, h, &logical)) {
            set_err("failed to decode RAW IFD pixels");
            return RAWJXL_ERR_FORMAT;
        }
        uint16_t* mem = static_cast<uint16_t*>(std::malloc(logical.size() * sizeof(uint16_t)));
        if (!mem) { set_err("malloc failed"); return RAWJXL_ERR_NOMEM; }
        std::memcpy(mem, logical.data(), logical.size() * sizeof(uint16_t));
        *out_pixels = mem;
        *out_w = w;
        *out_h = h;
        if (out_sample_format) *out_sample_format = 1;
        clear_err();
        return RAWJXL_OK;
    }

    if (comp != COMP_JXL) {
        set_err("unsupported RAW compression: " + std::to_string(comp));
        return RAWJXL_ERR_UNSUPPORTED;
    }
    const bool is_fp16 = (sf == 3);
    if (sf != 1 && sf != 3) {
        set_err("unsupported JXL RAW SampleFormat: " + std::to_string(sf));
        return RAWJXL_ERR_UNSUPPORTED;
    }

    uint32_t rif = static_cast<uint32_t>(tf.entry_u32_scalar(raw_ifd, 50975, 1));
    uint32_t cif = static_cast<uint32_t>(tf.entry_u32_scalar(raw_ifd, 52547, 1));
    if (rif == 0) rif = 1;
    if (cif == 0) cif = 1;

    std::vector<uint16_t> stored(size_t(w) * h, 0);
    const TiffEntry* to_e = raw_ifd.find(324);
    const TiffEntry* tb_e = raw_ifd.find(325);
    if (to_e && tb_e) {
        uint32_t tw = static_cast<uint32_t>(tf.entry_u32_scalar(raw_ifd, 322, 0));
        uint32_t tl = static_cast<uint32_t>(tf.entry_u32_scalar(raw_ifd, 323, 0));
        if (tw == 0 || tl == 0) { set_err("invalid JXL tile dimensions"); return RAWJXL_ERR_FORMAT; }
        std::vector<uint64_t> offs, cnts;
        if (!tf.entry_values_u64(*to_e, &offs) || !tf.entry_values_u64(*tb_e, &cnts) || offs.size() != cnts.size()) {
            set_err("failed to read JXL TileOffsets/TileByteCounts");
            return RAWJXL_ERR_FORMAT;
        }
        uint32_t tx_n = (w + tw - 1) / tw;
        uint32_t ty_n = (h + tl - 1) / tl;
        if (offs.size() < size_t(tx_n) * ty_n) {
            set_err("JXL tile count mismatch");
            return RAWJXL_ERR_FORMAT;
        }
        std::vector<std::vector<uint8_t>> raw_tiles(size_t(tx_n) * ty_n);
        for (size_t ti = 0; ti < raw_tiles.size(); ++ti) {
            if (cnts[ti] == 0 || cnts[ti] > (256ull << 20)) { set_err("invalid JXL tile byte count"); return RAWJXL_ERR_FORMAT; }
            raw_tiles[ti].resize(static_cast<size_t>(cnts[ti]));
            if (!reader.read_at(offs[ti], raw_tiles[ti].data(), raw_tiles[ti].size())) {
                set_err("failed to read JXL tile bytes");
                return RAWJXL_ERR_IO;
            }
        }
        std::vector<int> dec_ok(raw_tiles.size(), 1);
        rawjxl_detail::ScopedParallelScope dec_scope;
        rawjxl_detail::parallel_for(static_cast<int>(raw_tiles.size()), [&](int idx) {
            std::vector<uint16_t> tpx;
            std::string derr;
            if (!rawjxl_detail::decode_jxl_gray_16(raw_tiles[idx].data(), raw_tiles[idx].size(),
                                                   is_fp16, tw, tl, &tpx, &derr)) {
                dec_ok[idx] = 0;
                return;
            }
            uint32_t ty = static_cast<uint32_t>(idx) / tx_n;
            uint32_t tx = static_cast<uint32_t>(idx) % tx_n;
            uint32_t y0 = ty * tl, x0 = tx * tw;
            uint32_t copy_h = std::min(tl, h - y0);
            uint32_t copy_w = std::min(tw, w - x0);
            for (uint32_t r = 0; r < copy_h; ++r) {
                std::memcpy(stored.data() + size_t(y0 + r) * w + x0,
                            tpx.data() + size_t(r) * tw,
                            size_t(copy_w) * sizeof(uint16_t));
            }
        });
        for (int ok : dec_ok) {
            if (!ok) { set_err("JXL tile decode failed"); return RAWJXL_ERR_FORMAT; }
        }
    } else {
        // Single-strip JXL
        const TiffEntry* so_e = raw_ifd.find(273);
        const TiffEntry* sb_e = raw_ifd.find(279);
        if (!so_e || !sb_e) { set_err("missing JXL tile/strip offsets"); return RAWJXL_ERR_FORMAT; }
        std::vector<uint64_t> offs, cnts;
        if (!tf.entry_values_u64(*so_e, &offs) || !tf.entry_values_u64(*sb_e, &cnts) || offs.empty() || cnts.empty()) {
            set_err("invalid JXL strip offsets");
            return RAWJXL_ERR_FORMAT;
        }
        std::vector<uint8_t> buf(static_cast<size_t>(cnts[0]));
        if (!reader.read_at(offs[0], buf.data(), buf.size())) { set_err("failed to read JXL strip"); return RAWJXL_ERR_IO; }
        std::string derr;
        if (!rawjxl_detail::decode_jxl_gray_16(buf.data(), buf.size(), is_fp16, w, h, &stored, &derr)) {
            set_err("JXL strip decode failed: " + derr);
            return RAWJXL_ERR_FORMAT;
        }
    }

    // Undo RIF/CIF interleaving back to logical Bayer order if needed.
    std::vector<uint16_t> logical(size_t(w) * h);
    if (rif == 1 && cif == 1) {
        logical.swap(stored);
    } else {
        InterleaveMapper mapper;
        mapper.build(w, h, rif, cif);
        for (uint32_t sy = 0; sy < h; ++sy) {
            uint32_t ly = mapper.sy_to_ly[sy];
            const uint16_t* srow = stored.data() + size_t(sy) * w;
            uint16_t* lrow = logical.data() + size_t(ly) * w;
            for (uint32_t sx = 0; sx < w; ++sx) {
                lrow[mapper.sx_to_lx[sx]] = srow[sx];
            }
        }
    }

    uint16_t* mem = static_cast<uint16_t*>(std::malloc(logical.size() * sizeof(uint16_t)));
    if (!mem) { set_err("malloc failed"); return RAWJXL_ERR_NOMEM; }
    std::memcpy(mem, logical.data(), logical.size() * sizeof(uint16_t));
    *out_pixels = mem;
    *out_w = w;
    *out_h = h;
    if (out_sample_format) *out_sample_format = sf;
    clear_err();
    return RAWJXL_OK;
}

int32_t rawjxl_dng_read_private_fd(int fd, uint8_t** out_data, size_t* out_size) {
    clear_err();
    if (out_data) *out_data = nullptr;
    if (out_size) *out_size = 0;
    if (fd < 0 || !out_data || !out_size) {
        set_err("invalid arguments to rawjxl_dng_read_private_fd");
        return RAWJXL_ERR_INVALID_ARG;
    }
    rawjxl_detail::FdPosReader reader(fd);
    TiffFile tf(reader);
    if (!tf.ok() || tf.first_ifd() == 0) {
        set_err("invalid TIFF/DNG file");
        return RAWJXL_ERR_FORMAT;
    }
    TiffIfd ifd0;
    if (!tf.read_ifd(tf.first_ifd(), &ifd0)) {
        set_err("failed to read IFD0");
        return RAWJXL_ERR_FORMAT;
    }
    const TiffEntry* e = ifd0.find(50740);
    if (!e || e->byte_size == 0) {
        set_err("DNGPrivateData (50740) tag not found in IFD0");
        return RAWJXL_ERR_FORMAT;
    }
    std::vector<uint8_t> bytes;
    if (!tf.entry_bytes(*e, &bytes)) {
        set_err("failed to read DNGPrivateData bytes");
        return RAWJXL_ERR_IO;
    }
    void* mem = std::malloc(bytes.size());
    if (!mem) {
        set_err("malloc failed");
        return RAWJXL_ERR_NOMEM;
    }
    std::memcpy(mem, bytes.data(), bytes.size());
    *out_data = static_cast<uint8_t*>(mem);
    *out_size = bytes.size();
    clear_err();
    return RAWJXL_OK;
}

namespace {

// Helper to read a preview IFD's pixel bytes into an owned blob descriptor.
bool extract_preview_from_ifd(const TiffFile& tf, const TiffIfd& ifd, uint32_t source_kind,
                              rawjxl_owned_blob* out) {
    uint64_t w = tf.entry_u32_scalar(ifd, 256, 0);
    uint64_t h = tf.entry_u32_scalar(ifd, 257, 0);
    uint64_t comp = tf.entry_u32_scalar(ifd, 259, 1);
    uint64_t spp = tf.entry_u32_scalar(ifd, 277, 1);
    uint64_t photo = tf.entry_u32_scalar(ifd, 262, 1);
    uint64_t bps = 8;
    if (const TiffEntry* b = ifd.find(258)) bps = tf.entry_u16_at(*b, 0, 8);
    if (w == 0 || h == 0 || w > 65535 || h > 65535) return false;
    if (spp == 0 || spp > 4) spp = 3;

    const TiffEntry* off_e = ifd.find(273);
    const TiffEntry* cnt_e = ifd.find(279);
    uint64_t tw = 0, th = 0;
    if (!off_e || !cnt_e) {
        off_e = ifd.find(324);
        cnt_e = ifd.find(325);
        if (!off_e || !cnt_e) return false;
        tw = tf.entry_u32_scalar(ifd, 322, static_cast<uint32_t>(w));
        th = tf.entry_u32_scalar(ifd, 323, static_cast<uint32_t>(h));
        // For tiled JXL or tiled uncompressed previews we only support single tile here (typical embedded previews).
        if (off_e->count != 1 || cnt_e->count != 1) return false;
    }

    std::vector<uint64_t> offsets, counts;
    if (!tf.entry_values_u64(*off_e, &offsets) || !tf.entry_values_u64(*cnt_e, &counts)) return false;
    if (offsets.empty() || offsets.size() != counts.size()) return false;

    uint16_t out_comp = (comp == 6 || comp == 7) ? 7 : static_cast<uint16_t>(comp);
    if (out_comp != 1 && out_comp != 7 && out_comp != 52546) return false;
    if (out_comp == 7 && offsets.size() != 1) return false;  // multi-strip JPEG not a single JPEG stream

    std::vector<uint8_t> bytes;
    if (out_comp == 1 && offsets.size() > 1) {
        // Concatenate uncompressed strips.
        uint64_t total = 0;
        for (uint64_t c : counts) total += c;
        if (total > (256ull << 20)) return false;
        bytes.reserve(static_cast<size_t>(total));
        for (size_t i = 0; i < offsets.size(); ++i) {
            std::vector<uint8_t> chunk;
            if (!tf.read_bytes(offsets[i], static_cast<size_t>(counts[i]), &chunk)) return false;
            bytes.insert(bytes.end(), chunk.begin(), chunk.end());
        }
    } else {
        uint64_t n = counts[0];
        if (n > (256ull << 20)) return false;
        if (!tf.read_bytes(offsets[0], static_cast<size_t>(n), &bytes)) return false;
    }
    if (bytes.empty()) return false;

    void* mem = std::malloc(bytes.size());
    if (!mem) return false;
    std::memcpy(mem, bytes.data(), bytes.size());

    std::memset(out, 0, sizeof(*out));
    out->view.width = static_cast<uint32_t>(w);
    out->view.height = static_cast<uint32_t>(h);
    out->view.bits_per_sample = static_cast<uint16_t>(bps);
    out->view.compression = out_comp;
    out->view.samples_per_pixel = static_cast<uint16_t>(spp);
    out->view.photometric = static_cast<uint16_t>(photo);
    uint64_t nst = tf.entry_u32_scalar(ifd, 254, 1);
    out->view.new_subfile_type = static_cast<uint32_t>(nst);
    out->view.data = static_cast<const uint8_t*>(mem);
    out->view.size = bytes.size();
    out->source_kind = source_kind;
    out->is_jpeg = (bytes.size() >= 2 && bytes[0] == 0xFF && bytes[1] == 0xD8) ? 1 : 0;
    (void)tw; (void)th;
    return true;
}

bool looks_raw_ifd(const TiffFile& tf, const TiffIfd& ifd) {
    uint64_t photo = tf.entry_u32_scalar(ifd, 262, 0);
    uint64_t nst = tf.entry_u32_scalar(ifd, 254, 1);
    return (photo == 32803) || (nst == 0 && ifd.find(256) && ifd.find(259) && tf.entry_u32_scalar(ifd, 262, 0) != 2 && tf.entry_u32_scalar(ifd, 262, 0) != 6);
}

void collect_previews_internal(const TiffFile& tf, std::vector<rawjxl_owned_blob>& out) {
    out.clear();
    TiffIfd ifd0;
    if (!tf.read_ifd(tf.first_ifd(), &ifd0)) return;

    TiffIfd raw_ifd;
    bool raw_is_ifd0 = false, is_sub = false;
    bool have_raw = rawjxl_detail::find_raw_ifd(tf, &raw_ifd, &ifd0, &raw_is_ifd0, &is_sub);
    uint64_t raw_off = have_raw ? raw_ifd.offset : 0;

    // IFD0
    if (ifd0.offset != raw_off && ifd0.find(256)) {
        rawjxl_owned_blob b{};
        if (extract_preview_from_ifd(tf, ifd0, 0, &b)) {
            if (b.view.new_subfile_type == 0) b.view.new_subfile_type = 1;
            out.push_back(b);
        }
    }

    // SubIFDs (tag 330)
    if (const TiffEntry* sub = ifd0.find(330)) {
        std::vector<uint64_t> offs;
        if (tf.entry_values_u64(*sub, &offs)) {
            for (uint64_t o : offs) {
                TiffIfd sifd;
                if (!tf.read_ifd(o, &sifd)) continue;
                if (sifd.offset == raw_off || looks_raw_ifd(tf, sifd)) continue;
                rawjxl_owned_blob b{};
                if (extract_preview_from_ifd(tf, sifd, 1, &b)) out.push_back(b);
            }
        }
    }

    // Next IFD chain
    uint64_t nx = ifd0.next_ifd;
    int guard = 0;
    while (nx != 0 && guard++ < 16) {
        TiffIfd cand;
        if (!tf.read_ifd(nx, &cand)) break;
        if (cand.offset != raw_off && !looks_raw_ifd(tf, cand)) {
            rawjxl_owned_blob b{};
            if (extract_preview_from_ifd(tf, cand, 2, &b)) out.push_back(b);
        }
        nx = cand.next_ifd;
    }
}

bool write_file_bytes(const std::string& path, const uint8_t* data, size_t size) {
    int fd = ::open(path.c_str(), O_WRONLY | O_CREAT | O_TRUNC, 0644);
    if (fd < 0) return false;
    bool ok = pwrite_exact(fd, 0, data, size);
    if (ok) ok = (::ftruncate(fd, static_cast<off_t>(size)) == 0);
    ::close(fd);
    return ok;
}

}  // namespace

int32_t rawjxl_dng_extract_previews_fd(int fd, rawjxl_owned_blob** out_blobs, uint32_t* out_count) {
    clear_err();
    if (out_blobs) *out_blobs = nullptr;
    if (out_count) *out_count = 0;
    if (fd < 0 || !out_blobs || !out_count) {
        set_err("invalid arguments to rawjxl_dng_extract_previews_fd");
        return RAWJXL_ERR_INVALID_ARG;
    }
    rawjxl_detail::FdPosReader reader(fd);
    TiffFile tf(reader);
    if (!tf.ok()) {
        set_err("not a valid TIFF/DNG file");
        return RAWJXL_ERR_FORMAT;
    }
    std::vector<rawjxl_owned_blob> items;
    collect_previews_internal(tf, items);
    if (items.empty()) {
        *out_blobs = nullptr;
        *out_count = 0;
        clear_err();
        return RAWJXL_OK;
    }
    rawjxl_owned_blob* arr = static_cast<rawjxl_owned_blob*>(std::calloc(items.size(), sizeof(rawjxl_owned_blob)));
    if (!arr) {
        set_err("allocation failed for preview descriptors");
        return RAWJXL_ERR_NOMEM;
    }
    for (size_t i = 0; i < items.size(); ++i) {
        arr[i] = items[i];
        items[i].view.data = nullptr;  // ownership stays with arr copy
    }
    // Free originals' pointers? No: arr[i] now holds the malloc'd pointers; clear items[i] pointers only.
    *out_blobs = arr;
    *out_count = static_cast<uint32_t>(items.size());
    clear_err();
    return RAWJXL_OK;
}

void rawjxl_free_preview_blobs(rawjxl_owned_blob* blobs, uint32_t count) {
    if (!blobs) return;
    for (uint32_t i = 0; i < count; ++i) {
        std::free(const_cast<uint8_t*>(blobs[i].view.data));
        blobs[i].view.data = nullptr;
    }
    std::free(blobs);
}

int32_t rawjxl_dng_collect_tags_fd(int fd,
                                    rawjxl_tag** out_ifd0_tags, uint32_t* out_ifd0_count,
                                    rawjxl_tag** out_raw_tags, uint32_t* out_raw_count,
                                    rawjxl_tag** out_exif_tags, uint32_t* out_exif_count) {
    clear_err();
    if (out_ifd0_tags) *out_ifd0_tags = nullptr;
    if (out_ifd0_count) *out_ifd0_count = 0;
    if (out_raw_tags) *out_raw_tags = nullptr;
    if (out_raw_count) *out_raw_count = 0;
    if (out_exif_tags) *out_exif_tags = nullptr;
    if (out_exif_count) *out_exif_count = 0;
    if (fd < 0 || !out_ifd0_tags || !out_ifd0_count || !out_raw_tags || !out_raw_count || !out_exif_tags || !out_exif_count) {
        set_err("invalid arguments to rawjxl_dng_collect_tags_fd");
        return RAWJXL_ERR_INVALID_ARG;
    }
    rawjxl_detail::FdPosReader reader(fd);
    TiffFile tf(reader);
    if (!tf.ok()) {
        set_err("not a valid TIFF/DNG file");
        return RAWJXL_ERR_FORMAT;
    }
    TiffIfd raw_ifd, ifd0;
    bool is_ifd0 = false, is_sub = false;
    if (!rawjxl_detail::find_raw_ifd(tf, &raw_ifd, &ifd0, &is_ifd0, &is_sub)) {
        set_err("RAW IFD not found");
        return RAWJXL_ERR_FORMAT;
    }

    TagMap m_ifd0 = collect_ifd_tags_map(tf, ifd0, true);
    TagMap m_raw = (raw_ifd.offset == ifd0.offset) ? TagMap{} : collect_ifd_tags_map(tf, raw_ifd, false);

    TagMap m_exif;
    if (const TiffEntry* ex = ifd0.find(34665)) {
        std::vector<uint64_t> offs;
        if (tf.entry_values_u64(*ex, &offs) && !offs.empty()) {
            TiffIfd eifd;
            if (tf.read_ifd(offs[0], &eifd)) {
                m_exif = collect_ifd_tags_map(tf, eifd, false);
            }
        }
    }

    struct OwnedTagList {
        std::vector<rawjxl_tag> tags;
        std::vector<std::vector<uint8_t>> bufs;
    };
    auto build_owned = [](const TagMap& m, rawjxl_tag** out_arr, uint32_t* out_n) -> bool {
        if (m.items.empty()) {
            *out_arr = nullptr;
            *out_n = 0;
            return true;
        }
        // Allocate each tag data with malloc so rawjxl_free_tags can free directly without side structs.
        rawjxl_tag* arr = static_cast<rawjxl_tag*>(std::calloc(m.items.size(), sizeof(rawjxl_tag)));
        if (!arr) return false;
        size_t i = 0;
        for (const auto& kv : m.items) {
            uint32_t tsz = TiffFile::type_size(kv.second.first);
            size_t n = kv.second.second.size();
            void* mem = std::malloc(n ? n : 1);
            if (!mem) {
                for (size_t j = 0; j < i; ++j) std::free(const_cast<uint8_t*>(arr[j].data));
                std::free(arr);
                return false;
            }
            std::memcpy(mem, kv.second.second.data(), n);
            arr[i].tag = kv.first;
            arr[i].type = kv.second.first;
            arr[i].count = static_cast<uint32_t>(n / tsz);
            arr[i].data = static_cast<const uint8_t*>(mem);
            ++i;
        }
        *out_arr = arr;
        *out_n = static_cast<uint32_t>(m.items.size());
        return true;
    };

    if (!build_owned(m_ifd0, out_ifd0_tags, out_ifd0_count) ||
        !build_owned(m_raw, out_raw_tags, out_raw_count) ||
        !build_owned(m_exif, out_exif_tags, out_exif_count)) {
        rawjxl_free_tags(*out_ifd0_tags, *out_ifd0_count);
        rawjxl_free_tags(*out_raw_tags, *out_raw_count);
        rawjxl_free_tags(*out_exif_tags, *out_exif_count);
        *out_ifd0_tags = nullptr; *out_ifd0_count = 0;
        *out_raw_tags = nullptr; *out_raw_count = 0;
        *out_exif_tags = nullptr; *out_exif_count = 0;
        set_err("allocation failed while collecting tags");
        return RAWJXL_ERR_NOMEM;
    }
    clear_err();
    return RAWJXL_OK;
}

void rawjxl_free_tags(rawjxl_tag* tags, uint32_t count) {
    if (!tags) return;
    for (uint32_t i = 0; i < count; ++i) {
        std::free(const_cast<uint8_t*>(tags[i].data));
        tags[i].data = nullptr;
    }
    std::free(tags);
}

static int32_t repack_fd_internal(int in_fd, int out_fd, const rawjxl_repack_options* opt,
                                  const uint16_t* predecoded_logical) {
    clear_err();
    if (in_fd < 0 || out_fd < 0 || !opt) {
        set_err("invalid arguments to rawjxl_dng_repack_fd");
        return RAWJXL_ERR_INVALID_ARG;
    }
    rawjxl_detail::FdPosReader reader(in_fd);
    TiffFile tf(reader);
    if (!tf.ok()) {
        set_err("input is not a valid TIFF/DNG");
        return RAWJXL_ERR_FORMAT;
    }
    TiffIfd raw_ifd, ifd0;
    bool raw_is_ifd0 = false, is_sub = false;
    if (!rawjxl_detail::find_raw_ifd(tf, &raw_ifd, &ifd0, &raw_is_ifd0, &is_sub)) {
        set_err("RAW IFD not found in input DNG");
        return RAWJXL_ERR_FORMAT;
    }
    uint32_t W = static_cast<uint32_t>(tf.entry_u32_scalar(raw_ifd, 256, 0));
    uint32_t H = static_cast<uint32_t>(tf.entry_u32_scalar(raw_ifd, 257, 0));
    uint32_t comp = static_cast<uint32_t>(tf.entry_u32_scalar(raw_ifd, 259, 1));
    if (comp != 1 && comp != 7) {
        set_err("rawjxl_dng_repack_fd only decodes input Compression=1 (uncompressed) or 7 (LJPEG-92); got " + std::to_string(comp));
        return RAWJXL_ERR_UNSUPPORTED;
    }

    std::vector<uint16_t> logical;
    const uint16_t* logical_ptr = predecoded_logical;
    if (!logical_ptr) {
        if (!rawjxl_detail::decode_raw_ifd_u16(tf, raw_ifd, W, H, &logical)) {
            set_err("failed to decode input RAW pixels");
            return RAWJXL_ERR_FORMAT;
        }
        logical_ptr = logical.data();
    }

    // Collect base tags from input.
    TagMap base_ifd0 = collect_ifd_tags_map(tf, ifd0, true);
    TagMap base_raw = (raw_ifd.offset != ifd0.offset) ? collect_ifd_tags_map(tf, raw_ifd, false) : TagMap{};
    TagMap base_exif;
    if (const TiffEntry* ex = ifd0.find(34665)) {
        std::vector<uint64_t> offs;
        if (tf.entry_values_u64(*ex, &offs) && !offs.empty()) {
            TiffIfd eifd;
            if (tf.read_ifd(offs[0], &eifd)) base_exif = collect_ifd_tags_map(tf, eifd, false);
        }
    }

    // Defaults and caller overrides.
    bool keep_previews_in_dng = 1;
    bool keep_private_data = 1;
    int32_t external_preview_fd = -1;
    const char* external_preview_path = nullptr;
    if (opt->struct_size != 0 || opt->write.struct_size != 0) {
        keep_previews_in_dng = opt->keep_previews_in_dng;  // caller explicitly initialized struct_size: honor 0 or 1
    } else {
        keep_previews_in_dng = opt->keep_previews_in_dng ? 1 : 0;
        if (opt->keep_previews_in_dng == 0 && opt->external_preview_fd < 0 && !opt->external_preview_path) {
            // Zero-initialized struct convenience: treat keep_previews_in_dng as default 1 unless explicitly set via struct_size.
            keep_previews_in_dng = 1;
        }
    }
    keep_private_data = (opt->keep_private_data == 0 && (opt->struct_size != 0 || opt->write.struct_size != 0)) ? 0 : 1;
    external_preview_fd = opt->external_preview_fd;
    external_preview_path = opt->external_preview_path;
    // If struct_size != 0, external_preview_fd of 0 is a real fd; if zero-initialized struct with struct_size==0 and caller didn't set fd, treat 0 as -1 to avoid clobbering stdin!
    if (opt->struct_size == 0 && opt->write.struct_size == 0 && external_preview_fd == 0 && !opt->external_preview_path && opt->keep_previews_in_dng == 0) {
        external_preview_fd = -1;
    }

    // Build merged write options and tag arrays.
    std::vector<std::vector<uint8_t>> cbufs_ifd0, cbufs_raw, cbufs_exif;
    TagMap ifd0_m = base_ifd0;
    for (const auto& kv : sanitize_c_tags(opt->write.ifd0_extra_tags, opt->write.ifd0_extra_count).items) {
        ifd0_m.items[kv.first] = kv.second;
    }
    TagMap raw_m = base_raw;
    for (const auto& kv : sanitize_c_tags(opt->write.raw_extra_tags, opt->write.raw_extra_count).items) {
        raw_m.items[kv.first] = kv.second;
    }
    TagMap exif_m = base_exif;
    for (const auto& kv : sanitize_c_tags(opt->write.exif_ifd_tags, opt->write.exif_ifd_count).items) {
        exif_m.items[kv.first] = kv.second;
    }

    // Convert TagMaps to C arrays whose pointers remain valid (backing vectors stored outside loop, stable after reserve).
    auto tagmap_to_cptrs = [](const TagMap& m, std::vector<std::vector<uint8_t>>* bufs, std::vector<rawjxl_tag>* tags) {
        bufs->clear(); tags->clear();
        bufs->reserve(m.items.size()); tags->reserve(m.items.size());
        for (const auto& kv : m.items) bufs->push_back(kv.second.second);
        size_t i = 0;
        for (const auto& kv : m.items) {
            rawjxl_tag t;
            t.tag = kv.first;
            t.type = kv.second.first;
            t.count = static_cast<uint32_t>(bufs->at(i).size() / TiffFile::type_size(t.type));
            t.data = bufs->at(i).data();
            tags->push_back(t);
            ++i;
        }
    };
    std::vector<rawjxl_tag> c_ifd0, c_raw, c_exif;
    tagmap_to_cptrs(ifd0_m, &cbufs_ifd0, &c_ifd0);
    tagmap_to_cptrs(raw_m, &cbufs_raw, &c_raw);
    tagmap_to_cptrs(exif_m, &cbufs_exif, &c_exif);

    // Extract previews from input.
    std::vector<rawjxl_owned_blob> previews;
    collect_previews_internal(tf, previews);

    // IFD0 preview candidate: source_kind == 0.
    const rawjxl_image_blob* src_ifd0_prev = nullptr;
    std::vector<rawjxl_image_blob> sub_previews;
    for (const auto& b : previews) {
        if (b.source_kind == 0) {
            if (!src_ifd0_prev) src_ifd0_prev = &b.view;
        } else {
            sub_previews.push_back(b.view);
        }
    }

    // Find largest SubIFD preview by byte size (only JPEG or uncompressed single image).
    int largest_idx = -1;
    for (size_t i = 0; i < sub_previews.size(); ++i) {
        if (largest_idx < 0 || sub_previews[i].size > sub_previews[largest_idx].size) largest_idx = static_cast<int>(i);
    }

    // Handle external preview extraction targets BEFORE writing DNG (in_fd and out_fd independent).
    bool external_target_used = false;
    if (external_preview_path != nullptr && largest_idx >= 0) {
        // Write largest to external_preview_path; write additional ones to "<stem>_<i><ext>".
        std::string main_path(external_preview_path);
        std::string stem = main_path;
        std::string ext = ".jpg";
        size_t dot = main_path.find_last_of('.');
        size_t slash = main_path.find_last_of('/');
        if (dot != std::string::npos && (slash == std::string::npos || dot > slash)) {
            stem = main_path.substr(0, dot);
            ext = main_path.substr(dot);
        }
        if (!write_file_bytes(main_path, sub_previews[largest_idx].data, sub_previews[largest_idx].size)) {
            for (auto& b : previews) std::free(const_cast<uint8_t*>(b.view.data));
            set_err("failed to write external preview file: " + main_path);
            return RAWJXL_ERR_IO;
        }
        std::vector<int> others;
        for (size_t i = 0; i < sub_previews.size(); ++i) {
            if (static_cast<int>(i) != largest_idx) others.push_back(static_cast<int>(i));
        }
        for (size_t j = 0; j < others.size(); ++j) {
            int idx = others[j];
            std::string p = stem + "_" + std::to_string(j + 1) + ext;
            if (!write_file_bytes(p, sub_previews[idx].data, sub_previews[idx].size)) {
                for (auto& b : previews) std::free(const_cast<uint8_t*>(b.view.data));
                set_err("failed to write additional external preview file: " + p);
                return RAWJXL_ERR_IO;
            }
        }
        external_target_used = true;
        keep_previews_in_dng = 0;  // preview separation: omit extra preview SubIFDs from DNG
    } else if (external_preview_fd >= 0) {
        if (largest_idx >= 0) {
            const auto& pb = sub_previews[largest_idx];
            if (!pwrite_exact(external_preview_fd, 0, pb.data, pb.size) || ::ftruncate(external_preview_fd, static_cast<off_t>(pb.size)) != 0) {
                for (auto& b : previews) std::free(const_cast<uint8_t*>(b.view.data));
                set_err("failed to write largest preview to external_preview_fd");
                return RAWJXL_ERR_IO;
            }
            external_target_used = true;
        }
        keep_previews_in_dng = 0;
    }

    bool externalized_ifd0_preview = false;
    if (!external_target_used && keep_previews_in_dng == 0 && largest_idx < 0 &&
        (external_preview_path != nullptr || external_preview_fd >= 0) &&
        !raw_is_ifd0 && src_ifd0_prev != nullptr && opt->write.ifd0_image == nullptr) {
        // Only an IFD0 preview exists (no SubIFD preview) and caller requested external preview separation:
        // write the IFD0 preview externally and promote RAW to IFD0 so IFD0 is never pixel-less.
        const auto& pb = *src_ifd0_prev;
        bool ok_ext = false;
        if (external_preview_path != nullptr) {
            ok_ext = write_file_bytes(external_preview_path, pb.data, pb.size);
        } else if (external_preview_fd >= 0) {
            ok_ext = pwrite_exact(external_preview_fd, 0, pb.data, pb.size) &&
                     (::ftruncate(external_preview_fd, static_cast<off_t>(pb.size)) == 0);
        }
        if (!ok_ext) {
            for (auto& b : previews) std::free(const_cast<uint8_t*>(b.view.data));
            set_err("failed to write IFD0 preview to external target");
            return RAWJXL_ERR_IO;
        }
        externalized_ifd0_preview = true;
    }

    (void)external_target_used;

    // Select IFD0 preview and extra preview blobs to embed.
    rawjxl_image_blob chosen_ifd0{};
    bool have_chosen_ifd0 = false;
    if (opt->write.ifd0_image != nullptr) {
        chosen_ifd0 = *opt->write.ifd0_image;
        have_chosen_ifd0 = true;
    } else if (!externalized_ifd0_preview && !raw_is_ifd0 && src_ifd0_prev != nullptr) {
        chosen_ifd0 = *src_ifd0_prev;
        if (chosen_ifd0.new_subfile_type == 0) chosen_ifd0.new_subfile_type = 1;
        have_chosen_ifd0 = true;
    }

    rawjxl_image_blob chosen_extra{};
    bool have_chosen_extra = false;
    if (opt->write.extra_preview != nullptr) {
        chosen_extra = *opt->write.extra_preview;
        have_chosen_extra = true;
    } else if (keep_previews_in_dng) {
        if (!sub_previews.empty()) {
            if (largest_idx >= 0) {
                chosen_extra = sub_previews[largest_idx];
            } else {
                chosen_extra = sub_previews[0];
            }
            if (chosen_extra.new_subfile_type == 0) chosen_extra.new_subfile_type = 1;
            have_chosen_extra = true;
        }
    }

    // Private data: write.private_data takes precedence; otherwise keep input's DNGPrivateData if keep_private_data.
    std::vector<uint8_t> in_private;
    const uint8_t* priv_data = opt->write.private_data;
    size_t priv_size = opt->write.private_data_size;
    const char* priv_owner = opt->write.private_owner;
    if (priv_data == nullptr && keep_private_data) {
        if (const TiffEntry* pe = ifd0.find(50740)) {
            if (tf.entry_bytes(*pe, &in_private) && !in_private.empty()) {
                priv_data = in_private.data();
                priv_size = in_private.size();
                priv_owner = nullptr;  // raw tag bytes copied verbatim (avoid re-prefixing RawMaxCompact)
            }
        }
    }

    rawjxl_dng_write_options wopt = opt->write;
    wopt.struct_size = sizeof(rawjxl_dng_write_options);
    wopt.width = W;
    wopt.height = H;
    wopt.raw_in_ifd0 = (raw_is_ifd0 || externalized_ifd0_preview) ? 1 : 0;
    // On repack, row_interleave == 0 / col_interleave == 0 means "inherit from input RAW IFD".
    // Explicit 1 or 2 is honored as requested. Decoded logical pixels are re-interleaved losslessly to match.
    if (wopt.row_interleave == 0) {
        uint64_t in_rif = tf.entry_u32_scalar(raw_ifd, 50975, 1);
        wopt.row_interleave = static_cast<uint32_t>(in_rif ? in_rif : 1);
    }
    if (wopt.col_interleave == 0) {
        uint64_t in_cif = tf.entry_u32_scalar(raw_ifd, 52547, 1);
        wopt.col_interleave = static_cast<uint32_t>(in_cif ? in_cif : 1);
    }
    // For input RIF/CIF from 2x2-interleaved source, decode_raw_ifd_u16 already de-interleaved into logical pixels,
    // so writing logical pixels with same RIF/CIF re-interleaves them into the exact same S raster (lossless).
    uint16_t in_bps = 16;
    if (const TiffEntry* be = raw_ifd.find(258)) in_bps = static_cast<uint16_t>(tf.entry_u16_at(*be, 0, 16));
    wopt.bits_per_sample_tag = wopt.bits_per_sample_tag ? wopt.bits_per_sample_tag : in_bps;
    wopt.photometric = wopt.photometric ? wopt.photometric : PHOTO_CFA;
    wopt.ifd0_image = have_chosen_ifd0 ? &chosen_ifd0 : nullptr;
    wopt.extra_preview = have_chosen_extra ? &chosen_extra : nullptr;
    wopt.include_exif_subifd = !c_exif.empty() ? 1 : wopt.include_exif_subifd;
    wopt.ifd0_extra_tags = c_ifd0.empty() ? nullptr : c_ifd0.data();
    wopt.ifd0_extra_count = static_cast<uint32_t>(c_ifd0.size());
    wopt.raw_extra_tags = c_raw.empty() ? nullptr : c_raw.data();
    wopt.raw_extra_count = static_cast<uint32_t>(c_raw.size());
    wopt.exif_ifd_tags = c_exif.empty() ? nullptr : c_exif.data();
    wopt.exif_ifd_count = static_cast<uint32_t>(c_exif.size());
    wopt.private_data = priv_data;
    wopt.private_data_size = priv_size;
    wopt.private_owner = priv_owner;
    // transform_bayer if caller supplied one still applies on repack (e.g., denoiser step).

    int32_t rc = rawjxl_dng_write_fd(&wopt, logical_ptr, W, out_fd);

    for (auto& b : previews) std::free(const_cast<uint8_t*>(b.view.data));
    return rc;
}

int32_t rawjxl_dng_repack_fd(int in_fd, int out_fd, const rawjxl_repack_options* opt) {
    return repack_fd_internal(in_fd, out_fd, opt, nullptr);
}

}  // extern "C"

namespace {

std::string oppo_read_ascii_tag(const TiffFile& tf, const TiffIfd& ifd, uint16_t tag) {
    const TiffEntry* e = ifd.find(tag);
    if (!e) return std::string();
    std::vector<uint8_t> b;
    if (!tf.entry_bytes(*e, &b) || b.empty()) return std::string();
    size_t n = 0;
    while (n < b.size() && b[n] != 0) ++n;
    return std::string(reinterpret_cast<const char*>(b.data()), n);
}

bool oppo_read_black_level_zero(const TiffFile& tf, const TiffIfd& raw_ifd, const TiffIfd& ifd0) {
    if (ifd0.find(0xC618) || raw_ifd.find(0xC618) || ifd0.find(0xC61B) || raw_ifd.find(0xC61B) ||
        ifd0.find(0xC61C) || raw_ifd.find(0xC61C)) {
        return false;
    }
    const TiffEntry* e = raw_ifd.find(0xC61A);
    if (!e) e = ifd0.find(0xC61A);
    if (!e) return false;
    uint16_t typ = e->type;
    uint64_t count = e->count;
    if ((typ != 3 && typ != 4 && typ != 5) || (count != 1 && count != 4)) return false;
    std::vector<uint8_t> data;
    if (!tf.entry_bytes(*e, &data)) return false;
    size_t expect = static_cast<size_t>(typ == 3 ? 2 : (typ == 4 ? 4 : 8)) * static_cast<size_t>(count);
    if (data.size() < expect) return false;
    if (typ == 5) {
        for (uint64_t k = 0; k < count; ++k) {
            uint32_t num = tf.u32(data.data() + k * 8);
            uint32_t den = tf.u32(data.data() + k * 8 + 4);
            if (num != 0 || den == 0) return false;
        }
        return true;
    }
    for (size_t i = 0; i < expect; ++i) if (data[i] != 0) return false;
    return true;
}

double oppo_read_focal_mm(const TiffFile& tf, const TiffIfd& ifd0) {
    const TiffEntry* exif_ptr = ifd0.find(0x8769);
    if (!exif_ptr) return 0.0;
    std::vector<uint64_t> offs;
    if (!tf.entry_values_u64(*exif_ptr, &offs) || offs.empty()) return 0.0;
    TiffIfd exif_ifd;
    if (!tf.read_ifd(offs[0], &exif_ifd)) return 0.0;
    const TiffEntry* f = exif_ifd.find(0x920A);
    if (!f || f->type != 5 || f->count < 1) return 0.0;
    std::vector<uint8_t> b;
    if (!tf.entry_bytes(*f, &b) || b.size() < 8) return 0.0;
    uint32_t num = tf.u32(b.data()), den = tf.u32(b.data() + 4);
    return den ? static_cast<double>(num) / static_cast<double>(den) : 0.0;
}

int oppo_read_cfa_id_from_tiff(const TiffFile& tf, const TiffIfd& raw_ifd, const TiffIfd& ifd0) {
    const TiffEntry* e = raw_ifd.find(0x828E);
    if (!e) e = ifd0.find(0x828E);
    if (!e || e->count < 4) return -1;
    uint16_t p[4];
    for (int i = 0; i < 4; ++i) {
        uint64_t v = tf.entry_u16_at(*e, static_cast<size_t>(i), 0);
        if (v > 2) return -1;
        p[i] = static_cast<uint16_t>(v);
    }
    static const uint16_t pats[4][4] = {{0,1,1,2}, {1,0,2,1}, {1,2,0,1}, {2,1,1,0}};
    for (int k = 0; k < 4; ++k) {
        if (p[0] == pats[k][0] && p[1] == pats[k][1] && p[2] == pats[k][2] && p[3] == pats[k][3]) return k;
    }
    return -1;
}

bool oppo_contains_rmax_payload(const uint8_t* b, size_t n) {
    if (!b || !n) return false;
    size_t lim = n < 256 ? n : 256;
    for (size_t i = 0; i + 8 <= lim; ++i) {
        if (std::memcmp(b + i, "RMAXBAY1", 8) == 0 ||
            std::memcmp(b + i, "RMAXBAY2", 8) == 0 ||
            std::memcmp(b + i, "RMAXFP16", 8) == 0) return true;
    }
    return false;
}

struct PreCleanCopyCtx {
    const uint16_t* clean = nullptr;
};

int32_t preclean_copy_cb(void* user, const uint16_t* src, uint16_t* dst, uint32_t w, uint32_t h) {
    (void)src;
    const PreCleanCopyCtx* ctx = static_cast<const PreCleanCopyCtx*>(user);
    if (!ctx || !ctx->clean || !dst) return 1;
    std::memcpy(dst, ctx->clean, static_cast<size_t>(w) * h * sizeof(uint16_t));
    return 0;
}

void oppo_build_repack_opts(const rawjxl_oppo_dng_options& local_opt, uint32_t effort_fallback, rawjxl_repack_options* ropt) {
    std::memset(ropt, 0, sizeof(*ropt));
    ropt->struct_size = sizeof(*ropt);
    ropt->write.struct_size = sizeof(ropt->write);
    ropt->write.effort = (local_opt.jxl_effort >= 1 && local_opt.jxl_effort <= 4) ? local_opt.jxl_effort : static_cast<int32_t>(effort_fallback);
    ropt->write.group_shift = (local_opt.jxl_group_shift >= 1 && local_opt.jxl_group_shift <= 3) ? local_opt.jxl_group_shift : 1;
    // Use 2048x2048 tiles instead of 0 (auto 704px -> ~130 tiles causing serial per-tile MA-tree overhead).
    ropt->write.tile_width = 2048;
    ropt->write.tile_length = 2048;
    ropt->write.num_threads = local_opt.num_threads;
    ropt->write.row_interleave = (local_opt.row_interleave == -1) ? 0u : (local_opt.row_interleave == 1 ? 1u : 2u);
    ropt->write.col_interleave = (local_opt.col_interleave == -1) ? 0u : (local_opt.col_interleave == 1 ? 1u : 2u);
    ropt->keep_previews_in_dng = local_opt.keep_previews_in_dng;
    ropt->external_preview_fd = local_opt.external_preview_fd;
    ropt->external_preview_path = local_opt.external_preview_path;
}

}  // namespace

extern "C" {

int32_t rawjxl_oppo_dng_denoise_fd(int in_fd, int out_fd,
                                   const rawjxl_oppo_dng_options* opt,
                                   rawjxl_oppo_dng_info* info) {
    clear_err();
    if (info) std::memset(info, 0, sizeof(*info));
    if (in_fd < 0 || out_fd < 0) {
        set_err("rawjxl_oppo_dng_denoise_fd: invalid fd");
        return RAWJXL_ERR_INVALID_ARG;
    }
    const auto t_start = std::chrono::steady_clock::now();
    auto ms_since = [](const std::chrono::steady_clock::time_point& t0) {
        return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
    };

    rawjxl_dng_info dinfo{};
    int32_t irc = rawjxl_dng_inspect_fd(in_fd, &dinfo);
    if (irc != RAWJXL_OK) return irc;

    rawjxl_oppo_dng_options local_opt{};
    local_opt.cfa_id_override = -1;
    if (opt) local_opt = *opt;
    local_opt.external_preview_fd = (opt && opt->external_preview_fd >= 3) ? opt->external_preview_fd : -1;

    std::vector<uint8_t> existing_priv;
    uint8_t* malloc_priv = nullptr;
    size_t malloc_priv_sz = 0;
    if (rawjxl_dng_read_private_fd(in_fd, &malloc_priv, &malloc_priv_sz) == RAWJXL_OK && malloc_priv) {
        existing_priv.assign(malloc_priv, malloc_priv + malloc_priv_sz);
        std::free(malloc_priv);
        malloc_priv = nullptr;
    } else {
        rawjxl_detail::FdPosReader reader_check(in_fd);
        TiffFile tf_check(reader_check);
        TiffIfd raw_ifd_c, ifd0_c;
        bool is0_c = false, isub_c = false;
        if (tf_check.ok() && rawjxl_detail::find_raw_ifd(tf_check, &raw_ifd_c, &ifd0_c, &is0_c, &isub_c)) {
            if (const TiffEntry* pe = raw_ifd_c.find(50740)) tf_check.entry_bytes(*pe, &existing_priv);
        }
    }

    if (oppo_contains_rmax_payload(existing_priv.data(), existing_priv.size())) {
        if (dinfo.compression == 52546) {
            // Already a JXL DNG carrying RMAX payload: byte-exact passthrough copy without re-decoding
            // or re-denoising. Preserves all IFDs, previews, JXL codestreams and tag 50740 verbatim.
            struct stat st_in {};
            if (fstat(in_fd, &st_in) != 0 || st_in.st_size <= 0) {
                set_err("rawjxl_oppo_dng_denoise_fd: cannot stat input size for JXL passthrough");
                return RAWJXL_ERR_IO;
            }
            const off_t in_size = st_in.st_size;
            const size_t chunk_sz = 4u * 1024u * 1024u;
            std::vector<uint8_t> buf(chunk_sz);
            int32_t rc = RAWJXL_OK;
            for (off_t off = 0; off < in_size; ) {
                size_t want = static_cast<size_t>(std::min<off_t>(in_size - off, static_cast<off_t>(chunk_sz)));
                ssize_t r = ::pread(in_fd, buf.data(), want, off);
                if (r <= 0) { rc = RAWJXL_ERR_IO; break; }
                size_t done = 0;
                while (done < static_cast<size_t>(r)) {
                    ssize_t w = ::pwrite(out_fd, buf.data() + done, static_cast<size_t>(r) - done, off + static_cast<off_t>(done));
                    if (w <= 0) { rc = RAWJXL_ERR_IO; break; }
                    done += static_cast<size_t>(w);
                }
                if (rc != RAWJXL_OK) break;
                off += r;
            }
            if (rc == RAWJXL_OK && ::ftruncate(out_fd, in_size) != 0) rc = RAWJXL_ERR_IO;
            if (rc != RAWJXL_OK) {
                set_err("rawjxl_oppo_dng_denoise_fd: JXL passthrough write failed");
                return rc;
            }
            if (info) {
                info->raw_width = dinfo.width;
                info->raw_height = dinfo.height;
                info->input_compression = dinfo.compression;
                info->already_had_payload = 1;
                info->row_interleave = dinfo.row_interleave;
                info->col_interleave = dinfo.col_interleave;
                info->write_ms = ms_since(t_start);
                info->e2e_ms = ms_since(t_start);
                info->denoise.cfa_id = -1;
                info->denoise.mode = 0;
                info->denoise.payload_size = existing_priv.size();
            }
            return RAWJXL_OK;
        }
        rawjxl_repack_options ropt;
        oppo_build_repack_opts(local_opt, 2, &ropt);
        ropt.keep_private_data = 1;
        int32_t rc = rawjxl_dng_repack_fd(in_fd, out_fd, &ropt);
        if (info) {
            info->raw_width = dinfo.width;
            info->raw_height = dinfo.height;
            info->input_compression = dinfo.compression;
            info->already_had_payload = 1;
            info->row_interleave = (local_opt.row_interleave == -1) ? dinfo.row_interleave : ropt.write.row_interleave;
            info->col_interleave = (local_opt.col_interleave == -1) ? dinfo.col_interleave : ropt.write.col_interleave;
            info->write_ms = ms_since(t_start);
            info->e2e_ms = ms_since(t_start);
            info->denoise.cfa_id = -1;
            info->denoise.mode = 0;
        }
        return rc;
    }

    if (dinfo.compression != 1 && dinfo.compression != 7) {
        set_err("rawjxl_oppo_dng_denoise_fd: input Compression must be 1 or 7 (got " + std::to_string(dinfo.compression) + ")");
        return RAWJXL_ERR_UNSUPPORTED;
    }

    std::string make_s, model_s, ucm_s;
    double focal_mm = 0.0;
    uint32_t wl = 0;
    bool zero_bl = false;
    int cfa_id = -1;
    uint32_t in_rif = dinfo.row_interleave ? dinfo.row_interleave : 1;
    uint32_t in_cif = dinfo.col_interleave ? dinfo.col_interleave : 1;
    {
        rawjxl_detail::FdPosReader reader(in_fd);
        TiffFile tf(reader);
        if (!tf.ok()) {
            set_err("rawjxl_oppo_dng_denoise_fd: invalid TIFF header");
            return RAWJXL_ERR_FORMAT;
        }
        TiffIfd raw_ifd, ifd0;
        bool is_ifd0 = false, is_sub = false;
        if (!rawjxl_detail::find_raw_ifd(tf, &raw_ifd, &ifd0, &is_ifd0, &is_sub)) {
            set_err("rawjxl_oppo_dng_denoise_fd: RAW IFD not found");
            return RAWJXL_ERR_FORMAT;
        }
        make_s = oppo_read_ascii_tag(tf, ifd0, 0x010F);
        model_s = oppo_read_ascii_tag(tf, ifd0, 0x0110);
        ucm_s = oppo_read_ascii_tag(tf, ifd0, 0xC614);
        focal_mm = oppo_read_focal_mm(tf, ifd0);
        zero_bl = oppo_read_black_level_zero(tf, raw_ifd, ifd0);
        uint64_t wlv = tf.entry_u32_scalar(raw_ifd, 0xC61D, 0);
        if (wlv == 0) wlv = tf.entry_u32_scalar(ifd0, 0xC61D, 0);
        wl = static_cast<uint32_t>(wlv);
        cfa_id = oppo_read_cfa_id_from_tiff(tf, raw_ifd, ifd0);
    }

    const auto t_dec0 = std::chrono::steady_clock::now();
    uint16_t* orig_malloc = nullptr;
    uint32_t dw = 0, dh = 0;
    irc = rawjxl_dng_read_raw_u16_fd(in_fd, &orig_malloc, &dw, &dh);
    if (irc != RAWJXL_OK || !orig_malloc) {
        if (orig_malloc) std::free(orig_malloc);
        set_err("rawjxl_oppo_dng_denoise_fd: failed to decode RAW Bayer pixels");
        return irc != RAWJXL_OK ? irc : RAWJXL_ERR_FORMAT;
    }
    std::vector<uint16_t> orig_vec(orig_malloc, orig_malloc + static_cast<size_t>(dw) * dh);
    std::free(orig_malloc);
    orig_malloc = nullptr;
    double decode_ms = ms_since(t_dec0);

    int chosen_cfa = (local_opt.cfa_id_override >= 0 && local_opt.cfa_id_override <= 3) ? local_opt.cfa_id_override
                   : ((cfa_id >= 0) ? cfa_id : 0);
    rawjxl_oppo_denoise_options dopt{};
    dopt.struct_size = sizeof(dopt);
    dopt.make = make_s.c_str();
    dopt.model = model_s.c_str();
    dopt.unique_camera_model = ucm_s.c_str();
    dopt.focal_mm = focal_mm;
    dopt.white_level = wl;
    dopt.zero_black_level = zero_bl ? 1 : 0;
    dopt.cfa_id = chosen_cfa;
    dopt.cfa_pattern = nullptr;
    dopt.force_branch = 0;
    dopt.num_threads = local_opt.num_threads;

    std::vector<uint16_t> clean_vec(static_cast<size_t>(dw) * dh);
    uint8_t* payload = nullptr;
    size_t payload_size = 0;
    rawjxl_oppo_denoise_info dinfo_out{};
    int32_t drc = rawjxl_oppo_denoise_u16(orig_vec.data(), clean_vec.data(), dw, dh, &dopt,
                                          &payload, &payload_size, &dinfo_out);
    if (drc != RAWJXL_OK) {
        if (payload) rawjxl_free(payload);
        return drc;
    }

    rawjxl_repack_options ropt;
    oppo_build_repack_opts(local_opt, 2, &ropt);
    ropt.keep_private_data = 0;
    ropt.write.private_owner = nullptr;
    ropt.write.private_data = payload;
    ropt.write.private_data_size = payload_size;
    PreCleanCopyCtx copy_ctx;
    copy_ctx.clean = clean_vec.data();
    ropt.write.transform_bayer = preclean_copy_cb;
    ropt.write.transform_user = &copy_ctx;

    const auto t_w0 = std::chrono::steady_clock::now();
    int32_t wrc = repack_fd_internal(in_fd, out_fd, &ropt, orig_vec.data());
    double write_ms = ms_since(t_w0);
    rawjxl_free(payload);

    if (info) {
        info->denoise = dinfo_out;
        info->raw_width = dw;
        info->raw_height = dh;
        info->input_compression = dinfo.compression;
        info->already_had_payload = 0;
        info->row_interleave = (local_opt.row_interleave == -1) ? in_rif : ropt.write.row_interleave;
        info->col_interleave = (local_opt.col_interleave == -1) ? in_cif : ropt.write.col_interleave;
        info->decode_ms = decode_ms;
        info->write_ms = write_ms;
        info->e2e_ms = ms_since(t_start);
    }
    return wrc;
}

}  // extern "C"
