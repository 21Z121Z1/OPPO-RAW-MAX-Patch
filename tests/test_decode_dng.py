import tempfile
import unittest
from pathlib import Path
from unittest.mock import MagicMock, patch

import numpy as np
import tifffile

from rawmax_inverse import decode_dng_raw


class DecodeDngTests(unittest.TestCase):
    def setUp(self):
        self.raw = np.arange(32, dtype=np.uint16).reshape(4, 8)
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.path = Path(self.temp.name) / "sample.dng"
        with tifffile.TiffWriter(self.path) as tif:
            tif.write(np.zeros((2, 2), dtype=np.uint8),
                      subifds=1, subfiletype=1, photometric="minisblack")
            tif.write(self.raw, photometric=32803, metadata=None,
                      extratags=[(33422, "B", 4, (0, 1, 1, 2), False)])

    def test_rawpy_success(self):
        rawpy = MagicMock()
        rawpy.imread.return_value.__enter__.return_value.raw_image = self.raw
        with patch.dict("sys.modules", {"rawpy": rawpy, "tifffile": None}):
            np.testing.assert_array_equal(decode_dng_raw(self.path, 8, 4), self.raw)

    def test_rawpy_failure_falls_back_to_subifd(self):
        rawpy = MagicMock()
        rawpy.imread.side_effect = RuntimeError("unsupported DNG")
        with patch.dict("sys.modules", {"rawpy": rawpy}):
            np.testing.assert_array_equal(decode_dng_raw(self.path, 8, 4), self.raw)

    def test_rawpy_shape_mismatch_falls_back(self):
        rawpy = MagicMock()
        rawpy.imread.return_value.__enter__.return_value.raw_image = self.raw[:2]
        with patch.dict("sys.modules", {"rawpy": rawpy}):
            np.testing.assert_array_equal(decode_dng_raw(self.path, 8, 4), self.raw)

    def test_missing_rawpy_falls_back(self):
        with patch.dict("sys.modules", {"rawpy": None}):
            np.testing.assert_array_equal(decode_dng_raw(self.path, 8, 4), self.raw)

    def test_all_backends_unavailable(self):
        with patch.dict("sys.modules", {"rawpy": None, "tifffile": None}), \
             patch("rawmax_inverse.shutil.which", return_value=None), \
             patch("rawmax_inverse.os.path.exists", return_value=False):
            with self.assertRaises(RuntimeError) as ctx:
                decode_dng_raw(self.path, 8, 4)
        for backend in ("rawpy", "tifffile", "unprocessed_raw"):
            self.assertIn(backend, str(ctx.exception))

    def test_memory_error_is_not_swallowed(self):
        rawpy = MagicMock()
        rawpy.imread.side_effect = MemoryError("out of memory")
        with patch.dict("sys.modules", {"rawpy": rawpy}):
            with self.assertRaises(MemoryError):
                decode_dng_raw(self.path, 8, 4)


if __name__ == "__main__":
    unittest.main()
