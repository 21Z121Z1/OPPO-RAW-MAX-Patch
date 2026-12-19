#!/usr/bin/env python3
"""
DNG 1.7 Lossless JPEG XL (Compression=52546) Packer & Verifier
Uses hand-written jxl_max_enc (ISO/IEC 18181-1 Modular) to repack 16-bit Bayer DNGs
into DNG 1.7.0.0 (Compression=52546, PhotometricInterpretation=32803 CFA) while
preserving all IFD0/EXIF/ColorMatrix/BlackLevel/WhiteLevel/Preview metadata.
"""
from pathlib import Path
import argparse, os, struct, subprocess, sys, tempfile, time
import numpy as np

TYPE_SIZES = {1: 1, 2: 1, 3: 2, 4: 4, 5: 8, 6: 1, 7: 1, 8: 2, 9: 4, 10: 8, 11: 4, 12: 8}

def parse_ifd(data, off, endian):
    n = struct.unpack_from(endian + 'H', data, off)[0]
    entries = []
    for i in range(n):
        tag, typ, cnt, raw_val = struct.unpack_from(endian + 'HHII', data, off + 2 + i * 12)
        entries.append([tag, typ, cnt, raw_val, off + 2 + i * 12])
    next_ifd = struct.unpack_from(endian + 'I', data, off + 2 + n * 12)[0]
    return entries, next_ifd

def decode_dng_pixels(dng_path, expected_w, expected_h):
    # Use zero-dependency native C++20/GCD LJPEG-92 decoder from rawmax_inverse_all.py
    for p in ['/tmp', os.path.expanduser('~/Downloads')]:
        if p not in sys.path:
            sys.path.insert(0, p)
    import rawmax_inverse_all as ria
    arr = ria._decode_dng_ljpeg92_native(Path(dng_path), expected_w, expected_h)
    if arr is None:
        raise RuntimeError("Native LJPEG-92 decode failed; ensure librawmax_lj92 is available")
    return np.ascontiguousarray(arr, dtype=np.uint16)

def write_pgm16(path, arr):
    h, w = arr.shape
    with open(path, 'wb') as f:
        f.write(f"P5\n{w} {h}\n65535\n".encode('ascii'))
        f.write(arr.astype('>u2').tobytes())

def read_pgm16(path):
    with open(path, 'rb') as f:
        b = f.read()
    # Parse P5 header
    idx = 0
    tokens = []
    while len(tokens) < 4:
        while b[idx:idx+1] in b' \t\r\n': idx += 1
        if b[idx:idx+1] == b'#':
            idx = b.index(b'\n', idx) + 1
            continue
        end = idx
        while b[end:end+1] not in b' \t\r\n': end += 1
        tokens.append(b[idx:end])
        idx = end
    idx += 1  # single whitespace byte after maxval
    w, h = int(tokens[1]), int(tokens[2])
    return np.frombuffer(b, dtype='>u2', offset=idx, count=w * h).reshape((h, w)).astype(np.uint16)

