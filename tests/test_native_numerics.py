import ctypes
import math
import os
import unittest
from unittest import mock

import numpy as np

import rawmax_inverse as raw


class NumericalContract(unittest.TestCase):
    def test_adreno_half_integer(self):
        # This coordinate used to produce 28 with NumPy and 29 with the native library.
        s = np.array([430914.09375], dtype=np.float32)
        with mock.patch.object(raw, "_USE_GPU", False):
            field = raw._adreno_noise_s(s, random=raw._pro_random_840)
        self.assertEqual(field.view(np.uint32).item(), 0x3E918AB7)
        amp = np.float32(math.sqrt(0.05 * 32 + 150.0))
        self.assertEqual(np.rint(np.float32(32) - amp * field).item(), 29)

    def test_mean_lookup_matches_original_float64(self):
        grid = np.arange(1024, 1024 + 12000, dtype=np.float32) / np.float32(65536)
        off_grid = np.nextafter(grid, np.float32(1))
        u = np.concatenate((grid, off_grid, np.array([0.01, 0.99999994], dtype=np.float32)))
        v = u[::-1].copy()
        expected = raw._det_gauss_f64(u, v)
        np.testing.assert_array_equal(raw._adreno840_gauss_f64(u, v).view(np.uint64),
                                      expected.view(np.uint64))

    def test_contiguous_mean_uses_the_same_rounding(self):
        with mock.patch.object(raw, "_USE_GPU", False):
            shift = np.float32(17.100622)
            for first in (0, 430800, 2**19 - 155, 2**23 - 200, 2**24 - 200, 2**25 - 200, 2**26 - 800):
                with self.subTest(first=first):
                    s = np.arange(first, first + 1200, dtype=np.int64).astype(np.float32) + shift
                    expected = raw._adreno_noise_s(s, random=raw._pro_random_840)
                    got = raw._contiguous_gauss_gen(first, s.size, shift, "adreno840", adreno840_mean=True)
                    np.testing.assert_array_equal(got.view(np.uint32), expected.view(np.uint32))

    def test_near_tie_is_not_a_tie(self):
        dy = np.array([1, 0], dtype=np.float32)
        df = np.array([1, 0.00011, 1, 0.00010], dtype=np.float32)

        def evaluate(q):
            f = df[q:q + 2]
            return q, float(np.sum(dy * f, dtype=np.float64)
                            / (math.sqrt(np.sum(f * f, dtype=np.float64)) + 1e-8))

        qs = range(0, 4, 2)
        scores = np.array([evaluate(q)[1] for q in qs], dtype=np.float32)
        self.assertEqual(scores.tolist(), [1.0, 1.0])
        rescored = raw._rescore_coarse_shifts(qs, scores, evaluate)
        self.assertGreater(rescored[1][1], rescored[0][1])
        self.assertEqual(max(rescored, key=lambda r: r[1])[0], 2)
        df[-1] = df[1]
        tied = raw._rescore_coarse_shifts(qs, scores, evaluate)
        self.assertEqual(tied[0][1], tied[1][1])
        self.assertEqual(max(tied, key=lambda r: r[1])[0], 0)

    def test_bad_native_scores_rescan(self):
        q_range = range(3)
        self.assertIsNone(raw._rescore_coarse_shifts(q_range, [0.0, float("nan"), 0.1], lambda q: (q, 0.0)))
        self.assertIsNone(raw._rescore_coarse_shifts(q_range, [0.0, 0.0, 0.1], lambda q: (q, 0.0)))
        checked = []
        self.assertEqual(raw._rescore_coarse_shifts(q_range, [0.0, 0.2, 0.1],
                                                   lambda q: (checked.append(q) or q, 0.2)), [(1, 0.2)])
        self.assertEqual(checked, [1])

    def test_numpy_only_does_not_build_a_backend(self):
        with mock.patch.object(raw, "_USE_GPU", False), mock.patch.object(raw, "_compiled_backend") as build:
            self.assertIsNone(raw._get_metal_lib())
            self.assertIsNone(raw._get_span_lib())
            raw._contiguous_rgb_f32(1000, 65537, np.float32(17.100622), "adreno840")
            build.assert_not_called()

    def test_compiler_unavailable_uses_numpy(self):
        with mock.patch.object(raw, "_compiled_backend", return_value=None), \
             mock.patch.object(raw, "_SPAN_LIB", False), mock.patch.object(raw, "_METAL_LIB", False):
            shift = np.float32(56.25833)
            got = raw._contiguous_rgb_f32(2**24-128, 65537, shift, "adreno840")
            with mock.patch.object(raw, "_USE_GPU", False):
                expected = raw._contiguous_rgb_f32(2**24-128, 65537, shift, "adreno840")
            np.testing.assert_array_equal(got.view(np.uint32), expected.view(np.uint32))

    def test_native_contiguous_span_if_available(self):
        lib = raw._get_span_lib()
        if lib is None:
            if os.environ.get("RAWMAX_TEST_BACKEND") or os.environ.get("RAWMAX_TEST_OPENCL"):
                self.fail("required native span unavailable")
            self.skipTest("native compiler unavailable")
        shift = np.float32(17.100622)
        for start in [0, 430000, 2**23-123, 2**24-123, 2**25-123, 2**26-1024]:
            with self.subTest(first=start):
                with mock.patch.object(raw, "_USE_GPU", False):
                    expected = raw._contiguous_gauss_gen(start, 4099, shift, "adreno840", deterministic=True)
                    mean = raw._contiguous_gauss_gen(start, 4099, shift, "adreno840", adreno840_mean=True)
                got = raw._contiguous_gauss_gen(start, 4099, shift, "adreno840", deterministic=True)
                gotmean = raw._contiguous_gauss_gen(start, 4099, shift, "adreno840", adreno840_mean=True)
                np.testing.assert_array_equal(expected.view(np.uint64), got.view(np.uint64))
                np.testing.assert_array_equal(mean.view(np.uint32), gotmean.view(np.uint32))

    @unittest.skipUnless(os.environ.get("RAWMAX_TEST_OPENCL"), "set RAWMAX_TEST_OPENCL on a GPU host")
    def test_opencl_rgb_against_numpy(self):
        lib = raw._get_span_lib()
        self.assertIsNotNone(lib)
        self.assertTrue(lib.rm840_opencl_name(), "a verified OpenCL 1.2 GPU is required")
        for first in (0, 2**23-123, 2**24-123, 2**25-123):
            with self.subTest(first=first):
                shift, size = np.float32(56.2583313), 65537
                out = np.empty((size, 3), dtype=np.float32)
                self.assertTrue(lib.rm840_opencl_rgb(first, size, float(shift), out.ctypes.data))
                with mock.patch.object(raw, "_USE_GPU", False):
                    ref = raw._contiguous_rgb_f32(first, size, shift, "adreno840")
                np.testing.assert_array_equal(out.view(np.uint32), ref.view(np.uint32))

    def test_stale_or_incomplete_native_does_not_initialize(self):
        def load(lib):
            with mock.patch.object(raw, "_USE_GPU", True), mock.patch.object(raw, "_METAL_LIB", False), \
                 mock.patch.object(raw, "_METAL_REBUILD", False), mock.patch.object(raw, "_compiled_backend", return_value="test.dylib"), \
                 mock.patch.object(raw.ctypes, "CDLL", return_value=lib):
                self.assertIsNone(raw._get_metal_lib())
                self.assertIsNone(raw._get_metal_lib())  # Cached fallback
                return raw._METAL_REBUILD

        initialize = mock.Mock(return_value=2)
        stub = lambda **kw: type("Lib", (), kw)()
        self.assertTrue(load(stub(rm_metal_init=initialize)))
        self.assertTrue(load(stub(rm_metal_init=initialize, rm_math_abi=mock.Mock(return_value=999))))
        self.assertFalse(load(stub(rm_metal_init=initialize, rm_math_abi=mock.Mock(return_value=raw._METAL_MATH_ABI))))
        initialize.assert_not_called()


