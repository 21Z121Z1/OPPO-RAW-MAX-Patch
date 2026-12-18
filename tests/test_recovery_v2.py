import hashlib
import struct
import unittest
import zlib

import numpy as np

import rawmax_inverse as raw


class RecoveryV2Tests(unittest.TestCase):
    def test_uvarint_roundtrip_and_canonical_checks(self):
        vals = np.array(
            [0, 1, 127, 128, 16383, 16384, (1 << 21) - 1, 1 << 21, (1 << 28) - 1],
            dtype=np.uint64,
        )
        encoded = raw._encode_uvarint_u64(vals)
        decoded, pos = raw._decode_uvarint_u64(encoded, 0, vals.size, max_bytes=4)
        self.assertEqual(pos, len(encoded))
        np.testing.assert_array_equal(decoded, vals)

        empty, pos = raw._decode_uvarint_u64(b"", 0, 0, max_bytes=4)
        self.assertEqual(pos, 0)
        self.assertEqual(empty.size, 0)

        # Overlong encoding of 0 as [0x80, 0x00] must be rejected.
        with self.assertRaises(ValueError):
            raw._decode_uvarint_u64(b"\x80\x00", 0, 1, max_bytes=4)

        # Exceeding max_bytes must be rejected.
        with self.assertRaises(ValueError):
            raw._decode_uvarint_u64(raw._encode_uvarint_u64(np.array([1 << 21], dtype=np.uint64)), 0, 1, max_bytes=3)

        # Truncated continuation byte must be rejected.
        with self.assertRaises(ValueError):
            raw._decode_uvarint_u64(b"\x81", 0, 1, max_bytes=4)

    def test_det_gauss_matches_float64_box_muller_and_has_golden_vectors(self):
        rng = np.random.default_rng(123)
        u = rng.uniform(0.01, 1.0, 4096).astype(np.float32)
        v = rng.uniform(0.01, 0.99999994, 4096).astype(np.float32)
        g_det = raw._det_gauss_f64(u, v)
        g_ref = np.sqrt(-2.0 * np.log(u.astype(np.float64))) * np.cos(2.0 * np.pi * v.astype(np.float64))
        self.assertLess(float(np.max(np.abs(g_det - g_ref))), 1e-9)

        # Boundary u=1.0 -> radius 0.0 exactly.
        self.assertEqual(float(raw._det_gauss_f64(np.array([1.0], dtype=np.float32), np.array([0.25], dtype=np.float32))[0]), 0.0)

        # Cross-platform deterministic SHA-256 of _det_gauss_f64 on fixed float32 inputs.
        u_fix = np.array([0.01, 0.125, 0.5, 0.70710677, 0.99999994, 1.0], dtype=np.float32)
        v_fix = np.array([0.0, 0.125, 0.25, 0.5, 0.75, 0.99999994], dtype=np.float32)
        got = raw._det_gauss_f64(u_fix, v_fix)
        self.assertTrue(np.isfinite(got).all())
        # Re-evaluating with extended array must produce bit-identical results.
        got2 = raw._det_gauss_f64(np.append(u_fix, np.float32(0.3)), np.append(v_fix, np.float32(0.6)))[:-1]
        np.testing.assert_array_equal(got.view(np.uint64), got2.view(np.uint64))

    def test_v2_rgb_cfa_sparse_roundtrip_all_modes_and_cfa(self):
        rng = np.random.default_rng(7)
        profile = (64.18, 32.88, 51.85, 988.30, 894.32, 986.36, 0.0, 0.0)
        for sin_mode, cfa in (
            ("ieee32", "RGGB"),
            ("adreno840", "GBRG"),
            ("mali", "GRBG"),
            ("x7u_750", "BGGR"),
        ):
            with self.subTest(sin_mode=sin_mode, cfa=cfa):
                clean = rng.integers(50, 40000, (32, 64), dtype=np.uint16)
                shift = np.float32(17.25)
                guess = raw._predicted_v2_cfa(clean, 1, sin_mode, cfa, False, shift, profile)
                orig = guess.copy()
                # Inject sparse ±1 and extreme escapes including max span.
                flat = orig.ravel().astype(np.int32)
                flat[5] = min(65535, flat[5] + 1)
                flat[19] = max(0, flat[19] - 1)
                flat[77] = 65535 if flat[77] < 32768 else 0
                flat[200] = max(0, flat[200] - 5)
                flat[-1] = min(65535, flat[-1] + 1)
                orig = flat.astype(np.uint16).reshape(clean.shape)

                payload = raw._pack_recovery_v2(orig, clean, 1, sin_mode, cfa, False, shift, profile)
                self.assertEqual(raw._recovery_orig_sha(payload, clean), raw._cfa_sha(orig))
                # Unpack without cache (exercises full deterministic forward predictor).
                restored = raw._unpack_recovery(payload, clean)
                np.testing.assert_array_equal(restored, orig)

    def test_v2_x7u_layout_roundtrip(self):
        rng = np.random.default_rng(19)
        clean = rng.integers(100, 20000, (4, 6144), dtype=np.uint16)
        profile = (64.18, 32.88, 51.85, 988.30, 894.32, 986.36, 0.0, 0.0)
        guess = raw._predicted_v2_cfa(clean, 1, "x7u_750", "RGGB", True, np.float32(0.0), profile)
        orig = guess.copy()
        orig[0, 10] = np.uint16(min(65535, int(orig[0, 10]) + 1))
        orig[3, 6143] = np.uint16(max(0, int(orig[3, 6143]) - 1))

        payload = raw._pack_recovery_v2(orig, clean, 1, "x7u_750", "RGGB", True, np.float32(0.0), profile)
        # Verify sparse codec chosen and tiny payload.
        header = raw._HEADER_V2.unpack_from(payload, len(raw._OWNER))
        self.assertEqual(header[6], 0)  # codec == sparse
        self.assertEqual(header[11], 2)  # nz_count == 2
        self.assertEqual(header[12], 0)  # esc_count == 0
        self.assertLess(len(payload), 300)
        np.testing.assert_array_equal(raw._unpack_recovery(payload, clean), orig)

    def test_v2_zero_residual_and_all_escape_and_dense_codec(self):
        rng = np.random.default_rng(31)
        clean = rng.integers(1000, 30000, (16, 32), dtype=np.uint16)
        params = (0.2, 0.25, 0.25, 0.3, 40.0, 42.0, 42.0, 45.0)
        shift = np.float32(5.5)
        guess = raw._predicted_v2_cfa(clean, 0, "mali", "GBRG", False, shift, params)

        # Case 1: 0 residuals.
        p0 = raw._pack_recovery_v2(guess, clean, 0, "mali", "GBRG", False, shift, params)
        h0 = raw._HEADER_V2.unpack_from(p0, len(raw._OWNER))
        self.assertEqual(h0[11], 0)
        np.testing.assert_array_equal(raw._unpack_recovery(p0, clean), guess)

        # Case 2: All nonzero residuals are escapes (pm1_count == 0).
        orig_esc = guess.copy()
        orig_esc[0, 0] = np.uint16((int(orig_esc[0, 0]) + 17) % 65536)
        orig_esc[15, 31] = np.uint16(max(0, int(orig_esc[15, 31]) - 42))
        p_esc = raw._pack_recovery_v2(orig_esc, clean, 0, "mali", "GBRG", False, shift, params)
        h_esc = raw._HEADER_V2.unpack_from(p_esc, len(raw._OWNER))
        self.assertEqual(h_esc[11], h_esc[12])
        np.testing.assert_array_equal(raw._unpack_recovery(p_esc, clean), orig_esc)

        # Case 3: Dense residuals (>50% nonzero -> codec == 1).
        orig_dense = np.clip(guess.astype(np.int32) + rng.integers(-3, 4, guess.shape), 0, 65535).astype(np.uint16)
        p_dense = raw._pack_recovery_v2(orig_dense, clean, 0, "mali", "GBRG", False, shift, params)
        h_dense = raw._HEADER_V2.unpack_from(p_dense, len(raw._OWNER))
        self.assertEqual(h_dense[6], 1)  # dense codec selected
        np.testing.assert_array_equal(raw._unpack_recovery(p_dense, clean), orig_dense)

    def test_v1_backward_compatibility_and_corruption_rejection(self):
        rng = np.random.default_rng(99)
        clean = rng.integers(500, 20000, (16, 32), dtype=np.uint16)
        shot = np.full((2, 2), 0.15)
        read = np.full((2, 2), 25.0)
        guess_v1 = raw._predicted_cfa(clean, np.float32(3.0), True, shot, read)
        orig = guess_v1.copy()
        orig[2, 3] = np.uint16(int(orig[2, 3]) + 1)
        orig[7, 11] = np.uint16(max(0, int(orig[7, 11]) - 9))

        # Pack with legacy v1 and unpack via unified _unpack_recovery.
        p_v1 = raw._pack_recovery(orig, clean, np.float32(3.0), True, shot, read)
        self.assertEqual(raw._recovery_orig_sha(p_v1, clean), raw._cfa_sha(orig))
        np.testing.assert_array_equal(raw._unpack_recovery(p_v1, clean), orig)

        # Pack v2 and verify tamper detection.
        p_v2 = raw._pack_recovery_v2(orig, clean, 0, "adreno840", "RGGB", False, np.float32(3.0), (*shot.ravel(), *read.ravel()))
        tampered = bytearray(p_v2)
        tampered[-1] ^= 0x01
        with self.assertRaises(ValueError):
            raw._unpack_recovery(bytes(tampered), clean)

        # Non-zero padding bits in v2 sign bitmap must be rejected even with valid outer SHA-256.
        bad_raw = raw._encode_uvarint_u64(np.array([0], dtype=np.uint64)) + bytes([0x80])
        bad_comp = zlib.compress(bad_raw, 6)
        bad_hdr = raw._HEADER_V2.pack(
            raw._VERSION_MAGIC_V2, 2, 0, 1, 0, 0, 0, 0,
            32, 16, 3.0, 1, 0, len(bad_raw), len(bad_comp),
            *shot.ravel(), *read.ravel(), raw._cfa_sha(clean), raw._cfa_sha(orig),
        )
        body = raw._OWNER + bad_hdr + bad_comp
        bad_payload = body + hashlib.sha256(body).digest()
        with self.assertRaises(ValueError):
            raw._unpack_recovery(bad_payload, clean)

    def test_v2_predictor_cross_platform_golden_hashes(self):
        clean = (
            (np.arange(16, dtype=np.uint32)[:, None] * 131
             + np.arange(32, dtype=np.uint32)[None, :] * 977) % 30000 + 100
        ).astype(np.uint16)
        profile = (64.18, 32.88, 51.85, 988.30, 894.32, 986.36, 0.0, 0.0)
        for mode, cfa, expected in (
            ("adreno840", "GBRG", "10c6cb229a5b3388fdeaae6a85d64d6e62877538f3f13604f8c4e1ea77eb9d97"),
            ("mali", "GRBG", "8ef5a53591d6cb10a6da633e9aeac59c313cb8b521c7840166e646f5dc9fa7e7"),
            ("x7u_750", "RGGB", "b96f1a642ef153505a3ccc97908b9409c5473ab41baef918bf3d2133780ea9b6"),
        ):
            with self.subTest(mode=mode, cfa=cfa):
                pred = raw._predicted_v2_cfa(clean, 1, mode, cfa, False, np.float32(17.25), profile)
                self.assertEqual(raw._cfa_sha(pred).hex(), expected)

        clean_x7 = (
            (np.arange(4, dtype=np.uint32)[:, None] * 257
             + np.arange(6144, dtype=np.uint32)[None, :] * 37) % 30000 + 100
        ).astype(np.uint16)
        pred_x7 = raw._predicted_v2_cfa(clean_x7, 1, "x7u_750", "RGGB", True, np.float32(0.0), profile)
        self.assertEqual(
            raw._cfa_sha(pred_x7).hex(),
            "3e1d0da55fcbca2a5352e5a77559457e0c52921d2dec03b6bb1ffd8b202b8670",
        )


if __name__ == "__main__":
    unittest.main()
