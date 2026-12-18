import unittest
from unittest.mock import patch

import numpy as np

import rawmax_inverse as raw


class NoiseModelTests(unittest.TestCase):
    def test_x7u_index_preserves_row_rounding(self):
        # Single rounding would start these rows at 33557452 and 33571692.
        for width, first, y, expected in (
            (8192, 501562, 3955, [33557448, 33557452, 33557452, 33557452, 33557456]),
            (6144, 503726, 3947, [33571696, 33571696, 33571696, 33571696, 33571696]),
        ):
            with self.subTest(width=width):
                self.assertEqual(raw._x7u_index(0, 0, width), first)
                actual = raw._x7u_index(y, np.arange(len(expected)), width)
                np.testing.assert_array_equal(actual, expected)

    def test_x7u_12mp_index_layout(self):
        self.assertEqual(float(raw._x7u_index(0, 0, 4096)), 117080)
        self.assertEqual(float(raw._x7u_index(3071, 4095, 4096)), 12957955)
        y = np.arange(3072)
        expected = ((y + 28) * 4180 + 40).astype(np.float32)
        np.testing.assert_array_equal(raw._x7u_index(y, 0, 4096), expected)
        self.assertLess(int(expected.max()), 1 << 24)  # integer float32 stays exact

    def test_x7u_12mp_verify_accepts_matching_geometry(self):
        h, w = 3072, 4096
        orig = np.zeros((h, w), dtype=np.float32)
        for y0 in (200, 1200, 2400):
            yy, xx = np.meshgrid(
                np.arange(y0, y0 + 130, dtype=np.int64),
                np.arange(w, dtype=np.int64), indexing="ij")
            field = raw._rgb_field_mode(raw._x7u_index(yy, xx, w), np.float32(0.0), "x7u_750").sum(-1)
            orig[y0:y0 + 130] = np.float32(32768.0) + np.float32(200.0) * field
        ok, corr = raw._verify_x7u_phase(orig)
        self.assertTrue(ok)
        self.assertGreater(corr, 0.99)

    def test_x7u_output_agrees_with_phase_sampler(self):
        # Check both sides of the two float32 spacing changes and the last row.
        for width in (6144, 8192):
            for top in (0, 1942, 1947, 3946, 3954, 6142):
                with self.subTest(width=width, top=top):
                    field = raw._strip_gauss_x7u(top, top + 2, width)
                    self.assertTrue(np.isfinite(field).all())
                    x = np.r_[0:width:127, width - 4:width]
                    y = np.array([top, top + 1])[:, None]
                    indices = raw._x7u_index(y, x, width)
                    sampled = raw._rgb_field_mode(indices, 0, "x7u_750")
                    np.testing.assert_allclose(field[:, x], sampled, rtol=1e-6, atol=1e-6)

    def test_x7u_rejects_unknown_layout_or_absent_pattern(self):
        for shape in ((6144, 7104), (5312, 8192), (6144, 6144),
                      (3072, 8192), (6144, 4096), (4096, 3072)):
            empty = np.broadcast_to(np.float32(500), shape)
            self.assertFalse(raw._verify_x7u_phase(empty)[0])

    def test_detect_exact_shift_skips_50mp_bands_for_12mp(self):
        self.assertEqual(
            raw.detect_exact_shift(np.zeros((3072, 4096), dtype=np.uint16)),
            (0.0, 1.0, [0, 0, 0], [0.0, 0.0, 0.0]),
        )

    def test_lens_candidates_are_subject_to_both_folds(self):
        rng = np.random.default_rng(42)
        rgb = rng.uniform(200, 16000, (10000, 3))
        field = rng.normal(0, 1 / 3, rgb.shape)
        fold = np.arange(len(rgb)) % 2 == 1
        for model, focal, expected, shot, read in (
            ("X7U", 8.67, "X7U_Main1X", [64.18, 32.88, 51.85], [988.30, 894.32, 986.36]),
            ("X9", 13.85, "X9_Tele", [43.06, 51.35, 43.79], [39.90, 42.59, 41.47]),
            ("X9", 2.31, "X9_Wide", [210.44, 223.66, 233.55], [0, 0, 0]),
        ):
            with self.subTest(model=model, focal=focal):
                with patch.object(raw, "_dng_focal_and_white", return_value=(focal, 65535)):
                    choices = raw._lens_candidates_4gen(None, model)
                observed = (field * np.sqrt(rgb * shot / 256 + read)).sum(axis=1)
                witnesses = (rgb, field, observed, fold)
                self.assertEqual(raw._match_rows_4gen(witnesses, choices)[0], expected)
                observed[fold] *= 0.5
                self.assertIsNone(raw._match_rows_4gen(witnesses, choices)[0])

    def test_mali_sin_properties_and_contiguous_agreement(self):
        zeros = np.array([0.0, -0.0], dtype=np.float32)
        np.testing.assert_array_equal(raw._mali_sin_f32(zeros).view(np.uint32), zeros.view(np.uint32))
        rng = np.random.default_rng(7)
        xs = np.concatenate([
            rng.uniform(-39000.0, 39000.0, 512).astype(np.float32),
            rng.integers(1 << 20, 55_000_000, 1024).astype(np.float32),
        ])
        mali = raw._mali_sin_f32(xs)
        ref = np.sin(xs.astype(np.float64)).astype(np.float32)
        self.assertLessEqual(int(np.max(np.abs(mali.view(np.int32) - ref.view(np.int32)))), 1)
        # Elementwise determinism: adding an extra large value must not perturb earlier outputs.
        extended = np.append(xs, np.float32(1 << 26))
        np.testing.assert_array_equal(raw._mali_sin_f32(extended)[:-1].view(np.uint32), mali.view(np.uint32))
        # _contiguous_gauss_gen must match _rgb_field_mode across 2^23 and 2^24 boundaries.
        shift = np.float32(17.25)
        for start in (0, (1 << 23) - 64, (1 << 24) - 64, (1 << 25) - 64):
            with self.subTest(start=start):
                fast = raw._contiguous_gauss_gen(start, 256, shift, "mali")
                ref_f = raw._rgb_field_mode(np.arange(start, start + 256, dtype=np.int64), shift, "mali")
                np.testing.assert_allclose(fast, ref_f, rtol=1e-6, atol=1e-6)

    def test_adreno750_sin_properties(self):
        zeros = np.array([0.0, -0.0], dtype=np.float32)
        np.testing.assert_array_equal(raw._adreno750_sin_f32(zeros).view(np.uint32), zeros.view(np.uint32))
        rng = np.random.default_rng(11)
        xs = rng.integers(500_000, 52_000_000, 1024).astype(np.float32)
        vals = raw._adreno750_sin_f32(xs)
        self.assertTrue(np.isfinite(vals).all())
        self.assertTrue(np.all(np.abs(vals) <= 1.0))
        # Odd symmetry sin(-x) == -sin(x)
        np.testing.assert_array_equal(raw._adreno750_sin_f32(-xs).view(np.uint32), (-vals).view(np.uint32))
        # Elementwise determinism
        extended = np.append(xs, np.float32(1 << 26))
        np.testing.assert_array_equal(raw._adreno750_sin_f32(extended)[:-1].view(np.uint32), vals.view(np.uint32))
        # Bit-exact regression vectors sampled on physical Snapdragon 8 Gen 3 / Adreno 750 GLES 3.2
        vectors = (
            (0x48F4E740, 0x3EDE8CBD),  # 501562.0
            (0x48F4E760, 0x3F7E1FD2),  # 501563.0
            (0x48F4E780, 0x3F235540),  # 501564.0
            (0x48F4E7A0, 0xBE9B4076),  # 501565.0
            (0x4B800000, 0xBF47917C),  # 2**24
            (0x4C000000, 0xBF79FD0A),  # 2**25
            (0x4BFF3CB4, 0x3D10D4E1),  # odd-quadrant borrow
            (0x4C453848, 0xBEB608EF),  # 51700000.0
            (0x4BBDBFA8, 0xBEE1EC5E),  # 24870736.0
            (0x4C3CE127, 0xBF4BDC16),  # 49513628.0
            (0x3FC90960, 0x3F7FFFFF),  # near pi/2 below 1.0 threshold
            (0x3FC90769, 0x3F800000),  # near pi/2 at 1.0 threshold
        )
        vin = np.array([u for u, _ in vectors], dtype=np.uint32).view(np.float32)
        vexp = np.array([y for _, y in vectors], dtype=np.uint32)
        np.testing.assert_array_equal(raw._adreno750_sin_f32(vin).view(np.uint32), vexp)


if __name__ == "__main__":
    unittest.main()
