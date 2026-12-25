// Internal positional reader and TIFF/IFD parsing + LJPEG-92 / uncompressed RAW decoding.
// SPDX-License-Identifier: Apache-2.0
#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

#include "rawjxl/rawjxl.h"

namespace rawjxl_detail {

class PosReader {
public:
    virtual ~PosReader() = default;
    // Reads exactly size bytes at byte offset; returns true on success.
    virtual bool read_at(uint64_t offset, void* dst, size_t size) const = 0;
};

class FdPosReader : public PosReader {
public:
    explicit FdPosReader(int fd) : fd_(fd) {}
    bool read_at(uint64_t offset, void* dst, size_t size) const override;
private:
    int fd_;
};

struct TiffEntry {
    uint16_t tag = 0;
    uint16_t type = 0;
    uint64_t count = 0;
    uint64_t value_or_offset = 0;  // raw 4/8-byte slot value (when inlined, holds the packed bytes as LE/BE integer)
    uint64_t value_offset = 0;     // absolute byte offset where the value bytes start (inline or external)
    uint32_t byte_size = 0;
};

struct TiffIfd {
    uint64_t offset = 0;
    uint64_t next_ifd = 0;
    std::vector<TiffEntry> entries;

    const TiffEntry* find(uint16_t tag) const {
        for (const auto& e : entries) if (e.tag == tag) return &e;
        return nullptr;
    }
};

class TiffFile {
public:
    explicit TiffFile(const PosReader& r);
    bool ok() const { return ok_; }
    bool is_big_tiff() const { return big_tiff_; }
    bool little_endian() const { return le_; }
    uint64_t first_ifd() const { return first_ifd_; }
    uint32_t file_size() const { return 0; }

    bool read_ifd(uint64_t offset, TiffIfd* out, uint64_t* next_ifd_out = nullptr) const;
    bool entry_values_u32(const TiffEntry& e, std::vector<uint32_t>* out) const;
    bool entry_values_u64(const TiffEntry& e, std::vector<uint64_t>* out) const;
    bool entry_bytes(const TiffEntry& e, std::vector<uint8_t>* out) const;
    bool read_bytes(uint64_t offset, size_t n, std::vector<uint8_t>* out) const;

    uint16_t u16(const uint8_t* p) const {
        return le_ ? uint16_t(p[0] | (p[1] << 8)) : uint16_t((p[0] << 8) | p[1]);
    }
    uint32_t u32(const uint8_t* p) const {
        return le_ ? uint32_t(p[0] | (uint32_t(p[1]) << 8) | (uint32_t(p[2]) << 16) | (uint32_t(p[3]) << 24))
                   : uint32_t((uint32_t(p[0]) << 24) | (uint32_t(p[1]) << 16) | (uint32_t(p[2]) << 8) | p[3]);
    }

    uint64_t entry_u32_scalar(const TiffIfd& ifd, uint16_t tag, uint64_t def) const;
    uint64_t entry_u16_at(const TiffEntry& e, size_t idx, uint64_t def) const;

private:
    const PosReader& r_;
    bool ok_ = false;
    bool big_tiff_ = false;
    bool le_ = true;
    uint64_t first_ifd_ = 0;
    static constexpr size_t kMaxIfdEntries = 65536;

public:
    static uint32_t type_size(uint16_t t) {
        switch (t) {
            case RAWJXL_TT_BYTE: case RAWJXL_TT_ASCII: case RAWJXL_TT_SBYTE: case RAWJXL_TT_UNDEFINED: return 1;
            case RAWJXL_TT_SHORT: case RAWJXL_TT_SSHORT: return 2;
            case RAWJXL_TT_LONG: case RAWJXL_TT_SLONG: case RAWJXL_TT_FLOAT: case RAWJXL_TT_IFD: return 4;
            case RAWJXL_TT_RATIONAL: case RAWJXL_TT_SRATIONAL: case RAWJXL_TT_DOUBLE: return 8;
            default: return 0;
        }
    }
};

// Decodes LJPEG-92 (JPEG SOF3 lossless) single-scan stream into row-major uint16 output.
// out_w_out / out_h_out receive the actual sample dimensions encoded in SOF3 (for Ns>1, width = Ns * SOF_width).
bool decode_ljpeg92(const uint8_t* data, size_t size, std::vector<uint16_t>* out,
                    uint32_t* out_w, uint32_t* out_h);

// Finds the RAW IFD (tile IFD with Compression or NewSubFileType==0 / CFA photometric) and its parent (IFD0).
bool find_raw_ifd(const TiffFile& tf, TiffIfd* raw_ifd, TiffIfd* ifd0_out, bool* raw_is_ifd0, bool* is_subifd);

// Decodes RAW IFD with Compression=1 (uncompressed) or Compression=7 (LJPEG-92) into logical (de-interleaved)
// uint16 raster of shape (height, width). Supports strips and tiles, RIF/CIF interleave, endianness conversion.
bool decode_raw_ifd_u16(const TiffFile& tf, const TiffIfd& raw_ifd, uint32_t width, uint32_t height,
                        std::vector<uint16_t>* out_logical);

}  // namespace rawjxl_detail