@unittest.skipUnless(os.environ.get("RAWMAX_TEST_BACKEND"), "set RAWMAX_TEST_BACKEND to verify a rebuilt library")
class NativeRegression(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.lib = raw._get_metal_lib()
        if cls.lib is None:
            raise AssertionError("expected a rebuilt native library")
        observed = cls.lib.rm_metal_backend_name().decode()
        if not observed.startswith(os.environ["RAWMAX_TEST_BACKEND"]):
            raise AssertionError(f"unexpected backend: {observed}")

    def test_mean_bits_across_batch_and_coordinate_boundaries(self):
        for s0 in (0, 430000, 2**23 - 2048, 2**24 - 2048, 2**25 - 2048, 2**26 - 8192):
            for n in (4095, 4096, 4600):
                with self.subTest(s0=s0, n=n):
                    s = np.arange(s0, s0 + n).astype(np.float32) + np.float32(17.100622)
                    got = raw._adreno_noise_s(s, random=raw._pro_random_840)
                    with mock.patch.object(raw, "_USE_GPU", False):
                        expected = raw._adreno_noise_s(s, random=raw._pro_random_840)
                    np.testing.assert_array_equal(got.view(np.uint32), expected.view(np.uint32))

    def test_coarse_phase_through_detector(self):
        h, w, q = 2208, 4096, 37
        x = np.arange(2064 * w, 2192 * w, dtype=np.int64).reshape(-1, w).astype(np.float32)

        def field(s):
            u = s.astype(np.uint32)
            u = (u ^ (u >> 16)) * np.uint32(0x7FEB352D)
            u = (u ^ (u >> 15)) * np.uint32(0x846CA68B)
            return ((u ^ (u >> 16)) & 255).astype(np.float32) - 128

        orig = np.zeros((h, w), dtype=np.float32)
        orig[2064:2192] = 256 + field(x + np.float32(q))
        with mock.patch.object(raw, "_USE_GPU", False):
            expected = raw.detect_exact_shift(orig, noise_fn=field)
        self.assertEqual(expected[2][0], q)
        self.assertEqual(raw.detect_exact_shift(orig, noise_fn=field), expected)

    def test_bayer_roundtrip_with_native_and_numpy(self):
        rng = np.random.default_rng(6547)
        shift = np.float32(17.100622)
        names = ("X9U_Wide", "X9U_Main1X", "X9U_Main2X", "X9U_Tele1")
        for cfa, name in zip(("RGGB", "GRBG", "GBRG", "BGGR"), names):
            with self.subTest(cfa=cfa):
                src = rng.integers(0, 1100, size=(264, 480), dtype=np.uint16)
                src[::11, ::11] = 0
                src[::13, ::13] = 65535
                p = np.array(raw._PROFILE_ROWS_4GEN[name], dtype=np.float32)
                params = (*p.tolist(), 0.0, 0.0)
                got = raw._invert_profile_cfa(src, shift, p, cfa, "adreno840")
                payload = raw._pack_recovery_v2(src, got, 1, "adreno840", cfa, False, shift, params)
                with mock.patch.object(raw, "_USE_GPU", False):
                    expected = raw._invert_profile_cfa(src, shift, p, cfa, "adreno840")
                    np.testing.assert_array_equal(got, expected)
                    np.testing.assert_array_equal(raw._unpack_recovery(payload, got), src)
                    numpy_payload = raw._pack_recovery_v2(src, expected, 1, "adreno840", cfa, False, shift, params)
                np.testing.assert_array_equal(raw._unpack_recovery(numpy_payload, expected), src)


if __name__ == "__main__":
    unittest.main()