def repack_dng17_jxl(in_dng, out_dng, jxl_enc_bin, leaves=64, group_shift=2, verify=True):
    t0 = time.perf_counter()
    orig_bytes = open(in_dng, 'rb').read()
    endian = '<' if orig_bytes[:2] == b'II' else '>'
    ifd0_off = struct.unpack_from(endian + 'I', orig_bytes, 4)[0]
    e0, _ = parse_ifd(orig_bytes, ifd0_off, endian)
    e0_map = {e[0]: e for e in e0}

    # Locate the CFA RAW SubIFD
    sub_entry = e0_map[330]
    sub_cnt = sub_entry[2]
    sub_offs = [sub_entry[3]] if sub_cnt == 1 else list(struct.unpack_from(f'{endian}{sub_cnt}I', orig_bytes, sub_entry[3]))
    raw_sub_off = None
    for soff in sub_offs:
        se, _ = parse_ifd(orig_bytes, soff, endian)
        sem = {e[0]: e for e in se}
        if 262 in sem and (sem[262][3] & 0xFFFF) == 32803:
            raw_sub_off = soff
            raw_entries = se
            break
    if raw_sub_off is None:
        raise RuntimeError("No CFA SubIFD (PhotometricInterpretation=32803) found in DNG")

    # 1. Decode full 16-bit Bayer CFA pixels
    t_dec0 = time.perf_counter()
    rem0 = {e[0]: e for e in raw_entries}
    bayer = decode_dng_pixels(in_dng, rem0[256][3], rem0[257][3])
    h, w = bayer.shape
    t_dec = (time.perf_counter() - t_dec0) * 1e3

    # 2. Encode 1-channel 16-bit Bayer CFA with jxl_max_enc (Predictor #9 WW + adaptive HybridUint + MA tree)
    with tempfile.TemporaryDirectory() as td:
        pgm_path = os.path.join(td, 'raw.pgm')
        jxl_path = os.path.join(td, 'raw.jxl')
        write_pgm16(pgm_path, bayer)
        t_enc0 = time.perf_counter()
        cmd = [jxl_enc_bin, pgm_path, jxl_path, '--leaves', str(leaves), '--group-shift', str(group_shift)]
        res = subprocess.run(cmd, capture_output=True, text=True, check=True)
        t_enc = (time.perf_counter() - t_enc0) * 1e3
        jxl_payload = open(jxl_path, 'rb').read()

    # 3. Build compact DNG 1.7 file:
    # Keep all non-RAW-tile data from original DNG by copying everything EXCEPT the old tile payload range!
    rem = {e[0]: e for e in raw_entries}
    old_tile_cnt = rem[324][2]
    old_offsets = [rem[324][3]] if old_tile_cnt == 1 else list(struct.unpack_from(f'{endian}{old_tile_cnt}I', orig_bytes, rem[324][3]))
    old_counts = [rem[325][3]] if old_tile_cnt == 1 else list(struct.unpack_from(f'{endian}{old_tile_cnt}I', orig_bytes, rem[325][3]))
    tile_min = min(old_offsets)
    tile_max = max(o + c for o, c in zip(old_offsets, old_counts))

    # Build clean output: keep prefix [0:tile_min] and suffix [tile_max:] if metadata lives after tiles,
    # shifting only the SubIFD0 pointer if needed — even simpler: place new JXL payload right at tile_min,
    # relocate any trailing metadata cleanly if tile_max < len(orig_bytes)!
    # Wait: check what lies in [tile_max:] (usually SubIFD0 itself + its external tag arrays, ~2 KB!)
    trailing = orig_bytes[tile_max:]
    jxl_aligned_len = (len(jxl_payload) + 3) & ~3
    shift = (tile_min + jxl_aligned_len) - tile_max  # negative when JXL is smaller than LJPEG-92!

    out = bytearray(orig_bytes[:tile_min])
    jxl_off = len(out)
    out.extend(jxl_payload)
    while len(out) % 4 != 0:
        out.append(0)
    new_trailing_start = len(out)
    out.extend(trailing)

    # Helper to shift any TIFF offset that pointed into [tile_max, len(orig_bytes))
    def patch_ifd_offsets(ifd_pos):
        n = struct.unpack_from(endian + 'H', out, ifd_pos)[0]
        for i in range(n):
            ep = ifd_pos + 2 + i * 12
            tag, typ, cnt, val = struct.unpack_from(endian + 'HHII', out, ep)
            byte_len = TYPE_SIZES.get(typ, 1) * cnt
            if byte_len > 4 and val >= tile_max:
                struct.pack_into(endian + 'I', out, ep + 8, val + shift)
            if tag in (330, 34665, 34853):  # SubIFDs, ExifIFD, GPSIFD
                if cnt == 1:
                    if val >= tile_max:
                        struct.pack_into(endian + 'I', out, ep + 8, val + shift)
                    patch_ifd_offsets(val + shift if val >= tile_max else val)
                else:
                    arr_pos = val + shift if val >= tile_max else val
                    for k in range(cnt):
                        so = struct.unpack_from(endian + 'I', out, arr_pos + k * 4)[0]
                        if so >= tile_max:
                            so += shift
                            struct.pack_into(endian + 'I', out, arr_pos + k * 4, so)
                        patch_ifd_offsets(so)

    # Shift IFD0 pointer if needed, then patch all IFDs
    new_ifd0 = ifd0_off + shift if ifd0_off >= tile_max else ifd0_off
    struct.pack_into(endian + 'I', out, 4, new_ifd0)
    patch_ifd_offsets(new_ifd0)

    # Update DNGVersion (50706) and DNGBackwardVersion (50707) -> 1.7.0.0 in IFD0
    e0_new, _ = parse_ifd(out, new_ifd0, endian)
    for tag, typ, cnt, val, ep in e0_new:
        if tag in (50706, 50707):
            out[ep + 8 : ep + 12] = bytes([1, 7, 0, 0])

    # Update SubIFD0 (CFA RAW IFD): Compression=52546, TileWidth=W, TileLength=H, TileOffsets=[jxl_off], TileByteCounts=[len(jxl)]
    new_raw_sub = raw_sub_off + shift if raw_sub_off >= tile_max else raw_sub_off
    se_new, _ = parse_ifd(out, new_raw_sub, endian)
    for tag, typ, cnt, val, ep in se_new:
        if tag == 259:    # Compression = 52546 (JPEG XL DNG 1.7)
            struct.pack_into(endian + 'HHII', out, ep, 259, 3, 1, 52546)
        elif tag == 322:  # TileWidth = W
            struct.pack_into(endian + 'HHII', out, ep, 322, 4, 1, w)
        elif tag == 323:  # TileLength = H
            struct.pack_into(endian + 'HHII', out, ep, 323, 4, 1, h)
        elif tag == 324:  # TileOffsets = [jxl_off]
            struct.pack_into(endian + 'HHII', out, ep, 324, 4, 1, jxl_off)
        elif tag == 325:  # TileByteCounts = [len(jxl_payload)]
            struct.pack_into(endian + 'HHII', out, ep, 325, 4, 1, len(jxl_payload))

    with open(out_dng, 'wb') as f:
        f.write(out)

    t_tot = (time.perf_counter() - t0) * 1e3
    print(f"Input  DNG (LJPEG-92) : {len(orig_bytes):>10,d} B ({len(orig_bytes)/1048576:.2f} MiB)")
    print(f"Output DNG 1.7 (JXL)  : {len(out):>10,d} B ({len(out)/1048576:.2f} MiB) | Saved {(1 - len(out)/len(orig_bytes))*100:.2f}% ({(len(orig_bytes)-len(out))/1048576:.2f} MiB)")
    print(f"Embedded JXL Payload  : {len(jxl_payload):>10,d} B ({len(jxl_payload)*8/(w*h):.3f} bpp) | Decode={t_dec:.0f}ms, JXL={t_enc:.0f}ms, Total={t_tot:.0f}ms")

    if verify:
        # Read back out_dng from scratch, extract Compression=52546 payload, decode via djxl, check EVERY pixel!
        rb = open(out_dng, 'rb').read()
        rb_e = '<' if rb[:2] == b'II' else '>'
        rb_ifd0 = struct.unpack_from(rb_e + 'I', rb, 4)[0]
        rb_e0, _ = parse_ifd(rb, rb_ifd0, rb_e)
        rb_e0m = {e[0]: e for e in rb_e0}
        ver = list(rb[rb_e0m[50706][4]+8 : rb_e0m[50706][4]+12])
        s_ent = rb_e0m[330]
        s_offs = [s_ent[3]] if s_ent[2] == 1 else list(struct.unpack_from(f'{rb_e}{s_ent[2]}I', rb, s_ent[3]))
        for so in s_offs:
            se, _ = parse_ifd(rb, so, rb_e)
            sem = {e[0]: e for e in se}
            if (sem[262][3] & 0xFFFF) == 32803:
                comp = sem[259][3] & 0xFFFF
                tw, th = sem[322][3], sem[323][3]
                toff, tcnt = sem[324][3], sem[325][3]
                assert comp == 52546, f"Bad Compression {comp}"
                assert tw == w and th == h
                extracted = rb[toff : toff + tcnt]
                with tempfile.TemporaryDirectory() as td:
                    ejxl = os.path.join(td, 'ext.jxl')
                    epgm = os.path.join(td, 'ext.pgm')
                    open(ejxl, 'wb').write(extracted)
                    subprocess.run(['/opt/homebrew/bin/djxl', ejxl, epgm], check=True, capture_output=True)
                    dec_bayer = read_pgm16(epgm)
                diff = int(np.sum(bayer != dec_bayer))
                print(f"DNG 1.7 Verify        : DNGVersion={'.'.join(map(str,ver))} Compression={comp} Tile={tw}x{th} -> djxl diff={diff}/{w*h} ({'BIT-EXACT!' if diff==0 else 'MISMATCH!'})")
                if diff != 0:
                    sys.exit(1)

if __name__ == '__main__':
    ap = argparse.ArgumentParser()
    ap.add_argument('in_dng')
    ap.add_argument('out_dng')
    ap.add_argument('--enc', default='/tmp/jxl_max_enc')
    ap.add_argument('--leaves', type=int, default=64)
    ap.add_argument('--group-shift', type=int, default=2)
    ap.add_argument('--no-verify', action='store_true')
    args = ap.parse_args()
    repack_dng17_jxl(args.in_dng, args.out_dng, args.enc, args.leaves, args.group_shift, verify=not args.no_verify)
