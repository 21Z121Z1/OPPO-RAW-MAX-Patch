import errno
import ctypes
import hashlib
import heapq
import zlib
import argparse
import math
import mmap
import os
import platform
import threading
import shutil
import struct
import subprocess
import sys
import tempfile
from concurrent.futures import ThreadPoolExecutor
from functools import lru_cache
from pathlib import Path

import numpy as np

TWO_PI = np.float32(2.0 * math.pi)
_WORKERS = min(os.cpu_count() or 4, 8)

_USE_GPU = True
_METAL_LIB = False  # False=unloaded, None=unavailable, CDLL=loaded
_METAL_MATH_ABI = 1
_METAL_REBUILD = False
_METAL_CFA_IDS = {"RGGB": 0, "GRBG": 1, "GBRG": 2, "BGGR": 3}


_BUILD_LOCK = threading.RLock()
_SPAN_LIB = False


@lru_cache(maxsize=2)
def _compiled_backend(kind):
    if kind == "metal" and sys.platform != "darwin":
        return None
    if sys.platform == "darwin":
        try:
            if subprocess.run(["/usr/bin/xcode-select", "-p"], stdout=subprocess.DEVNULL,
                              stderr=subprocess.DEVNULL, timeout=5).returncode:
                return None
        except (OSError, subprocess.TimeoutExpired):
            return None
    arch = platform.machine().lower()
    if kind == "metal":
        compiler = shutil.which("clang++")
        files = {"metal.mm": _METAL_SOURCE}
        flags = ["-O3", "-fno-fast-math", "-ffp-contract=off", "-std=c++17", "-fobjc-arc",
                 "-dynamiclib", "-framework", "Foundation", "-framework", "Metal"]
    else:
        compiler = shutil.which("clang++") or shutil.which("g++") or shutil.which("c++")
        files = {"span.cpp": _SPAN_SOURCE}
        flags = ["-O3", "-fno-fast-math", "-ffp-contract=off", "-std=c++20", "-shared"]
        if os.name != "nt":
            flags.append("-fPIC")
        if sys.platform.startswith("linux"):
            flags.extend(["-ldl", "-pthread"])
        if arch in ("arm64", "aarch64") and os.name != "nt":
            files["neon.S"] = _NEON_SOURCE
            flags.append("-DRM_NEON")
        elif arch in ("x86_64", "amd64") and os.name != "nt":
            files["avx2.S"] = _AVX_SOURCE
            flags.append("-DRM_AVX2")
    if not compiler:
        return None
    if sys.platform == "darwin":
        base = Path.home() / "Library" / "Caches"
    elif os.name == "nt":
        base = Path(os.environ.get("LOCALAPPDATA") or Path.home() / "AppData" / "Local")
    else:
        base = Path(os.environ.get("XDG_CACHE_HOME") or Path.home() / ".cache")
    digest = hashlib.sha256()
    for part in (arch, sys.platform, platform.release(), compiler, *files, *flags, *files.values()):
        digest.update(part.encode() + b"\0")
    root = base / "oppo-raw-max"
    directory = root / digest.hexdigest()[:24]
    suffix = ".dll" if os.name == "nt" else ".dylib" if sys.platform == "darwin" else ".so"
    binary = directory / (kind + suffix)
    try:
        with _BUILD_LOCK:
            for path in (root, directory):
                path.mkdir(mode=0o700, parents=(path == root), exist_ok=True)
                st = path.lstat()
                if path.is_symlink() or (os.name != "nt" and (st.st_uid != os.getuid() or st.st_mode & 0o022)):
                    return None
            if binary.is_symlink():
                return None
            if binary.is_file():
                st = binary.stat()
                if os.name != "nt" and (st.st_uid != os.getuid() or st.st_mode & 0o022):
                    return None
                return binary
            with tempfile.TemporaryDirectory(dir=directory) as td:
                for name, body in files.items():
                    (Path(td) / name).write_text(body, encoding="utf-8")
                tmp = Path(td) / binary.name
                env = dict(os.environ, LC_ALL="C")
                def build(names, options):
                    return subprocess.run([compiler, *names, *options, "-o", str(tmp)], cwd=td,
                                          env=env, stdin=subprocess.DEVNULL,
                                          stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                          timeout=90).returncode == 0 and tmp.is_file()
                if not build(list(files), flags):
                    if len(files) == 1 or not build(["span.cpp"], [x for x in flags if not x.startswith("-DRM_")]):
                        return None
                try:
                    os.replace(tmp, binary)
                except OSError:
                    if not binary.is_file():
                        raise
            return binary
    except (OSError, subprocess.TimeoutExpired):
        return None


def _get_span_lib():
    global _SPAN_LIB
    if not _USE_GPU:
        return None
    with _BUILD_LOCK:
        if _SPAN_LIB is not False:
            return _SPAN_LIB
        try:
            path = _compiled_backend("span")
            if not path:
                _SPAN_LIB = None
                return None
            lib = ctypes.CDLL(str(path))
            if lib.rm840_span_abi() != 1:
                raise ValueError("incompatible span library")
            args = [ctypes.c_uint32, ctypes.c_size_t, ctypes.c_float, ctypes.c_void_p]
            lib.rm840_span64.argtypes = args
            lib.rm840_span64.restype = ctypes.c_int
            lib.rm840_span.argtypes = args + [ctypes.c_void_p]
            lib.rm840_span.restype = ctypes.c_int
            lib.rm840_span_name.restype = ctypes.c_char_p
            lib.rm840_opencl_rgb.argtypes = args
            lib.rm840_opencl_rgb.restype = ctypes.c_int
            lib.rm840_opencl_name.restype = ctypes.c_char_p
        except (AttributeError, OSError, ValueError):
            lib = None
        _SPAN_LIB = lib
        return lib


def _get_metal_lib():
    global _METAL_LIB, _METAL_REBUILD
    if not _USE_GPU:
        return None
    if _METAL_LIB is not False:
        return _METAL_LIB
    dylib = _compiled_backend("metal")
    if not dylib:
        _METAL_LIB = None
        return None
    try:
        lib = ctypes.CDLL(str(dylib))
        try:
            lib.rm_math_abi.argtypes = []
            lib.rm_math_abi.restype = ctypes.c_uint32
            if lib.rm_math_abi() != _METAL_MATH_ABI:
                _METAL_REBUILD = True
                _METAL_LIB = None
                return None
        except AttributeError:
            _METAL_REBUILD = True
            _METAL_LIB = None
            return None
        lib.rm_metal_init.argtypes = []
        lib.rm_metal_init.restype = ctypes.c_int
        lib.rm_metal_backend_name.restype = ctypes.c_char_p
        lib.rm_adreno840_random.argtypes = [ctypes.c_void_p, ctypes.c_void_p, ctypes.c_uint64]
        lib.rm_adreno840_random.restype = ctypes.c_int
        lib.rm_adreno840_noise_mean.argtypes = [ctypes.c_void_p, ctypes.c_void_p, ctypes.c_uint64]
        lib.rm_adreno840_noise_mean.restype = ctypes.c_int
        lib.rm_batch_shift_corr.argtypes = [
            ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p,
            ctypes.c_int32, ctypes.c_int32, ctypes.c_int32,
            ctypes.c_void_p, ctypes.c_int32, ctypes.c_int32,
            ctypes.c_float, ctypes.c_void_p,
        ]
        lib.rm_batch_shift_corr.restype = ctypes.c_int
        lib.rm_camera_rgb_cfa.argtypes = [
            ctypes.c_void_p, ctypes.c_void_p, ctypes.c_int32, ctypes.c_int32, ctypes.c_int32,
        ]
        lib.rm_camera_rgb_cfa.restype = ctypes.c_int
        lib.rm_invert_bayer_adreno840.argtypes = [
            ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p,
            ctypes.c_int32, ctypes.c_int32, ctypes.c_float, ctypes.c_void_p, ctypes.c_int32,
        ]
        lib.rm_invert_bayer_adreno840.restype = ctypes.c_int
        if lib.rm_metal_init() > 0:
            _METAL_LIB = lib
            return lib
    except Exception:
        pass
    _METAL_LIB = None
    return None


def _fract_f32(x: np.ndarray) -> np.ndarray:
    f = x - np.floor(x)
    return np.minimum(f, np.float32(0.99999994))


def _pro_random(x: np.ndarray) -> np.ndarray:
    s = np.sin(x.astype(np.float64)).astype(np.float32)
    y = _fract_f32(np.float32(10000.0) * s)
    y = _fract_f32(np.float32(100.0) * y)
    return np.clip(y, np.float32(0.01), np.float32(0.99999994))


def _pro_gauss(x: np.ndarray, y: np.ndarray) -> np.ndarray:
    return np.sqrt(np.float32(-2.0) * np.log(x)) * np.cos(TWO_PI * y)


def _det_log_f64(u_f32: np.ndarray) -> np.ndarray:
    """Deterministic natural log for positive finite float32 inputs using pure IEEE-754 arithmetic."""
    bits = np.asarray(u_f32, dtype=np.float32).view(np.uint32)
    adj = bits + np.uint32(0x3F800000 - 0x3F3504F3)
    exp_u = adj >> np.uint32(23)
    exp = exp_u.astype(np.int32) - np.int32(127)
    m_bits = (bits - (exp_u << np.uint32(23))) + np.uint32(0x3F800000)
    m = m_bits.view(np.float32).astype(np.float64)
    z = (m - 1.0) / (m + 1.0)
    z2 = z * z
    poly = (((((1.0 / 11.0) * z2 + (1.0 / 9.0)) * z2 + (1.0 / 7.0)) * z2 + (1.0 / 5.0)) * z2 + (1.0 / 3.0)) * z2 + 1.0
    return exp.astype(np.float64) * 0.69314718055994530942 + (2.0 * z) * poly


def _det_cos_2pi_f64(v_f32: np.ndarray) -> np.ndarray:
    """Deterministic cos(2*pi*v) for v in [0, 1] using pure IEEE-754 arithmetic."""
    v = np.asarray(v_f32, dtype=np.float64)
    v = np.where(v > 0.5, 1.0 - v, v)
    neg = v > 0.25
    t = np.where(neg, 0.5 - v, v)
    x = t * 6.2831853071795864769
    x2 = x * x
    c = ((((((1.0 / 87178291200.0) * x2 - (1.0 / 479001600.0)) * x2
            + (1.0 / 3628800.0)) * x2 - (1.0 / 40320.0)) * x2
          + (1.0 / 720.0)) * x2 - (1.0 / 24.0)) * x2 + 0.5
    res = 1.0 - x2 * c
    return np.where(neg, -res, res)


def _det_gauss_f64(x: np.ndarray, y: np.ndarray) -> np.ndarray:
    """Platform-independent Box-Muller Gaussian sample in float64 (zero libm log/cos calls)."""
    return np.sqrt(np.maximum(0.0, -2.0 * _det_log_f64(x))) * _det_cos_2pi_f64(y)


def _std_noise_s(s: np.ndarray) -> np.ndarray:
    s = np.asarray(s, dtype=np.float32)
    g0 = _pro_gauss(_pro_random(s + np.float32(1.0)), _pro_random(s + np.float32(100.0)))
    g1 = _pro_gauss(_pro_random(s + np.float32(2.0)), _pro_random(s + np.float32(200.0)))
    g2 = _pro_gauss(_pro_random(s + np.float32(3.0)), _pro_random(s + np.float32(300.0)))
    return (g0 + g1 + g2) / np.float32(3.0)


_ADR_C1 = np.uint32(0xbf2aaaa4).view(np.float32)
_ADR_C2 = np.uint32(0x3e08873e).view(np.float32)
_ADR_C3 = np.uint32(0xbc4fb223).view(np.float32)
_ADR_C4 = np.uint32(0x3a2e9c5b).view(np.float32)
_ADR_HALF_PI = np.uint32(0x3fc90fdb).view(np.float32)

_ADR_W0 = np.float64(0xa2f983) * (2.0 ** -24)
_ADR_W1 = np.float64(0x6e4e44) * (2.0 ** -48)
_ADR_W2 = np.float64(0x1529fc) * (2.0 ** -72)
_ADR_W3 = np.float64(0x2757d1) * (2.0 ** -96)


def _adreno_sin_f32(x: np.ndarray) -> np.ndarray:
    x = np.asarray(x, dtype=np.float32)
    xd = np.abs(x).astype(np.float64)
    p0 = xd * _ADR_W0; p0 -= np.floor(p0 * 0.25) * 4.0
    p1 = xd * _ADR_W1; p1 -= np.floor(p1 * 0.25) * 4.0
    p2 = xd * _ADR_W2; p2 -= np.floor(p2 * 0.25) * 4.0
    t = p0 + p1 + p2 + xd * _ADR_W3
    ti = np.floor(t)
    q = ti.astype(np.int32) & 3
    f = t - ti
    f = np.where((q & 1) != 0, 1.0 - f, f)
    r = f.astype(np.float32) * _ADR_HALF_PI
    y = np.float32(0.5) * r
    y2 = y * y
    p = _ADR_C4 * y2 + _ADR_C3
    p = p * y2 + _ADR_C2
    p = p * y2 + _ADR_C1
    out = (p * y2) * r + r
    neg = ((q & 2) != 0) ^ np.signbit(x)
    return np.where(neg, -out, out)


def _pro_random_adreno(x: np.ndarray) -> np.ndarray:
    s = _adreno_sin_f32(x)
    y = _fract_f32(np.float32(10000.0) * s)
    y = _fract_f32(np.float32(100.0) * y)
    return np.clip(y, np.float32(0.01), np.float32(0.99999994))


def _adreno840_sin_f32(x):
    """Adreno 8xx float32 sin approximation for 50MP RAW Max index ranges."""
    x=np.asarray(x,dtype=np.float32)
    ax=np.abs(x)
    bits=ax.view(np.uint32)
    exponent=((bits>>23).astype(np.int32)-127).clip(0,25).astype(np.uint64)
    mantissa=((bits&0x7fffff)|0x800000).astype(np.uint64)
    # Empirical 53 fractional bits of 2**exponent * (2/pi) before the mantissa product.
    # Use the top 80 bits of 2/pi, split at bit 40. The upper word is even.
    hi=mantissa*np.uint64(0xa2f9836e4e >> 1)
    lo=mantissa*(np.uint64(0x441529fc27)>>(27-exponent))
    t=(hi<<exponent)+(lo>>14)
    q=t>>62
    f=(t^((q&1)*np.uint64(0xffffffffffffffff)))&np.uint64(0x3fffffffffffffff)
    # Discard all but the 32 leading significant bits before rounding to binary32.
    shift=np.maximum(0,np.frexp(f.astype(np.float64))[1]-32)
    u=np.ldexp((f>>shift.astype(np.uint64)).astype(np.float32),shift-62)
    half_pi=np.uint32(0x3fc90fdb).view(np.float32)
    u=np.where(ax<=half_pi,ax*np.float32(2/np.pi),u)
    r=u*half_pi
    y=r*np.float32(.5)
    y2=y*y
    p=np.uint32(0x3a2e9c5b).view(np.float32)*y2+np.uint32(0xbc4fb223).view(np.float32)
    p=p*y2+np.uint32(0x3e08873e).view(np.float32)
    p=p*y2+np.uint32(0xbf2aaaa4).view(np.float32)
    out=(p*y2)*r+r
    return np.where(((q&2)!=0)^np.signbit(x),-out,out)


def _pro_random_840(x):
    x = np.asarray(x, dtype=np.float32)
    hi = x >= np.float32(2**26)
    if not np.any(hi):
        lib = _get_metal_lib() if x.size >= 4096 else None
        if lib is not None:
            xc = np.ascontiguousarray(x, dtype=np.float32)
            out = np.empty_like(xc)
            if lib.rm_adreno840_random(xc.ctypes.data, out.ctypes.data, xc.size):
                return out
        s = _adreno840_sin_f32(x)
        y = _fract_f32(np.float32(10000.0) * s)
        y = _fract_f32(np.float32(100.0) * y)
        return np.clip(y, np.float32(0.01), np.float32(0.99999994))
    out = np.empty_like(x)
    lo = ~hi
    if np.any(lo):
        s = _adreno840_sin_f32(x[lo])
        y = _fract_f32(np.float32(10000.0) * s)
        y = _fract_f32(np.float32(100.0) * y)
        out[lo] = np.clip(y, np.float32(0.01), np.float32(0.99999994))
    out[hi] = _pro_random_adreno(x[hi])
    return out


_MALI_T_MAIN = np.array([
    0x00000000, 0x3dc8bd91, 0x3e47c695, 0x3e949fe7,
    0x3ec3ee7d, 0x3ef15a92, 0x3f0e3a3d, 0x3f226759,
    0x00000000, 0x3f45e438, 0x3f54daef, 0x3f61c5af,
    0x3f6c837e, 0x3f74fa16, 0x3f7b14b4, 0x3f7ec46c,
], dtype=np.uint32)
_MALI_T_AXIS = np.array([0x80000000, 0x3f34fc52, 0x3f800000, 0x3f350d94], dtype=np.uint32)
_MALI_T_OFF = np.array([
    0xb9434000, 0xb5372000, 0xb6574000, 0x361ba000,
    0x36a4c000, 0x36470000, 0xb6eea000, 0x36a60000,
], dtype=np.uint32)


def _build_mali_tables():
    sin_u = np.empty(64, dtype=np.uint32)
    off_u = np.empty(64, dtype=np.uint32)
    for k in range(64):
        sgn = (k << 26) & 0x80000000
        if (k & 7) == 0:
            sin_u[k] = _MALI_T_AXIS[(k >> 3) & 3] ^ sgn
        else:
            sin_u[k] = _MALI_T_MAIN[((-k) if (k & 16) else k) & 15] ^ sgn
        if (k & 15) == 0:
            off_u[k] = 0x80000000
        else:
            w8 = k >> 3
            off_u[k] = _MALI_T_OFF[((-k) if (w8 & 1) else k) & 7] ^ ((w8 & 1) << 31)
    return sin_u.view(np.float32), np.roll(sin_u, -16).view(np.float32), off_u.view(np.float32)


_MALI_SIN_TAB, _MALI_COS_TAB, _MALI_OFF_TAB = _build_mali_tables()
_MALI_C12 = np.uint32(0x3daaa720).view(np.float32)
_MALI_PI_F32 = float(np.uint32(0x40490fdb).view(np.float32))
_MALI_C2OPI = np.uint32(0x3f22f983).view(np.float32)
_MALI_BIAS = np.uint32(0x49400000).view(np.float32)
_MALI_P0 = np.uint32(0xbfc80000).view(np.float32)
_MALI_P1 = np.uint32(0xbc07ed51).view(np.float32)
_MALI_P2 = np.uint32(0xae85a309).view(np.float32)


def _fma32(a: np.ndarray, b: np.ndarray, c: np.ndarray) -> np.ndarray:
    return (a.astype(np.float64) * b.astype(np.float64) + c.astype(np.float64)).astype(np.float32)


def _mali_sin_f32(x: np.ndarray) -> np.ndarray:
    """Mali 5th-gen float32 sin (64-entry table + degree-5 polynomial + 80-bit 2/pi reduction)."""
    x = np.asarray(x, dtype=np.float32)
    large = np.abs(x) >= np.float32(39086.0)
    k = np.empty(x.shape, dtype=np.int32)
    e_hi = np.empty(x.shape, dtype=np.float32)
    e_lo = np.empty(x.shape, dtype=np.float32)

    if np.any(large):
        xl = x[large].astype(np.float64)
        p0 = xl * _ADR_W0
        p0 -= np.floor(p0 * 0.25) * 4.0
        p1 = xl * _ADR_W1
        p1 -= np.floor(p1 * 0.25) * 4.0
        p2 = xl * _ADR_W2
        p2 -= np.floor(p2 * 0.25) * 4.0
        t32 = (p0 + p1 + p2 + xl * _ADR_W3) * 16.0
        k_int = np.rint(t32)
        k[large] = (k_int.astype(np.int64) & 63).astype(np.int32)
        d_full = (t32 - k_int) * (1.0 / 32.0)
        d_hi = d_full.astype(np.float32).astype(np.float64)
        d_lo = d_full - d_hi
        prod = d_hi * _MALI_PI_F32
        eh = prod.astype(np.float32)
        ecc = (prod - eh.astype(np.float64)).astype(np.float32)
        e_hi[large] = eh
        e_lo[large] = (d_lo * _MALI_PI_F32 + ecc.astype(np.float64)).astype(np.float32)

    small = ~large
    if np.any(small):
        xs = x[small]
        x_u6 = _fma32(xs, _MALI_C2OPI, _MALI_BIAS)
        kf = x_u6 - _MALI_BIAS
        k[small] = (x_u6.view(np.uint32) & np.uint32(63)).astype(np.int32)
        t0 = _fma32(kf, _MALI_P0, xs)
        e_hi[small] = _fma32(kf, _MALI_P1, t0)
        e_lo[small] = kf * _MALI_P2

    sp420 = e_lo + _MALI_OFF_TAB[k]
    sp41c = e_hi + sp420
    sp418 = sp41c * sp41c
    sp414 = sp41c - e_hi
    sp410 = sp418 * _MALI_C12
    sp40c = (sp414 - sp420) * np.float32(0.5)
    sp408 = _fma32(sp41c, sp410, sp40c) * np.float32(2.0)
    sp404 = sp41c - sp408
    sp400 = _fma32(sp418, sp410, -sp418) * np.float32(0.5)
    sk = _MALI_SIN_TAB[k]
    ck = _MALI_COS_TAB[k]
    out = _fma32(sp404, ck, sp400 * sk) + sk
    return np.where(x == np.float32(0.0), x, out)


def _pro_random_mali(x: np.ndarray) -> np.ndarray:
    s = _mali_sin_f32(x)
    y = _fract_f32(np.float32(10000.0) * s)
    y = _fract_f32(np.float32(100.0) * y)
    return np.clip(y, np.float32(0.01), np.float32(0.99999994))


def _gauss_radius_f64(u):
    return np.sqrt(np.maximum(0.0, -2.0 * _det_log_f64(u)))


@lru_cache(maxsize=1)
def _adreno840_gauss_tables():
    grid = np.arange(65536, dtype=np.float32) / np.float32(65536)
    grid[0] = 1.0  # The Adreno uniform input is clamped above zero.
    return _gauss_radius_f64(grid), _det_cos_2pi_f64(grid)


def _adreno840_gauss_f64(u, v):
    if u.size < 4096:
        return _det_gauss_f64(u, v)
    rad, cos = _adreno840_gauss_tables()

    def exact_lookup(x, table, evaluate):
        # No approximation: a lookup is valid only when the coordinate is on the grid.
        scaled = x * np.float32(65536)
        i = scaled.astype(np.uint16)
        values = table[i]
        off_grid = scaled != i
        if np.any(off_grid):
            values[off_grid] = evaluate(x[off_grid])
        return values

    return exact_lookup(u, rad, _gauss_radius_f64) * exact_lookup(v, cos, _det_cos_2pi_f64)


def _adreno_noise_s(s: np.ndarray, random=_pro_random_adreno) -> np.ndarray:
    s = np.asarray(s, dtype=np.float32)
    if random is _pro_random_840 and s.size >= 4096 and float(np.max(s)) < float(2**26 - 512):
        lib = _get_metal_lib()
        if lib is not None:
            sc = np.ascontiguousarray(s, dtype=np.float32)
            out = np.empty_like(sc)
            if lib.rm_adreno840_noise_mean(sc.ctypes.data, out.ctypes.data, sc.size):
                return out
    if random is _pro_random_840:
        g0 = _adreno840_gauss_f64(random(s + np.float32(1.0)), random(s + np.float32(100.0)))
        g1 = _adreno840_gauss_f64(random(s + np.float32(2.0)), random(s + np.float32(200.0)))
        g2 = _adreno840_gauss_f64(random(s + np.float32(3.0)), random(s + np.float32(300.0)))
        return (((g0 + g1) + g2) / 3.0).astype(np.float32)
    g0 = _pro_gauss(random(s + np.float32(1.0)), random(s + np.float32(100.0)))
    g1 = _pro_gauss(random(s + np.float32(2.0)), random(s + np.float32(200.0)))
    g2 = _pro_gauss(random(s + np.float32(3.0)), random(s + np.float32(300.0)))
    return (g0 + g1 + g2) / np.float32(3.0)


def parse_dng_geometry(path: Path):
    with path.open("rb") as f, mmap.mmap(f.fileno(), 0, access=mmap.ACCESS_READ) as buf:
        endian, root, entries, _ = _tiff_root(buf)
        _, _, _, _, w, h, cfa, comp = _select_raw_ifd(buf, endian, root, entries)
        return w, h, cfa, comp, endian


def _ifd_ascii(buf, endian, tags, tag):
    typ, count, offset = tags.get(tag, (0, 0, 0))
    if typ != 2 or not 1 <= count <= 256:
        return ""
    if count <= 4:
        data = struct.pack(endian + "I", offset)[:count]
    elif 8 <= offset <= len(buf) - count:
        data = buf[offset:offset + count]
    else:
        return ""
    return " ".join(data.rstrip(b"\x00").decode("ascii", errors="replace").casefold().split())


def _is_find_x9_ultra(path: Path):
    with path.open("rb") as f, mmap.mmap(f.fileno(), 0, access=mmap.ACCESS_READ) as buf:
        endian, _, entries, _ = _tiff_root(buf)
        tags = {tag: (typ, count, val) for tag, typ, count, val in entries}
        make = _ifd_ascii(buf, endian, tags, 0x010F)
        model = _ifd_ascii(buf, endian, tags, 0x0110)
        unique = _ifd_ascii(buf, endian, tags, 0xC614)

    if make not in ("oppo", ""):
        return False
    if model in ("oppo find x9 ultra", "find x9 ultra", "pma110", "pma120"):
        return True
    return not model and unique in ("oppo find x9 ultra", "find x9 ultra", "pma110", "pma110-oppo-oppo", "pma120", "pma120-oppo-oppo")


def decode_dng_raw(path: Path, expected_w: int, expected_h: int) -> np.ndarray:
    errors = []
    try:
        import rawpy
        with rawpy.imread(str(path)) as raw:
            arr = np.array(raw.raw_image, dtype=np.uint16, order="C", copy=True)
        if arr.shape == (expected_h, expected_w):
            return arr
        errors.append(f"rawpy: 像素尺寸 {arr.shape} 与预期 {(expected_h, expected_w)} 不符")
    except MemoryError:
        raise
    except Exception as exc:
        errors.append(f"rawpy: {type(exc).__name__}: {exc}")

    try:
        import tifffile
        with tifffile.TiffFile(str(path)) as tif:
            pages = []
            for p in tif.pages:
                pages.append(p)
                if getattr(p, "subifds", None):
                    pages.extend(p.pages)
            for p in pages:
                tags = p.tags
                if 0x828E not in tags:
                    continue
                subfile = tags[0x00FE].value if 0x00FE in tags else 0
                photo = tags[0x0106].value if 0x0106 in tags else 32803
                if subfile != 0 or photo != 32803:
                    continue
                if p.shape == (expected_h, expected_w):
                    arr = p.asarray()
                    if arr.ndim == 2 and arr.shape == (expected_h, expected_w):
                        return np.ascontiguousarray(arr, dtype=np.uint16)
        errors.append("tifffile: 找不到匹配的 Bayer RAW 页面")
    except MemoryError:
        raise
    except Exception as exc:
        errors.append(f"tifffile: {type(exc).__name__}: {exc}")

    unproc = shutil.which("unprocessed_raw") or ("/opt/homebrew/bin/unprocessed_raw" if os.path.exists("/opt/homebrew/bin/unprocessed_raw") else None)
    if unproc:
        try:
            with tempfile.TemporaryDirectory() as td:
                src_link = os.path.join(td, "in.dng")
                os.symlink(os.path.abspath(path), src_link)
                subprocess.run([unproc, "-T", src_link], check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                tiff_path = Path(src_link + ".tiff")
                raw_bytes = expected_w * expected_h * 2
                with tiff_path.open("rb") as f, mmap.mmap(f.fileno(), 0, access=mmap.ACCESS_READ) as tbuf:
                    tendian, _, tents, _ = _tiff_root(tbuf)
                    ttags = {t: (k, n, v) for t, k, n, v in tents}
                    offs = _read_u32_array(tbuf, tendian, *ttags[0x0111])
                    cnts = _read_u32_array(tbuf, tendian, *ttags[0x0117])
                    if len(offs) != len(cnts):
                        raise ValueError("unprocessed_raw 输出的 TIFF 条带元数据异常")
                    chunks = []
                    for o, bc in zip(offs, cnts):
                        if o < 8 or o + bc > len(tbuf):
                            raise ValueError("unprocessed_raw 输出的 TIFF 条带偏移越界")
                        chunks.append(bytes(tbuf[o:o + bc]))
                    raw_buf = b"".join(chunks)
                    if len(raw_buf) != raw_bytes:
                        raise ValueError("unprocessed_raw 输出的像素字节数与尺寸不符")
                    arr = np.frombuffer(raw_buf, dtype=tendian + "u2").reshape(expected_h, expected_w).astype(np.uint16, copy=True)
                return arr
        except MemoryError:
            raise
        except Exception as exc:
            errors.append(f"unprocessed_raw: {type(exc).__name__}: {exc}")
    else:
        errors.append("unprocessed_raw: 未安装或不在 PATH 中")

    raise RuntimeError(
        "无法解码 DNG。请确认文件有效且已安装推荐依赖：\n"
        "  python3 -m pip install numpy rawpy\n"
        "解码器诊断：\n  " + "\n  ".join(errors)
    )



_OWNER = b"RawMaxCompact" + bytes(1)
_HEADER = struct.Struct("<8sBBBBIIfII8d32s32s")
_VERSION_MAGIC = b"RMAXBAY1"
_VERSION_MAGIC_V2 = b"RMAXBAY2"
_SIN_MODES_V2 = ("ieee32", "adreno840", "mali", "x7u_750")
_CFA_PATTERNS_V2 = ("RGGB", "GRBG", "GBRG", "BGGR")
_HEADER_V2 = struct.Struct("<8sBBBBBBHIIfIIII8d32s32s")
_MIN_HEADER_SIZE = min(_HEADER.size, _HEADER_V2.size)
_PRIVATE_TAG = 0xC634
_MAX_PIXELS = 1 << 26
_MAX_PAYLOAD = 280 * 1024 * 1024
_FRAME_MAGIC = b"RMAXAPP2"
_FRAME = struct.Struct("<8sQQI32s32s")


def _rename_no_replace(src: Path, dst: Path):
    if os.name == "nt":
        os.rename(src, dst)
        return
    libc = ctypes.CDLL(None, use_errno=True)
    a, b = os.fsencode(src), os.fsencode(dst)
    if sys.platform == "darwin" and hasattr(libc, "renamex_np"):
        rename = libc.renamex_np
        rename.argtypes = (ctypes.c_char_p, ctypes.c_char_p, ctypes.c_uint)
        result = rename(a, b, 4)
    elif sys.platform.startswith("linux") and hasattr(libc, "renameat2"):
        rename = libc.renameat2
        rename.argtypes = (ctypes.c_int, ctypes.c_char_p, ctypes.c_int, ctypes.c_char_p, ctypes.c_uint)
        result = rename(-100, a, -100, b, 1)
    else:
        result = -1
        ctypes.set_errno(errno.ENOTSUP)
    if result:
        error = ctypes.get_errno()
        if error in (errno.ENOTSUP, errno.ENOSYS, errno.EINVAL):
            raise OSError(error, "输出卷不支持安全写入，请用 -o 指定其他目录", str(dst))
        raise OSError(error, os.strerror(error), str(dst))


def _publish_new(path: Path, chunks, verify=None):
    with tempfile.NamedTemporaryFile(dir=path.parent, prefix=".rawmax-", suffix=".tmp", delete=False) as f:
        tmp_path = Path(f.name)
        try:
            for chunk in chunks:
                f.write(chunk)
            f.flush()
            os.fsync(f.fileno())
            f.close()
            if verify is not None:
                verify(tmp_path)
            try:
                os.link(tmp_path, path)
            except OSError as e:
                if e.errno not in (errno.EOPNOTSUPP, errno.EXDEV, errno.EPERM, getattr(errno, "ENOTSUP", errno.EOPNOTSUPP)):
                    raise
                _rename_no_replace(tmp_path, path)
        finally:
            tmp_path.unlink(missing_ok=True)


def _ifd_at(buf, endian, offset):
    if offset < 8 or offset + 2 > len(buf):
        raise ValueError("TIFF 目录偏移越界")
    n = struct.unpack_from(endian + "H", buf, offset)[0]
    if n > 4096 or offset + 2 + 12 * n + 4 > len(buf):
        raise ValueError("TIFF 目录长度异常")
    entries = [struct.unpack_from(endian + "HHII", buf, offset + 2 + 12 * i) for i in range(n)]
    return entries, struct.unpack_from(endian + "I", buf, offset + 2 + 12 * n)[0]


def _tiff_root(buf):
    endian = "<" if buf[:4] == b"II*\x00" else ">" if buf[:4] == b"MM\x00*" else None
    if endian is None:
        raise ValueError("仅支持经典 TIFF 格式的 DNG")
    offset = struct.unpack_from(endian + "I", buf, 4)[0]
    entries, next_ifd = _ifd_at(buf, endian, offset)
    return endian, offset, entries, next_ifd


def _private_entry(entries):
    hits = [e for e in entries if e[0] == _PRIVATE_TAG]
    if len(hits) > 1:
        raise ValueError("DNGPrivateData 标签重复")
    return hits[0] if hits else None


def _read_private(path, require=False):
    with path.open("rb") as f:
        with mmap.mmap(f.fileno(), 0, access=mmap.ACCESS_READ) as buf:
            endian, _, entries, _ = _tiff_root(buf)
            entry = _private_entry(entries)
            if not require:
                if entry is not None:
                    raise ValueError("文件已有 DNGPrivateData，不能覆盖")
                return None
            if entry is None:
                raise ValueError("缺少恢复数据，请使用本脚本处理后的 DNG")
            _, kind, n, at = entry
            if kind != 1 or not len(_OWNER) + _MIN_HEADER_SIZE + 32 <= n <= _MAX_PAYLOAD or at < 8 or at + n > len(buf):
                raise ValueError("DNGPrivateData 类型、长度或偏移有误")
            return bytes(buf[at:at + n])


def _cfa_sha(a):
    return hashlib.sha256(np.ascontiguousarray(a, dtype="<u2")).digest()


def _checked_zlib(payload, n):
    d = zlib.decompressobj()
    a = d.decompress(payload, n + 1)
    if len(a) != n or not d.eof or d.unused_data or d.unconsumed_tail:
        raise ValueError("恢复数据的 zlib 压缩流有误")
    return a


def _predicted_cfa(clean, shift, use_adreno, shot, read, field=None):
    if not np.any(shot) and not np.any(read):
        return clean.copy()
    h, w = clean.shape
    out = np.empty_like(clean)
    shot_2x2 = np.asarray(shot, dtype=np.float64).reshape(1, 2, 1, 2)
    read_2x2 = np.asarray(read, dtype=np.float64).reshape(1, 2, 1, 2)
    shift_f32 = np.float32(shift)
    strips = [(y0, min(h, y0 + 256)) for y0 in range(0, h, 256)]

    def _run_strip(yr):
        y0, y1 = yr
        rows = y1 - y0
        if field is not None:
            g = field[y0:y1]
        else:
            n = np.arange(y0 * w, y1 * w, dtype=np.int64)
            g = eval_field_chunk(n, shift_f32, use_adreno).reshape(rows, w)
        c = clean[y0:y1].astype(np.float32)
        yl = compute_y_lum(c).astype(np.float64).reshape(rows // 2, 2, w // 2, 2)
        amp = np.sqrt(shot_2x2 * yl + read_2x2).reshape(rows, w).astype(np.float32)
        out[y0:y1] = np.rint(np.clip(c + amp * g, 0, 65535)).astype(np.uint16)

    if len(strips) > 1 and _WORKERS > 1:
        with ThreadPoolExecutor(max_workers=_WORKERS) as pool:
            list(pool.map(_run_strip, strips))
    else:
        for yr in strips:
            _run_strip(yr)
    return out


def _pack_recovery(orig, clean, shift, use_adreno, shot, read, field=None):
    h, w = orig.shape
    _check_predictor(shift, (*shot.ravel(), *read.ravel()))
    guess = _predicted_cfa(clean, shift, use_adreno, shot, read, field=field)
    err = orig.astype(np.int32).ravel() - guess.astype(np.int32).ravel()
    mask = err != 0
    nz = err[mask]
    lo = nz.min(initial=0)
    hi = nz.max(initial=0)
    width = 1 if -128 <= lo and hi <= 127 else 2 if -32768 <= lo and hi <= 32767 else 4
    packed_mask = zlib.compress(np.packbits(mask, bitorder="little").tobytes(), 6)
    packed_values = zlib.compress(nz.astype(f"<i{width}").tobytes(), 6)
    hd = _HEADER.pack(_VERSION_MAGIC, 1, int(use_adreno), width, 0, w, h, float(shift),
                      len(packed_mask), len(packed_values), *shot.ravel(), *read.ravel(), _cfa_sha(clean), _cfa_sha(orig))
    data = _OWNER + hd + packed_mask + packed_values
    full_payload = data + hashlib.sha256(data).digest()
    key = (int(use_adreno), float(np.float32(shift)), *shot.ravel(), *read.ravel())
    verified = _unpack_recovery(full_payload, clean, cached=(key, guess))
    if not np.array_equal(verified, orig):
        raise RuntimeError("恢复数据写前回验失败：还原像素与原图不一致")
    return full_payload


def _check_predictor(shift, params):
    if not -2.0 <= shift <= 105.0 or any(not np.isfinite(x) or x < 0 for x in params):
        raise ValueError("恢复数据中的噪点估算参数无效")


def _split_recovery(data):
    if data.startswith(_OWNER + _FRAME_MAGIC):
        at = len(_OWNER)
        start = at + _FRAME.size
        if len(data) < start + len(_OWNER) + _MIN_HEADER_SIZE + 32:
            raise ValueError("恢复数据的文件边界记录不完整")
        return _FRAME.unpack_from(data, at)[1:], data[start:]
    return None, data


def _encode_uvarint_u64(vals: np.ndarray) -> bytes:
    """Vectorized canonical LEB128 uvarint encoder for values in [0, 2**28)."""
    v = np.asarray(vals, dtype=np.uint64)
    if v.size == 0:
        return b""
    if int(v.max()) >= (1 << 28):
        raise ValueError("uvarint 数值超出范围")
    b1 = v < 0x80
    if b1.all():
        return v.astype(np.uint8).tobytes()
    b2 = (~b1) & (v < 0x4000)
    b3 = (~b1) & (~b2) & (v < 0x200000)
    b4 = (~b1) & (~b2) & (~b3)
    lens = np.ones(v.size, dtype=np.int64) + (~b1) + (~b1 & ~b2) + b4
    buf = np.empty(int(lens.sum()), dtype=np.uint8)
    pos = np.empty(v.size, dtype=np.int64)
    pos[0] = 0
    if v.size > 1:
        np.cumsum(lens[:-1], out=pos[1:])
    if np.any(b1):
        buf[pos[b1]] = v[b1].astype(np.uint8)
    if np.any(b2):
        x, p = v[b2], pos[b2]
        buf[p] = ((x & 0x7F) | 0x80).astype(np.uint8)
        buf[p + 1] = (x >> 7).astype(np.uint8)
    if np.any(b3):
        x, p = v[b3], pos[b3]
        buf[p] = ((x & 0x7F) | 0x80).astype(np.uint8)
        buf[p + 1] = (((x >> 7) & 0x7F) | 0x80).astype(np.uint8)
        buf[p + 2] = (x >> 14).astype(np.uint8)
    if np.any(b4):
        x, p = v[b4], pos[b4]
        buf[p] = ((x & 0x7F) | 0x80).astype(np.uint8)
        buf[p + 1] = (((x >> 7) & 0x7F) | 0x80).astype(np.uint8)
        buf[p + 2] = (((x >> 14) & 0x7F) | 0x80).astype(np.uint8)
        buf[p + 3] = (x >> 21).astype(np.uint8)
    return buf.tobytes()


def _decode_uvarint_u64(buf, offset: int, count: int, max_bytes: int):
    """Vectorized canonical LEB128 uvarint decoder returning (uint64 array, next_offset)."""
    if count == 0:
        return np.empty(0, dtype=np.uint64), offset
    if offset >= len(buf):
        raise ValueError("恢复数据的变长编码流不完整")
    arr = np.frombuffer(buf, dtype=np.uint8, offset=offset)
    ends = np.flatnonzero(arr < 0x80)
    if ends.size < count:
        raise ValueError("恢复数据的变长编码条目不足")
    end_pos = ends[:count].astype(np.int64)
    start_pos = np.empty(count, dtype=np.int64)
    start_pos[0] = 0
    if count > 1:
        start_pos[1:] = end_pos[:-1] + 1
    lens = end_pos - start_pos + 1
    if int(lens.max()) > max_bytes:
        raise ValueError("恢复数据的变长编码长度超限")
    multi = lens > 1
    if np.any(multi) and np.any(arr[end_pos[multi]] == 0):
        raise ValueError("恢复数据包含非规范变长编码")
    vals = np.empty(count, dtype=np.uint64)
    m1 = lens == 1
    if np.any(m1):
        vals[m1] = arr[start_pos[m1]]
    m2 = lens == 2
    if np.any(m2):
        p = start_pos[m2]
        vals[m2] = (arr[p].astype(np.uint64) & 0x7F) | (arr[p + 1].astype(np.uint64) << 7)
    m3 = lens == 3
    if np.any(m3):
        p = start_pos[m3]
        vals[m3] = ((arr[p].astype(np.uint64) & 0x7F)
                    | ((arr[p + 1].astype(np.uint64) & 0x7F) << 7)
                    | (arr[p + 2].astype(np.uint64) << 14))
    m4 = lens == 4
    if np.any(m4):
        p = start_pos[m4]
        vals[m4] = ((arr[p].astype(np.uint64) & 0x7F)
                    | ((arr[p + 1].astype(np.uint64) & 0x7F) << 7)
                    | ((arr[p + 2].astype(np.uint64) & 0x7F) << 14)
                    | (arr[p + 3].astype(np.uint64) << 21))
    return vals, offset + int(end_pos[-1]) + 1


def _unpack_bits_checked(buf, offset: int, count: int, label: str):
    nbytes = (count + 7) // 8
    if offset + nbytes > len(buf):
        raise ValueError(f"{label}数据长度不足")
    if nbytes == 0:
        return np.empty(0, dtype=np.bool_), offset
    chunk = buf[offset:offset + nbytes]
    if count % 8 and chunk[-1] >> (count % 8):
        raise ValueError(f"{label}的填充位不为零")
    bits = np.unpackbits(np.frombuffer(chunk, dtype=np.uint8), bitorder="little", count=count).view(np.bool_)
    return bits, offset + nbytes


def _predicted_v2_cfa(clean, predictor, sin_mode, cfa, is_x7u, shift, params):
    """Deterministic forward predictor for v2 recovery across 3-channel RGB CFA and 2x2 Y_lum models."""
    p = np.asarray(params, dtype=np.float64)
    if not np.any(p):
        return clean.copy()
    h, w = clean.shape
    out = np.empty_like(clean)
    shift_f32 = np.float32(shift)
    workers = min(8, _WORKERS)

    if predictor == 0:
        shot_2x2 = p[:4].reshape(1, 2, 1, 2)
        read_2x2 = p[4:8].reshape(1, 2, 1, 2)
        strips = [(y0, min(h, y0 + 128)) for y0 in range(0, h, 128)]

        def _run_ylum(yr):
            y0, y1 = yr
            rows = y1 - y0
            f = _contiguous_gauss_gen(y0 * w, rows * w, shift_f32, sin_mode, deterministic=True).reshape(rows, w, 3)
            g = (f[..., 0] + f[..., 1]) + f[..., 2]
            c64 = clean[y0:y1].astype(np.float64)
            yl = compute_y_lum(c64).reshape(rows // 2, 2, w // 2, 2)
            amp = np.sqrt(shot_2x2 * yl + read_2x2).reshape(rows, w)
            out[y0:y1] = np.rint(np.clip(c64 + amp * g, 0.0, 65535.0)).astype(np.uint16)

        if len(strips) > 1 and workers > 1:
            with ThreadPoolExecutor(max_workers=workers) as pool:
                list(pool.map(_run_ylum, strips))
        else:
            for yr in strips:
                _run_ylum(yr)
        return out

    a0, a1, a2 = p[0] / 256.0, p[1] / 256.0, p[2] / 256.0
    b0, b1, b2 = p[3], p[4], p[5]
    strips = list(range(0, h, 96))

    def _run_rgb(y):
        end = min(y + 96, h)
        lo, hi = max(y - 6, 0), min(h, end + 6)
        if is_x7u:
            f = _strip_gauss_x7u(lo, hi, w, deterministic=True)
        else:
            f = _contiguous_gauss_gen(lo * w, (hi - lo) * w, shift_f32, sin_mode, deterministic=True).reshape(hi - lo, w, 3)
        rgb = _camera_rgb_cfa(clean[lo:hi].astype(np.float32), cfa).astype(np.float64)
        d0 = np.sqrt(rgb[..., 0] * a0 + b0) * f[..., 0]
        d1 = np.sqrt(rgb[..., 1] * a1 + b1) * f[..., 1]
        d2 = np.sqrt(rgb[..., 2] * a2 + b2) * f[..., 2]
        delta = (d0 + d1) + d2
        pred = np.rint(np.clip(clean[lo:hi].astype(np.float64) + delta, 0.0, 65535.0)).astype(np.uint16)
        out[y:end] = pred[y - lo:end - lo]

    if len(strips) > 1 and workers > 1:
        with ThreadPoolExecutor(max_workers=workers) as pool:
            list(pool.map(_run_rgb, strips))
    else:
        for y in strips:
            _run_rgb(y)
    return out


def _pack_recovery_v2(orig, clean, predictor, sin_mode, cfa, is_x7u, shift, params):
    h, w = orig.shape
    p = tuple(float(x) for x in params)
    if len(p) != 8:
        raise ValueError("恢复预测参数数量必须为 8")
    _check_predictor(float(shift), p)
    sin_id = _SIN_MODES_V2.index(sin_mode)
    cfa_id = _CFA_PATTERNS_V2.index(cfa)
    flags = 1 if is_x7u else 0
    shift_f32 = np.float32(shift)
    guess = _predicted_v2_cfa(clean, predictor, sin_mode, cfa, is_x7u, shift_f32, p)
    err = orig.astype(np.int32).ravel() - guess.astype(np.int32).ravel()
    nz_idx = np.flatnonzero(err)
    nz_count = int(nz_idx.size)
    nz_vals = err[nz_idx]
    is_pm1 = (nz_vals == 1) | (nz_vals == -1)
    esc_count = int(nz_count - int(np.count_nonzero(is_pm1)))

    sign_bytes = np.packbits((nz_vals[is_pm1] > 0).astype(np.uint8), bitorder="little").tobytes() if (nz_count - esc_count) else b""
    if esc_count:
        esc_flag_bytes = np.packbits((~is_pm1).astype(np.uint8), bitorder="little").tobytes()
        esc_v = nz_vals[~is_pm1].astype(np.int64)
        esc_zz = ((esc_v << 1) ^ (esc_v >> 63)).astype(np.uint64)
        esc_bytes = _encode_uvarint_u64(esc_zz)
    else:
        esc_flag_bytes = b""
        esc_bytes = b""
    val_tail = sign_bytes + esc_flag_bytes + esc_bytes

    total = w * h

    def _build_sparse():
        if nz_count:
            gaps = np.empty(nz_count, dtype=np.uint64)
            gaps[0] = nz_idx[0]
            if nz_count > 1:
                gaps[1:] = np.diff(nz_idx) - 1
            raw_buf = _encode_uvarint_u64(gaps) + val_tail
        else:
            raw_buf = b""
        return 0, len(raw_buf), zlib.compress(raw_buf, 6)

    def _build_dense():
        mask = err != 0
        raw_buf = np.packbits(mask, bitorder="little").tobytes() + val_tail
        return 1, len(raw_buf), zlib.compress(raw_buf, 6)

    if nz_count == 0 or nz_count * 20 < total:
        codec, raw_size, comp = _build_sparse()
    elif nz_count * 5 > total:
        codec, raw_size, comp = _build_dense()
    else:
        cand_s = _build_sparse()
        cand_d = _build_dense()
        codec, raw_size, comp = cand_s if len(cand_s[2]) <= len(cand_d[2]) else cand_d

    hd = _HEADER_V2.pack(
        _VERSION_MAGIC_V2, 2, predictor, sin_id, cfa_id, flags, codec, 0,
        w, h, float(shift_f32), nz_count, esc_count, raw_size, len(comp),
        *p, _cfa_sha(clean), _cfa_sha(orig),
    )
    data = _OWNER + hd + comp
    full_payload = data + hashlib.sha256(data).digest()
    key = (2, predictor, sin_id, cfa_id, flags, float(shift_f32), *p)
    verified = _unpack_recovery(full_payload, clean, cached=(key, guess))
    if not np.array_equal(verified, orig):
        raise RuntimeError("恢复数据写前回验失败：还原像素与原图不一致")
    return full_payload


def _recovery_fields_v2(data, clean):
    payload = memoryview(data)
    if len(data) < len(_OWNER) + _HEADER_V2.size + 32 or hashlib.sha256(payload[:-32]).digest() != data[-32:]:
        raise ValueError("恢复数据未通过 SHA-256 校验")
    (magic, version, predictor, sin_id, cfa_id, flags, codec, reserved,
     w, h, shift, nz_count, esc_count, raw_size, comp_size, *rest) = _HEADER_V2.unpack_from(data, len(_OWNER))
    params = rest[:8]
    clean_sha, orig_sha = rest[8], rest[9]
    if (magic != _VERSION_MAGIC_V2 or version != 2 or predictor not in (0, 1)
            or sin_id >= len(_SIN_MODES_V2) or cfa_id >= len(_CFA_PATTERNS_V2)
            or (flags & ~1) or codec not in (0, 1) or reserved
            or w < 4 or w % 2 or h < 2 or h % 2 or w * h > _MAX_PIXELS
            or clean.shape != (h, w)):
        raise ValueError("恢复数据的版本或图像尺寸不受支持")
    is_x7u = bool(flags & 1)
    if is_x7u and (predictor != 1 or sin_id != 3 or w not in _X7U_LAYOUTS):
        raise ValueError("恢复数据的 X7U 模型标记无效")
    if predictor == 0 and sin_id == 3:
        raise ValueError("恢复数据的预测器与正弦模型组合无效")
    _check_predictor(shift, params)
    if predictor == 1 and (params[6] != 0.0 or params[7] != 0.0):
        raise ValueError("恢复数据的三通道保留参数非零")
    if nz_count > w * h or esc_count > nz_count:
        raise ValueError("恢复数据的残差计数超出图像范围")
    beg = len(_OWNER) + _HEADER_V2.size
    if beg + comp_size + 32 != len(data):
        raise ValueError("恢复数据长度与记录不符")
    pm1_count = nz_count - esc_count
    sign_len = (pm1_count + 7) // 8
    esc_flag_len = (nz_count + 7) // 8 if esc_count else 0
    if codec == 0:
        min_raw = nz_count + sign_len + esc_flag_len + esc_count
        max_raw = 4 * nz_count + sign_len + esc_flag_len + 3 * esc_count
    else:
        mask_len = (w * h + 7) // 8
        min_raw = mask_len + sign_len + esc_flag_len + esc_count
        max_raw = mask_len + sign_len + esc_flag_len + 3 * esc_count
    if not min_raw <= raw_size <= min(max_raw, _MAX_PAYLOAD):
        raise ValueError("恢复数据的解压长度超出合理范围")
    if _cfa_sha(clean) != clean_sha:
        raise ValueError("处理后的 Bayer 数据未通过 SHA-256 校验")
    return (payload, beg, comp_size, raw_size, predictor, sin_id, cfa_id, flags, codec,
            w, h, shift, nz_count, esc_count, params, clean_sha, orig_sha)


def _recovery_fields(data, clean):
    _, data = _split_recovery(data)
    if not data.startswith(_OWNER):
        raise ValueError("无法识别 DNGPrivateData 中的数据")
    payload = memoryview(data)
    if len(data) < len(_OWNER) + _HEADER.size + 32 or hashlib.sha256(payload[:-32]).digest() != data[-32:]:
        raise ValueError("恢复数据未通过 SHA-256 校验")
    magic, version, adreno, width, reserved, w, h, shift, msize, vsize, *p = _HEADER.unpack_from(data, len(_OWNER))
    if (magic != _VERSION_MAGIC or version != 1 or adreno not in (0, 1) or width not in (1, 2, 4)
            or reserved or w < 4 or w % 2 or h < 2 or h % 2 or w * h > _MAX_PIXELS
            or clean.shape != (h, w)):
        raise ValueError("恢复数据的版本或图像尺寸不受支持")
    _check_predictor(shift, p[:8])
    beg = len(_OWNER) + _HEADER.size
    if beg + msize + vsize + 32 != len(data):
        raise ValueError("恢复数据长度与记录不符")
    if _cfa_sha(clean) != p[8]:
        raise ValueError("处理后的 Bayer 数据未通过 SHA-256 校验")
    return payload, beg, msize, adreno, width, w, h, shift, p


def _recovery_magic(data):
    _, body = _split_recovery(data)
    if not body.startswith(_OWNER) or len(body) < len(_OWNER) + 8:
        raise ValueError("无法识别 DNGPrivateData 中的数据")
    return body, body[len(_OWNER):len(_OWNER) + 8]


def _recovery_orig_sha(data, clean):
    body, magic = _recovery_magic(data)
    if magic == _VERSION_MAGIC_V2:
        return _recovery_fields_v2(body, clean)[-1]
    return _recovery_fields(data, clean)[-1][9]


def _unpack_recovery_v2(body, clean, cached=None):
    (payload, beg, comp_size, raw_size, predictor, sin_id, cfa_id, flags, codec,
     w, h, shift, nz_count, esc_count, params, _, orig_sha) = _recovery_fields_v2(body, clean)
    raw_buf = _checked_zlib(payload[beg:beg + comp_size], raw_size)
    pos = 0
    if codec == 0:
        gaps, pos = _decode_uvarint_u64(raw_buf, pos, nz_count, max_bytes=4)
        if nz_count:
            idx = np.cumsum(gaps + np.uint64(1), dtype=np.uint64) - np.uint64(1)
            if int(idx[-1]) >= w * h:
                raise ValueError("恢复数据的稀疏坐标越界")
        else:
            idx = np.empty(0, dtype=np.uint64)
        mask = None
    else:
        mask, pos = _unpack_bits_checked(raw_buf, pos, w * h, "校正位图")
        if int(np.count_nonzero(mask)) != nz_count:
            raise ValueError("校正位图与非零残差数量不符")
        idx = None

    pm1_count = nz_count - esc_count
    sign_bits, pos = _unpack_bits_checked(raw_buf, pos, pm1_count, "符号位图")
    pm1_vals = np.where(sign_bits, np.int32(1), np.int32(-1)) if pm1_count else np.empty(0, dtype=np.int32)
    if esc_count:
        is_esc, pos = _unpack_bits_checked(raw_buf, pos, nz_count, "逃逸位图")
        if int(np.count_nonzero(is_esc)) != esc_count:
            raise ValueError("逃逸位图与大残差数量不符")
        esc_zz, pos = _decode_uvarint_u64(raw_buf, pos, esc_count, max_bytes=3)
        esc_vals = ((esc_zz >> np.uint64(1)).astype(np.int64) ^ -(esc_zz & np.uint64(1)).astype(np.int64)).astype(np.int32)
        if np.any(np.abs(esc_vals) < 2) or np.any(np.abs(esc_vals) > 65535):
            raise ValueError("大残差数值超出合法范围")
        vals = np.empty(nz_count, dtype=np.int32)
        vals[~is_esc] = pm1_vals
        vals[is_esc] = esc_vals
    else:
        vals = pm1_vals
    if pos != raw_size:
        raise ValueError("恢复数据的残差流存在多余字节")

    if cached is None:
        guess = _predicted_v2_cfa(
            clean, predictor, _SIN_MODES_V2[sin_id], _CFA_PATTERNS_V2[cfa_id],
            bool(flags & 1), shift, params,
        )
    else:
        key, guess = cached
        expected_key = (2, predictor, sin_id, cfa_id, flags, float(np.float32(shift)), *params)
        if expected_key != key or guess.shape != clean.shape or guess.dtype != np.uint16:
            raise ValueError("恢复预测参数与写入记录不符")
    out = guess.astype(np.int32).ravel()
    if nz_count:
        if codec == 0:
            out[idx] += vals
        else:
            out[mask] += vals
        if out.min() < 0 or out.max() > 65535:
            raise ValueError("恢复后的像素值超出 0–65535")
    result = out.astype(np.uint16).reshape(h, w)
    if _cfa_sha(result) != orig_sha:
        raise ValueError("恢复后的 Bayer 数据未通过 SHA-256 校验，可能是浮点计算差异")
    return result


def _unpack_recovery(data, clean, cached=None):
    body, magic = _recovery_magic(data)
    if magic == _VERSION_MAGIC_V2:
        return _unpack_recovery_v2(body, clean, cached=cached)
    payload, beg, msize, adreno, width, w, h, shift, p = _recovery_fields(data, clean)
    mask_size = (w * h + 7) // 8
    mb = _checked_zlib(payload[beg:beg + msize], mask_size)
    if w * h % 8 and mb[-1] >> (w * h % 8):
        raise ValueError("校正位图的填充位不为零")
    mask = np.unpackbits(np.frombuffer(mb, dtype=np.uint8), bitorder="little", count=w * h).view(np.bool_)
    n = np.count_nonzero(mask)
    vb = _checked_zlib(payload[beg + msize:-32], n * width)
    vals = np.frombuffer(vb, dtype=f"<i{width}")
    if np.any(vals == 0) or np.any(vals < -65535) or np.any(vals > 65535):
        raise ValueError("校正值超出范围或与位图不符")
    if cached is None:
        guess = _predicted_cfa(clean, shift, bool(adreno), p[:4], p[4:8])
    else:
        key, guess = cached
        if (adreno, shift, *p[:8]) != key or guess.shape != clean.shape or guess.dtype != np.uint16:
            raise ValueError("恢复预测参数与写入记录不符")
    out = guess.astype(np.int32).ravel()
    out[mask] += vals
    if out.min() < 0 or out.max() > 65535:
        raise ValueError("恢复后的像素值超出 0–65535")
    result = out.astype(np.uint16).reshape(h, w)
    if _cfa_sha(result) != p[9]:
        raise ValueError("恢复后的 Bayer 数据未通过 SHA-256 校验，可能是浮点计算差异")
    return result


def _build_huffman_table(counts):
    items = [[int(counts[s]), [s]] for s in range(17) if counts[s] > 0]
    items.append([0, [17]])
    if len(items) == 1:
        items.append([0, [0]])
    heapq.heapify(items)
    lengths = [0] * 18
    while len(items) > 1:
        lo = heapq.heappop(items)
        hi = heapq.heappop(items)
        for s in lo[1]:
            lengths[s] += 1
        for s in hi[1]:
            lengths[s] += 1
        heapq.heappush(items, [lo[0] + hi[0], lo[1] + hi[1]])

    bits = [0] * 33
    for s in range(18):
        if lengths[s] > 0:
            bits[lengths[s]] += 1
    for i in range(32, 16, -1):
        while bits[i] > 0:
            j = i - 2
            while bits[j] == 0:
                j -= 1
            bits[i] -= 2
            bits[i - 1] += 1
            bits[j + 1] += 2
            bits[j] -= 1
    i = 16
    while bits[i] == 0:
        i -= 1
    bits[i] -= 1

    active = sorted([s for s in range(17) if counts[s] > 0], key=lambda s: (-counts[s], s))
    huff_len = np.zeros(17, dtype=np.uint8)
    huff_code = np.zeros(17, dtype=np.uint32)
    huffval = []
    code = 0
    idx = 0
    for length in range(1, 17):
        for _ in range(bits[length]):
            sym = active[idx]
            idx += 1
            huff_len[sym] = length
            huff_code[sym] = code
            huffval.append(sym)
            code += 1
        code <<= 1
    return bits[1:17], huffval, huff_len, huff_code


def encode_ljpeg92_bayer(raw: np.ndarray) -> bytes:
    h, w = raw.shape
    if raw.dtype != np.uint16 or w % 2 != 0:
        raise ValueError("LJPEG92 编码仅支持偶宽 uint16 Bayer 图像")

    pred = np.empty((h, w), dtype=np.int32)
    pred[:, 2:] = raw[:, :-2]
    pred[1:, :2] = raw[:-1, :2]
    pred[0, :2] = 32768
    diff = (raw.astype(np.int32) - pred) & 0xFFFF
    diff = np.where(diff >= 32768, diff - 65536, diff)

    abs_d = np.abs(diff)
    ssss = np.zeros(diff.shape, dtype=np.uint8)
    nz = abs_d > 0
    _, exp = np.frexp(abs_d[nz].astype(np.float32))
    ssss[nz] = exp.astype(np.uint8)
    counts0 = np.bincount(ssss[:, 0::2].ravel(), minlength=17)
    counts1 = np.bincount(ssss[:, 1::2].ravel(), minlength=17)
    bits0, hval0, hlen0, hcode0 = _build_huffman_table(counts0)
    bits1, hval1, hlen1, hcode1 = _build_huffman_table(counts1)

    sof3 = struct.pack(">HHBHHBBBBBBB",
                       0xFFC3, 8 + 3 * 2, 16, h, w // 2, 2,
                       1, 0x11, 0,
                       2, 0x11, 0)
    dht0_p = bytes([0x00]) + bytes(bits0) + bytes(hval0)
    dht1_p = bytes([0x01]) + bytes(bits1) + bytes(hval1)
    dht0 = struct.pack(">HH", 0xFFC4, 2 + len(dht0_p)) + dht0_p
    dht1 = struct.pack(">HH", 0xFFC4, 2 + len(dht1_p)) + dht1_p
    sos = struct.pack(">HHBBBBBBBB",
                      0xFFDA, 6 + 2 * 2, 2,
                      1, 0x00,
                      2, 0x10,
                      1, 0, 0)
    chunks_out = [b"\xFF\xD8" + sof3 + dht0 + dht1 + sos]

    carry_bits = 0
    carry_val = 0
    for y0 in range(0, h, 256):
        y1 = min(h, y0 + 256)
        d_c = diff[y0:y1].ravel()
        s_c = ssss[y0:y1].ravel()
        ex_len = np.where(s_c == 16, np.uint8(0), s_c)
        ex_val = np.where(d_c < 0, d_c + ((1 << ex_len.astype(np.int32)) - 1), d_c).astype(np.uint32)
        ex_val = np.where(ex_len == 0, np.uint32(0), ex_val)

        hl = np.empty(s_c.shape, dtype=np.uint8)
        hc = np.empty(s_c.shape, dtype=np.uint32)
        hl[0::2] = hlen0[s_c[0::2]]
        hl[1::2] = hlen1[s_c[1::2]]
        hc[0::2] = hcode0[s_c[0::2]]
        hc[1::2] = hcode1[s_c[1::2]]
        nbits = (hl + ex_len).astype(np.int64)
        code = (hc.astype(np.uint64) << ex_len.astype(np.uint64)) | ex_val.astype(np.uint64)

        bit_end = np.cumsum(nbits, dtype=np.int64) + carry_bits
        bit_start = bit_end - nbits
        total_bits = int(bit_end[-1])

        w0 = bit_start >> 5
        off = (bit_start & 31).astype(np.uint64)
        shifted = code << (np.uint64(64) - off - nbits.astype(np.uint64))
        hi32 = (shifted >> np.uint64(32)).astype(np.float64)
        lo32 = (shifted & np.uint64(0xFFFFFFFF)).astype(np.float64)

        n_words = (total_bits + 31) // 32 + 1
        words = np.bincount(w0, weights=hi32, minlength=n_words)
        words += np.bincount(w0 + 1, weights=lo32, minlength=n_words)
        words_u32 = words.astype(np.uint32)
        if carry_bits > 0:
            words_u32[0] |= np.uint32(carry_val << (32 - carry_bits))

        full_words = total_bits // 32
        rem_bits = total_bits & 31
        if rem_bits > 0:
            carry_val = int(words_u32[full_words]) >> (32 - rem_bits)
            carry_bits = rem_bits
        else:
            carry_val = 0
            carry_bits = 0

        raw_b = words_u32[:full_words].astype(">u4").view(np.uint8)
        ff_idx = np.flatnonzero(raw_b == 0xFF)
        if ff_idx.size > 0:
            out_b = np.empty(raw_b.size + ff_idx.size, dtype=np.uint8)
            inc = np.zeros(raw_b.size, dtype=np.int32)
            inc[ff_idx] = 1
            pos = np.arange(raw_b.size, dtype=np.int32) + np.cumsum(inc) - inc
            out_b[pos] = raw_b
            out_b[ff_idx + np.arange(1, ff_idx.size + 1, dtype=np.int32)] = 0x00
            chunks_out.append(out_b.tobytes())
        else:
            chunks_out.append(raw_b.tobytes())

    if carry_bits > 0:
        pad = (8 - (carry_bits & 7)) & 7
        val = (carry_val << pad) | ((1 << pad) - 1)
        tail = val.to_bytes((carry_bits + pad) // 8, "big")
        chunks_out.append(tail.replace(b"\xFF", b"\xFF\x00"))

    chunks_out.append(b"\xFF\xD9")
    return b"".join(chunks_out)


def _read_u32_array(buf, endian, typ, cnt, val):
    if typ not in (3, 4, 13) or cnt < 1 or cnt > 4096:
        raise ValueError("TIFF 整数字段的类型或数量无效")
    code = "H" if typ == 3 else "I"
    size = struct.calcsize(code) * cnt
    if size <= 4:
        return struct.unpack_from(endian + f"{cnt}{code}", struct.pack(endian + "I", val))
    if val < 8 or val + size > len(buf):
        raise ValueError("TIFF 整数数组偏移越界")
    return struct.unpack_from(endian + f"{cnt}{code}", buf, val)


def _ifd_int(buf, endian, tags, key, default):
    if key not in tags:
        return default
    typ, cnt, val = tags[key]
    if cnt != 1:
        raise ValueError(f"TIFF 标签 0x{key:04X} 不是单个整数")
    return _read_u32_array(buf, endian, typ, cnt, val)[0]


def _select_raw_ifd(buf, endian, root, entries):
    root_tags = {t: (k, n, v) for t, k, n, v in entries}
    children = _read_u32_array(buf, endian, *root_tags[0x014A]) if 0x014A in root_tags else ()
    found = []
    for index, off in enumerate((root, *children), -1):
        e, nxt = _ifd_at(buf, endian, off)
        tags = {t: (k, n, v) for t, k, n, v in e}
        if 0x828E not in tags or _ifd_int(buf, endian, tags, 0x0106, 32803) != 32803:
            continue
        if _ifd_int(buf, endian, tags, 0x00FE, 0) != 0:
            continue
        w = _ifd_int(buf, endian, tags, 0x0100, 0)
        h = _ifd_int(buf, endian, tags, 0x0101, 0)
        k, n, v = tags[0x828E]
        if k != 1 or n != 4 or w < 1 or h < 1:
            continue
        pat = struct.pack(endian + "I", v)
        if sorted(pat) != [0, 1, 1, 2]:
            continue
        if _ifd_int(buf, endian, tags, 0x0115, 1) != 1 or _ifd_int(buf, endian, tags, 0x0102, 16) != 16:
            continue
        if _ifd_int(buf, endian, tags, 0x0153, 1) != 1:
            continue
        cfa = "".join("RGB"[x] for x in pat)
        comp = _ifd_int(buf, endian, tags, 0x0103, 1)
        found.append((children, index, e, nxt, w, h, cfa, comp))
    if len(found) != 1:
        raise ValueError("找不到唯一的 16 位 Bayer RAW 目录")
    return found[0]


def _buffer_sha(buf, zero_at=None):
    digest = hashlib.sha256()
    with memoryview(buf) as view:
        if zero_at is None:
            digest.update(view)
        else:
            digest.update(view[:zero_at])
            digest.update(bytes(32))
            digest.update(view[zero_at + 32:])
    return digest.digest()


def _verified_original(src_path, frame):
    if frame is None:
        return None
    original_size, full_size, old_ifd, original_sha, full_sha = frame
    with src_path.open("rb") as f, mmap.mmap(f.fileno(), 0, access=mmap.ACCESS_READ) as buf:
        endian, root, entries, _ = _tiff_root(buf)
        entry = _private_entry(entries)
        if entry is None:
            return None
        _, _, n, at = entry
        sha_at = at + len(_OWNER) + _FRAME.size - 32
        if (full_size != len(buf) or not 8 <= old_ifd < original_size <= at
                or root < original_size or not at + n <= full_size
                or not sha_at + 32 <= at + n or _buffer_sha(buf, sha_at) != full_sha):
            return None
        original = bytearray(buf[:original_size])
    struct.pack_into(endian + "I", original, 4, old_ifd)
    return original if _buffer_sha(original) == original_sha else None


def _pixel_verifier(w, h, expected):
    def verify(path):
        if _cfa_sha(decode_dng_raw(path, w, h)) != expected:
            raise ValueError("写出的 Bayer 像素校验失败，未保存文件")
    return verify


def restore_original(src_path, dst_path):
    data = _read_private(src_path, require=True)
    w, h, _, _, _ = parse_dng_geometry(src_path)
    if not 0 < w * h <= _MAX_PIXELS:
        raise ValueError("图像尺寸无效或超出恢复上限")
    clean = decode_dng_raw(src_path, w, h)
    orig_sha = _recovery_orig_sha(data, clean)
    frame, _ = _split_recovery(data)
    original = _verified_original(src_path, frame)
    verify = _pixel_verifier(w, h, orig_sha)
    if original is not None:
        _publish_new(dst_path, (original,), verify)
        return True
    raw = _unpack_recovery(data, clean)
    write_compact_dng(src_path, dst_path, raw, None, restoring=True, compress=True, verify=True)
    return False


def encode_ljpeg92_tiled(raw: np.ndarray, tile_w: int = 256, tile_h: int = 256) -> list:
    h, w = raw.shape
    coords = [(y0, x0) for y0 in range(0, h, tile_h) for x0 in range(0, w, tile_w)]

    def _enc_one(yx):
        y0, x0 = yx
        sub = raw[y0:y0 + tile_h, x0:x0 + tile_w]
        if sub.shape != (tile_h, tile_w):
            padded = np.zeros((tile_h, tile_w), dtype=np.uint16)
            padded[:sub.shape[0], :sub.shape[1]] = sub
            sub = padded
        return encode_ljpeg92_bayer(sub)

    if len(coords) > 1 and _WORKERS > 1:
        with ThreadPoolExecutor(max_workers=_WORKERS) as pool:
            return list(pool.map(_enc_one, coords))
    return [_enc_one(yx) for yx in coords]


def write_compact_dng(src_path: Path, dst_path: Path, clean_u16: np.ndarray, payload,
                      restoring=False, compress=True, verify=False):
    h, w = clean_u16.shape
    buf = bytearray(src_path.read_bytes())
    endian, root, root_entries, root_next = _tiff_root(buf)
    existing = _private_entry(root_entries)
    if restoring:
        if existing is None:
            raise ValueError("缺少恢复数据")
    elif existing is not None:
        raise ValueError("文件已有 DNGPrivateData，不能覆盖")
    children, raw_index, raw_entries, raw_next, rw, rh, _, _ = _select_raw_ifd(buf, endian, root, root_entries)
    if (w, h) != (rw, rh):
        raise ValueError("Bayer 图像尺寸与 RAW 目录不符")

    def align(n):
        buf.extend(bytes((-len(buf)) % n))

    def add_ifd(entries, nxt):
        align(4)
        offset = len(buf)
        buf.extend(struct.pack(endian + "H", len(entries)))
        for t, k, n, v in sorted(entries):
            buf.extend(struct.pack(endian + "HHII", t, k, n, v))
        buf.extend(struct.pack(endian + "I", nxt))
        return offset

    def array_tag(tag, values):
        if len(values) == 1:
            return tag, 4, 1, values[0]
        align(4)
        offset = len(buf)
        buf.extend(struct.pack(endian + f"{len(values)}I", *values))
        return tag, 4, len(values), offset

    drop_raw = {0x0103, 0x0111, 0x0116, 0x0117, 0x0142, 0x0143, 0x0144, 0x0145, 0x015B,
                0xC71C, 0xC71E, 0xC71F, 0xC7A7}
    cut = _compact_prefix_end(buf, endian, root, root_entries, root_next,
                              children, raw_index, raw_entries, raw_next,
                              drop_raw, existing, restoring)
    if cut is not None:
        del buf[cut:]

    priv = None
    if payload is not None:
        align(4)
        at = len(buf)
        buf.extend(payload)
        n = len(buf) - at
        if n > _MAX_PAYLOAD:
            raise ValueError("恢复数据超过大小限制")
        priv = (_PRIVATE_TAG, 1, n, at)

    align(16)
    image_tags = []
    if compress:
        tile_w = tile_h = 256
        tiles = encode_ljpeg92_tiled(clean_u16, tile_w, tile_h)
        offsets, counts = [], []
        for tile in tiles:
            offsets.append(len(buf))
            counts.append(len(tile))
            buf.extend(tile)
        image_tags.extend(((0x0142, 4, 1, tile_w), (0x0143, 4, 1, tile_h),
                           array_tag(0x0144, offsets), array_tag(0x0145, counts)))
    else:
        offset = len(buf)
        pixels = clean_u16.astype(endian + "u2", copy=False).tobytes()
        buf.extend(pixels)
        image_tags.extend(((0x0111, 4, 1, offset), (0x0116, 4, 1, h), (0x0117, 4, 1, len(pixels))))
    code = 7 if compress else 1
    image_tags.append((0x0103, 3, 1, code if endian == "<" else code << 16))
    drop_raw = {0x0103, 0x0111, 0x0116, 0x0117, 0x0142, 0x0143, 0x0144, 0x0145, 0x015B,
                0xC71C, 0xC71E, 0xC71F, 0xC7A7}
    new_raw = [e for e in raw_entries if e[0] not in drop_raw and not (raw_index == -1 and e[0] == _PRIVATE_TAG)]
    new_raw.extend(image_tags)
    if raw_index == -1 and priv is not None:
        new_raw.append(priv)
    new_raw_off = add_ifd(new_raw, raw_next)

    new_root_off = new_raw_off
    if raw_index != -1:
        new_children = list(children)
        new_children[raw_index] = new_raw_off
        new_root = [e for e in root_entries if e[0] not in (0x014A, 0xC71C, 0xC7A7, _PRIVATE_TAG)]
        new_root.append(array_tag(0x014A, new_children))
        if priv is not None:
            new_root.append(priv)
        new_root_off = add_ifd(new_root, root_next)
    struct.pack_into(endian + "I", buf, 4, new_root_off)

    _publish_new(dst_path, (buf,), _pixel_verifier(w, h, _cfa_sha(clean_u16)) if verify else None)


def _rescore_coarse_shifts(q_range, scores, evaluate):
    # For finite RAW windows (up to 128 × 4096), native uses double/float2 sums over
    # 256 lanes and a float32 result. Leave margin for the float32 products, normalizer
    # and quotient. Exact scores within one error bound of the same score can differ
    # by twice that bound. Falling outside the bound triggers the full reference scan.
    err = 8e-6
    scores = np.asarray(scores, dtype=np.float64)
    if (scores.shape != (len(q_range),) or not scores.size
            or not np.all(np.isfinite(scores)) or np.any(np.abs(scores) > 1.0 + err)):
        return None
    keep = np.flatnonzero(scores + err >= scores.max() - err)
    results = [evaluate(q_range[i]) for i in keep]
    if any(not math.isfinite(r) or abs(r - scores[i]) > err for i, (_, r) in zip(keep, results)):
        return None
    return results


def detect_exact_shift(orig: np.ndarray, noise_fn=None) -> tuple:

    coarse_fn = _std_noise_s if noise_fn is None else noise_fn
    H, W = orig.shape
    shifts = []
    corrs = []
    if H * W < (1 << 23) + 32 * W:
        return 0.0, 1.0, [0, 0, 0], [0.0, 0.0, 0.0]
    band_specs = [
        (1, 23, range(0, 104, 1)),
        (2, 24, range(0, 104, 2)),
        (4, 25, range(0, 104, 4)),
    ]
    for pitch, oct_e, q_range in band_specs:
        lo_y = (1 << oct_e) // W + 2
        hi_y = min(H - 2, (1 << (oct_e + 1)) // W - 2)
        if hi_y - lo_y < 32:
            shifts.append(0)
            corrs.append(0.0)
            continue
        win = min(128, hi_y - lo_y)
        y0 = (lo_y + hi_y - win) // 2
        y1 = y0 + win
        x0 = max(0, (W - 4096) // 2)
        x1 = min(W, x0 + 4096)
        patch = orig[y0:y1, x0:x1].astype(np.float32)
        dy = patch[2:, :] - patch[:-2, :]
        cap = np.median(np.abs(dy)) * 5.0 + 5.0
        dy = np.clip(dy, -cap, cap)
        dy_norm = math.sqrt(float(np.sum(dy.astype(np.float64) ** 2))) + 1e-8
        if dy_norm == 1e-8:
            shifts.append(q_range[0])
            corrs.append(0.0)
            continue

        yy = np.arange(y0, y1, dtype=np.int64)[:, None]
        xx = np.arange(x0, x1, dtype=np.int64)[None, :]
        n_grid = (yy * W + xx).astype(np.float32)

        left = n_grid[:, :1].astype(np.int64)
        high = (n_grid[:, -1:] + np.float32(q_range[-1])).astype(np.int64)
        span = int(np.max(high - left)) + 1
        width = (span + 63) // 64 * 64
        coarse_field = coarse_fn((left + np.arange(width, dtype=np.int64)).astype(np.float32))
        row_index = np.arange(y1 - y0)[:, None]

        ulp = max(1, int(np.spacing(np.float32(high.max()))))
        slide = pitch % ulp == 0 and (ulp == 1 or W % (2 * ulp) == 0)
        if slide and ulp > 1:
            slide = np.spacing(n_grid[0, 0]) == np.spacing(np.float32(high.max()))
        if slide:
            coarse_df = coarse_field[2:, :] - coarse_field[:-2, :]
            col = n_grid[0].astype(np.int64) - left[0, 0]

        def _eval_q(q):
            if not slide:
                shifted = (n_grid + np.float32(q)).astype(np.int64)
                f = coarse_field[row_index, shifted - left]
                df = f[2:, :] - f[:-2, :]
            elif ulp == 1:
                df = coarse_df[:, q:q + x1 - x0]
            else:
                df = np.take(coarse_df, col + q, axis=1)
            return q, float(np.sum(dy * df, dtype=np.float64) / (dy_norm * (math.sqrt(float(np.sum(df * df, dtype=np.float64))) + 1e-8)))

        q_results = None
        if slide:
            lib = _get_metal_lib()
            if lib is not None:
                dy_c = np.ascontiguousarray(dy, dtype=np.float32)
                df_c = np.ascontiguousarray(coarse_df, dtype=np.float32)
                col_c = np.ascontiguousarray(col, dtype=np.int32)
                qs_c = np.ascontiguousarray(list(q_range), dtype=np.int32)
                out_c = np.empty(qs_c.size, dtype=np.float32)
                if lib.rm_batch_shift_corr(
                    dy_c.ctypes.data, df_c.ctypes.data, col_c.ctypes.data,
                    dy_c.shape[0], dy_c.shape[1], df_c.shape[1],
                    qs_c.ctypes.data, qs_c.size, 1 if ulp == 1 else 0,
                    ctypes.c_float(float(dy_norm)), out_c.ctypes.data,
                ):
                    q_results = _rescore_coarse_shifts(q_range, out_c, _eval_q)

        if q_results is None:
            if _WORKERS > 1:
                with ThreadPoolExecutor(max_workers=_WORKERS) as pool:
                    q_results = list(pool.map(_eval_q, q_range))
            else:
                q_results = [_eval_q(q) for q in q_range]
        best_q, best_r = 0, -1.0
        for q, r in q_results:
            if r > best_r:
                best_r, best_q = r, q
        shifts.append(best_q)
        corrs.append(best_r)

    if corrs[0] >= 0.08:
        s_est = float(shifts[0])
    elif corrs[1] >= 0.08:
        s_est = float(shifts[1])
    elif corrs[2] >= 0.08:
        s_est = float(shifts[2])
    else:
        return float(shifts[0]), 1.0, shifts, corrs
    fine_ulp = 1.0


    for e in range(22, 14, -1):
        ulp = float(2.0 ** (e - 23))
        y_lo = max(0, (1 << e) // W)
        y_hi = min(H, (1 << (e + 1)) // W)
        if y_hi - y_lo < 4:
            continue
        if y_hi - y_lo > 128:
            mid = (y_lo + y_hi) // 2
            y_lo, y_hi = mid - 64, mid + 64
        patch = orig[y_lo:y_hi, :]
        dy = patch[2:, :] - patch[:-2, :]
        cap = np.median(np.abs(dy)) * 5.0 + 5.0
        dy = np.clip(dy, -cap, cap)
        dy_norm = math.sqrt(float(np.sum(dy.astype(np.float64) ** 2))) + 1e-8

        yy = np.arange(y_lo, y_hi, dtype=np.int64)[:, None]
        xx = np.arange(W, dtype=np.int64)[None, :]
        n_f32 = (yy * W + xx).astype(np.float32)

        best_s, best_r = s_est, -1.0
        r_vals = []
        for k in (-2, -1, 0, 1, 2):
            cand = float(np.float32(s_est + k * ulp))
            f = coarse_fn(n_f32 + np.float32(cand))
            df = f[2:, :] - f[:-2, :]
            r = float(np.sum(dy * df, dtype=np.float64) / (dy_norm * (math.sqrt(float(np.sum(df * df, dtype=np.float64))) + 1e-8)))
            r_vals.append(r)
            if r > best_r:
                best_r, best_s = r, cand
        r_sorted = sorted(r_vals, reverse=True)
        if best_r > 0.10 and (best_r - r_sorted[1]) > 0.02:
            s_est = best_s
            fine_ulp = ulp
        else:
            break


    top_rows = min(H, max(8, (32768 + W - 1) // W))
    if fine_ulp <= 0.005 and top_rows * W >= 32768:
        flat_top = orig[:top_rows, :].ravel()

        n_chk = np.arange(16384, 32768, dtype=np.int64).astype(np.float32)
        seg_chk = flat_top[16384:32768]
        dx_chk = seg_chk[2:] - seg_chk[:-2]
        cap_chk = np.median(np.abs(dx_chk)) * 5.0 + 5.0
        dx_chk = np.clip(dx_chk, -cap_chk, cap_chk)
        dx_chk_n = math.sqrt(float(np.sum(dx_chk.astype(np.float64) ** 2))) + 1e-8
        def _corr_chk(fn):
            f = fn(n_chk + np.float32(s_est))
            df = f[2:] - f[:-2]
            return float(np.sum(dx_chk * df, dtype=np.float64) / (dx_chk_n * (math.sqrt(float(np.sum(df * df, dtype=np.float64))) + 1e-8)))
        noise_fn = (_adreno_noise_s if _corr_chk(_adreno_noise_s) >= _corr_chk(_std_noise_s) else _std_noise_s) if noise_fn is None else noise_fn

        for e in range(14, 4, -1):
            ulp = float(2.0 ** (e - 23))
            n0, n1 = (1 << e), (1 << (e + 1))
            if n1 > flat_top.size:
                continue
            seg = flat_top[n0:n1]
            dx = seg[2:] - seg[:-2]
            cap = np.median(np.abs(dx)) * 5.0 + 5.0
            dx = np.clip(dx, -cap, cap)
            dx_norm = math.sqrt(float(np.sum(dx.astype(np.float64) ** 2))) + 1e-8
            n_f32 = np.arange(n0, n1, dtype=np.int64).astype(np.float32)

            best_s, best_r = s_est, -1.0
            r_vals = []
            for k in (-2, -1, 0, 1, 2):
                cand = float(np.float32(s_est + k * ulp))
                f = noise_fn(n_f32 + np.float32(cand))
                df = f[2:] - f[:-2]
                r = float(np.sum(dx * df, dtype=np.float64) / (dx_norm * (math.sqrt(float(np.sum(df * df, dtype=np.float64))) + 1e-8)))
                r_vals.append(r)
                if r > best_r:
                    best_r, best_s = r, cand
            r_sorted = sorted(r_vals, reverse=True)
            if best_r > 0.10 and (best_r - r_sorted[1]) > 0.02:
                s_est = best_s
                fine_ulp = ulp
            else:
                break

    return s_est, fine_ulp, shifts, corrs


def eval_field_chunk(n_int: np.ndarray, shift_f32: np.float32, use_adreno: bool) -> np.ndarray:

    t = n_int.astype(np.float32) + shift_f32
    if use_adreno:
        return _adreno_noise_s(t)
    return _std_noise_s(t)


def decide_use_adreno(orig: np.ndarray, shift_f32: np.float32) -> tuple:

    H, W = orig.shape
    gains = []
    y_bands = (512, 1400, 2240, 3220, 4900) if H >= 5000 else tuple(
        sorted({int(round(H * frac)) for frac in (0.10, 0.25, 0.45, 0.65, 0.85) if 16 <= int(round(H * frac)) <= H - 66})
    )
    for y0 in y_bands:
        if y0 + 64 >= H:
            continue
        x0 = max(0, (W - 2048) // 2)
        x1 = min(W, x0 + 2048)
        patch = orig[y0:y0 + 64, x0:x1].astype(np.float32)
        dy = patch[2:, :] - patch[:-2, :]
        cap = np.median(np.abs(dy)) * 4.0 + 4.0
        dy = np.clip(dy, -cap, cap)
        dy_n = math.sqrt(float(np.sum(dy * dy, dtype=np.float64))) + 1e-8

        yy = np.arange(y0, y0 + 64, dtype=np.int64)[:, None]
        xx = np.arange(x0, x1, dtype=np.int64)[None, :]
        n = yy * W + xx
        f_ref = eval_field_chunk(n, shift_f32, False)
        f_adreno = eval_field_chunk(n, shift_f32, True)

        def score(f):
            df = f[2:, :] - f[:-2, :]
            return float(np.sum(dy * df, dtype=np.float64) / (dy_n * (math.sqrt(float(np.sum(df * df, dtype=np.float64))) + 1e-8)))

        r_ref = score(f_ref)
        r_adreno = score(f_adreno)
        if r_ref > 0.12:
            gains.append(r_adreno - r_ref)

    if len(gains) >= 2 and sum(g > 0.002 for g in gains) >= 2 and min(gains) > -0.01 and float(np.mean(gains)) > 0.003:
        return True, float(np.mean(gains))
    return False, float(np.mean(gains)) if gains else 0.0


def compute_y_lum(img: np.ndarray) -> np.ndarray:
    c00 = img[0::2, 0::2]
    c01 = img[0::2, 1::2]
    c10 = img[1::2, 0::2]
    c11 = img[1::2, 1::2]
    Y_q = (c00 + 0.5 * (c01 + c10) + c11) / 3.0
    return np.repeat(np.repeat(Y_q, 2, axis=0), 2, axis=1)


def fit_global_amp(orig: np.ndarray, Y_lum: np.ndarray, field: np.ndarray, cfa: str, cache=None):

    H, W = orig.shape
    y_fit0 = min(2048, H // 3)
    y_fit0 -= (y_fit0 % 2)

    edges = np.array([10, 100, 250, 500, 1000, 2000, 4000, 8000, 12000, 18000, 28000, 45000], dtype=np.float64)
    shot_2x2 = np.zeros((2, 2), dtype=np.float64)
    read_2x2 = np.zeros((2, 2), dtype=np.float64)

    def _fit_ch(yoxo):
        yo, xo = yoxo
        op = orig[y_fit0 + yo::2, xo::2]
        lp = Y_lum[y_fit0 + yo::2, xo::2]
        if cache is not None and yoxo in cache:
            keep, do_v, df_v = cache[yoxo]
        else:
            fp = field[y_fit0 + yo::2, xo::2]
            do = op[1:, :] - op[:-1, :]
            keep = (op[1:, :] > 10) & (op[:-1, :] > 10) & (np.abs(do) < 600.0)
            do_v = do[keep]
            df_v = (fp[1:, :] - fp[:-1, :])[keep]
            if cache is not None:
                cache[yoxo] = (keep, do_v, df_v)
        ym_v = 0.5 * (lp[1:, :] + lp[:-1, :])[keep].astype(np.float64)
        bins = np.searchsorted(edges, ym_v, side="right")
        counts = np.bincount(bins, minlength=len(edges) + 1)
        xs, a2s = [], []
        for b in range(1, len(edges)):
            if counts[b] >= 1500:
                m = bins == b
                d_o = do_v[m].astype(np.float64)
                d_f = df_v[m].astype(np.float64)
                num = float(np.sum(d_o * d_f))
                den = float(np.sum(d_f * d_f))
                if den > 0 and num > 0:
                    xs.append(float(np.median(ym_v[m])))
                    a2s.append((num / den) ** 2)
        if len(xs) >= 2:
            xs_a, a2_a = np.array(xs), np.array(a2s)
            slopes = [(a2_a[j] - a2_a[i]) / (xs_a[j] - xs_a[i])
                      for i in range(len(xs_a)) for j in range(i + 1, len(xs_a))
                      if xs_a[j] - xs_a[i] > 150.0]
            sc = max(float(np.median(slopes)) if slopes else 0.05, 0.0)
            low_m = xs_a < 1500.0
            rc = float(np.median(a2_a[low_m] - sc * xs_a[low_m])) if low_m.any() else float(np.median(a2_a - sc * xs_a))
            rc = max(rc, 1.0)
        elif len(xs) == 1:
            sc, rc = 0.03, max(a2s[0], 1.0)
        else:
            sc, rc = 0.05, 150.0
        return yo, xo, sc, rc

    ch_coords = [(0, 0), (0, 1), (1, 0), (1, 1)]
    if _WORKERS > 1:
        with ThreadPoolExecutor(max_workers=min(4, _WORKERS)) as pool:
            ch_res = list(pool.map(_fit_ch, ch_coords))
    else:
        ch_res = [_fit_ch(c) for c in ch_coords]
    for yo, xo, sc, rc in ch_res:
        shot_2x2[yo, xo] = sc
        read_2x2[yo, xo] = rc

    g_pos = [(i // 2, i % 2) for i, ch in enumerate(cfa) if ch == "G"]
    if len(g_pos) == 2:
        (r0, c0), (r1, c1) = g_pos
        s_g = 0.5 * (shot_2x2[r0, c0] + shot_2x2[r1, c1])
        r_g = 0.5 * (read_2x2[r0, c0] + read_2x2[r1, c1])
        shot_2x2[r0, c0] = shot_2x2[r1, c1] = s_g
        read_2x2[r0, c0] = read_2x2[r1, c1] = r_g

    return shot_2x2, read_2x2


def _bayer_rgb(b, cfa):
    planes = [b[i//2::2, i%2::2] for i in range(4)]
    green = [planes[i] for i, ch in enumerate(cfa) if ch == "G"]
    return np.stack((planes[cfa.index("R")], (green[0] + green[1]) * 0.5,
                     planes[cfa.index("B")]), axis=-1)


def _rgb_field(n, shift, use_adreno):
    # RGB refinement runs only for the X9 Ultra in this script.
    random = _pro_random_840 if use_adreno else _pro_random
    s = n.astype(np.float32) + shift
    return np.stack([_pro_gauss(random(s + np.float32(i)),
                               random(s + np.float32(i * 100))) / np.float32(3)
                     for i in (1, 2, 3)], axis=-1)


def _rgb_blend(c):
    luma = (c[..., 0] + c[..., 1] + c[..., 2]) / 3
    t = np.clip((luma - 320) / 448, 0, 1)
    return 1 - t*t*(3-2*t)


def _rgb_observations(orig, base, cfa, shift, use_adreno, y0, y1, axes):
    h, w = orig.shape
    rng = np.random.default_rng(42)
    slices = []
    for y in range(y0, y1 - 3, 32):
        last = min(y+32, y1-2)
        yy, xx = np.meshgrid(np.arange(y, last), np.arange(0, w-2, 11), indexing="ij")
        xx = np.minimum(xx + rng.integers(0, 11, xx.shape), w-3)
        yy, xx = yy.ravel(), xx.ravel()
        rgb = _bayer_rgb(base[y:last+2], cfa)
        c0 = rgb[(yy-y)//2, xx//2]
        a0 = orig[yy, xx].astype(np.float32)
        b0 = base[yy, xx].astype(np.float32)
        for axis in axes:
            y2, x2 = (yy+2, xx) if axis == 0 else (yy, xx+2)
            c1 = rgb[(y2-y)//2, x2//2]
            a1 = orig[y2, x2].astype(np.float32)
            b1 = base[y2, x2].astype(np.float32)
            luma = (c0.sum(axis=1) + c1.sum(axis=1)) / 6
            good = (luma >= 12) & (luma < 768) & (a0 >= 1) & (a1 >= 1)
            good &= np.max(np.abs(c1-c0), axis=1) < 24 + 0.08*luma
            if not np.any(good):
                continue
            f0 = _rgb_field(yy[good]*w+xx[good], shift, use_adreno)
            f1 = _rgb_field(y2[good]*w+x2[good], shift, use_adreno)
            slices.append(np.column_stack((c0[good], c1[good], f0, f1, a0[good],
                                           a1[good], b0[good], b1[good], luma[good])))
    return np.concatenate(slices).astype(np.float64) if slices else np.empty((0,17))


def _rgb_fit(rows, prior):
    x0, x1 = rows[:, :3]/256, rows[:, 3:6]/256
    f0, f1 = rows[:, 6:9], rows[:, 9:12]
    w0, w1 = _rgb_blend(rows[:, :3]), _rgb_blend(rows[:, 3:6])
    wt0, wt1 = w0[:,None]*f0, w1[:,None]*f1
    b0, b1 = rows[:,12]-rows[:,14], rows[:,13]-rows[:,15]
    target = rows[:,15]-rows[:,14] + w1*b1 - w0*b0
    cap = 6 + 0.035 * rows[:,16]
    bins = np.digitize(rows[:,16], [40,80,160,320,480])
    strat = 1 / np.maximum(2000, np.bincount(bins)[bins])
    p = prior.copy()
    def evaluate(q, jac=False):
        a0, a1 = np.sqrt(q[:3]*x0+q[3:]), np.sqrt(q[:3]*x1+q[3:])
        res = target - np.sum(wt1*a1 - wt0*a0, axis=1)
        if jac:
            j0, j1 = wt0/(2*a0), wt1/(2*a1)
            return res, np.column_stack((j1*x1-j0*x0,j1-j0))
        v = np.abs(res)
        return float(np.sum(strat * np.where(v<=cap,0.5*v*v,cap*(v-0.5*cap))))
    loss = evaluate(p)
    for _ in range(8):
        res,j = evaluate(p,True)
        weight = strat*np.minimum(1,cap/np.maximum(np.abs(res),1e-8))
        A = j.T @ (weight[:,None]*j)
        step = np.linalg.solve(A + np.eye(6)*1e-6, j.T@(weight*res))
        for factor in (1, 0.5, 0.25, 0.125, 0.0625):
            q = np.clip(p+factor*step, [0,0,0,4,4,4], [4096,4096,4096,4096,4096,4096])
            score = evaluate(q)
            if score < loss-1e-8:
                p,loss=q,score
                break
        else:
            break
    return p


def _rgb_validate(rows, p):
    if rows.shape[0] < 8192:
        return False, []
    c0,c1=rows[:,:3],rows[:,3:6]
    w0,w1=_rgb_blend(c0),_rgb_blend(c1)
    a0=np.sqrt(p[:3]*c0/256+p[3:])
    a1=np.sqrt(p[:3]*c1/256+p[3:])
    b0,b1=rows[:,14],rows[:,15]
    d0=np.sum(rows[:,6:9]*a0,axis=1)
    d1=np.sum(rows[:,9:12]*a1,axis=1)
    out0=np.rint(np.clip((1-w0)*b0+w0*(rows[:,12]-d0),0,65535))
    out1=np.rint(np.clip((1-w1)*b1+w1*(rows[:,13]-d1),0,65535))
    old=(np.rint(b1)-np.rint(b0))**2
    new=(out1-out0)**2
    ratios=[]
    for lo,hi in zip((12,40,80,160,320,480),(40,80,160,320,480,768)):
        m=(rows[:,16]>=lo)&(rows[:,16]<hi)
        if m.sum() >= 1024 and float(old[m].sum())>0:
            ratios.append(float(new[m].sum()/old[m].sum()))
    return (len(ratios)>=2 and min(ratios)<0.98 and max(ratios)<=1.03
            and float(np.mean(ratios))<0.995), ratios


def _refine_rgb(orig, base, cfa, shift, use_adreno, shot, read):
    h,w=orig.shape
    start=(h//3)//2*2
    end=(h*13//24)//2*2
    hold=(h*2//3)//2*2
    train=_rgb_observations(orig,base,cfa,shift,use_adreno,start,end,(0,))
    if len(train)<8192 or np.ptp(train[:,16])<80:
        return base
    par=_rgb_fit(train,np.r_[np.full(3,256*float(shot.mean())),np.full(3,float(read.mean()))].clip(4,4096))
    del train
    valid, ratios=_rgb_validate(_rgb_observations(orig,base,cfa,shift,use_adreno,hold,h,(0,1)),par)
    print("    暗部留出验证：三路模型 / 共同幅值误差 " + " / ".join(f"{r:.2f}" for r in ratios))
    if not valid:
        return base
    print("    采用三路估算，仅调整暗部扣除量")
    def _apply_rgb(y):
        block=base[y:y+128]
        rgb=_bayer_rgb(block,cfa)
        mix=_rgb_blend(rgb)
        if not np.any(mix>0):
            return
        amp=np.sqrt(rgb*(par[:3]/256).astype(np.float32)+par[3:].astype(np.float32))
        a0=orig[y:y+len(block)]
        for i in (0,1):
            rr=np.arange(y+i,y+len(block),2,dtype=np.int64)[:,None]*w
            for j in (0,1):
                ix=rr+np.arange(j,w,2)
                use=mix>0
                delta=np.sum(_rgb_field(ix[use],shift,use_adreno)*amp[use],axis=1)
                dst=block[i::2,j::2]
                dst[use]=(1-mix[use])*dst[use]+mix[use]*(a0[i::2,j::2][use]-delta)
    rows = range(0, h, 128)
    if _WORKERS > 1:
        with ThreadPoolExecutor(max_workers=min(_WORKERS, 4)) as pool:
            list(pool.map(_apply_rgb, rows))
    else:
        for y in rows:
            _apply_rgb(y)
    return base


def _zero_black_level(path: Path) -> bool:
    with path.open("rb") as f, mmap.mmap(f.fileno(), 0, access=mmap.ACCESS_READ) as buf:
        endian, root, entries, _ = _tiff_root(buf)
        _, _, raw, _, _, _, _, _ = _select_raw_ifd(buf, endian, root, entries)
        root_tags = {t: (k, n, v) for t, k, n, v in entries}
        raw_tags = {t: (k, n, v) for t, k, n, v in raw}
        if any(k in tags for tags in (root_tags, raw_tags) for k in (0xC618, 0xC61B, 0xC61C)):
            return False
        typ, count, val = raw_tags.get(0xC61A, root_tags.get(0xC61A, (0, 0, 0)))
        item_size = {3: 2, 4: 4, 5: 8}.get(typ, 0)
        if not item_size or count not in (1, 4):
            return False
        size = item_size * count
        if size <= 4:
            data = struct.pack(endian + "I", val)[:size]
        elif 8 <= val <= len(buf) - size:
            data = buf[val:val + size]
        else:
            return False
        if typ == 5:
            vals = struct.unpack(endian + f"{count * 2}I", data)
            return not any(vals[::2]) and all(vals[1::2])
        return not any(data)


def _cap_black_red(orig, clean, field, cfa):
    pos = cfa.index("R")
    red = np.s_[pos // 2::2, pos % 2::2]
    src, out, pattern = orig[red], clean[red], field[red]
    h, w = src.shape
    if h < 5 or w < 5:
        return 0
    offsets = ((-1, 0), (1, 0), (0, -1), (0, 1),
               (-2, -1), (-2, 1), (2, -1), (2, 1),
               (-1, -2), (1, -2), (-1, 2), (1, 2))
    changed = 0
    for y0 in range(2, h - 2, 128):
        y1 = min(y0 + 128, h - 2)
        part = np.s_[y0:y1, 2:-2]
        yy, xx = np.nonzero((src[part] == 0) & (out[part] > 0) & (pattern[part] < 0))
        yy += y0
        xx += 2
        for start in range(0, len(yy), 32768):
            y, x = yy[start:start + 32768], xx[start:start + 32768]
            vals = np.stack([np.where(src[y+dy, x+dx] > 0, out[y+dy, x+dx], np.nan)
                             for dy, dx in offsets])
            enough = np.count_nonzero(np.isfinite(vals), axis=0) >= 6
            if not np.any(enough):
                continue
            vals, y, x = vals[:, enough], y[enough], x[enough]
            med = np.nanmedian(vals, axis=0)
            mad = np.nanmedian(np.abs(vals - med), axis=0) * 1.4826
            cap = np.rint(med + mad)
            mask = (med <= 128) & (mad <= 4) & (out[y, x] > cap)
            out[y[mask], x[mask]] = cap[mask].astype(np.uint16)
            changed += int(np.count_nonzero(mask))
    return changed


# Pre-calibrated 6-parameter RGB noise profiles [shot_R, shot_G, shot_B, read_R, read_G, read_B] (per 256 DN, DN^2).
# All entries are candidates only; two independent height-band folds of the actual image must confirm unit scale.
_PROFILE_ROWS_4GEN = {
    'X9U_Wide': (324.293385888, 326.951238248, 332.907829822, 143.573145464, 142.885905632, 143.90204241),
    'X9U_Main1X': (26.453851833, 16.775607415, 32.747185508, 503.243148307, 456.288024261, 504.236022119),
    'X9U_Main2X': (102.070500383, 156.861944619, 105.279984802, 265.769135436, 333.915459293, 265.996049634),
    'X9U_Tele1': (218.895539828, 233.688043014, 220.89365788, 54.732329413, 55.256440768, 57.367771915),
    'X9U_Tele2': (49.980686933, 52.078478916, 48.351788928, 25.057880771, 25.919299159, 26.265772048),
    'X7U_Wide': (201.3886872, 197.785317, 196.1774804, 87.0518528, 86.4371528, 86.8528905),
    'X7U_Main1X': (64.1844836, 32.8801905, 51.8495496, 988.3026034, 894.3245276, 986.3565707),
    'X7U_Main2X': (105.2799848, 156.8619446, 102.0705004, 265.9960496, 333.9154593, 265.7691354),
    'X7U_Tele1': (237.8262448, 219.8945989, 229.5498412, 55.3376536, 56.0500507, 55.1752279),
    'X7U_Tele2': (208.6560457, 196.6649517, 207.9717856, 105.558658, 102.6473056, 101.7957353),
    'X8U_Wide': (194.206485, 198.580763, 200.905446, 88.799287, 87.19929, 86.769599),
    'X8U_Main': (11.806756, 5.739896, 9.331856, 178.765683, 166.230321, 184.938505),
    'X8U_Tele1': (82.428978, 79.028509, 86.057591, 19.21806, 17.474237, 18.578906),
    'X8U_Tele2': (52.337725, 49.144272, 52.304197, 26.834007, 26.369516, 25.726033),
    'X9_Wide': (210.4390804, 223.6646503, 233.5474083, 0.0, 0.0, 0.0),
    'X9_Main': (31.4621189, 48.1804483, 22.8362466, 68.9350669, 71.2111217, 68.273283),
    'X9_Tele': (43.0585086, 51.3492658, 43.7919457, 39.9040364, 42.5947376, 41.4687511),
}

def _detect_oppo_gen(path: Path) -> str:
    """Identify OPPO Find X7U / X8U / X9 / X9U from DNG TIFF Model & UniqueCameraModel tags."""
    try:
        with path.open("rb") as f, mmap.mmap(f.fileno(), 0, access=mmap.ACCESS_READ) as buf:
            endian, _, entries, _ = _tiff_root(buf)
            tags = {tag: (typ, count, val) for tag, typ, count, val in entries}
            make = _ifd_ascii(buf, endian, tags, 0x010F)
            model = _ifd_ascii(buf, endian, tags, 0x0110)
            unique = _ifd_ascii(buf, endian, tags, 0xC614)
    except Exception:
        return "OTHER"
    if make not in ("oppo", ""):
        return "OTHER"
    hay = f"{model} | {unique}"
    if "find x9 ultra" in hay or "pma110" in hay or "pma120" in hay:
        return "X9U"
    if "find x8 ultra" in hay or "pkj110" in hay:
        return "X8U"
    if "find x7 ultra" in hay or "phy110" in hay:
        return "X7U"
    if ("find x9" in hay and "pro" not in hay and "ultra" not in hay) or "plj110" in hay:
        return "X9"
    return "OTHER"


def _dng_focal_and_white(path: Path):
    """Return (focal_mm, white_level) from EXIF and RAW IFD, or (None, 0) on error."""
    try:
        with path.open("rb") as f, mmap.mmap(f.fileno(), 0, access=mmap.ACCESS_READ) as buf:
            order, root, entries, _ = _tiff_root(buf)
            root_tags = {k: (t, n, v) for k, t, n, v in entries}
            raw = _select_raw_ifd(buf, order, root, entries)[2]
            tags = {k: (t, n, v) for k, t, n, v in raw}
            wl = _ifd_int(buf, order, tags, 0xC61D, 0)
            exif_offset = _ifd_int(buf, order, root_tags, 0x8769, 0)
            if not exif_offset:
                return None, wl
            exif = {k: (t, n, v) for k, t, n, v in _ifd_at(buf, order, exif_offset)[0]}
            typ, count, off = exif.get(0x920A, (0, 0, 0))
            if typ != 5 or count != 1 or off < 8 or off > len(buf) - 8:
                return None, wl
            num, den = struct.unpack_from(order + "II", buf, off)
            if not den:
                return None, wl
            return num / den, wl
    except (ValueError, KeyError, struct.error):
        return None, 0


def _lens_candidates_4gen(path: Path, gen: str) -> tuple:
    """Return candidate fixed-profile keys for (generation, physical focal length)."""
    focal, wl = _dng_focal_and_white(path)
    if focal is None or wl != 65535:
        return ()
    if gen == "X9U":
        table = ((2.63, ("X9U_Wide",)), (7.73, ("X9U_Main1X", "X9U_Main2X")),
                 (20.10, ("X9U_Tele1",)), (34.80, ("X9U_Tele2",)))
    elif gen == "X7U":
        table = ((2.59, ("X7U_Wide",)), (8.67, ("X7U_Main1X", "X7U_Main2X")),
                 (15.38, ("X7U_Tele1",)), (22.36, ("X7U_Tele2",)))
    elif gen == "X8U":
        table = ((2.30, ("X8U_Wide",)), (8.67, ("X8U_Main",)),
                 (16.53, ("X8U_Tele1",)), (24.85, ("X8U_Tele2",)))
    elif gen == "X9":
        table = ((2.31, ("X9_Wide",)), (6.06, ("X9_Main",)), (13.85, ("X9_Tele",)))
    else:
        return ()
    for mm, names in table:
        if abs(focal - mm) <= 0.06:
            return names
    return ()


# Validated Find X7 Ultra width -> (internal row stride, horizontal offset); both use y + 60.
_X7U_LAYOUTS = {8192: (8358, 82, 60), 6144: (8378, 1046, 60), 4096: (4180, 40, 28)}


def _x7u_index(y, x, width):
    stride, left, top = _X7U_LAYOUTS[width]
    # Rounding the row product before adding x matters past 2**25.
    row = np.asarray((y + top) * stride, dtype=np.float32)
    return row + np.asarray(x + left, dtype=np.float32)


# Octave layout for the 144-segment Adreno 750 SFU table covering [2**-11, 1.0):
# (exponent, segment_count, segment_index_bits).
_A750_OCTAVES = (
    (-1, 32, 5), (-2, 32, 5), (-3, 16, 4),
    (-4, 8, 3), (-5, 8, 3), (-6, 8, 3), (-7, 8, 3),
    (-8, 8, 3), (-9, 8, 3), (-10, 8, 3), (-11, 8, 3),
)

# Per-segment fixed-point LSB offsets relative to rounded degree-2 Chebyshev polynomials
# calibrated against physical Snapdragon 8 Gen 3 / Adreno 750 GLES 3.2 output.
_A750_SFU_DELTAS = {
    3: (0, -1, 0), 16: (0, -1, 0), 22: (1, -11, -1), 25: (1, -9, -1), 26: (1, -8, 0), 29: (0, -1, 0),
    30: (0, -3, 0), 31: (0, 0, -1), 33: (0, -1, 0), 36: (0, -1, -1), 38: (0, 0, -1), 39: (0, 0, -1),
    40: (0, -1, 0), 41: (0, 0, -1), 42: (0, -1, -1), 43: (0, -1, 0), 46: (0, 0, -1), 47: (0, 0, -1),
    48: (1, -3, 0), 51: (1, -2, 0), 53: (1, -5, 0), 54: (0, -1, 0), 55: (0, 0, -1), 56: (1, -5, -1),
    59: (0, -1, 0), 62: (0, -1, -1), 63: (0, -1, 0), 64: (0, -1, 0), 65: (0, -1, -1), 66: (0, 0, -1),
    67: (0, -1, 0), 68: (0, -1, -1), 69: (0, 0, -1), 73: (0, -1, 0), 75: (0, -1, 0), 80: (3, 0, -1),
    81: (2, -2, 0), 82: (2, 1, 0), 83: (0, -2, 0), 84: (0, 1, 0), 85: (0, 1, 0), 86: (0, -1, -1),
    87: (0, 0, -1), 88: (0, -2, -1), 89: (0, 0, -1), 90: (0, 0, -1), 91: (0, -1, -1), 93: (0, -1, 0),
    94: (0, -2, 0), 95: (0, -2, -1), 96: (0, -3, -1), 97: (0, 1, 0), 98: (0, -3, -1), 99: (1, -3, 0),
    100: (0, 1, 0), 101: (0, -3, 0), 102: (0, 1, -1), 104: (0, -3, -1), 105: (0, 0, -1), 106: (0, -3, -1),
    107: (0, 5, -1), 108: (0, -2, 0), 109: (0, 5, 0), 110: (0, 6, 0), 111: (0, 5, 0), 112: (0, -3, 0),
    113: (0, 1, 0), 115: (0, -5, -1), 116: (0, -7, -1), 117: (0, -1, 0), 118: (0, 1, 0), 119: (0, -3, 0),
    120: (0, -2, -1), 121: (0, -1, 0), 122: (0, 0, -1), 123: (0, -7, -1), 124: (0, -3, -1), 125: (0, 2, 0),
    126: (0, 2, -1), 127: (0, -2, -1), 128: (0, -2, -1), 129: (0, -2, -1), 130: (0, -1, -1), 131: (0, -3, -1),
    132: (0, 0, -1), 133: (0, 1, -1), 134: (0, -2, -1), 135: (0, 0, -1), 136: (0, -2, 0), 137: (0, 1, 0),
    138: (0, 1, 0), 139: (0, 1, 0), 140: (0, -2, 0), 141: (0, -1, 0), 142: (0, -2, 0), 143: (0, -2, 0),
}


def _build_adreno750_sfu_tables():
    """Build exact fixed-point (C0, C1, C2) SFU tables for sin(pi/2 * fc) on [2**-11, 1.0)."""
    tk = np.cos((np.arange(16) + 0.5) * np.pi / 16.0)
    tables = []
    seg_global = 0
    for e_oct, nseg, seg_bits in _A750_OCTAVES:
        lo = 2.0 ** e_oct
        step = lo / nseg
        scale_exp = e_oct - 30
        starts = lo + np.arange(nseg) * step
        yk = np.sin(0.5 * np.pi * (starts[:, None] + 0.5 * step + 0.5 * step * tk[None, :]))
        a0 = np.mean(yk, axis=1)
        a1 = 2.0 * np.mean(yk * tk[None, :], axis=1)
        a2 = 2.0 * np.mean(yk * (2.0 * tk[None, :] ** 2 - 1.0), axis=1)
        ch0 = a0 - a1 + a2
        ch1 = 2.0 * a1 - 8.0 * a2
        ch2 = 8.0 * a2
        rows = np.empty((nseg, 3), dtype=np.int64)
        for s in range(nseg):
            d0, d1, d2 = _A750_SFU_DELTAS.get(seg_global, (0, 0, 0))
            rows[s, 0] = int(round(ch0[s] / (2.0 ** (scale_exp + 5)))) + d0
            rows[s, 1] = int(round(ch1[s] / (2.0 ** (scale_exp + 3)))) + d1
            rows[s, 2] = int(round((-ch2[s]) / (2.0 ** (scale_exp + 6)))) + d2
            seg_global += 1
        tables.append((e_oct, nseg, seg_bits, rows))
    return tuple(tables)


_A750_SFU_TABLES = _build_adreno750_sfu_tables()


def _adreno750_sin_f32(x: np.ndarray) -> np.ndarray:
    """Bit-exact Adreno 750 float32 sin: 52-bit RTZ 2/pi reduction + 144-segment fixed-point SFU."""
    x = np.asarray(x, dtype=np.float32)
    orig_shape = x.shape
    x_flat = x.ravel()
    bits = x_flat.view(np.uint32)
    sgn = (bits >> np.uint32(31)).astype(np.uint8)
    exp = ((bits >> np.uint32(23)) & np.uint32(0xFF)).astype(np.int32) - 127
    man = ((bits & np.uint32(0x7FFFFF)) | np.uint32(0x800000)).astype(np.uint64)

    # 24-bit mantissa x 48-bit (2/pi) -> top 52 bits (RTZ).
    p_lo = man * np.uint64(0x6E4E44)
    p_hi = man * np.uint64(0xA2F983) + (p_lo >> np.uint64(24))
    lo24 = p_lo & np.uint64(0xFFFFFF)
    is71 = (p_hi >> np.uint64(47)) != np.uint64(0)
    p52 = np.where(
        is71,
        (p_hi << np.uint64(4)) | (lo24 >> np.uint64(20)),
        (p_hi << np.uint64(5)) | (lo24 >> np.uint64(19)),
    )
    frac_bits = np.where(is71, 51, 52) - exp

    q = np.zeros(x_flat.shape, dtype=np.uint8)
    fc_u = np.zeros(x_flat.shape, dtype=np.uint32)
    valid = (exp >= -126) & (exp < 128)

    m_small = valid & (frac_bits >= 52)
    if np.any(m_small):
        e32 = 51 - frac_bits[m_small]
        ok = e32 >= -126
        if np.any(ok):
            idx = np.flatnonzero(m_small)[ok]
            m24 = (p52[idx] >> np.uint64(28)).astype(np.uint32) & np.uint32(0x7FFFFF)
            fc_u[idx] = ((e32[ok] + 127).astype(np.uint32) << np.uint32(23)) | m24

    m_mid = valid & (frac_bits > 0) & (frac_bits < 52)
    if np.any(m_mid):
        fb_m = frac_bits[m_mid].astype(np.uint64)
        p_m = p52[m_mid]
        q_m = ((p_m >> fb_m) & np.uint64(3)).astype(np.uint8)
        q[m_mid] = q_m
        frac_m = p_m & ((np.uint64(1) << fb_m) - np.uint64(1))
        odd_m = (q_m & 1) != 0
        f_int = np.where(odd_m, (np.uint64(1) << fb_m) - frac_m, frac_m)
        nz = f_int != np.uint64(0)
        if np.any(nz):
            idx = np.flatnonzero(m_mid)[nz]
            fi = f_int[nz]
            fb_nz = frac_bits[idx]
            odd_nz = odd_m[nz]
            bl = ((fi.astype(np.float64).view(np.uint64) >> np.uint64(52)) & np.uint64(0x7FF)).astype(np.int32) - 1022
            e32 = (bl - 1) - fb_nz
            ok = e32 >= -126
            if np.any(ok):
                idx = idx[ok]
                fi = fi[ok]
                bl = bl[ok]
                e32 = e32[ok]
                odd_nz = odd_nz[ok]
                gt24 = bl > 24
                sh_r = np.where(gt24, bl - 24, 0).astype(np.uint64)
                sh_l = np.where(gt24, 0, 24 - bl).astype(np.uint64)
                m24 = np.where(gt24, fi >> sh_r, fi << sh_l)
                lo_zero = np.where(gt24, (fi & ((np.uint64(1) << sh_r) - np.uint64(1))) == np.uint64(0), True)
                fb_u = ((e32 + 127).astype(np.uint32) << np.uint32(23)) | (m24.astype(np.uint32) & np.uint32(0x7FFFFF))
                fc_u[idx] = np.where(odd_nz & lo_zero, fb_u - np.uint32(1), fb_u)

    m_huge = valid & (frac_bits <= 0)
    if np.any(m_huge):
        sh_h = (-frac_bits[m_huge]).astype(np.uint64)
        q[m_huge] = np.where(sh_h < 2, (p52[m_huge] << sh_h) & np.uint64(3), np.uint64(0)).astype(np.uint8)

    out_u = np.zeros(x_flat.shape, dtype=np.uint32)
    e_fc = ((fc_u >> np.uint32(23)) & np.uint32(0xFF)).astype(np.int32) - 127

    # Small-angle linear path for fc < 2**-11.
    m_lin = (fc_u != np.uint32(0)) & (e_fc < -11)
    if np.any(m_lin):
        m_fc = ((fc_u[m_lin] & np.uint32(0x7FFFFF)) | np.uint32(0x800000)).astype(np.uint64)
        ef = e_fc[m_lin]
        prod = (m_fc * np.uint64(0xC90FDA)) & ~np.uint64(0xFFFF)
        hi = (prod >> np.uint64(47)) != np.uint64(0)
        sh = np.where(hi, np.uint64(24), np.uint64(23))
        m_out = prod >> sh
        rem = prod & ((np.uint64(1) << sh) - np.uint64(1))
        half = np.uint64(1) << (sh - np.uint64(1))
        m_out = m_out + ((rem > half) | ((rem == half) & ((m_out & np.uint64(1)) != np.uint64(0)))).astype(np.uint64)
        carry = m_out >= np.uint64(1 << 24)
        m_out = np.where(carry, m_out >> np.uint64(1), m_out)
        e_out = ef + hi.astype(np.int32) + carry.astype(np.int32)
        out_u[m_lin] = (((e_out + 127).astype(np.uint32)) << np.uint32(23)) | (m_out.astype(np.uint32) & np.uint32(0x7FFFFF))

    # 144-segment fixed-point quadratic SFU for fc in [2**-11, 1.0).
    for e_oct, nseg, seg_bits, table in _A750_SFU_TABLES:
        mo = e_fc == e_oct
        if not np.any(mo):
            continue
        u_bits = 23 - seg_bits
        sh1 = u_bits - 3
        scale_exp = e_oct - 30
        f_sub = fc_u[mo]
        s_idx = (f_sub >> np.uint32(u_bits)) & np.uint32(nseg - 1)
        u_int = (f_sub & np.uint32((1 << u_bits) - 1)).astype(np.int64)
        u15 = u_int >> (u_bits - 15)
        sq = (u15 * u15) >> 11
        acc = (table[s_idx, 0] << 5) + ((table[s_idx, 1] * u_int) >> sh1) + (~((table[s_idx, 2] * sq) >> 13))
        if e_oct == -1:
            m_one = (s_idx == 31) & (acc >= 0x7FFFFFFF)
            m24 = np.minimum((acc + 0x40) >> 7, np.int64(0xFFFFFF)).astype(np.uint32)
            out_u[mo] = np.where(m_one, np.uint32(0x3F800000), np.uint32(0x3F000000) | (m24 & np.uint32(0x7FFFFF)))
        else:
            m31 = acc >= (1 << 31)
            sh = np.where(m31, 8, 7)
            m24 = (acc + (np.int64(1) << (sh - 1))) >> sh
            carry = m24 >= (1 << 24)
            m24 = np.where(carry, m24 >> 1, m24)
            e32 = (np.where(m31, 31, 30) + scale_exp) + carry.astype(np.int64)
            out_u[mo] = (((e32 + 127).astype(np.uint32)) << np.uint32(23)) | (m24.astype(np.uint32) & np.uint32(0x7FFFFF))

    out_u[e_fc >= 0] = np.uint32(0x3F800000)
    sign_out = sgn ^ ((q >> 1) & 1)
    is_zero = (bits & np.uint32(0x7FFFFFFF)) == np.uint32(0)
    out_u = np.where(is_zero, bits, out_u | (sign_out.astype(np.uint32) << np.uint32(31)))
    out_u = np.where(exp == 128, np.uint32(0x7FC00000), out_u)
    return out_u.view(np.float32).reshape(orig_shape)


def _pro_random_x7u(x: np.ndarray) -> np.ndarray:
    s = _adreno750_sin_f32(x)
    return np.clip(_fract_f32(np.float32(1_000_000.0) * s), np.float32(0.01), np.float32(1.0))


def _x7u_components(x, deterministic: bool = False):
    """Evaluate the deterministic Box-Muller radius and cosine factors for Find X7 Ultra."""
    u = _pro_random_x7u(x)
    if deterministic:
        return np.sqrt(np.maximum(0.0, -2.0 * _det_log_f64(u))), _det_cos_2pi_f64(u)
    return np.sqrt(np.float32(-2.0) * np.log(u)), np.cos(TWO_PI * u)


def _strip_gauss_x7u(y0: int, y1: int, w: int, deterministic: bool = False) -> np.ndarray:
    """Use a shared integer range per strip with the same two roundings as the sampler."""
    y = np.arange(y0, y1, dtype=np.int32)[:, None]
    x = np.arange(w, dtype=np.int32)[None, :]
    s = _x7u_index(y, x, w)
    origin = int(s[0, 0])
    last = int(s[-1, -1] + np.float32(300))
    tab = np.arange(origin, last + 1, dtype=np.int32).astype(np.float32)
    radius, cosine = _x7u_components(tab, deterministic=deterministic)
    out = np.empty(s.shape + (3,), dtype=np.float64 if deterministic else np.float32)
    div = 3.0 if deterministic else np.float32(3)
    for i in (1, 2, 3):
        a = (s + np.float32(i)).astype(np.int32) - origin
        b = (s + np.float32(100 * i)).astype(np.int32) - origin
        out[..., i - 1] = radius[a] * cosine[b] / div
    return out



def _random_fn_for_mode(sin_mode: str):
    if sin_mode == "adreno840":
        return _pro_random_840
    if sin_mode == "mali":
        return _pro_random_mali
    return _pro_random


def _noise_fn_for_mode(sin_mode: str):
    if sin_mode == "adreno840":
        return lambda s: _adreno_noise_s(s, random=_pro_random_840)
    if sin_mode == "mali":
        return lambda s: _adreno_noise_s(s, random=_pro_random_mali)
    return _std_noise_s


def _rgb_field_mode(n_int: np.ndarray, shift: np.float32, sin_mode: str,
                    deterministic: bool = False) -> np.ndarray:
    """Evaluate the 3-channel z/3 Gaussian field for sin_mode in ('adreno840', 'mali', 'ieee32', 'x7u_750')."""
    s = n_int.astype(np.float32) + np.float32(shift)
    div = 3.0 if deterministic else np.float32(3)
    if sin_mode == "x7u_750":
        a, b = _x7u_components(s[..., None] + np.float32([1, 2, 3, 100, 200, 300]), deterministic=deterministic)
        return (a[..., :3] * b[..., 3:]) / div
    random = _random_fn_for_mode(sin_mode)
    gauss = _det_gauss_f64 if deterministic else _pro_gauss
    return np.stack([gauss(random(s + np.float32(i)),
                           random(s + np.float32(100 * i))) / div
                     for i in (1, 2, 3)], axis=-1)


def _detect_shift_robust(orig: np.ndarray, use_840_hint: bool = False, sin_mode: str = None) -> tuple:
    """Use the fast shift detector with the target sin model; recover with flat-masked 2D bands if weak or stalled."""
    mode = sin_mode if sin_mode is not None else ("adreno840" if use_840_hint else "ieee32")
    noise_fn = _noise_fn_for_mode(mode)
    s_est, fine_ulp, shifts, corrs = detect_exact_shift(orig, noise_fn=noise_fn)
    H, W = orig.shape
    has_24 = H * W >= (1 << 24) + 32 * W
    need_coarse = (
        (max(corrs[1], corrs[2]) < 0.08 or (corrs[0] < 0.10 and max(corrs[1], corrs[2]) >= 0.08))
        if has_24 else (corrs[0] < 0.10)
    )
    need_fine = fine_ulp > 0.005
    if not need_coarse and not need_fine:
        return s_est, fine_ulp, shifts, corrs

    def corr_band_2d(n_lo, n_hi, cands, max_rows=80, stride_x=2):
        y_lo = max(0, n_lo // W)
        y_hi = min(H, (n_hi + W - 1) // W)
        if y_hi - y_lo < 4:
            return None
        sy = max(1, (y_hi - y_lo) // max_rows)
        p0 = orig[y_lo:y_hi - 2:sy, ::stride_x]
        p2 = orig[y_lo + 2:y_hi:sy, ::stride_x]
        dy = p2 - p0
        yy, xx = np.meshgrid(np.arange(y_lo, y_hi - 2, sy, dtype=np.int64),
                             np.arange(0, W, stride_x, dtype=np.int64), indexing="ij")
        idx0 = yy * W + xx
        in_b = (idx0 >= n_lo) & (idx0 + 2 * W < n_hi) & (p0 > 0) & (p2 > 0) & (p0 < 65000) & (p2 < 65000)
        if int(in_b.sum()) < 256:
            return None
        thr = float(np.quantile(np.abs(dy[in_b]), 0.35))
        mask = in_b & (np.abs(dy) <= max(thr, 30.0))
        if int(mask.sum()) < 128:
            mask = in_b
        dy_m = dy[mask].astype(np.float64)
        dy_m -= dy_m.mean()
        dy_n = math.sqrt(float(dy_m @ dy_m)) + 1e-12
        n0 = idx0[mask].astype(np.float32)
        n2 = (idx0[mask] + 2 * W).astype(np.float32)
        out = []
        for c in cands:
            cf = np.float32(c)
            df = (noise_fn(n2 + cf) - noise_fn(n0 + cf)).astype(np.float64)
            df -= df.mean()
            r = float((dy_m @ df) / (dy_n * (math.sqrt(float(df @ df)) + 1e-12)))
            out.append((c, r))
        return out

    if need_coarse:
        sx_coarse = 2 if H * W < (1 << 24) else 4
        res23 = corr_band_2d(1 << 23, min(1 << 24, H * W), [float(q) for q in range(0, 104)], max_rows=80, stride_x=sx_coarse)
        if res23 is None:
            res22 = corr_band_2d(1 << 22, min(1 << 23, H * W), [0.5 * k for k in range(0, 208)], max_rows=80, stride_x=2)
            if res22 is None:
                return s_est, fine_ulp, shifts, corrs
            res22.sort(key=lambda x: x[1], reverse=True)
            top_q, top_r = res22[0]
            gap22 = top_r - res22[1][1]
            if top_r < 0.04 or gap22 < 0.02:
                return s_est, fine_ulp, shifts, corrs
            cands21 = sorted({float(top_q + 0.25 * d) for d in (-1, 0, 1) if 0.0 <= top_q + 0.25 * d <= 104.0})
            res21_chk = corr_band_2d(1 << 21, 1 << 22, cands21 + [float((top_q + 37.0) % 104.0)], max_rows=64, stride_x=2)
            r21_best = max(res21_chk[:-1], key=lambda x: x[1])[1] if res21_chk else 0.0
            r21_ctrl = res21_chk[-1][1] if res21_chk else 0.0
            if top_r < 0.08 and (r21_best - r21_ctrl) < 0.02:
                return s_est, fine_ulp, shifts, corrs
            s_est = top_q
            shifts = [int(round(top_q)), shifts[1], shifts[2]]
            corrs = [max(corrs[0], top_r), max(corrs[1], r21_best), corrs[2]]
            fine_ulp = 0.5
        else:
            res23.sort(key=lambda x: x[1], reverse=True)
            top_q, top_r = res23[0]
            gap23 = top_r - res23[1][1]
            if top_r < 0.04 or gap23 < 0.02:
                res24 = corr_band_2d(1 << 24, 1 << 25, [float(q) for q in range(0, 104, 2)], max_rows=64, stride_x=4)
                if res24 is None:
                    return s_est, fine_ulp, shifts, corrs
                res24.sort(key=lambda x: x[1], reverse=True)
                if res24[0][1] < 0.04 or (res24[0][1] - res24[1][1]) < 0.02:
                    return s_est, fine_ulp, shifts, corrs
                s_est = res24[0][0]
                corrs = [corrs[0], max(corrs[1], res24[0][1]), corrs[2]]
            else:
                cands24 = sorted({float(int(top_q) + d) for d in (-2, 0, 2) if 0 <= int(top_q) + d <= 104})
                res24_chk = corr_band_2d(1 << 24, 1 << 25, cands24 + [float((int(top_q) + 37) % 104)], max_rows=64, stride_x=4)
                if res24_chk is not None:
                    r_chk_best = max(res24_chk[:-1], key=lambda x: x[1])[1]
                    r_chk_ctrl = res24_chk[-1][1]
                else:
                    cands22 = sorted({float(top_q + 0.5 * d) for d in (-1, 0, 1) if 0.0 <= top_q + 0.5 * d <= 104.0})
                    res22_chk = corr_band_2d(1 << 22, 1 << 23, cands22 + [float((top_q + 37.0) % 104.0)], max_rows=64, stride_x=2)
                    r_chk_best = max(res22_chk[:-1], key=lambda x: x[1])[1] if res22_chk else 0.0
                    r_chk_ctrl = res22_chk[-1][1] if res22_chk else 0.0
                if top_r < 0.08 and (r_chk_best - r_chk_ctrl) < 0.02:
                    return s_est, fine_ulp, shifts, corrs
                s_est = top_q
                shifts = [int(top_q), shifts[1], shifts[2]]
                corrs = [max(corrs[0], top_r), max(corrs[1], r_chk_best), corrs[2]]
            fine_ulp = 1.0
    else:
        int_cands = sorted({float(s + d) for s, rad in ((shifts[0], 1), (shifts[1], 2), (shifts[2], 3))
                            for d in range(-rad, rad + 1) if 0 <= s + d <= 104})
        res23 = corr_band_2d(1 << 23, min(1 << 24, H * W), int_cands, max_rows=64, stride_x=4)
        if res23:
            res23.sort(key=lambda x: x[1], reverse=True)
            if res23[0][1] > 0.03 and (len(res23) < 2 or res23[0][1] - res23[1][1] > 0.01):
                s_est = res23[0][0]
                fine_ulp = 1.0

    e_start = 21 if fine_ulp <= 0.5 else 22
    for e in range(e_start, 14, -1):
        ulp = float(2.0 ** (e - 23))
        cands = [float(np.float32(s_est + k * ulp)) for k in (-2, -1, 0, 1, 2)]
        res = corr_band_2d(1 << e, 1 << (e + 1), cands, max_rows=80, stride_x=(2 if e >= 18 else 1))
        if not res:
            continue
        res.sort(key=lambda x: x[1], reverse=True)
        if res[0][1] > 0.03 and (res[0][1] - res[1][1]) > 0.01:
            s_est = res[0][0]
            fine_ulp = ulp
        else:
            break

    top_rows = min(H, max(16, (32768 + W - 1) // W))
    if fine_ulp <= 0.01 and top_rows * W >= 32768:
        flat_top = orig[:top_rows, :].ravel()
        for e in range(14, 4, -1):
            ulp = float(2.0 ** (e - 23))
            n0, n1 = 1 << e, 1 << (e + 1)
            if n1 > flat_top.size:
                continue
            seg = flat_top[n0:n1]
            dx = seg[2:] - seg[:-2]
            in_b = (seg[:-2] > 0) & (seg[2:] > 0) & (seg[:-2] < 65000) & (seg[2:] < 65000)
            if int(in_b.sum()) < 32:
                continue
            thr = float(np.quantile(np.abs(dx[in_b]), 0.5))
            m = in_b & (np.abs(dx) <= max(thr, 30.0))
            if int(m.sum()) < 32:
                m = in_b
            dx_m = dx[m].astype(np.float64)
            dx_m -= dx_m.mean()
            dx_n = math.sqrt(float(dx_m @ dx_m)) + 1e-12
            idx = np.arange(n0, n0 + len(dx), dtype=np.int64)[m]
            ia, ib = idx.astype(np.float32), (idx + 2).astype(np.float32)
            res = []
            for k in (-2, -1, 0, 1, 2):
                cand = float(np.float32(s_est + k * ulp))
                cf = np.float32(cand)
                df = (noise_fn(ib + cf) - noise_fn(ia + cf)).astype(np.float64)
                df -= df.mean()
                r = float((dx_m @ df) / (dx_n * (math.sqrt(float(df @ df)) + 1e-12)))
                res.append((cand, r))
            res.sort(key=lambda x: x[1], reverse=True)
            if res[0][1] > 0.05 and (res[0][1] - res[1][1]) > 0.015:
                s_est = res[0][0]
                fine_ulp = ulp
            else:
                break

    return s_est, fine_ulp, shifts, corrs


def _compare_sin_models(orig: np.ndarray, cand_mode: str, cand_shift: np.float32,
                        ref_mode: str = "ieee32", ref_shift=None) -> list:
    """Compare candidate sin model against reference on flat-masked e=22..24 bands."""
    H, W = orig.shape
    gains = []
    cand_f32 = np.float32(cand_shift)
    ref_f32 = cand_f32 if ref_shift is None else np.float32(ref_shift)
    cand_fn = _noise_fn_for_mode(cand_mode)
    ref_fn = _noise_fn_for_mode(ref_mode)
    octaves = (21, 22, 23, 24) if H * W < (1 << 24) else (22, 23, 24)
    for e in octaves:
        y_lo = max(0, (1 << e) // W + 2)
        y_hi = min(H - 2, (1 << (e + 1)) // W - 2)
        if y_hi - y_lo < 8:
            continue
        sy = max(1, (y_hi - y_lo) // 64)
        p0 = orig[y_lo:y_hi - 2:sy, ::4]
        p2 = orig[y_lo + 2:y_hi:sy, ::4]
        dy = p2 - p0
        in_b = (p0 > 0) & (p2 > 0) & (p0 < 65000) & (p2 < 65000)
        if int(in_b.sum()) < 512:
            continue
        thr = float(np.quantile(np.abs(dy[in_b]), 0.35))
        mask = in_b & (np.abs(dy) <= max(thr, 30.0))
        if int(mask.sum()) < 256:
            mask = in_b
        dy_m = dy[mask].astype(np.float64)
        dy_m -= dy_m.mean()
        dy_n = math.sqrt(float(dy_m @ dy_m)) + 1e-12
        yy, xx = np.meshgrid(np.arange(y_lo, y_hi - 2, sy, dtype=np.int64),
                             np.arange(0, W, 4, dtype=np.int64), indexing="ij")
        n0 = (yy[mask] * W + xx[mask]).astype(np.float32)
        n2 = ((yy[mask] + 2) * W + xx[mask]).astype(np.float32)
        def corr_fn(fn, phase):
            df = (fn(n2 + phase) - fn(n0 + phase)).astype(np.float64)
            df -= df.mean()
            return float((dy_m @ df) / (dy_n * (math.sqrt(float(df @ df)) + 1e-12)))
        r_ref = corr_fn(ref_fn, ref_f32)
        r_cand = corr_fn(cand_fn, cand_f32)
        if max(r_cand, r_ref) > 0.04:
            gains.append(r_cand - r_ref)
    return gains


def _decide_adreno_robust(orig: np.ndarray, shift_f32: np.float32, prefer_840: bool = False,
                          ref_shift=None) -> tuple:
    """Compare target Adreno 840 sin directly against standard IEEE float32 sin on flat-masked e=22..24 bands."""
    gains = _compare_sin_models(orig, "adreno840", shift_f32, "ieee32", ref_shift=ref_shift)
    if prefer_840:
        if len(gains) >= 1 and sum(gains) > 0.005 and min(gains) > -0.002:
            return True, float(np.mean(gains))
        return False, float(np.mean(gains)) if gains else 0.0
    if len(gains) >= 2 and min(gains) > 0.005:
        return True, float(np.mean(gains))
    return False, float(np.mean(gains)) if gains else 0.0


def _select_phase_and_sin_model(orig: np.ndarray, gen: str, use_hw_sin: bool) -> tuple:
    """Jointly select (phase, sin_mode, corrs) across 'adreno840', 'mali', and 'ieee32'."""
    if not use_hw_sin:
        exact_shift, _, _, corrs = _detect_shift_robust(orig, sin_mode="ieee32")
        return exact_shift, "ieee32", corrs

    if gen in ("X9U", "X8U"):
        exact_shift, use_ad, corrs = _select_phase_model(orig, prefer_840=True, allow_other_840=False)
        return exact_shift, ("adreno840" if use_ad else "ieee32"), corrs

    if gen == "X9":
        exact_shift, _, _, corrs = _detect_shift_robust(orig, sin_mode="mali")
        if max(corrs) < 0.08:
            ref_shift, _, _, ref_corrs = _detect_shift_robust(orig, sin_mode="ieee32")
            if max(ref_corrs) >= 0.08:
                gains = _compare_sin_models(orig, "mali", ref_shift, "ieee32", ref_shift=ref_shift)
                if gains and sum(gains) > 0.0:
                    return ref_shift, "mali", ref_corrs
                return ref_shift, "ieee32", ref_corrs
            return exact_shift, "mali", corrs
        gains = _compare_sin_models(orig, "mali", exact_shift, "ieee32", ref_shift=exact_shift)
        if len(gains) >= 2 and max(gains) < -0.005:
            ref_shift, _, _, ref_corrs = _detect_shift_robust(orig, sin_mode="ieee32")
            if max(ref_corrs) >= 0.08:
                gains2 = _compare_sin_models(orig, "mali", exact_shift, "ieee32", ref_shift=ref_shift)
                if len(gains2) >= 2 and max(gains2) < -0.005:
                    return ref_shift, "ieee32", ref_corrs
        return exact_shift, "mali", corrs

    # OTHER (e.g. Find X9 Pro / Find X10 / other Dimensity or Snapdragon RAW Max models)
    exact_shift, _, _, corrs = _detect_shift_robust(orig, sin_mode="ieee32")
    if max(corrs) < 0.08:
        return exact_shift, "ieee32", corrs
    cand_ad, _ = _decide_adreno_robust(orig, np.float32(exact_shift), prefer_840=False)
    if cand_ad:
        ad_phase, _, _, ad_corrs = _detect_shift_robust(orig, sin_mode="adreno840")
        if max(ad_corrs) >= 0.08:
            confirmed, _ = _decide_adreno_robust(orig, np.float32(ad_phase), prefer_840=False, ref_shift=exact_shift)
            if confirmed:
                return ad_phase, "adreno840", ad_corrs
    g_mali = _compare_sin_models(orig, "mali", exact_shift, "ieee32", ref_shift=exact_shift)
    if len(g_mali) >= 2 and min(g_mali) > 0.001 and sum(g_mali) > 0.005:
        mali_phase, _, _, mali_corrs = _detect_shift_robust(orig, sin_mode="mali")
        if max(mali_corrs) >= 0.08:
            g_mali2 = _compare_sin_models(orig, "mali", mali_phase, "ieee32", ref_shift=exact_shift)
            if len(g_mali2) >= 2 and min(g_mali2) > 0.001 and sum(g_mali2) > 0.005:
                return mali_phase, "mali", mali_corrs
    return exact_shift, "ieee32", corrs


def _select_phase_model(orig: np.ndarray, prefer_840: bool, allow_other_840: bool = False) -> tuple:
    """Jointly select (phase, use_adreno, corrs) so the final phase always matches the chosen sin model."""
    exact_shift, _, _, corrs = _detect_shift_robust(orig, use_840_hint=prefer_840)
    if prefer_840:
        use_adreno, _ = _decide_adreno_robust(orig, np.float32(exact_shift), prefer_840=True)
        if not use_adreno or max(corrs) < 0.08:
            ref_phase, _, _, ref_corrs = _detect_shift_robust(orig, use_840_hint=False)
            if max(ref_corrs) >= 0.08:
                if max(corrs) >= 0.08:
                    use_adreno, _ = _decide_adreno_robust(orig, np.float32(exact_shift), prefer_840=True, ref_shift=ref_phase)
                else:
                    use_adreno = False
                if not use_adreno:
                    exact_shift, corrs = ref_phase, ref_corrs
            elif max(corrs) >= 0.08:
                use_adreno = True
        return exact_shift, use_adreno, corrs
    use_adreno = False
    if allow_other_840 and max(corrs) >= 0.08:
        cand_ad, _ = _decide_adreno_robust(orig, np.float32(exact_shift), prefer_840=False)
        if cand_ad:
            ad_phase, _, _, ad_corrs = _detect_shift_robust(orig, use_840_hint=True)
            if max(ad_corrs) >= 0.08:
                confirmed, _ = _decide_adreno_robust(orig, np.float32(ad_phase), prefer_840=False, ref_shift=exact_shift)
                if confirmed:
                    return ad_phase, True, ad_corrs
    return exact_shift, use_adreno, corrs


def _verify_x7u_phase(orig: np.ndarray) -> tuple:
    """Confirm the candidate X7U geometry against a shifted negative control."""
    H, W = orig.shape
    if W not in _X7U_LAYOUTS or H not in (6144, 3072):
        return False, 0.0
    corrs = []
    bands_y = (200, 1400, 4800) if H == 6144 else (200, 1200, 2400)
    for y0 in bands_y:
        p0 = orig[y0:y0 + 128:2, ::4]
        p2 = orig[y0 + 2:y0 + 130:2, ::4]
        dy = p2 - p0
        in_b = (p0 > 0) & (p2 > 0) & (p0 < 65000) & (p2 < 65000)
        if int(in_b.sum()) < 512:
            continue
        thr = float(np.quantile(np.abs(dy[in_b]), 0.4))
        m = in_b & (np.abs(dy) <= max(thr, 30.0))
        if int(m.sum()) < 256:
            m = in_b
        dy_m = dy[m].astype(np.float64)
        dy_m -= dy_m.mean()
        dy_n = math.sqrt(float(dy_m @ dy_m)) + 1e-12
        yy, xx = np.meshgrid(np.arange(y0, y0 + 128, 2, dtype=np.int64),
                             np.arange(0, W, 4, dtype=np.int64), indexing="ij")
        n0 = _x7u_index(yy[m], xx[m], W)
        n2 = _x7u_index(yy[m] + 2, xx[m], W)
        df = (_rgb_field_mode(n2, np.float32(0.0), "x7u_750") - _rgb_field_mode(n0, np.float32(0.0), "x7u_750")).sum(1).astype(np.float64)
        df -= df.mean()
        r_ok = float((dy_m @ df) / (dy_n * (math.sqrt(float(df @ df)) + 1e-12)))
        df_bad = (_rgb_field_mode(n2 + 64, np.float32(0.0), "x7u_750") - _rgb_field_mode(n0 + 64, np.float32(0.0), "x7u_750")).sum(1).astype(np.float64)
        df_bad -= df_bad.mean()
        r_bad = float((dy_m @ df_bad) / (dy_n * (math.sqrt(float(df_bad @ df_bad)) + 1e-12)))
        corrs.append((r_ok, r_bad))
    if not corrs:
        return False, 0.0
    best_ok = max(a for a, _ in corrs)
    med_gap = float(np.median([a - b for a, b in corrs]))
    return (best_ok > 0.08 and med_gap > 0.04), best_ok


def _witnesses_cfa(a: np.ndarray, shift: np.float32, cfa: str, sin_mode: str,
                   stride: int = None, offset: int = 0):
    """Build two alternating height-band folds of same-colour vertical differences for any 2x2 CFA."""
    h, w = a.shape
    st = w if stride is None else stride
    # Cover upper, mid, and lower bands while keeping the RGB proxy 4-8 rows away from the tested pair.
    if h >= 2200:
        ranges = [(96, min(504, h - 20)), (548, min(1004, h - 20)),
                  (h // 3 + 16, h * 7 // 16 - 20), (h * 7 // 16 + 20, h * 13 // 24 - 12),
                  (h * 2 // 3 + 16, h * 3 // 4 - 20), (h * 3 // 4 + 20, h - 96)]
    else:
        margin = max(16, min(64, h // 24))
        step = (h - 2 * margin) // 6
        ranges = [(margin + b * step, margin + (b + 1) * step - 16) for b in range(6)]
    rng = np.random.default_rng(983)
    y_parts, x_parts, folds = [], [], []
    for band, (lo, hi) in enumerate(ranges):
        if hi - lo < 16:
            continue
        sy_w, sx_w = (3, 7) if h * w < 10_000_000 else ((4, 9) if h * w < 20_000_000 else (7, 15))
        yy, xx = np.meshgrid(np.arange(lo, hi, sy_w), np.arange(8, w - 16, sx_w), indexing="ij")
        y_parts.append(yy.ravel())
        x_parts.append(xx.ravel() + rng.integers(0, sx_w, xx.size))
        folds.append(np.full(yy.size, band % 2, dtype=bool))
    if not y_parts:
        return None
    y, x, fold = map(np.concatenate, (y_parts, x_parts, folds))
    x = np.minimum(x, w - 4)
    j, k = y & ~1, x & ~1

    r_idx = cfa.index("R")
    b_idx = cfa.index("B")
    g_idxs = [idx for idx, ch in enumerate(cfa) if ch == "G"]
    ry, rx = r_idx // 2, r_idx % 2
    by, bx = b_idx // 2, b_idx % 2
    g0y, g0x = g_idxs[0] // 2, g_idxs[0] % 2
    g1y, g1x = g_idxs[1] // 2, g_idxs[1] % 2

    def rgb(d):
        return np.stack((a[j + d + ry, k + rx].astype("f"),
                         0.5 * (a[j + d + g0y, k + g0x].astype("f") + a[j + d + g1y, k + g1x]),
                         a[j + d + by, k + bx].astype("f")), axis=1)

    upper = 0.5 * (rgb(-6) + rgb(-4))
    lower = 0.5 * (rgb(6) + rgb(8))
    c = 0.5 * (upper + lower)
    good = (c.min(1) >= 42) & (c.max(1) < 56000)
    good &= np.max(np.abs(upper - lower), axis=1) < 45.0 + 0.045 * c.mean(1)
    good &= (a[y, x] > 0) & (a[y + 2, x] > 0) & (a[y, x] < 65535) & (a[y + 2, x] < 65535)
    y, x, fold = y[good], x[good], fold[good]
    if len(y) < 4096:
        return None
    if sin_mode == "x7u_750":
        n0 = _x7u_index(y, x, w)
        n2 = _x7u_index(y + 2, x, w)
    else:
        n0 = y * st + x + offset
        n2 = (y + 2) * st + x + offset
    u = _rgb_field_mode(n2, shift, sin_mode) - _rgb_field_mode(n0, shift, sin_mode)
    return c[good], u, a[y + 2, x].astype("f") - a[y, x].astype("f"), fold


def _match_rows_4gen(witnesses, choices):
    """Profile-independent Huber scoring across candidates with two-fold SE-gated gain verification."""
    if witnesses is None or not choices:
        return None, {}
    rgb, field, observed, fold = witnesses
    preds = {}
    for name in choices:
        p = np.asarray(_PROFILE_ROWS_4GEN[name], dtype="f")
        preds[name] = (field * np.sqrt(np.maximum(rgb * (p[:3] / 256) + p[3:], 1e-6))).sum(1)

    fold_caps = []
    for k in (~fold, fold):
        cnt = int(np.count_nonzero(k))
        if cnt < 2048:
            return None, {}
        max_sc = max(math.sqrt(float(preds[n][k].astype("d") @ preds[n][k].astype("d")) / cnt) for n in choices)
        if max_sc < 0.5:
            return None, {}
        fold_caps.append(2.0 * max_sc)

    tests = {}
    for name in choices:
        pred = preds[name]
        values = []
        for fi, k in enumerate((~fold, fold)):
            d = observed[k].astype("d")
            u = pred[k].astype("d")
            energy = float(u @ u)
            if energy < 1.0:
                return None, {}
            scale = math.sqrt(energy / len(u))
            cap_cmp = fold_caps[fi]
            r = d - u
            cost = float(np.mean(np.minimum(np.abs(r), cap_cmp)))
            c_own = 2.0 * scale
            r_c = np.clip(r, -c_own, c_own)
            gain = 1.0 + float((u @ r_c) / energy)
            se = math.sqrt(float(np.sum((u * r_c) ** 2))) / energy
            reduction = (float(np.mean(np.minimum(np.abs(d), c_own))) - float(np.mean(np.minimum(np.abs(r), c_own)))) / scale
            values.append((cost, gain, reduction, se, len(u)))
        tests[name] = values

    chosen = min(tests, key=lambda name: tests[name][0][0])
    if chosen != min(tests, key=lambda name: tests[name][1][0]):
        return None, tests
    for cost, gain, reduction, se, cnt in tests[chosen]:
        if abs(gain - 1.0) > 0.07 or se > 0.035 or reduction <= 0.015 or (gain / max(se, 1e-6)) < 15.0:
            return None, tests
    return chosen, tests


def _fit_frame_profile(witnesses):
    """Fit full-dynamic-range 6-param RGB model on fold 0 and cross-validate strictly on fold 1."""
    if witnesses is None:
        return None, None
    rgb, field, observed, fold = witnesses
    m0, m1 = ~fold, fold
    if int(m0.sum()) < 2048 or int(m1.sum()) < 2048:
        return None, None

    def _fit_subset(mask, init):
        C = rgb[mask].astype(np.float64) / 256.0
        U = field[mask].astype(np.float64)
        DY = observed[mask].astype(np.float64)
        p = init.copy()
        # Levenberg-Marquardt damping stabilizes Gauss-Newton steps; predictive accuracy is gated on held-out fold 1.
        for _ in range(14):
            v = np.maximum(C * p[:3] + p[3:], 0.25)
            amp = np.sqrt(v)
            pred = (U * amp).sum(1)
            res = DY - pred
            sc = np.maximum(np.sqrt(np.maximum((U * U * v).sum(1), 1.0)) * 2.0, 4.0)
            wt = np.minimum(1.0, sc / np.maximum(np.abs(res), 1e-8)) / (sc * sc)
            s = U * (0.5 / amp)
            J = np.column_stack([s * C, s])
            H = J.T @ (wt[:, None] * J) + np.eye(6) * 1e-5
            g = J.T @ (wt * res)
            try:
                step = np.linalg.solve(H, g)
            except np.linalg.LinAlgError:
                break
            def obj(q):
                vv = np.maximum(C * q[:3] + q[3:], 0.25)
                rr = np.abs(DY - (U * np.sqrt(vv)).sum(1))
                return float(np.sum(np.where(rr <= sc, 0.5 * rr * rr, sc * (rr - 0.5 * sc)) / (sc * sc)))
            base_o = obj(p)
            for fac in (1.0, 0.5, 0.25, 0.125, 0.0625):
                q = np.clip(p + fac * step, [0.0, 0.0, 0.0, 0.25, 0.25, 0.25], [2000.0, 2000.0, 2000.0, 4000.0, 4000.0, 4000.0])
                if obj(q) < base_o - 1e-9:
                    p = q
                    break
            else:
                break
        return p

    # Quick scalar OLS init from fold 0
    u_sum = field[m0].sum(1).astype(np.float64)
    dy0 = observed[m0].astype(np.float64)
    a0 = max(float((u_sum @ dy0) / max(float(u_sum @ u_sum), 1.0)), 1.0)
    lum0 = float(np.median(rgb[m0].mean(1))) / 256.0
    init = np.array([min(a0 * a0 / max(2.0 * lum0, 1.0), 300.0)] * 3 + [max(a0 * a0 * 0.5, 1.0)] * 3, dtype=np.float64)

    p_f0 = _fit_subset(m0, init)
    # Validate p_f0 on completely held-out fold 1!
    u1 = (field[m1].astype(np.float64) * np.sqrt(np.maximum(rgb[m1].astype(np.float64) / 256.0 * p_f0[:3] + p_f0[3:], 0.25))).sum(1)
    d1 = observed[m1].astype(np.float64)
    e1 = float(u1 @ u1)
    if e1 < 1.0:
        return None, None
    sc1 = math.sqrt(e1 / len(u1))
    r1 = d1 - u1
    r1_c = np.clip(r1, -2.0 * sc1, 2.0 * sc1)
    gain1 = 1.0 + float((u1 @ r1_c) / e1)
    se1 = math.sqrt(float(np.sum((u1 * r1_c) ** 2))) / e1
    red1 = (float(np.mean(np.minimum(np.abs(d1), 2.0 * sc1))) - float(np.mean(np.minimum(np.abs(r1), 2.0 * sc1)))) / sc1
    if abs(gain1 - 1.0) > 0.12 or se1 > 0.05 or red1 <= 0.015 or (gain1 / max(se1, 1e-6)) < 12.0:
        return None, (gain1, red1, se1)

    # Refit on all witnesses for lowest variance once held-out validation passes!
    p_all = _fit_subset(np.ones(len(observed), dtype=bool), p_f0)
    return p_all.astype(np.float32), (gain1, red1, se1)


def _profile_for_frame_4gen(a: np.ndarray, shift: np.float32, choices: tuple,
                            cfa: str, sin_mode: str, stride: int = None, offset: int = 0):
    """Select verified fixed profile if available; otherwise fit and cross-validate per-frame RGB profile."""
    wit = _witnesses_cfa(a, shift, cfa, sin_mode, stride=stride, offset=offset)
    if choices:
        selected, scores = _match_rows_4gen(wit, choices)
        if selected is not None:
            msg = " / ".join(f"{value[1]:.4f}" for value in scores[selected])
            print(f"    已验证固定参数 {selected}，两组实测幅度比 {msg}")
            return np.asarray(_PROFILE_ROWS_4GEN[selected], dtype=np.float32), selected
    p_fit, info = _fit_frame_profile(wit)
    if p_fit is not None:
        g1, red1, se1 = info
        print(f"    已通过单帧全亮度三路拟合（留出折幅度比 {g1:.4f}，SE={se1:.4f}）")
        return p_fit, "frame_rgb"
    print("    双折未确认全亮度三路模型")
    return None, None


def _contiguous_gauss_gen(first: int, size: int, shift: np.float32, sin_mode: str,
                          deterministic: bool = False, *, adreno840_mean: bool = False) -> np.ndarray:
    """Generate z/3 (or the Adreno 840 mean) while sharing random values between adjacent pixels."""
    if (deterministic or adreno840_mean) and sin_mode == "adreno840" and size >= 1024 and 0 <= first < (1 << 26):
        lib = _get_span_lib()
        if lib is not None:
            if adreno840_mean:
                out = np.empty(size, dtype=np.float32)
                if lib.rm840_span(first, size, float(shift), None, out.ctypes.data):
                    return out
            else:
                out = np.empty((size, 3), dtype=np.float64)
                if lib.rm840_span64(first, size, float(shift), out.ctypes.data):
                    return out
    n = np.arange(first, first + size + 301, dtype=np.int64)
    if sin_mode == "x7u_750":
        return _rgb_field_mode(n[:size], shift, "x7u_750", deterministic=deterministic)
    s = n.astype(np.float32) + np.float32(shift)
    if s[-1] >= 2**26 - 512:
        if adreno840_mean:
            return _adreno_noise_s(s[:size], random=_pro_random_840)
        return _rgb_field_mode(n[:size], shift, sin_mode, deterministic=deterministic)
    rnd = _random_fn_for_mode(sin_mode)
    if s[0] >= 2**23:
        origin = int(s[0])
        tab = rnd(np.arange(origin, int(s[size - 1]) + 309, dtype=np.int64).astype(np.float32))
        def random_at(d):
            return tab[(s[:size] + np.float32(d)).astype(np.int32) - origin]
    else:
        tab = rnd(s)
        def random_at(d):
            u = s[:size] + np.float32(d)
            valid = s[d:d + size] == u
            if valid.all():
                return tab[d:d + size]
            if valid.mean() < 0.5:
                return rnd(u)
            result = tab[d:d + size].copy()
            result[~valid] = rnd(u[~valid])
            return result
    if adreno840_mean:
        g0, g1, g2 = (_adreno840_gauss_f64(random_at(i), random_at(100 * i)) for i in (1, 2, 3))
        return (((g0 + g1) + g2) / 3.0).astype(np.float32)
    gauss = _det_gauss_f64 if deterministic else _pro_gauss
    div = 3.0 if deterministic else np.float32(3)
    return np.stack([gauss(random_at(i), random_at(100 * i)) / div
                     for i in (1, 2, 3)], axis=-1)


_CL_REPORTED = False
_CL_DISABLED = False


def _contiguous_rgb_f32(first, size, shift, sin_mode):
    global _CL_REPORTED, _CL_DISABLED
    if (_USE_GPU and not _CL_DISABLED and sys.platform != "darwin" and sin_mode == "adreno840"
            and size >= 65536 and first >= 0 and first + size <= (1 << 26)
            and abs(shift) <= 1024 and np.float32(first + size - 1) + np.float32(shift) < (1 << 26) - 512):
        lib = _get_span_lib()
        name = lib.rm840_opencl_name() if lib is not None else None
        if name:
            out = np.empty((size, 3), dtype=np.float32)
            if lib.rm840_opencl_rgb(first, size, float(shift), out.ctypes.data):
                if not _CL_REPORTED:
                    with _BUILD_LOCK:
                        if not _CL_REPORTED:
                            print(f"    RGB 噪声场：OpenCL（{name.decode(errors='replace')}）")
                            _CL_REPORTED = True
                return out
            _CL_DISABLED = True
    return _contiguous_gauss_gen(first, size, shift, sin_mode, deterministic=True).astype(np.float32)


def _camera_rgb_cfa(plane: np.ndarray, cfa: str) -> np.ndarray:
    """Edge-directed RGB proxy for any 2x2 Bayer CFA (RGGB/GBRG/GRBG/BGGR), used only for noise amplitude."""
    h, w = plane.shape
    if h * w >= 65536 and cfa in _METAL_CFA_IDS:
        lib = _get_metal_lib()
        if lib is not None:
            pc = np.ascontiguousarray(plane, dtype=np.float32)
            out = np.empty((h, w, 3), dtype=np.float32)
            if lib.rm_camera_rgb_cfa(pc.ctypes.data, out.ctypes.data, h, w, _METAL_CFA_IDS[cfa]):
                return out
    out = np.empty((h, w, 3), dtype=np.float32)
    p = np.pad(plane, 2, mode="reflect")
    c = p[2:-2, 2:-2]
    l1, r1 = p[2:-2, 1:-3], p[2:-2, 3:-1]
    u1, d1 = p[1:-3, 2:-2], p[3:-1, 2:-2]
    l2, r2 = p[2:-2, :-4], p[2:-2, 4:]
    u2, d2 = p[:-4, 2:-2], p[4:, 2:-2]
    tl, tr = p[1:-3, 1:-3], p[1:-3, 3:-1]
    bl, br = p[3:-1, 1:-3], p[3:-1, 3:-1]

    # Hamilton-Adams soft directional Green at R/B sites
    gh = (l1 + r1) * np.float32(0.5)
    gv = (u1 + d1) * np.float32(0.5)
    dh = np.abs(l1 - r1) + np.abs(np.float32(2.0) * c - l2 - r2)
    dv = np.abs(u1 - d1) + np.abs(np.float32(2.0) * c - u2 - d2)
    wh = np.float32(1.0) / (dh * dh + np.float32(16.0))
    wv = np.float32(1.0) / (dv * dv + np.float32(16.0))
    g_est = (wh * gh + wv * gv) / (wh + wv)

    r_idx = cfa.index("R")
    b_idx = cfa.index("B")
    ry, rx = r_idx // 2, r_idx % 2
    by, bx = b_idx // 2, b_idx % 2
    g_sites = [(idx // 2, idx % 2) for idx, ch in enumerate(cfa) if ch == "G"]

    G = c.copy()
    G[ry::2, rx::2] = g_est[ry::2, rx::2]
    G[by::2, bx::2] = g_est[by::2, bx::2]
    out[..., 1] = G

    # Green-similarity weighted R/B interpolation
    gp = np.pad(G, 1, mode="reflect")
    gl, gr = gp[1:-1, :-2], gp[1:-1, 2:]
    gu, gd = gp[:-2, 1:-1], gp[2:, 1:-1]
    gtl, gtr = gp[:-2, :-2], gp[:-2, 2:]
    gbl, gbr = gp[2:, :-2], gp[2:, 2:]

    wl = np.float32(1.0) / ((gl - G) ** 2 + np.float32(16.0))
    wr = np.float32(1.0) / ((gr - G) ** 2 + np.float32(16.0))
    h_interp = (wl * l1 + wr * r1) / (wl + wr)
    wu = np.float32(1.0) / ((gu - G) ** 2 + np.float32(16.0))
    wd = np.float32(1.0) / ((gd - G) ** 2 + np.float32(16.0))
    v_interp = (wu * u1 + wd * d1) / (wu + wd)

    wtl = np.float32(1.0) / ((gtl - G) ** 2 + np.float32(16.0))
    wtr = np.float32(1.0) / ((gtr - G) ** 2 + np.float32(16.0))
    wbl = np.float32(1.0) / ((gbl - G) ** 2 + np.float32(16.0))
    wbr = np.float32(1.0) / ((gbr - G) ** 2 + np.float32(16.0))
    diag_interp = (wtl * tl + wtr * tr + wbl * bl + wbr * br) / (wtl + wtr + wbl + wbr)

    # R site: R=center, B=diag
    out[ry::2, rx::2, 0] = c[ry::2, rx::2]
    out[ry::2, rx::2, 2] = diag_interp[ry::2, rx::2]
    # B site: B=center, R=diag
    out[by::2, bx::2, 2] = c[by::2, bx::2]
    out[by::2, bx::2, 0] = diag_interp[by::2, bx::2]
    # G sites: horizontal neighbors match the color on the same row
    for gy, gx in g_sites:
        if gy == ry:
            out[gy::2, gx::2, 0] = h_interp[gy::2, gx::2]
            out[gy::2, gx::2, 2] = v_interp[gy::2, gx::2]
        else:
            out[gy::2, gx::2, 2] = h_interp[gy::2, gx::2]
            out[gy::2, gx::2, 0] = v_interp[gy::2, gx::2]
    np.clip(out, np.float32(0.0), np.float32(65535.0), out=out)
    return out


def _solve_own_quad(y_eff: np.ndarray, g: np.ndarray, a: float, b: float,
                    prior=None) -> np.ndarray:
    """Constrained continuous local inverse of S + g*sqrt(a*S + b) = y_eff on [0, 65535].
    Evaluates both quadratic branches (handling non-monotonic dark/low-read regimes), selects the valid root
    nearest `prior`, and minimizes the constrained forward residual when no real root exists."""
    y, g = np.broadcast_arrays(np.asarray(y_eff, dtype=np.float64), np.asarray(g, dtype=np.float64))
    if a < 0.0 or b < 0.0:
        raise ValueError("noise variance parameters must be nonnegative")
    if a == 0.0:
        return np.clip(y - g * math.sqrt(b), 0.0, 65535.0)
    ag = a * g
    disc = ag * ag + 4.0 * (a * y + b)
    sd = np.sqrt(np.maximum(disc, 0.0))
    tp = 0.5 * (-ag + sd)
    tm = 0.5 * (-ag - sd)
    xp, xm = y - g * tp, y - g * tm
    sb = math.sqrt(b)
    vp = (disc >= 0.0) & (tp >= sb) & (xp >= 0.0) & (xp <= 65535.0)
    vm = (disc >= 0.0) & (tm >= sb) & (xm >= 0.0) & (xm <= 65535.0)
    if prior is None:
        prior = xp
    choose_m = vm & (~vp | (np.abs(xm - prior) < np.abs(xp - prior)))
    turn = np.clip(np.where(g < 0.0, a * g * g / 4.0 - b / a, 0.0), 0.0, 65535.0)
    r0 = np.abs(g * sb - y)
    r1 = np.abs(65535.0 + g * math.sqrt(a * 65535.0 + b) - y)
    rt = np.abs(turn + g * np.sqrt(a * turn + b) - y)
    fallback = np.where(r0 <= r1, 0.0, 65535.0)
    fallback = np.where(rt < np.minimum(r0, r1), turn, fallback)
    return np.where(choose_m, xm, np.where(vp, xp, fallback))


def _zero_integer_interval(y_eff, g, a: float, b: float):
    """Exact integer feasible set {S in Z intersect [0, 65535] : S + g*sqrt(a*S + b) < y_eff}.
    Empty set is encoded as lo=1, hi=0. Vectorized 16-step binary search on both monotonic branches."""
    y, g = np.broadcast_arrays(np.asarray(y_eff, dtype=np.float64), np.asarray(g, dtype=np.float64))
    def value(x):
        return x + g * np.sqrt(a * x + b)
    turn = np.clip(np.where(g < 0.0, a * g * g / 4.0 - b / a, 0.0), 0.0, 65535.0) if a > 0.0 else np.zeros_like(y)
    m0 = np.floor(turn).astype(np.int32)
    m1 = np.ceil(turn).astype(np.int32)
    mid = np.where(value(m0) <= value(m1), m0, m1)
    ok = value(mid) < y
    l, r = np.full_like(mid, -1), mid.copy()
    for _ in range(16):
        m = (l + r) // 2
        good = (m >= 0) & (value(np.maximum(m, 0)) < y)
        r = np.where(good, m, r)
        l = np.where(good, l, m)
    lower = r
    l, r = mid.copy(), np.full_like(mid, 65536)
    for _ in range(16):
        m = (l + r) // 2
        good = value(m) < y
        l = np.where(good, m, l)
        r = np.where(good, r, m)
    return np.where(ok, lower, 1).astype(np.uint16), np.where(ok, l, 0).astype(np.uint16)


def _inverse_strip_cfa(raw: np.ndarray, field: np.ndarray, p: np.ndarray, cfa: str,
                       return_intervals: bool = False):
    """Two-pass CFA inverse: Pass 1 Picard + Pass 2 exact dual-root own-channel quadratic solve (radius 6)."""
    observed = raw.astype(np.float32)
    rgb = _camera_rgb_cfa(observed, cfa)
    rgb *= p[:3] / np.float32(256)
    rgb += p[3:]
    np.sqrt(rgb, out=rgb)
    rgb *= field
    delta = (rgb[..., 0] + rgb[..., 1]) + rgb[..., 2]
    current = np.clip(observed - delta, 0, 65535)

    rgb = _camera_rgb_cfa(current, cfa).astype(np.float64)
    rgb *= p[:3].astype(np.float64) / 256.0
    rgb += p[3:].astype(np.float64)
    np.maximum(rgb, 0.0, out=rgb)
    np.sqrt(rgb, out=rgb)
    rgb *= field
    out = np.empty(raw.shape, dtype=np.float64)
    lower = np.ones(raw.shape, dtype=np.uint16) if return_intervals else None
    upper = np.zeros(raw.shape, dtype=np.uint16) if return_intervals else None
    for idx, ch in enumerate(cfa):
        c0 = "RGB".index(ch)
        sl = np.s_[idx // 2::2, idx % 2::2]
        others = [j for j in range(3) if j != c0]
        d_other = rgb[sl][..., others[0]] + rgb[sl][..., others[1]]
        g0 = field[sl][..., c0]
        a0, b0 = float(p[c0]) / 256.0, float(p[3 + c0])
        out[sl] = _solve_own_quad(observed[sl].astype(np.float64) - d_other, g0, a0, b0, prior=current[sl])
        if return_intervals:
            zero = raw[sl] == 0
            if np.any(zero):
                # Truncation floor(S + delta) == 0 implies S + delta < 1.0
                lo, hi = _zero_integer_interval(1.0 - d_other[zero], g0[zero], a0, b0)
                lower[sl][zero], upper[sl][zero] = lo, hi
                feasible = lo <= hi
                initial = out[sl][zero]
                out[sl][zero] = np.where(feasible, np.clip(np.rint(initial), lo, hi), initial)
    out[raw == 65535] = 65535.0
    clean = np.rint(np.clip(out, 0.0, 65535.0)).astype(np.uint16)
    if return_intervals:
        return clean, (lower, upper)
    return clean


def _erfcx_pos(x: np.ndarray) -> np.ndarray:
    """Cody (1969) float64 rational approximation for erfcx(x) = exp(x^2)*erfc(x), x >= 0 (rel err < 1e-15)."""
    x = np.asarray(x, dtype=np.float64)
    out = np.empty_like(x)
    m1 = x <= 4.0
    if np.any(m1):
        z = x[m1]
        p = (3.16112374387056560e00, 1.13864154151050156e02, 3.77485237685302021e02,
             3.20937758913846947e03, 1.85777706184603153e-01)
        q = (2.36012909523441209e01, 2.44024637934444173e02, 1.28261652607737228e03,
             2.84423683343917062e03)
        m0 = z < 0.46875
        r = np.empty_like(z)
        if np.any(m0):
            u = z[m0]
            u2 = u * u
            num = (((p[4] * u2 + p[0]) * u2 + p[1]) * u2 + p[2]) * u2 + p[3]
            den = (((u2 + q[0]) * u2 + q[1]) * u2 + q[2]) * u2 + q[3]
            r[m0] = np.exp(u2) * (1.0 - u * num / den)
        if np.any(~m0):
            u = z[~m0]
            c = (5.64188496988670089e-01, 8.88314979438837594e00, 6.61191906371416295e01,
                 2.98635138197400131e02, 8.81952221241769090e02, 1.71204761263407058e03,
                 2.05107837782607147e03, 1.23033935479799725e03, 2.15311535474403846e-08)
            d = (1.57449261107098347e01, 1.17693950891312499e02, 5.37181101862009858e02,
                 1.62138957456669019e03, 3.29079923573345963e03, 4.36261909014324716e03,
                 3.43936767414372164e03, 1.23033935480374942e03)
            num = (((((((c[8] * u + c[0]) * u + c[1]) * u + c[2]) * u + c[3]) * u + c[4]) * u + c[5]) * u + c[6]) * u + c[7]
            den = (((((((u + d[0]) * u + d[1]) * u + d[2]) * u + d[3]) * u + d[4]) * u + d[5]) * u + d[6]) * u + d[7]
            r[~m0] = num / den
        out[m1] = r
    if np.any(~m1):
        u = x[~m1]
        inv_u = 1.0 / u
        inv_u2 = inv_u * inv_u
        pp = (3.05326634961232344e-01, 3.60344899949804439e-01, 1.25781726111229246e-01,
              1.60837851487422766e-02, 6.58749161529837803e-04, 1.63153871373020978e-02)
        qq = (2.56852019228982242e00, 1.87295284992346047e00, 5.27905102951428412e-01,
              6.05183413124413191e-02, 2.33520497626869185e-03)
        num = ((((pp[5] * inv_u2 + pp[0]) * inv_u2 + pp[1]) * inv_u2 + pp[2]) * inv_u2 + pp[3]) * inv_u2 + pp[4]
        den = ((((inv_u2 + qq[0]) * inv_u2 + qq[1]) * inv_u2 + qq[2]) * inv_u2 + qq[3]) * inv_u2 + qq[4]
        out[~m1] = inv_u * (0.56418958354775628695 - inv_u2 * num / den)
    return out


def _trunc_normal_mean(mu: np.ndarray, sigma: np.ndarray, hi: np.ndarray) -> np.ndarray:
    """Numerically stable E[S | 0 <= S <= hi] for S ~ N(mu, sigma^2) via Mills ratio / erfcx (no tail cancellation)."""
    mu = np.asarray(mu, dtype=np.float64)
    s = np.maximum(np.asarray(sigma, dtype=np.float64), 0.75)
    hi = np.maximum(np.asarray(hi, dtype=np.float64), 0.0)
    a = -mu / s
    b = (hi - mu) / s
    inv_s2 = 0.7071067811865475244
    sp2 = 1.2533141373155002512

    ez = np.empty_like(a)
    tiny = (b - a) <= 1e-7
    ez[tiny] = 0.5 * (a[tiny] + b[tiny])

    # Right tail: 0 <= a < b
    rt = (~tiny) & (a >= 0.0)
    if np.any(rt):
        ar, br = a[rt], b[rt]
        d = 0.5 * (br - ar) * (br + ar)
        e = np.exp(-d)
        denom = _erfcx_pos(ar * inv_s2) * sp2 - e * _erfcx_pos(br * inv_s2) * sp2
        ez[rt] = np.where(denom > 1e-300, -np.expm1(-d) / np.where(denom > 1e-300, denom, 1.0), 0.5 * (ar + br))

    # Left tail: a < b <= 0 (symmetric reflection)
    lt = (~tiny) & (b <= 0.0)
    if np.any(lt):
        ar, br = -b[lt], -a[lt]
        d = 0.5 * (br - ar) * (br + ar)
        e = np.exp(-d)
        denom = _erfcx_pos(ar * inv_s2) * sp2 - e * _erfcx_pos(br * inv_s2) * sp2
        ez[lt] = -np.where(denom > 1e-300, -np.expm1(-d) / np.where(denom > 1e-300, denom, 1.0), 0.5 * (ar + br))

    # Straddling 0: a < 0 < b
    mid = (~tiny) & (a < 0.0) & (b > 0.0)
    if np.any(mid):
        am, bm = a[mid], b[mid]
        pa = np.exp(-0.5 * am * am) * 0.39894228040143267794
        pb = np.exp(-0.5 * bm * bm) * 0.39894228040143267794
        Z = 1.0 - 0.5 * (np.exp(-0.5 * bm * bm) * _erfcx_pos(bm * inv_s2) +
                         np.exp(-0.5 * am * am) * _erfcx_pos((-am) * inv_s2))
        ez[mid] = np.where(Z > 1e-12, (pa - pb) / np.where(Z > 1e-12, Z, 1.0), 0.5 * (am + bm))

    return np.clip(mu + s * ez, 0.0, hi)


def _restore_floor_cfa(raw: np.ndarray, clean: np.ndarray, cfa: str, intervals=None):
    """Bound only censored (raw==0) sites across all 4 CFA channels via green-ratio chroma guidance + MMSE."""
    h, w = raw.shape
    offsets = [(2 * i, 2 * j) for i in range(-2, 3) for j in range(-2, 3) if i or j]
    total = [0] * 4
    if min(h, w) < 12 or not np.any(raw == 0):
        return total

    g_sites = [(idx // 2, idx % 2) for idx, ch in enumerate(cfa) if ch == "G"]
    green = np.zeros_like(raw, dtype=np.float32)
    valid = np.zeros_like(raw, dtype=np.uint8)
    for i, j in g_sites:
        ok = raw[i::2, j::2] > 0
        valid[i::2, j::2] = ok
        green[i::2, j::2] = np.where(ok, clean[i::2, j::2], 0)

    region = np.s_[1:-1, 1:-1]
    for i, j in ((0, 0), (0, 1), (1, 0), (1, 1)):
        src = raw[i::2, j::2]
        if not np.any(src == 0):
            continue
        is_g = (i, j) in g_sites
        neighbours = ((-1, -1), (1, 1), (-1, 1), (1, -1)) if is_g else ((-1, 0), (1, 0), (0, -1), (0, 1))
        guide = np.zeros((h // 2, w // 2), dtype=np.float32)
        count = np.zeros_like(guide, dtype=np.uint8)
        for dy, dx in neighbours:
            key = np.s_[2 + i + dy:h - 2 + i + dy:2, 2 + j + dx:w - 2 + j + dx:2]
            guide[region] += green[key]
            count[region] += valid[key]
        guide /= np.maximum(count, 1)

        for y0 in range(3, h // 2 - 3, 96):
            y1 = min(y0 + 96, h // 2 - 3)
            part = np.s_[y0:y1, 3:-3]
            if intervals is not None:
                lo_p, hi_p = (v[i::2, j::2][part] for v in intervals)
                yy, xx = np.nonzero((src[part] == 0) & (lo_p < hi_p))
            else:
                yy, xx = np.nonzero((src[part] == 0) & (clean[i::2, j::2][part] > 0))
            yy += y0
            xx += 3
            for start in range(0, len(yy), 16384):
                y, x = yy[start:start + 16384], xx[start:start + 16384]
                target = guide[y, x]
                a, b = 2 * y + i, 2 * x + j
                values = np.empty((len(offsets), len(y)), dtype="f")
                scaled = np.empty_like(values)
                similar = np.empty_like(values, dtype=bool)
                for index, (dy, dx) in enumerate(offsets):
                    k = y + dy // 2, x + dx // 2
                    gk = guide[k]
                    gap = gk - target
                    ok = raw[a + dy, b + dx] > 0
                    val = np.where(ok, clean[a + dy, b + dx], np.nan)
                    values[index] = val
                    similar[index] = ok & (count[k] >= 2) & (np.abs(gap) <= 4.0 + 0.08 * target)
                    if not is_g:
                        ratio = np.clip((target + 4.0) / (gk + 4.0), 0.5, 2.0)
                        good_r = ok & (count[k] >= 2) & (np.abs(gap) <= 12.0 + 0.25 * target)
                        scaled[index] = np.where(good_r, val * ratio, np.nan)
                    else:
                        scaled[index] = val

                enough = np.isfinite(values).sum(0) >= 6
                if not enough.any():
                    continue
                values = values[:, enough]
                scaled = scaled[:, enough]
                similar = similar[:, enough]
                a, b = a[enough], b[enough]
                y_e, x_e = y[enough], x[enough]

                has_guide = count[y_e, x_e] >= 2
                if not is_g:
                    use_sim = has_guide & (similar.sum(0) >= 4)
                    use_r = has_guide & (np.isfinite(scaled).sum(0) >= 4)
                    selected = np.where(use_sim, np.where(similar, scaled, np.nan),
                                        np.where(use_r, scaled, values))
                else:
                    use_sim = has_guide & (similar.sum(0) >= 4)
                    selected = np.where(~use_sim | similar, values, np.nan)

                med = np.nanmedian(selected, axis=0)
                mad = 1.4826 * np.nanmedian(np.abs(selected - med), axis=0)
                if intervals is not None:
                    lower = intervals[0][a, b].astype("f")
                    bound = intervals[1][a, b].astype("f")
                else:
                    lower = 0.0
                    bound = clean[a, b].astype("f")

                # 4-axis directional support (with 2-step fallback when immediate neighbor is also clipped)
                dir_hi = med.copy()
                is_thin = np.zeros(len(a), dtype=bool)
                for dy, dx in ((2, 0), (0, 2), (2, 2), (2, -2)):
                    left = values[offsets.index((dy, dx))]
                    right = values[offsets.index((-dy, -dx))]
                    l2 = values[offsets.index((2 * dy, 2 * dx))]
                    r2 = values[offsets.index((-2 * dy, -2 * dx))]
                    left = np.where(np.isfinite(left), left, l2)
                    right = np.where(np.isfinite(right), right, r2)
                    ori = 0.5 * (left + right)
                    sup = np.isfinite(ori) & (np.abs(left - right) <= 3.0) & (ori <= bound + 1.0)
                    sup &= ori > med + np.maximum(3.0, 2.5 * mad)
                    is_thin |= sup
                    dir_hi = np.where(sup, np.maximum(ori, dir_hi), dir_hi)

                mu_eff = np.where(is_thin, dir_hi, med)
                est = lower + _trunc_normal_mean(mu_eff - lower, np.maximum(mad, 1.0), bound - lower)
                cap = np.clip(np.rint(est), lower, bound)
                if intervals is not None:
                    take = (med <= 128) & (mad <= 8) & (clean[a, b].astype("f") != cap)
                else:
                    take = (med <= 128) & (mad <= 8) & (bound > cap)
                clean[a[take], b[take]] = cap[take].astype(np.uint16)
                total[2 * i + j] += int(take.sum())
    return total


def _invert_profile_cfa(orig: np.ndarray, shift: np.float32, p: np.ndarray,
                        cfa: str, sin_mode: str, is_x7u: bool = False) -> np.ndarray:
    h, w = orig.shape
    clean = np.empty_like(orig)
    has_zero = bool(np.any(orig == 0))
    intervals = (np.ones((h, w), dtype=np.uint16), np.zeros((h, w), dtype=np.uint16)) if has_zero else None
    used_native = False
    if sin_mode == "adreno840" and not is_x7u and cfa in _METAL_CFA_IDS and h * w < (1 << 26) - 512:
        lib = _get_metal_lib()
        if lib is not None:
            orig_c = np.ascontiguousarray(orig, dtype=np.uint16)
            p6 = np.ascontiguousarray(p[:6], dtype=np.float32)
            lo_ptr = intervals[0].ctypes.data if has_zero else 0
            hi_ptr = intervals[1].ctypes.data if has_zero else 0
            if lib.rm_invert_bayer_adreno840(
                orig_c.ctypes.data, clean.ctypes.data, lo_ptr, hi_ptr,
                h, w, ctypes.c_float(float(shift)), p6.ctypes.data, _METAL_CFA_IDS[cfa],
            ):
                used_native = True
    if not used_native:
        # Two edge-directed passes depend on radius 6; an even 6-row halo keeps strip outputs bit-exact.
        def block(y):
            end = min(y + 96, h)
            lo, hi = max(y - 6, 0), min(h, end + 6)
            if is_x7u:
                f = _strip_gauss_x7u(lo, hi, w, deterministic=True).astype(np.float32)
            else:
                f = _contiguous_rgb_f32(lo * w, (hi - lo) * w, shift, sin_mode).reshape(hi - lo, w, 3)
            if has_zero:
                out, local = _inverse_strip_cfa(orig[lo:hi], f, p, cfa, return_intervals=True)
                clean[y:end] = out[y - lo:end - lo]
                for dest, source in zip(intervals, local):
                    dest[y:end] = source[y - lo:end - lo]
            else:
                out = _inverse_strip_cfa(orig[lo:hi], f, p, cfa)
                clean[y:end] = out[y - lo:end - lo]
        if _WORKERS > 1:
            with ThreadPoolExecutor(max_workers=min(4, _WORKERS)) as pool:
                list(pool.map(block, range(0, h, 96)))
        else:
            for y in range(0, h, 96):
                block(y)
    counts = _restore_floor_cfa(orig, clean, cfa, intervals=intervals)
    if sum(counts):
        print(f"    截黑点约束更新 {cfa} 各 {counts} 个")
    return clean


def _compact_prefix_end(buf, endian, root, root_entries, root_next,
                        children, raw_index, raw_entries, raw_next,
                        drop_raw, existing_priv, restoring):
    """Return safe byte offset to truncate dead original RAW tiles (and old DNGPrivateData on restore), or None."""
    rt = {k: (t, n, v) for k, t, n, v in raw_entries}
    if 0x0111 in rt:
        offs = _read_u32_array(buf, endian, *rt[0x0111])
    elif 0x0144 in rt:
        offs = _read_u32_array(buf, endian, *rt[0x0144])
    else:
        return None
    if not offs:
        return None
    cut = min(offs)
    if restoring and existing_priv is not None:
        # existing_priv is (tag, typ, count, off)
        cut = min(cut, existing_priv[3])
    if cut < 8 or cut > len(buf):
        return None

    type_sz = {1: 1, 2: 1, 3: 2, 4: 4, 5: 8, 6: 1, 7: 1, 8: 2, 9: 4, 10: 8, 11: 4, 12: 8}
    raw_ifd_off = root if raw_index == -1 else children[raw_index]
    visited = set()
    max_live = 8

    def scan_ifd(off, is_root=False, is_raw=False):
        nonlocal max_live
        while off and off not in visited:
            visited.add(off)
            ents, nxt = _ifd_at(buf, endian, off)
            if not (is_root or is_raw):
                max_live = max(max_live, off + 2 + 12 * len(ents) + 4)
            tags_map = {t: (ty, cn, va) for t, ty, cn, va in ents}
            for tag, typ, cnt, val in ents:
                if is_raw and tag in drop_raw:
                    continue
                if is_root and tag == 0x014A:
                    for ci, co in enumerate(_read_u32_array(buf, endian, typ, cnt, val)):
                        scan_ifd(co, is_raw=(ci == raw_index))
                    continue
                if (is_root or (raw_index == -1 and is_raw)) and restoring and tag == _PRIVATE_TAG:
                    continue
                nbytes = type_sz.get(typ, 1) * cnt
                if nbytes > 4:
                    max_live = max(max_live, val + nbytes)
                if tag in (0x8769, 0x8825, 0xA005) and cnt == 1 and val >= 8:
                    scan_ifd(val)
            # Check non-RAW image/preview payload ranges (strips, tiles, JPEG preview)
            if not is_raw:
                for off_tag, cnt_tag in ((0x0111, 0x0117), (0x0144, 0x0145), (0x0201, 0x0202)):
                    if off_tag in tags_map and cnt_tag in tags_map:
                        o_arr = _read_u32_array(buf, endian, *tags_map[off_tag])
                        c_arr = _read_u32_array(buf, endian, *tags_map[cnt_tag])
                        for o, c in zip(o_arr, c_arr):
                            max_live = max(max_live, o + c)
            off = nxt
            is_root = False
            is_raw = False

    scan_ifd(root, is_root=True, is_raw=(raw_index == -1))
    if raw_next:
        scan_ifd(raw_next)
    return cut if max_live <= cut else None


def process_one(src: Path, dst: Path, use_adreno: bool, compress: bool = True):
    print(f"\n处理：{src.name}")
    _read_private(src)
    W, H, cfa, _, _ = parse_dng_geometry(src)
    if W % 2 != 0 or H % 2 != 0 or not 2_000_000 <= W * H <= _MAX_PIXELS:
        print(f"    跳过：不支持 {W} × {H} 的图像")
        return False

    orig_u16 = decode_dng_raw(src, W, H)
    orig = orig_u16.astype(np.float32)

    gen = _detect_oppo_gen(src)
    zero_bl = _zero_black_level(src)

    if gen == "X7U":
        if not zero_bl:
            print("    跳过：X7 Ultra 的黑电平非零")
            return False
        ok_x7, r_x7 = _verify_x7u_phase(orig)
        if ok_x7:
            print(f"    识别为 Find X7 Ultra 步长 {_X7U_LAYOUTS[W][0]}（相关性 {r_x7:.3f}）")
            choices = _lens_candidates_4gen(src, gen)
            profile, tag = _profile_for_frame_4gen(orig_u16, np.float32(0.0), choices, cfa, "x7u_750")
            if profile is not None:
                del orig
                clean_u16 = _invert_profile_cfa(orig_u16, np.float32(0.0), profile, cfa, "x7u_750", is_x7u=True)
                payload = _pack_recovery_v2(
                    orig_u16, clean_u16, 1, "x7u_750", cfa, True, np.float32(0.0),
                    (*profile.astype(np.float64), 0.0, 0.0),
                )
                write_compact_dng(src, dst, clean_u16, payload, compress=compress, verify=True)
                print(f"    已保存 {dst}（{dst.stat().st_size / 1048576:.1f} MiB，含恢复数据 {len(payload) / 1048576:.2f} MiB）")
                return True

        print("    跳过：X7 Ultra 坐标或三通道噪声模型未通过实拍验证")
        return False

    exact_shift, sin_mode, corrs = _select_phase_and_sin_model(orig, gen, use_hw_sin=use_adreno)
    if max(corrs[0], corrs[1], corrs[2]) < 0.08:
        print("    跳过：网格状噪点特征不明显")
        return False
    print("    找到疑似网格状噪点，开始处理")

    shift_f32 = np.float32(exact_shift)
    rgb_model = gen == "X9U"
    use_840 = sin_mode == "adreno840"
    use_adreno = use_840
    if sin_mode == "adreno840":
        print(f"    使用 {gen} Adreno 8xx 精确整数规约正弦")
    elif sin_mode == "mali":
        print(f"    使用 {gen} 天玑 / Mali 精确查表多项式正弦")
    else:
        print(f"    使用 {gen} 标准 IEEE float32 正弦")

    if zero_bl:
        choices = _lens_candidates_4gen(src, gen)
        profile, tag = _profile_for_frame_4gen(orig_u16, shift_f32, choices, cfa, sin_mode)
        if profile is not None:
            del orig
            clean_u16 = _invert_profile_cfa(orig_u16, shift_f32, profile, cfa, sin_mode, is_x7u=False)
            payload = _pack_recovery_v2(
                orig_u16, clean_u16, 1, sin_mode, cfa, False, shift_f32,
                (*profile.astype(np.float64), 0.0, 0.0),
            )
            write_compact_dng(src, dst, clean_u16, payload, compress=compress, verify=True)
            print(f"    已保存 {dst}（{dst.stat().st_size / 1048576:.1f} MiB，含恢复数据 {len(payload) / 1048576:.2f} MiB）")
            return True

    field = np.empty((H, W), dtype=np.float32)
    field_strips = [(y0, min(y0 + 256, H)) for y0 in range(0, H, 256)]

    def _fill_field(yr):
        y0, y1 = yr
        if sin_mode == "adreno840" and _get_metal_lib() is None:
            values = _contiguous_gauss_gen(y0 * W, (y1 - y0) * W, shift_f32, sin_mode, adreno840_mean=True)
        else:
            n = np.arange(y0 * W, y1 * W, dtype=np.int64)
            if sin_mode in ("adreno840", "mali"):
                values = _noise_fn_for_mode(sin_mode)(n.astype(np.float32) + shift_f32)
            else:
                values = eval_field_chunk(n, shift_f32, use_adreno)
        field[y0:y1] = values.reshape(y1 - y0, W)

    if _WORKERS > 1:
        with ThreadPoolExecutor(max_workers=_WORKERS) as pool:
            list(pool.map(_fill_field, field_strips))
    else:
        for yr in field_strips:
            _fill_field(yr)

    Y_lum = compute_y_lum(orig)
    clean_f32 = np.empty((H, W), dtype=np.float32)
    clean_strips = [(y0, min(y0 + 512, H)) for y0 in range(0, H, 512)]
    fit_cache = {}
    for it in range(2):
        shot_2x2, read_2x2 = fit_global_amp(orig, Y_lum, field, cfa, fit_cache)
        if it == 1:
            fit_cache.clear()
        s_b = shot_2x2.reshape(1, 2, 1, 2)
        r_b = read_2x2.reshape(1, 2, 1, 2)

        def _apply_clean(yr):
            y0, y1 = yr
            rows = y1 - y0
            yl = Y_lum[y0:y1].astype(np.float64).reshape(rows // 2, 2, W // 2, 2)
            amp = np.sqrt(s_b * yl + r_b).reshape(rows, W).astype(np.float32)
            clean_f32[y0:y1] = np.clip(orig[y0:y1] - amp * field[y0:y1], 0.0, 65535.0)

        if _WORKERS > 1:
            with ThreadPoolExecutor(max_workers=_WORKERS) as pool:
                list(pool.map(_apply_clean, clean_strips))
        else:
            for yr in clean_strips:
                _apply_clean(yr)
        if it == 0:
            Y_lum = compute_y_lum(clean_f32)

    del Y_lum
    if rgb_model:
        _refine_rgb(orig_u16, clean_f32, cfa, shift_f32, use_adreno, shot_2x2, read_2x2)
    np.rint(clean_f32, out=clean_f32)
    if rgb_model:
        np.clip(clean_f32, 0, 65535, out=clean_f32)
    clean_u16 = clean_f32.astype(np.uint16)
    del clean_f32, orig
    if rgb_model and _zero_black_level(src):
        changed = _cap_black_red(orig_u16, clean_u16, field, cfa)
        if changed:
            print(f"    限制了 {changed:,} 个近黑红点的抬升量")

    payload = _pack_recovery_v2(
        orig_u16, clean_u16, 0, sin_mode, cfa, False, shift_f32,
        (*shot_2x2.ravel(), *read_2x2.ravel()),
    )
    write_compact_dng(src, dst, clean_u16, payload, compress=compress, verify=True)
    comp_label = "无损 JPEG" if compress else "未压缩"
    print(f"    已保存：{dst}（{dst.stat().st_size / 1048576:.1f} MiB，{comp_label}，含恢复数据 {len(payload) / 1048576:.2f} MiB）")
    return True


def main():
    parser = argparse.ArgumentParser(description="OPPO RAW Max 四代统一反演工具（覆盖 Find X7U / X8U / X9 / X9U 全焦段，支持无损恢复）")
    parser.add_argument("inputs", nargs="+", type=Path, help="DNG 文件或目录（不含子目录）")
    parser.add_argument("-o", "--out-dir", type=Path, default=None, help="输出目录，默认为输入文件所在目录")
    parser.add_argument("--standard-sin", action="store_true", help="强制使用标准 IEEE float32 正弦模型")
    parser.add_argument("--uncompressed", action="store_true", help="写出未压缩的 16 位 DNG（新写出的像素默认用无损 JPEG）")
    parser.add_argument("--restore", action="store_true", help="从 DNGPrivateData 像素级恢复原始 16 位 Bayer 数据（不再冗余保留原图字节）")
    parser.add_argument("--no-gpu", action="store_true", help="跳过原生加速，使用 NumPy")
    args = parser.parse_args()
    if args.no_gpu:
        global _USE_GPU
        _USE_GPU = False
    elif (lib := _get_metal_lib()) is not None:
        print(f"加速后端：{lib.rm_metal_backend_name().decode()}")
    elif (span := _get_span_lib()) is not None:
        print(f"加速后端：{span.rm840_span_name().decode()}（Adreno 840 连续像素）")
    elif _METAL_REBUILD:
        print("Metal 缓存不可用，改用 CPU。")
    if args.restore and args.uncompressed:
        parser.error("--restore 不能与 --uncompressed 同时使用")

    files = []
    for p in args.inputs:
        if p.is_dir():
            files.extend(sorted(x for x in p.iterdir() if x.is_file() and x.suffix.lower() == ".dng"))
        elif p.is_file():
            files.append(p)
        else:
            print(f"警告：找不到路径 {p}", file=sys.stderr)

    if not files:
        sys.exit("找不到 DNG 文件")

    if args.out_dir:
        args.out_dir.mkdir(parents=True, exist_ok=True)

    ok_cnt = 0
    for src in files:
        out_dir = args.out_dir if args.out_dir else src.parent
        suffix = "restored" if args.restore else "inverse"
        dst = out_dir / f"{src.stem}_{suffix}.dng"
        try:
            if args.restore:
                exact = restore_original(src, dst)
                label = "原 DNG" if exact else "原始 Bayer 像素"
                print(f"已恢复{label}：{dst}（{dst.stat().st_size / 1048576:.1f} MiB）")
                ok_cnt += 1
            elif process_one(src, dst, not args.standard_sin, compress=not args.uncompressed):
                ok_cnt += 1
        except Exception as e:
            print(f"错误：{src.name}：{e}", file=sys.stderr)

    print(f"\n已写出 {ok_cnt}/{len(files)} 个 DNG")
    if ok_cnt != len(files):
        sys.exit(1)


# The optional kernels below are compiled from this file and cached per host.
# SPDX-License-Identifier: Apache-2.0
_METAL_SOURCE = r'''#import <Foundation/Foundation.h>
#import <Metal/Metal.h>
#include <dispatch/dispatch.h>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <algorithm>
#include <mutex>
#include <string>
#include <vector>

static NSString* const kMetalShaderSource = @R"MSL(
#include <metal_stdlib>
using namespace metal;
#pragma clang fp contract(off)

constant int kCfaLut[4][4] = {
    {0, 1, 1, 2}, // 0: RGGB
    {1, 0, 2, 1}, // 1: GRBG
    {1, 2, 0, 1}, // 2: GBRG
    {2, 1, 1, 0}  // 3: BGGR
};

// ---- Double-float (float2: hi + lo, ~48-bit) & Triple-float (float3, ~72-bit) with hardware FMA ----
// Requires #pragma clang fp contract(off) so TwoSum/QuickTwoSum roundings are preserved verbatim,
// while explicit metal::fma(a, b, -p) gives exact 2-instruction IEEE-754 TwoProd.

inline float2 df_quick_two_sum(float a, float b) {
    float s = a + b;
    float e = b - (s - a);
    return float2(s, e);
}

inline float2 df_two_sum(float a, float b) {
    float s = a + b;
    float bb = s - a;
    float e = (a - (s - bb)) + (b - bb);
    return float2(s, e);
}

inline float2 df_two_prod(float a, float b) {
    float p = a * b;
    return float2(p, metal::fma(a, b, -p));
}

inline float2 df_add(float2 a, float2 b) {
    float2 s = df_two_sum(a.x, b.x);
    float e = s.y + (a.y + b.y);
    return df_quick_two_sum(s.x, e);
}

inline float2 df_sub(float2 a, float2 b) {
    return df_add(a, float2(-b.x, -b.y));
}

inline float2 df_mul(float2 a, float2 b) {
    float2 p = df_two_prod(a.x, b.x);
    float e = p.y + ((a.x * b.y) + (a.y * b.x));
    return df_quick_two_sum(p.x, e);
}

inline float2 df_mul_f32(float2 a, float b) {
    float2 p = df_two_prod(a.x, b);
    float e = p.y + a.y * b;
    return df_quick_two_sum(p.x, e);
}

inline float2 df_div(float2 a, float2 b) {
    float q1 = a.x / b.x;
    float2 r = df_sub(a, df_mul_f32(b, q1));
    float q2 = r.x / b.x;
    return df_quick_two_sum(q1, q2);
}

inline float2 df_sqrt(float2 a) {
    if (a.x <= 0.0f) return float2(0.0f, 0.0f);
    float x0 = precise::sqrt(a.x);
    float2 x = float2(x0, 0.0f);
    float2 s = df_add(x, df_div(a, x));
    return float2(s.x * 0.5f, s.y * 0.5f);
}

inline float df_to_f32(float2 a) {
    return a.x + a.y;
}

// Exact round-to-nearest-even of a float2 in [0, 65535] without float32 truncation double-rounding.
inline float df_rint(float2 a) {
    float2 n = df_quick_two_sum(a.x, a.y);
    float r = rint(n.x);
    float rem = n.x - r;
    if (rem == 0.5f && n.y > 0.0f) return r + 1.0f;
    if (rem == -0.5f && n.y < 0.0f) return r - 1.0f;
    return r;
}

inline bool df_lt(float2 a, float2 b) {
    return (a.x < b.x) || (a.x == b.x && a.y < b.y);
}

inline bool df_ge(float2 a, float2 b) {
    return !df_lt(a, b);
}

inline bool df_le(float2 a, float2 b) {
    return (a.x < b.x) || (a.x == b.x && a.y <= b.y);
}

inline float2 df_abs(float2 a) {
    return (a.x < 0.0f || (a.x == 0.0f && a.y < 0.0f)) ? float2(-a.x, -a.y) : a;
}

inline float2 df_clamp(float2 a, float lo, float hi) {
    if (a.x < lo || (a.x == lo && a.y < 0.0f)) return float2(lo, 0.0f);
    if (a.x > hi || (a.x == hi && a.y > 0.0f)) return float2(hi, 0.0f);
    return a;
}

// ---- Triple-float (float3: hi + mid + lo, ~72-bit significand, > IEEE double 53-bit) ----

inline float3 tf_renorm3(float a0, float a1, float a2) {
    float2 s = df_two_sum(a1, a2);
    float2 t = df_two_sum(a0, s.x);
    float2 u = df_two_sum(t.y, s.y);
    float2 v = df_quick_two_sum(t.x, u.x);
    float2 w = df_quick_two_sum(v.y, u.y);
    return float3(v.x, w.x, w.y);
}

inline float3 tf_add(float3 a, float3 b) {
    float2 s0 = df_two_sum(a.x, b.x);
    float2 s1 = df_two_sum(a.y, b.y);
    float2 s2 = df_two_sum(a.z, b.z);
    float2 t1 = df_two_sum(s0.y, s1.x);
    float t2 = ((s1.y + s2.x) + t1.y) + s2.y;
    return tf_renorm3(s0.x, t1.x, t2);
}

inline float3 tf_sub(float3 a, float3 b) {
    return tf_add(a, float3(-b.x, -b.y, -b.z));
}

inline float3 tf_mul(float3 a, float3 b) {
    float2 p00 = df_two_prod(a.x, b.x);
    float2 p01 = df_two_prod(a.x, b.y);
    float2 p10 = df_two_prod(a.y, b.x);
    float2 s1 = df_two_sum(p00.y, p01.x);
    float2 s2 = df_two_sum(s1.x, p10.x);
    float t2 = (((s1.y + s2.y) + p01.y) + p10.y) + ((a.x * b.z + a.z * b.x) + a.y * b.y);
    return tf_renorm3(p00.x, s2.x, t2);
}

inline float3 tf_mul_f32(float3 a, float b) {
    float2 p0 = df_two_prod(a.x, b);
    float2 p1 = df_two_prod(a.y, b);
    float2 s1 = df_two_sum(p0.y, p1.x);
    float t2 = (s1.y + p1.y) + a.z * b;
    return tf_renorm3(p0.x, s1.x, t2);
}

inline float3 tf_div(float3 a, float3 b) {
    float q0 = a.x / b.x;
    float3 r = tf_sub(a, tf_mul_f32(b, q0));
    float q1 = r.x / b.x;
    r = tf_sub(r, tf_mul_f32(b, q1));
    float q2 = r.x / b.x;
    return tf_renorm3(q0, q1, q2);
}

// Division-free Newton rsqrt (~72-bit): 24 -> 48 -> 72 bits using only rsqrt + mul/add.
inline float3 tf_sqrt(float3 a) {
    if (a.x <= 0.0f) return float3(0.0f, 0.0f, 0.0f);
    float3 r = float3(precise::rsqrt(a.x), 0.0f, 0.0f);
    const float3 one = float3(1.0f, 0.0f, 0.0f);
    float3 e = tf_sub(one, tf_mul(a, tf_mul(r, r)));
    float3 dr = tf_mul(r, e);
    r = tf_add(r, float3(dr.x * 0.5f, dr.y * 0.5f, dr.z * 0.5f));
    e = tf_sub(one, tf_mul(a, tf_mul(r, r)));
    dr = tf_mul(r, e);
    r = tf_add(r, float3(dr.x * 0.5f, dr.y * 0.5f, dr.z * 0.5f));
    return tf_mul(a, r);
}

// Exact round-to-nearest-even of normalized float3 to float32 (breaks exact half-ULP ties using a.z).
inline float tf_to_f32(float3 a) {
    float y2 = a.y + a.z;
    if (y2 == a.y && a.z != 0.0f && ((as_type<uint>(a.y) & 0x7fffffu) == 0u)) {
        y2 = metal::nextafter(a.y, (a.z > 0.0f) ? as_type<float>(0x7f800000u) : as_type<float>(0xff800000u));
    }
    return a.x + y2;
}

// Exact triple-float constants matching _det_log_f64 & _det_cos_2pi_f64 in rawmax_inverse.py
constant float3 kTF_LN2    = float3(as_type<float>(0x3f317218u), as_type<float>(0xb102e308u), as_type<float>(0xa5000000u));
constant float3 kTF_TWO_PI = float3(as_type<float>(0x40c90fdbu), as_type<float>(0xb43bbd2eu), as_type<float>(0xa8000000u));
constant float3 kTF_THIRD  = float3(as_type<float>(0x3eaaaaabu), as_type<float>(0xb22aaaabu), as_type<float>(0x25a00000u));
constant float3 kTF_LOG_0  = float3(as_type<float>(0x3dba2e8cu), as_type<float>(0xb13a2e8cu), as_type<float>(0x24c00000u)); // 1/11
constant float3 kTF_LOG_1  = float3(as_type<float>(0x3de38e39u), as_type<float>(0xb0638e39u), as_type<float>(0x00000000u)); // 1/9
constant float3 kTF_LOG_2  = float3(as_type<float>(0x3e124925u), as_type<float>(0xb1db6db7u), as_type<float>(0x24800000u)); // 1/7
constant float3 kTF_LOG_3  = float3(as_type<float>(0x3e4ccccdu), as_type<float>(0xb14ccccdu), as_type<float>(0x24800000u)); // 1/5
constant float3 kTF_LOG_4  = float3(as_type<float>(0x3eaaaaabu), as_type<float>(0xb22aaaabu), as_type<float>(0x25a00000u)); // 1/3
constant float3 kTF_LOG_5  = float3(as_type<float>(0x3f800000u), as_type<float>(0x00000000u), as_type<float>(0x00000000u)); // 1
constant float3 kTF_COS_0  = float3(as_type<float>(0x2d49cba5u), as_type<float>(0x208c07cau), as_type<float>(0x93c00000u)); //  1/14!
constant float3 kTF_COS_1  = float3(as_type<float>(0xb10f76c7u), as_type<float>(0xa4ff8d8au), as_type<float>(0x18800000u)); // -1/12!
constant float3 kTF_COS_2  = float3(as_type<float>(0x3493f27eu), as_type<float>(0xa808760au), as_type<float>(0x9b800000u)); //  1/10!
constant float3 kTF_COS_3  = float3(as_type<float>(0xb7d00d01u), as_type<float>(0x2abfcbfdu), as_type<float>(0x9e000000u)); // -1/8!
constant float3 kTF_COS_4  = float3(as_type<float>(0x3ab60b61u), as_type<float>(0xae13e93fu), as_type<float>(0x21e00000u)); //  1/6!
constant float3 kTF_COS_5  = float3(as_type<float>(0xbd2aaaabu), as_type<float>(0x30aaaaabu), as_type<float>(0xa4200000u)); // -1/4!
constant float3 kTF_COS_6  = float3(as_type<float>(0x3f000000u), as_type<float>(0x00000000u), as_type<float>(0x00000000u)); //  1/2!

// Deterministic natural log for positive finite float32 inputs (matches _det_log_f64 to ~4.4e-16).
inline float3 tf_det_log(float u_f32) {
    uint bits = as_type<uint>(u_f32);
    uint adj = bits + (0x3F800000u - 0x3F3504F3u);
    uint exp_u = adj >> 23;
    int exp_i = int(exp_u) - 127;
    uint m_bits = (bits - (exp_u << 23)) + 0x3F800000u;
    float m = as_type<float>(m_bits);
    float3 m_tf = float3(m, 0.0f, 0.0f);
    float3 z = tf_div(tf_sub(m_tf, float3(1.0f, 0.0f, 0.0f)), tf_add(m_tf, float3(1.0f, 0.0f, 0.0f)));
    float3 z2 = tf_mul(z, z);
    float3 p = tf_add(tf_mul(kTF_LOG_0, z2), kTF_LOG_1);
    p = tf_add(tf_mul(p, z2), kTF_LOG_2);
    p = tf_add(tf_mul(p, z2), kTF_LOG_3);
    p = tf_add(tf_mul(p, z2), kTF_LOG_4);
    p = tf_add(tf_mul(p, z2), kTF_LOG_5);
    float3 term = tf_mul(float3(2.0f * z.x, 2.0f * z.y, 2.0f * z.z), p);
    return tf_add(tf_mul_f32(kTF_LN2, float(exp_i)), term);
}

// Deterministic cos(2*pi*v) for v in [0, 1] (matches _det_cos_2pi_f64 to ~4.4e-16).
inline float3 tf_det_cos_2pi(float v_f32) {
    // PR 7 binary64 polynomial at the two quarter turns. Its subtraction
    // rounds differently from higher-precision evaluation near zero.
    if (v_f32 == 0.25f || v_f32 == 0.75f)
        return float3(-0x1.1e76p-34f, 0.0f, 0.0f);
    float3 v_tf = (v_f32 > 0.5f)
        ? tf_sub(float3(1.0f, 0.0f, 0.0f), float3(v_f32, 0.0f, 0.0f))
        : float3(v_f32, 0.0f, 0.0f);
    bool neg = (v_tf.x > 0.25f) || (v_tf.x == 0.25f && (v_tf.y > 0.0f || (v_tf.y == 0.0f && v_tf.z > 0.0f)));
    float3 t_tf = neg ? tf_sub(float3(0.5f, 0.0f, 0.0f), v_tf) : v_tf;
    float3 x = tf_mul(t_tf, kTF_TWO_PI);
    float3 x2 = tf_mul(x, x);
    float3 c = tf_add(tf_mul(kTF_COS_0, x2), kTF_COS_1);
    c = tf_add(tf_mul(c, x2), kTF_COS_2);
    c = tf_add(tf_mul(c, x2), kTF_COS_3);
    c = tf_add(tf_mul(c, x2), kTF_COS_4);
    c = tf_add(tf_mul(c, x2), kTF_COS_5);
    c = tf_add(tf_mul(c, x2), kTF_COS_6);
    float3 res = tf_sub(float3(1.0f, 0.0f, 0.0f), tf_mul(x2, c));
    return neg ? float3(-res.x, -res.y, -res.z) : res;
}

// Deterministic Box-Muller Gaussian sample (matches _det_gauss_f64 to IEEE double epsilon).
inline float3 tf_det_gauss(float u, float v) {
    float3 lg = tf_det_log(u);
    float3 neg2lg = float3(-2.0f * lg.x, -2.0f * lg.y, -2.0f * lg.z);
    if (neg2lg.x <= 0.0f) return float3(0.0f, 0.0f, 0.0f);
    return tf_mul(tf_sqrt(neg2lg), tf_det_cos_2pi(v));
}

// Fast-path FMA double-float (~48-bit) Gaussian for single-channel gauss/3 field generation.
inline float2 df_det_log(float u_f32) {
    uint bits = as_type<uint>(u_f32);
    uint adj = bits + (0x3F800000u - 0x3F3504F3u);
    uint exp_u = adj >> 23;
    int exp_i = int(exp_u) - 127;
    uint m_bits = (bits - (exp_u << 23)) + 0x3F800000u;
    float m = as_type<float>(m_bits);
    float2 m_df = float2(m, 0.0f);
    float2 z = df_div(df_sub(m_df, float2(1.0f, 0.0f)), df_add(m_df, float2(1.0f, 0.0f)));
    float2 z2 = df_mul(z, z);
    float2 p = df_add(df_mul(kTF_LOG_0.xy, z2), kTF_LOG_1.xy);
    p = df_add(df_mul(p, z2), kTF_LOG_2.xy);
    p = df_add(df_mul(p, z2), kTF_LOG_3.xy);
    p = df_add(df_mul(p, z2), kTF_LOG_4.xy);
    p = df_add(df_mul(p, z2), kTF_LOG_5.xy);
    float2 term = df_mul(float2(2.0f * z.x, 2.0f * z.y), p);
    return df_add(df_mul_f32(kTF_LN2.xy, float(exp_i)), term);
}

inline float2 df_det_cos_2pi(float v_f32) {
    float2 v_df = (v_f32 > 0.5f)
        ? df_sub(float2(1.0f, 0.0f), float2(v_f32, 0.0f))
        : float2(v_f32, 0.0f);
    bool neg = (v_df.x > 0.25f) || (v_df.x == 0.25f && v_df.y > 0.0f);
    float2 t_df = neg ? df_sub(float2(0.5f, 0.0f), v_df) : v_df;
    float2 x = df_mul(t_df, kTF_TWO_PI.xy);
    float2 x2 = df_mul(x, x);
    float2 c = df_add(df_mul(kTF_COS_0.xy, x2), kTF_COS_1.xy);
    c = df_add(df_mul(c, x2), kTF_COS_2.xy);
    c = df_add(df_mul(c, x2), kTF_COS_3.xy);
    c = df_add(df_mul(c, x2), kTF_COS_4.xy);
    c = df_add(df_mul(c, x2), kTF_COS_5.xy);
    c = df_add(df_mul(c, x2), kTF_COS_6.xy);
    float2 res = df_sub(float2(1.0f, 0.0f), df_mul(x2, c));
    return neg ? float2(-res.x, -res.y) : res;
}

inline float2 df_det_gauss(float u, float v) {
    float2 lg = df_det_log(u);
    float2 neg2lg = float2(-2.0f * lg.x, -2.0f * lg.y);
    if (neg2lg.x <= 0.0f) return float2(0.0f, 0.0f);
    return df_mul(df_sqrt(neg2lg), df_det_cos_2pi(v));
}

// Conservative guard: triggers if |a.x| < 2^-13 (cos(2*pi*v) cancellation near 0.25/0.75)
// or if |a.y| is within 2^-14 * half_ulp of a float32 rounding tie (including negative half-ULP at 2^k).
inline bool df_near_half_ulp(float2 a) {
    uint ax = as_type<uint>(a.x) & 0x7fffffffu;
    uint ex = ax >> 23;
    if (ex < 114u) return true;
    float half_ulp = as_type<float>((ex - 24u) << 23);
    if ((ax & 0x7fffffu) == 0u && ((a.x > 0.0f) != (a.y > 0.0f)) && a.y != 0.0f) {
        half_ulp *= 0.5f;
    }
    return fabs(fabs(a.y) - half_ulp) <= (half_ulp * 6.103515625e-5f);
}

// Bit-exact match to tf_to_f32(tf_mul(tf_det_gauss(u, v), kTF_THIRD)) at ~2x speed.
inline float gauss3_chan_exact(float u, float v) {
    float2 g_df = df_mul(df_det_gauss(u, v), kTF_THIRD.xy);
    if (df_near_half_ulp(g_df)) {
        return tf_to_f32(tf_mul(tf_det_gauss(u, v), kTF_THIRD));
    }
    return df_to_f32(g_df);
}

// Uniform samples are often exact multiples of 2^-14 after the two
// fract operations. Index zero is reserved for the 0.01f lower clamp.
// Off-grid arguments must never be quantized into the table.
inline int factor_index(float x) {
    if (x == 0.01f) return 0;
    float scaled = x * 16384.0f;
    int i = int(scaled);
    return float(i) == scaled && i < 16384 ? i : -1;
}

inline float2 cached_g3(float u, float v, device const float4* factors) {
    int i = factor_index(u), j = factor_index(v);
    if ((i | j) < 0) {
        if (v == 0.25f || v == 0.75f)
            return df_mul(df_sqrt(df_mul_f32(df_det_log(u), -2.0f)), factors[j].zw);
        return df_mul(df_det_gauss(u, v), kTF_THIRD.xy);
    }
    return df_mul(factors[i].xy, factors[j].zw);
}
inline float cached_rgb(float u, float v, device const float4* factors) {
    float2 a = cached_g3(u, v, factors);
    if (df_near_half_ulp(a))
        return tf_to_f32(tf_mul(tf_det_gauss(u, v), kTF_THIRD));
    return df_to_f32(a);
}

// Exact float32 fract matching Python: f = x - floor(x); min(f, 0.99999994f)
inline float fract_f32(float x) {
    float f = x - floor(x);
    return min(f, as_type<float>(0x3f7fffffu));
}

// Bit-exact Adreno 8xx float32 sin approximation (80-bit 2/pi integer Payne-Hanek reduction)
// Matches _adreno840_sin_f32 in rawmax_inverse.py with 0 ULP difference for |x| < 2^26.
inline float adreno840_sin_f32(float x) {
    float ax = fabs(x);
    uint bits = as_type<uint>(ax);
    int exp_i = clamp(int(bits >> 23) - 127, 0, 25);
    ulong exponent = ulong(exp_i);
    ulong mantissa = ulong((bits & 0x7fffffu) | 0x800000u);

    ulong hi = mantissa * 0x517cc1b727ul; // 0xa2f9836e4e >> 1
    ulong lo = mantissa * (0x441529fc27ul >> (27ul - exponent));
    ulong t = (hi << exponent) + (lo >> 14);
    ulong q = t >> 62;
    ulong mask = (q & 1ul) ? 0xfffffffffffffffful : 0ul;
    ulong f = (t ^ mask) & 0x3ffffffffffffffful;

    int bitlen = (f == 0ul) ? 0 : (64 - int(clz(f)));
    int sh = max(0, bitlen - 32);
    float u = ldexp(float(f >> ulong(sh)), sh - 62);

    const float half_pi = as_type<float>(0x3fc90fdbu);
    const float two_over_pi = 0.6366197723675814f;
    if (ax <= half_pi) {
        u = ax * two_over_pi;
    }
    float r = u * half_pi;
    float y = r * 0.5f;
    float y2 = y * y;
    float p = as_type<float>(0x3a2e9c5bu) * y2 + as_type<float>(0xbc4fb223u);
    p = p * y2 + as_type<float>(0x3e08873eu);
    p = p * y2 + as_type<float>(0xbf2aaaa4u);
    float out = (p * y2) * r + r;
    bool neg = ((q & 2ul) != 0ul) ^ ((as_type<uint>(x) >> 31) != 0u);
    return neg ? -out : out;
}

inline float pro_random_840(float x) {
    float s = adreno840_sin_f32(x);
    float y = fract_f32(10000.0f * s);
    y = fract_f32(100.0f * y);
    return clamp(y, 0.01f, as_type<float>(0x3f7fffffu));
}

// Kernel 1: _pro_random_840(x)
kernel void k_adreno840_random(
    device const float* x [[buffer(0)]],
    device float* out [[buffer(1)]],
    constant uint& n [[buffer(2)]],
    uint gid [[thread_position_in_grid]])
{
    if (gid >= n) return;
    out[gid] = pro_random_840(x[gid]);
}

// Kernel 3: Batch shift correlation over qs[0..nq-1], one threadgroup per q
struct BatchCorrParams {
    int rows;
    int w_dy;
    int w_df;
    int nq;
    int slide_ulp1;
    float dy_norm;
};

kernel void k_batch_shift_corr(
    device const float* dy [[buffer(0)]],
    device const float* coarse_df [[buffer(1)]],
    device const int* col [[buffer(2)]],
    device const int* qs [[buffer(3)]],
    constant BatchCorrParams& P [[buffer(4)]],
    device float* out_corrs [[buffer(5)]],
    uint tg_id [[threadgroup_position_in_grid]],
    uint tid [[thread_position_in_threadgroup]],
    uint tpg [[threads_per_threadgroup]])
{
    if (int(tg_id) >= P.nq) return;
    int q = qs[tg_id];
    int total = P.rows * P.w_dy;

    float2 dot_acc = float2(0.0f, 0.0f);
    float2 norm_acc = float2(0.0f, 0.0f);

    for (int idx = int(tid); idx < total; idx += int(tpg)) {
        int r = idx / P.w_dy;
        int c = idx - r * P.w_dy;
        int df_col = (P.slide_ulp1 != 0) ? (c + q) : (col[c] + q);
        float d = dy[idx];
        float f = coarse_df[r * P.w_df + df_col];
        dot_acc = df_add(dot_acc, df_two_prod(d, f));
        norm_acc = df_add(norm_acc, df_two_prod(f, f));
    }

    threadgroup float2 s_dot[256];
    threadgroup float2 s_norm[256];
    s_dot[tid] = dot_acc;
    s_norm[tid] = norm_acc;
    threadgroup_barrier(mem_flags::mem_threadgroup);

    for (uint stride = tpg >> 1; stride > 0; stride >>= 1) {
        if (tid < stride) {
            s_dot[tid] = df_add(s_dot[tid], s_dot[tid + stride]);
            s_norm[tid] = df_add(s_norm[tid], s_norm[tid + stride]);
        }
        threadgroup_barrier(mem_flags::mem_threadgroup);
    }

    if (tid == 0) {
        float2 denom_rt = df_sqrt(s_norm[0]);
        float denom = P.dy_norm * (df_to_f32(denom_rt) + 1e-8f);
        out_corrs[tg_id] = df_to_f32(s_dot[0]) / denom;
    }
}

inline int reflect_idx(int i, int n) {
    if (i < 0) return -i;
    if (i >= n) return 2 * n - 2 - i;
    return i;
}

inline int cfa_color(int y, int x, int cfa_id) {
    int pos = ((y & 1) << 1) | (x & 1);
    return kCfaLut[cfa_id][pos];
}

inline int cfa_ry(int cfa_id) {
    return (cfa_id == 0 || cfa_id == 1) ? 0 : 1;
}

struct StripParams {
    int strip_h;
    int W;
    int y_start;
    int cfa_id;
    float shift;
    float a0, a1, a2;
    float b0, b1, b2;
    int out_y0;
    int out_rows;
    int global_y0;
};

// Kernel 4a: Compute directional Green plane G directly from global uint16 Bayer image (no b_obs buffer)
kernel void k_cfa_green_u16(
    device const ushort* orig_global [[buffer(0)]],
    device float* G_out [[buffer(1)]],
    constant StripParams& P [[buffer(2)]],
    uint2 gid [[thread_position_in_grid]])
{
    int x = int(gid.x);
    int y = int(gid.y);
    if (x >= P.W || y >= P.strip_h) return;

    int col = cfa_color(y, x, P.cfa_id);
    uint row0 = uint(P.y_start + y) * uint(P.W);
    float c = float(orig_global[row0 + uint(x)]);
    if (col == 1) {
        G_out[y * P.W + x] = c;
        return;
    }

    int xm1 = reflect_idx(x - 1, P.W);
    int xp1 = reflect_idx(x + 1, P.W);
    int xm2 = reflect_idx(x - 2, P.W);
    int xp2 = reflect_idx(x + 2, P.W);
    int ym1 = reflect_idx(y - 1, P.strip_h);
    int yp1 = reflect_idx(y + 1, P.strip_h);
    int ym2 = reflect_idx(y - 2, P.strip_h);
    int yp2 = reflect_idx(y + 2, P.strip_h);

    float l1 = float(orig_global[row0 + uint(xm1)]);
    float r1 = float(orig_global[row0 + uint(xp1)]);
    float u1 = float(orig_global[uint(P.y_start + ym1) * uint(P.W) + uint(x)]);
    float d1 = float(orig_global[uint(P.y_start + yp1) * uint(P.W) + uint(x)]);
    float l2 = float(orig_global[row0 + uint(xm2)]);
    float r2 = float(orig_global[row0 + uint(xp2)]);
    float u2 = float(orig_global[uint(P.y_start + ym2) * uint(P.W) + uint(x)]);
    float d2 = float(orig_global[uint(P.y_start + yp2) * uint(P.W) + uint(x)]);

    float gh = (l1 + r1) * 0.5f;
    float gv = (u1 + d1) * 0.5f;
    float dh = fabs(l1 - r1) + fabs(2.0f * c - l2 - r2);
    float dv = fabs(u1 - d1) + fabs(2.0f * c - u2 - d2);
    float wh = 1.0f / (dh * dh + 16.0f);
    float wv = 1.0f / (dv * dv + 16.0f);
    G_out[y * P.W + x] = (wh * gh + wv * gv) / (wh + wv);
}

// Kernel 4b: Generate 3-channel deterministic Gauss/3 field for strip (Adreno 840)
// Uses FMA float2 fast-path + exact float3 half-ULP boundary fallback (0-bit diff vs pure float3).
kernel void k_gen_gauss3_adreno840(
    device float* field [[buffer(0)]],
    device const float4* factors [[buffer(2)]],
    constant StripParams& P [[buffer(1)]],
    uint2 gid [[thread_position_in_grid]])
{
    int x = int(gid.x);
    int y = int(gid.y);
    if (x >= P.W || y >= P.strip_h) return;

    ulong n_idx = ulong(P.y_start + y) * ulong(P.W) + ulong(x);
    float s = float(n_idx) + P.shift;

    uint base = (uint(y) * uint(P.W) + uint(x)) * 3u;
    field[base + 0u] = cached_rgb(pro_random_840(s + 1.0f), pro_random_840(s + 100.0f), factors);
    field[base + 1u] = cached_rgb(pro_random_840(s + 2.0f), pro_random_840(s + 200.0f), factors);
    field[base + 2u] = cached_rgb(pro_random_840(s + 3.0f), pro_random_840(s + 300.0f), factors);
}

// Kernel 5: Compute directional Green plane G from float32 Bayer plane
kernel void k_cfa_green(
    device const float* plane [[buffer(0)]],
    device float* G_out [[buffer(1)]],
    constant StripParams& P [[buffer(2)]],
    uint2 gid [[thread_position_in_grid]])
{
    int x = int(gid.x);
    int y = int(gid.y);
    if (x >= P.W || y >= P.strip_h) return;

    int col = cfa_color(y, x, P.cfa_id);
    float c = plane[y * P.W + x];
    if (col == 1) {
        G_out[y * P.W + x] = c;
        return;
    }

    int xm1 = reflect_idx(x - 1, P.W);
    int xp1 = reflect_idx(x + 1, P.W);
    int xm2 = reflect_idx(x - 2, P.W);
    int xp2 = reflect_idx(x + 2, P.W);
    int ym1 = reflect_idx(y - 1, P.strip_h);
    int yp1 = reflect_idx(y + 1, P.strip_h);
    int ym2 = reflect_idx(y - 2, P.strip_h);
    int yp2 = reflect_idx(y + 2, P.strip_h);

    float l1 = plane[y * P.W + xm1];
    float r1 = plane[y * P.W + xp1];
    float u1 = plane[ym1 * P.W + x];
    float d1 = plane[yp1 * P.W + x];
    float l2 = plane[y * P.W + xm2];
    float r2 = plane[y * P.W + xp2];
    float u2 = plane[ym2 * P.W + x];
    float d2 = plane[yp2 * P.W + x];

    float gh = (l1 + r1) * 0.5f;
    float gv = (u1 + d1) * 0.5f;
    float dh = fabs(l1 - r1) + fabs(2.0f * c - l2 - r2);
    float dv = fabs(u1 - d1) + fabs(2.0f * c - u2 - d2);
    float wh = 1.0f / (dh * dh + 16.0f);
    float wv = 1.0f / (dv * dv + 16.0f);
    G_out[y * P.W + x] = (wh * gh + wv * gv) / (wh + wv);
}

inline float3 eval_rgb_at(
    device const float* plane,
    device const float* G,
    int y, int x, int H, int W, int cfa_id)
{
    int col = cfa_color(y, x, cfa_id);
    float c = plane[y * W + x];
    float g = G[y * W + x];

    int xm1 = reflect_idx(x - 1, W);
    int xp1 = reflect_idx(x + 1, W);
    int ym1 = reflect_idx(y - 1, H);
    int yp1 = reflect_idx(y + 1, H);

    float r_val, b_val;
    if (col == 0 || col == 2) {
        float tl = plane[ym1 * W + xm1];
        float tr = plane[ym1 * W + xp1];
        float bl = plane[yp1 * W + xm1];
        float br = plane[yp1 * W + xp1];

        float gtl = G[ym1 * W + xm1] - g;
        float gtr = G[ym1 * W + xp1] - g;
        float gbl = G[yp1 * W + xm1] - g;
        float gbr = G[yp1 * W + xp1] - g;

        float wtl = 1.0f / (gtl * gtl + 16.0f);
        float wtr = 1.0f / (gtr * gtr + 16.0f);
        float wbl = 1.0f / (gbl * gbl + 16.0f);
        float wbr = 1.0f / (gbr * gbr + 16.0f);
        float diag = (wtl * tl + wtr * tr + wbl * bl + wbr * br) / (wtl + wtr + wbl + wbr);
        if (col == 0) {
            r_val = c; b_val = diag;
        } else {
            r_val = diag; b_val = c;
        }
    } else {
        float l1 = plane[y * W + xm1];
        float r1 = plane[y * W + xp1];
        float u1 = plane[ym1 * W + x];
        float d1 = plane[yp1 * W + x];

        float gl = G[y * W + xm1] - g;
        float gr = G[y * W + xp1] - g;
        float gu = G[ym1 * W + x] - g;
        float gd = G[yp1 * W + x] - g;

        float wl = 1.0f / (gl * gl + 16.0f);
        float wr = 1.0f / (gr * gr + 16.0f);
        float h_i = (wl * l1 + wr * r1) / (wl + wr);

        float wu = 1.0f / (gu * gu + 16.0f);
        float wd = 1.0f / (gd * gd + 16.0f);
        float v_i = (wu * u1 + wd * d1) / (wu + wd);

        if ((y & 1) == cfa_ry(cfa_id)) {
            r_val = h_i; b_val = v_i;
        } else {
            r_val = v_i; b_val = h_i;
        }
    }
    return clamp(float3(r_val, g, b_val), 0.0f, 65535.0f);
}

kernel void k_cfa_rgb_out(
    device const float* plane [[buffer(0)]],
    device const float* G [[buffer(1)]],
    device float* rgb_out [[buffer(2)]],
    constant StripParams& P [[buffer(3)]],
    uint2 gid [[thread_position_in_grid]])
{
    int x = int(gid.x);
    int y = int(gid.y);
    if (x >= P.W || y >= P.strip_h) return;
    float3 rgb = eval_rgb_at(plane, G, y, x, P.strip_h, P.W, P.cfa_id);
    uint base = (uint(y) * uint(P.W) + uint(x)) * 3u;
    rgb_out[base + 0u] = rgb.x;
    rgb_out[base + 1u] = rgb.y;
    rgb_out[base + 2u] = rgb.z;
}

inline float3 eval_rgb_at_u16(
    device const ushort* orig_global,
    device const float* G,
    int y, int x, int y_start, int H, int W, int cfa_id)
{
    int col = cfa_color(y, x, cfa_id);
    uint row0 = uint(y_start + y) * uint(W);
    float c = float(orig_global[row0 + uint(x)]);
    float g = G[y * W + x];

    int xm1 = reflect_idx(x - 1, W);
    int xp1 = reflect_idx(x + 1, W);
    int ym1 = reflect_idx(y - 1, H);
    int yp1 = reflect_idx(y + 1, H);
    uint row_m1 = uint(y_start + ym1) * uint(W);
    uint row_p1 = uint(y_start + yp1) * uint(W);

    float r_val, b_val;
    if (col == 0 || col == 2) {
        float tl = float(orig_global[row_m1 + uint(xm1)]);
        float tr = float(orig_global[row_m1 + uint(xp1)]);
        float bl = float(orig_global[row_p1 + uint(xm1)]);
        float br = float(orig_global[row_p1 + uint(xp1)]);

        float gtl = G[ym1 * W + xm1] - g;
        float gtr = G[ym1 * W + xp1] - g;
        float gbl = G[yp1 * W + xm1] - g;
        float gbr = G[yp1 * W + xp1] - g;

        float wtl = 1.0f / (gtl * gtl + 16.0f);
        float wtr = 1.0f / (gtr * gtr + 16.0f);
        float wbl = 1.0f / (gbl * gbl + 16.0f);
        float wbr = 1.0f / (gbr * gbr + 16.0f);
        float diag = (wtl * tl + wtr * tr + wbl * bl + wbr * br) / (wtl + wtr + wbl + wbr);
        if (col == 0) {
            r_val = c; b_val = diag;
        } else {
            r_val = diag; b_val = c;
        }
    } else {
        float l1 = float(orig_global[row0 + uint(xm1)]);
        float r1 = float(orig_global[row0 + uint(xp1)]);
        float u1 = float(orig_global[row_m1 + uint(x)]);
        float d1 = float(orig_global[row_p1 + uint(x)]);

        float gl = G[y * W + xm1] - g;
        float gr = G[y * W + xp1] - g;
        float gu = G[ym1 * W + x] - g;
        float gd = G[yp1 * W + x] - g;

        float wl = 1.0f / (gl * gl + 16.0f);
        float wr = 1.0f / (gr * gr + 16.0f);
        float h_i = (wl * l1 + wr * r1) / (wl + wr);

        float wu = 1.0f / (gu * gu + 16.0f);
        float wd = 1.0f / (gd * gd + 16.0f);
        float v_i = (wu * u1 + wd * d1) / (wu + wd);

        if ((y & 1) == cfa_ry(cfa_id)) {
            r_val = h_i; b_val = v_i;
        } else {
            r_val = v_i; b_val = h_i;
        }
    }
    return clamp(float3(r_val, g, b_val), 0.0f, 65535.0f);
}

kernel void k_bayer_inv_pass1(
    device const ushort* orig_global [[buffer(0)]],
    device const float* G [[buffer(1)]],
    device const float* field [[buffer(2)]],
    device float* current [[buffer(3)]],
    constant StripParams& P [[buffer(4)]],
    uint2 gid [[thread_position_in_grid]])
{
    int x = int(gid.x);
    int y = int(gid.y);
    if (x >= P.W || y >= P.strip_h) return;

    float3 rgb = eval_rgb_at_u16(orig_global, G, y, x, P.y_start, P.strip_h, P.W, P.cfa_id);
    uint base = (uint(y) * uint(P.W) + uint(x)) * 3u;
    float d0 = precise::sqrt(rgb.x * P.a0 + P.b0) * field[base + 0u];
    float d1 = precise::sqrt(rgb.y * P.a1 + P.b1) * field[base + 1u];
    float d2 = precise::sqrt(rgb.z * P.a2 + P.b2) * field[base + 2u];
    float delta = (d0 + d1) + d2;
    float obs_c = float(orig_global[uint(P.y_start + y) * uint(P.W) + uint(x)]);
    current[y * P.W + x] = clamp(obs_c - delta, 0.0f, 65535.0f);
}

// Double-float (~48-bit) own-channel quadratic solver matching CPU/Python float64 _solve_own_quad.
// Returns full float2 root so caller can apply exact df_rint without float32 truncation double-rounding.
inline float2 solve_own_quad_df(float2 y_eff, float2 g, float a, float b, float prior) {
    float2 a_df = float2(a, 0.0f);
    float2 b_df = float2(b, 0.0f);
    float2 sb = df_sqrt(b_df);
    if (a == 0.0f) {
        return df_clamp(df_sub(y_eff, df_mul(g, sb)), 0.0f, 65535.0f);
    }
    float2 ag = df_mul_f32(g, a);
    float2 ay_b = df_add(df_mul_f32(y_eff, a), b_df);
    float2 disc = df_add(df_mul(ag, ag), float2(4.0f * ay_b.x, 4.0f * ay_b.y));
    float2 sd = df_sqrt(disc);
    float2 tp = df_mul_f32(df_sub(sd, ag), 0.5f);
    float2 tm = df_mul_f32(df_sub(float2(-ag.x, -ag.y), sd), 0.5f);
    float2 xp = df_sub(y_eff, df_mul(g, tp));
    float2 xm = df_sub(y_eff, df_mul(g, tm));

    bool disc_ok = df_ge(disc, float2(0.0f, 0.0f));
    bool vp = disc_ok && df_ge(tp, sb) && df_ge(xp, float2(0.0f, 0.0f)) && df_le(xp, float2(65535.0f, 0.0f));
    bool vm = disc_ok && df_ge(tm, sb) && df_ge(xm, float2(0.0f, 0.0f)) && df_le(xm, float2(65535.0f, 0.0f));
    float2 pr = float2(prior, 0.0f);
    bool choose_m = vm && (!vp || df_lt(df_abs(df_sub(xm, pr)), df_abs(df_sub(xp, pr))));
    if (choose_m) return xm;
    if (vp) return xp;

    float2 turn = float2(0.0f, 0.0f);
    if (g.x < 0.0f || (g.x == 0.0f && g.y < 0.0f)) {
        float2 g2 = df_mul(g, g);
        float2 t1 = df_mul_f32(g2, 0.25f * a);
        float2 t2 = df_div(b_df, a_df);
        turn = df_clamp(df_sub(t1, t2), 0.0f, 65535.0f);
    }
    float2 r0 = df_abs(df_sub(df_mul(g, sb), y_eff));
    float2 r1 = df_abs(df_sub(df_add(float2(65535.0f, 0.0f), df_mul(g, df_sqrt(df_add(df_two_prod(a, 65535.0f), b_df)))), y_eff));
    float2 rt = df_abs(df_sub(df_add(turn, df_mul(g, df_sqrt(df_add(df_mul_f32(turn, a), b_df)))), y_eff));
    float2 fb = df_le(r0, r1) ? float2(0.0f, 0.0f) : float2(65535.0f, 0.0f);
    float2 rmin = df_le(r0, r1) ? r0 : r1;
    if (df_lt(rt, rmin)) fb = turn;
    return fb;
}

inline float2 eval_zero_fn_df(int m, float2 g, float a, float b) {
    float2 mf = float2(float(m), 0.0f);
    float2 rad = df_sqrt(df_add(df_two_prod(a, float(m)), float2(b, 0.0f)));
    return df_add(mf, df_mul(g, rad));
}

inline ushort2 zero_interval_df(float2 y_eff, float2 g, float a, float b) {
    float2 turn = float2(0.0f, 0.0f);
    if (a > 0.0f && (g.x < 0.0f || (g.x == 0.0f && g.y < 0.0f))) {
        float2 g2 = df_mul(g, g);
        turn = df_clamp(df_sub(df_mul_f32(g2, 0.25f * a), df_div(float2(b, 0.0f), float2(a, 0.0f))), 0.0f, 65535.0f);
    }
    float tf = df_to_f32(turn);
    int m0 = int(floor(tf));
    int m1 = int(ceil(tf));
    float2 v0 = eval_zero_fn_df(m0, g, a, b);
    float2 v1 = eval_zero_fn_df(m1, g, a, b);
    int mid = df_le(v0, v1) ? m0 : m1;
    float2 vmid = df_le(v0, v1) ? v0 : v1;
    if (!df_lt(vmid, y_eff)) return ushort2(1, 0);
    int l = -1, r = mid;
    for (int it = 0; it < 16; ++it) {
        int m = (l + r) >> 1;
        bool good = (m >= 0) && df_lt(eval_zero_fn_df(m, g, a, b), y_eff);
        if (good) r = m; else l = m;
    }
    int lo = r;
    l = mid; r = 65536;
    for (int it = 0; it < 16; ++it) {
        int m = (l + r) >> 1;
        bool good = df_lt(eval_zero_fn_df(m, g, a, b), y_eff);
        if (good) l = m; else r = m;
    }
    return ushort2(ushort(lo), ushort(l));
}

kernel void k_bayer_inv_pass2(
    device const ushort* orig_global [[buffer(0)]],
    device const float* current [[buffer(1)]],
    device const float* G2 [[buffer(2)]],
    device const float* field [[buffer(3)]],
    device ushort* clean_global [[buffer(4)]],
    device ushort* lower_global [[buffer(5)]],
    device ushort* upper_global [[buffer(6)]],
    constant StripParams& P [[buffer(7)]],
    constant int& write_intervals [[buffer(8)]],
    uint2 gid [[thread_position_in_grid]])
{
    int x = int(gid.x);
    int local_out_y = int(gid.y);
    if (x >= P.W || local_out_y >= P.out_rows) return;

    int y = P.out_y0 + local_out_y;
    uint out_idx = uint(P.global_y0 + local_out_y) * uint(P.W) + uint(x);
    ushort rv = orig_global[out_idx];
    if (write_intervals != 0) {
        lower_global[out_idx] = 1;
        upper_global[out_idx] = 0;
    }
    if (rv == 65535) {
        clean_global[out_idx] = 65535;
        return;
    }

    float3 rgb = eval_rgb_at(current, G2, y, x, P.strip_h, P.W, P.cfa_id);
    uint base = (uint(y) * uint(P.W) + uint(x)) * 3u;
    float f0 = field[base + 0u];
    float f1 = field[base + 1u];
    float f2 = field[base + 2u];
    float2 d0 = df_mul_f32(df_sqrt(df_add(df_two_prod(rgb.x, P.a0), float2(P.b0, 0.0f))), f0);
    float2 d1 = df_mul_f32(df_sqrt(df_add(df_two_prod(rgb.y, P.a1), float2(P.b1, 0.0f))), f1);
    float2 d2 = df_mul_f32(df_sqrt(df_add(df_two_prod(rgb.z, P.a2), float2(P.b2, 0.0f))), f2);

    int c0 = cfa_color(y, x, P.cfa_id);
    float2 d_other, g0;
    float a_own, b_own;
    if (c0 == 0) {
        d_other = df_add(d1, d2); g0 = float2(f0, 0.0f); a_own = P.a0; b_own = P.b0;
    } else if (c0 == 1) {
        d_other = df_add(d0, d2); g0 = float2(f1, 0.0f); a_own = P.a1; b_own = P.b1;
    } else {
        d_other = df_add(d0, d1); g0 = float2(f2, 0.0f); a_own = P.a2; b_own = P.b2;
    }

    float2 y_eff = df_sub(float2(float(rv), 0.0f), d_other);
    float2 sol = solve_own_quad_df(y_eff, g0, a_own, b_own, current[y * P.W + x]);
    float sol_i = df_rint(df_clamp(sol, 0.0f, 65535.0f));
    if (write_intervals != 0 && rv == 0) {
        ushort2 iv = zero_interval_df(df_sub(float2(1.0f, 0.0f), d_other), g0, a_own, b_own);
        lower_global[out_idx] = iv.x;
        upper_global[out_idx] = iv.y;
        if (iv.x <= iv.y) {
            sol_i = clamp(sol_i, float(iv.x), float(iv.y));
        }
    }
    clean_global[out_idx] = ushort(sol_i);
}
)MSL";

// ---- Exact CPU C++17 + GCD fallback (aligned 0-ULP with _det_log_f64 / _det_cos_2pi_f64) ----

static inline float cpu_u32_to_f32(uint32_t u) { float f; std::memcpy(&f, &u, 4); return f; }
static inline uint32_t cpu_f32_to_u32(float f) { uint32_t u; std::memcpy(&u, &f, 4); return u; }

static inline float cpu_fract_f32(float x) {
    float f = x - std::floor(x);
    return std::min(f, cpu_u32_to_f32(0x3f7fffffu));
}

static inline float cpu_adreno840_sin_f32(float x) {
    float ax = std::fabs(x);
    uint32_t bits = cpu_f32_to_u32(ax);
    int exp_i = std::clamp(int(bits >> 23) - 127, 0, 25);
    uint64_t exponent = uint64_t(exp_i);
    uint64_t mantissa = uint64_t((bits & 0x7fffffu) | 0x800000u);

    uint64_t hi = mantissa * 0x517cc1b727ull;
    uint64_t lo = mantissa * (0x441529fc27ull >> (27ull - exponent));
    uint64_t t = (hi << exponent) + (lo >> 14);
    uint64_t q = t >> 62;
    uint64_t mask = (q & 1ull) ? 0xffffffffffffffffull : 0ull;
    uint64_t f = (t ^ mask) & 0x3fffffffffffffffull;

    int bitlen = (f == 0ull) ? 0 : (64 - __builtin_clzll(f));
    int sh = std::max(0, bitlen - 32);
    float u = std::ldexp(float(f >> uint64_t(sh)), sh - 62);

    const float half_pi = cpu_u32_to_f32(0x3fc90fdbu);
    const float two_over_pi = 0.6366197723675814f;
    if (ax <= half_pi) u = ax * two_over_pi;
    float r = u * half_pi;
    float y = r * 0.5f;
    float y2 = y * y;
    float p = cpu_u32_to_f32(0x3a2e9c5bu) * y2 + cpu_u32_to_f32(0xbc4fb223u);
    p = p * y2 + cpu_u32_to_f32(0x3e08873eu);
    p = p * y2 + cpu_u32_to_f32(0xbf2aaaa4u);
    float out = (p * y2) * r + r;
    bool neg = ((q & 2ull) != 0ull) ^ ((cpu_f32_to_u32(x) >> 31) != 0u);
    return neg ? -out : out;
}

static inline float cpu_pro_random_840(float x) {
    float s = cpu_adreno840_sin_f32(x);
    float y = cpu_fract_f32(10000.0f * s);
    y = cpu_fract_f32(100.0f * y);
    return std::clamp(y, 0.01f, cpu_u32_to_f32(0x3f7fffffu));
}

// Exact match to rawmax_inverse.py _det_log_f64
static inline double cpu_det_log_f64(float u_f32) {
    uint32_t bits = cpu_f32_to_u32(u_f32);
    uint32_t adj = bits + (0x3F800000u - 0x3F3504F3u);
    uint32_t exp_u = adj >> 23;
    int32_t exp_i = int32_t(exp_u) - 127;
    uint32_t m_bits = (bits - (exp_u << 23)) + 0x3F800000u;
    double m = double(cpu_u32_to_f32(m_bits));
    double z = (m - 1.0) / (m + 1.0);
    double z2 = z * z;
    double poly = (((((1.0 / 11.0) * z2 + (1.0 / 9.0)) * z2 + (1.0 / 7.0)) * z2 + (1.0 / 5.0)) * z2 + (1.0 / 3.0)) * z2 + 1.0;
    return double(exp_i) * 0.69314718055994530942 + (2.0 * z) * poly;
}

// Exact match to rawmax_inverse.py _det_cos_2pi_f64
static inline double cpu_det_cos_2pi_f64(float v_f32) {
    double v = double(v_f32);
    if (v > 0.5) v = 1.0 - v;
    bool neg = v > 0.25;
    double t = neg ? (0.5 - v) : v;
    double x = t * 6.2831853071795864769;
    double x2 = x * x;
    double c = ((((((1.0 / 87178291200.0) * x2 - (1.0 / 479001600.0)) * x2
                    + (1.0 / 3628800.0)) * x2 - (1.0 / 40320.0)) * x2
                  + (1.0 / 720.0)) * x2 - (1.0 / 24.0)) * x2 + 0.5;
    double res = 1.0 - x2 * c;
    return neg ? -res : res;
}

// Exact match to rawmax_inverse.py _det_gauss_f64
static inline double cpu_det_gauss_f64(float u, float v) {
    double rad = std::max(0.0, -2.0 * cpu_det_log_f64(u));
    return std::sqrt(rad) * cpu_det_cos_2pi_f64(v);
}

static inline int cpu_reflect_idx(int i, int n) {
    if (i < 0) return -i;
    if (i >= n) return 2 * n - 2 - i;
    return i;
}

static const int kCpuCfaLut[4][4] = {
    {0, 1, 1, 2},
    {1, 0, 2, 1},
    {1, 2, 0, 1},
    {2, 1, 1, 0}
};

static inline int cpu_cfa_color(int y, int x, int cfa_id) {
    return kCpuCfaLut[cfa_id][((y & 1) << 1) | (x & 1)];
}

static inline double cpu_solve_own_quad(double y_eff, double g, double a, double b, double prior) {
    if (a == 0.0) return std::clamp(y_eff - g * std::sqrt(b), 0.0, 65535.0);
    double ag = a * g;
    double disc = ag * ag + 4.0 * (a * y_eff + b);
    double sd = std::sqrt(std::max(disc, 0.0));
    double tp = 0.5 * (-ag + sd);
    double tm = 0.5 * (-ag - sd);
    double xp = y_eff - g * tp;
    double xm = y_eff - g * tm;
    double sb = std::sqrt(b);
    bool vp = (disc >= 0.0) && (tp >= sb) && (xp >= 0.0) && (xp <= 65535.0);
    bool vm = (disc >= 0.0) && (tm >= sb) && (xm >= 0.0) && (xm <= 65535.0);
    if (vm && (!vp || std::fabs(xm - prior) < std::fabs(xp - prior))) return xm;
    if (vp) return xp;
    double turn = (g < 0.0) ? std::clamp(a * g * g * 0.25 - b / a, 0.0, 65535.0) : 0.0;
    double r0 = std::fabs(g * sb - y_eff);
    double r1 = std::fabs(65535.0 + g * std::sqrt(a * 65535.0 + b) - y_eff);
    double rt = std::fabs(turn + g * std::sqrt(a * turn + b) - y_eff);
    double fb = (r0 <= r1) ? 0.0 : 65535.0;
    if (rt < std::min(r0, r1)) fb = turn;
    return fb;
}

static inline void cpu_eval_rgb(
    const float* plane, const float* G, int y, int x, int H, int W, int cfa_id,
    float& r_out, float& g_out, float& b_out)
{
    int col = cpu_cfa_color(y, x, cfa_id);
    float c = plane[y * W + x];
    float g = G[y * W + x];
    int xm1 = cpu_reflect_idx(x - 1, W), xp1 = cpu_reflect_idx(x + 1, W);
    int ym1 = cpu_reflect_idx(y - 1, H), yp1 = cpu_reflect_idx(y + 1, H);
    float rv, bv;
    if (col == 0 || col == 2) {
        float tl = plane[ym1 * W + xm1], tr = plane[ym1 * W + xp1];
        float bl = plane[yp1 * W + xm1], br = plane[yp1 * W + xp1];
        float gtl = G[ym1 * W + xm1] - g, gtr = G[ym1 * W + xp1] - g;
        float gbl = G[yp1 * W + xm1] - g, gbr = G[yp1 * W + xp1] - g;
        float wtl = 1.0f / (gtl * gtl + 16.0f), wtr = 1.0f / (gtr * gtr + 16.0f);
        float wbl = 1.0f / (gbl * gbl + 16.0f), wbr = 1.0f / (gbr * gbr + 16.0f);
        float diag = (wtl * tl + wtr * tr + wbl * bl + wbr * br) / (wtl + wtr + wbl + wbr);
        if (col == 0) { rv = c; bv = diag; } else { rv = diag; bv = c; }
    } else {
        float l1 = plane[y * W + xm1], r1 = plane[y * W + xp1];
        float u1 = plane[ym1 * W + x], d1 = plane[yp1 * W + x];
        float gl = G[y * W + xm1] - g, gr = G[y * W + xp1] - g;
        float gu = G[ym1 * W + x] - g, gd = G[yp1 * W + x] - g;
        float wl = 1.0f / (gl * gl + 16.0f), wr = 1.0f / (gr * gr + 16.0f);
        float h_i = (wl * l1 + wr * r1) / (wl + wr);
        float wu = 1.0f / (gu * gu + 16.0f), wd = 1.0f / (gd * gd + 16.0f);
        float v_i = (wu * u1 + wd * d1) / (wu + wd);
        int ry = (cfa_id == 0 || cfa_id == 1) ? 0 : 1;
        if ((y & 1) == ry) { rv = h_i; bv = v_i; } else { rv = v_i; bv = h_i; }
    }
    r_out = std::clamp(rv, 0.0f, 65535.0f);
    g_out = std::clamp(g, 0.0f, 65535.0f);
    b_out = std::clamp(bv, 0.0f, 65535.0f);
}

static void cpu_compute_green(const float* plane, float* G, int H, int W, int cfa_id) {
    dispatch_apply(size_t(H), dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^(size_t y_s) {
        int y = int(y_s);
        int ym1 = cpu_reflect_idx(y - 1, H), yp1 = cpu_reflect_idx(y + 1, H);
        int ym2 = cpu_reflect_idx(y - 2, H), yp2 = cpu_reflect_idx(y + 2, H);
        for (int x = 0; x < W; ++x) {
            float c = plane[y * W + x];
            if (cpu_cfa_color(y, x, cfa_id) == 1) {
                G[y * W + x] = c;
                continue;
            }
            int xm1 = cpu_reflect_idx(x - 1, W), xp1 = cpu_reflect_idx(x + 1, W);
            int xm2 = cpu_reflect_idx(x - 2, W), xp2 = cpu_reflect_idx(x + 2, W);
            float l1 = plane[y * W + xm1], r1 = plane[y * W + xp1];
            float u1 = plane[ym1 * W + x], d1 = plane[yp1 * W + x];
            float l2 = plane[y * W + xm2], r2 = plane[y * W + xp2];
            float u2 = plane[ym2 * W + x], d2 = plane[yp2 * W + x];
            float gh = (l1 + r1) * 0.5f, gv = (u1 + d1) * 0.5f;
            float dh = std::fabs(l1 - r1) + std::fabs(2.0f * c - l2 - r2);
            float dv = std::fabs(u1 - d1) + std::fabs(2.0f * c - u2 - d2);
            float wh = 1.0f / (dh * dh + 16.0f), wv = 1.0f / (dv * dv + 16.0f);
            G[y * W + x] = (wh * gh + wv * gv) / (wh + wv);
        }
    });
}

// ---- Metal State ----

struct MetalState {
    id<MTLDevice> device = nil;
    id<MTLCommandQueue> queue = nil;
    id<MTLComputePipelineState> p_random = nil;
    id<MTLComputePipelineState> p_batch_corr = nil;
    id<MTLComputePipelineState> p_cfa_green_u16 = nil;
    id<MTLComputePipelineState> p_gauss3 = nil;
    id<MTLComputePipelineState> p_cfa_green = nil;
    id<MTLComputePipelineState> p_cfa_rgb_out = nil;
    id<MTLComputePipelineState> p_inv_pass1 = nil;
    id<MTLComputePipelineState> p_inv_pass2 = nil;
    // Persistent reusable buffer pool for rm_invert_bayer_adreno840
    id<MTLBuffer> pool_orig = nil;
    id<MTLBuffer> pool_clean = nil;
    id<MTLBuffer> pool_lo = nil;
    id<MTLBuffer> pool_hi = nil;
    id<MTLBuffer> pool_field = nil;
    id<MTLBuffer> pool_G = nil;
    id<MTLBuffer> pool_cur = nil;
    bool initialized = false;
    bool metal_ok = false;
    std::string backend_name = "cpu_gcd";
};

static MetalState g_mtl;
// Created once. Only 256 KiB of coefficients, no image or phase data.
static id<MTLBuffer> cached_factors() {
    static id<MTLBuffer> const table = []() -> id<MTLBuffer> {
        id<MTLBuffer> buf = [g_mtl.device newBufferWithLength:16384*4*sizeof(float)
                                                     options:MTLResourceStorageModeShared];
        if (!buf) return nil;
        auto p = static_cast<float*>(buf.contents);
        for (int i = 0; i < 16384; ++i) {
            float x = i == 0 ? 0.01f : float(i) * 0x1p-14f;
            double r = std::sqrt(std::max(0.0, -2.0 * cpu_det_log_f64(x)));
            double v = cpu_det_cos_2pi_f64(x) / 3.0;
            p[4*i] = float(r); p[4*i + 1] = float(r - p[4*i]);
            p[4*i + 2] = float(v); p[4*i + 3] = float(v - p[4*i + 2]);
        }
        return buf;
    }();
    return table;
}
static std::mutex g_mtl_mutex;
static std::mutex g_pool_mutex;

static inline id<MTLBuffer> ensure_mtl_buf(id<MTLBuffer> __strong& buf, size_t bytes, MTLResourceOptions opts) {
    size_t req = std::max<size_t>(bytes, 16);
    if (!buf || buf.length < req) {
        buf = [g_mtl.device newBufferWithLength:req options:opts];
    }
    return buf;
}

static id<MTLComputePipelineState> make_pso(id<MTLDevice> dev, id<MTLLibrary> lib, NSString* name) {
    id<MTLFunction> fn = [lib newFunctionWithName:name];
    if (!fn) return nil;
    NSError* err = nil;
    id<MTLComputePipelineState> pso = [dev newComputePipelineStateWithFunction:fn error:&err];
    if (err) {
        fprintf(stderr, "rawmax_metal PSO error (%s): %s\n", [name UTF8String], [[err localizedDescription] UTF8String]);
        return nil;
    }
    return pso;
}

extern "C" {

uint32_t rm_math_abi() { return 1; }

int rm_metal_init() {
    std::lock_guard<std::mutex> lk(g_mtl_mutex);
    if (g_mtl.initialized) return g_mtl.metal_ok ? 2 : 1;
    g_mtl.initialized = true;
    const char* force_cpu = std::getenv("RAWMAX_FORCE_CPU_NATIVE");
    if (force_cpu && force_cpu[0] == '1') {
        g_mtl.metal_ok = false;
        g_mtl.backend_name = "cpu_gcd";
        return 1;
    }
    @autoreleasepool {
        g_mtl.device = MTLCreateSystemDefaultDevice();
        if (!g_mtl.device) {
            g_mtl.metal_ok = false;
            g_mtl.backend_name = "cpu_gcd";
            return 1;
        }
        g_mtl.queue = [g_mtl.device newCommandQueue];
        if (!g_mtl.queue) {
            g_mtl.metal_ok = false;
            g_mtl.backend_name = "cpu_gcd";
            return 1;
        }

        MTLCompileOptions* opts = [[MTLCompileOptions alloc] init];
        if (@available(macOS 15.0, *)) {
            opts.mathMode = MTLMathModeSafe;
            opts.mathFloatingPointFunctions = MTLMathFloatingPointFunctionsPrecise;
        } else {
            #pragma clang diagnostic push
            #pragma clang diagnostic ignored "-Wdeprecated-declarations"
            opts.fastMathEnabled = NO;
            #pragma clang diagnostic pop
        }
        NSError* err = nil;
        id<MTLLibrary> lib = [g_mtl.device newLibraryWithSource:kMetalShaderSource options:opts error:&err];
        if (!lib) {
            fprintf(stderr, "rawmax_metal MSL compile error: %s\n", [[err localizedDescription] UTF8String]);
            g_mtl.metal_ok = false;
            g_mtl.backend_name = "cpu_gcd";
            return 1;
        }

        g_mtl.p_random = make_pso(g_mtl.device, lib, @"k_adreno840_random");
        g_mtl.p_batch_corr = make_pso(g_mtl.device, lib, @"k_batch_shift_corr");
        g_mtl.p_cfa_green_u16 = make_pso(g_mtl.device, lib, @"k_cfa_green_u16");
        g_mtl.p_gauss3 = make_pso(g_mtl.device, lib, @"k_gen_gauss3_adreno840");
        g_mtl.p_cfa_green = make_pso(g_mtl.device, lib, @"k_cfa_green");
        g_mtl.p_cfa_rgb_out = make_pso(g_mtl.device, lib, @"k_cfa_rgb_out");
        g_mtl.p_inv_pass1 = make_pso(g_mtl.device, lib, @"k_bayer_inv_pass1");
        g_mtl.p_inv_pass2 = make_pso(g_mtl.device, lib, @"k_bayer_inv_pass2");

        g_mtl.metal_ok = (cached_factors() && g_mtl.p_random && g_mtl.p_batch_corr &&
                          g_mtl.p_cfa_green_u16 && g_mtl.p_gauss3 && g_mtl.p_cfa_green &&
                          g_mtl.p_cfa_rgb_out && g_mtl.p_inv_pass1 && g_mtl.p_inv_pass2);
        if (g_mtl.metal_ok) {
            g_mtl.backend_name = std::string("metal:") + [[g_mtl.device name] UTF8String];
            return 2;
        }
        g_mtl.backend_name = "cpu_gcd";
        return 1;
    }
}

const char* rm_metal_backend_name() {
    if (!g_mtl.initialized) rm_metal_init();
    return g_mtl.backend_name.c_str();
}

static int run_1d_metal(id<MTLComputePipelineState> pso, const float* x, float* out, uint64_t n) {
    @autoreleasepool {
        size_t bytes = size_t(n) * sizeof(float);
        id<MTLBuffer> bx = [g_mtl.device newBufferWithBytes:x length:bytes options:MTLResourceStorageModeShared];
        id<MTLBuffer> bo = [g_mtl.device newBufferWithLength:bytes options:MTLResourceStorageModeShared];
        uint32_t nu = uint32_t(n);

        id<MTLCommandBuffer> cb = [g_mtl.queue commandBuffer];
        id<MTLComputeCommandEncoder> enc = [cb computeCommandEncoder];
        [enc setComputePipelineState:pso];
        [enc setBuffer:bx offset:0 atIndex:0];
        [enc setBuffer:bo offset:0 atIndex:1];
        [enc setBytes:&nu length:sizeof(nu) atIndex:2];
        MTLSize grid = MTLSizeMake(n, 1, 1);
        NSUInteger tg_sz = std::min<NSUInteger>(256, pso.maxTotalThreadsPerThreadgroup);
        [enc dispatchThreads:grid threadsPerThreadgroup:MTLSizeMake(tg_sz, 1, 1)];
        [enc endEncoding];
        [cb commit];
        [cb waitUntilCompleted];
        if (cb.status != MTLCommandBufferStatusCompleted) return 0;
        std::memcpy(out, bo.contents, bytes);
        return 1;
    }
}

int rm_adreno840_random(const float* x, float* out, uint64_t n) {
    if (!g_mtl.initialized) rm_metal_init();
    if (n == 0) return 1;
    if (g_mtl.metal_ok && run_1d_metal(g_mtl.p_random, x, out, n)) return 1;

    const size_t CHUNK = 16384;
    size_t blocks = (size_t(n) + CHUNK - 1) / CHUNK;
    dispatch_apply(blocks, dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^(size_t b) {
        size_t i0 = b * CHUNK;
        size_t i1 = std::min(i0 + CHUNK, size_t(n));
        for (size_t i = i0; i < i1; ++i) out[i] = cpu_pro_random_840(x[i]);
    });
    return 1;
}

int rm_adreno840_noise_mean(const float* s, float* out, uint64_t n) {
    // Keep the three-term sum in the same float64 arithmetic as NumPy,
    // including cancellation cases where a float3 approximation can round differently.
    if (n == 0) return 1;
    const size_t CHUNK = 8192;
    size_t blocks = (size_t(n) + CHUNK - 1) / CHUNK;
    dispatch_apply(blocks, dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^(size_t b) {
        size_t i0 = b * CHUNK;
        size_t i1 = std::min(i0 + CHUNK, size_t(n));
        for (size_t i = i0; i < i1; ++i) {
            float sv = s[i];
            double g0 = cpu_det_gauss_f64(cpu_pro_random_840(sv + 1.0f), cpu_pro_random_840(sv + 100.0f));
            double g1 = cpu_det_gauss_f64(cpu_pro_random_840(sv + 2.0f), cpu_pro_random_840(sv + 200.0f));
            double g2 = cpu_det_gauss_f64(cpu_pro_random_840(sv + 3.0f), cpu_pro_random_840(sv + 300.0f));
            out[i] = float(((g0 + g1) + g2) / 3.0);
        }
    });
    return 1;
}

struct BatchCorrParamsCPU {
    int32_t rows;
    int32_t w_dy;
    int32_t w_df;
    int32_t nq;
    int32_t slide_ulp1;
    float dy_norm;
};

int rm_batch_shift_corr(
    const float* dy, const float* coarse_df, const int32_t* col,
    int32_t rows, int32_t w_dy, int32_t w_df,
    const int32_t* qs, int32_t nq, int32_t slide_ulp1,
    float dy_norm, float* out_corrs)
{
    if (!g_mtl.initialized) rm_metal_init();
    if (nq <= 0 || rows <= 0 || w_dy <= 0) return 0;

    if (g_mtl.metal_ok) {
        @autoreleasepool {
            id<MTLBuffer> b_dy = [g_mtl.device newBufferWithBytes:dy length:size_t(rows) * w_dy * sizeof(float) options:MTLResourceStorageModeShared];
            id<MTLBuffer> b_df = [g_mtl.device newBufferWithBytes:coarse_df length:size_t(rows) * w_df * sizeof(float) options:MTLResourceStorageModeShared];
            id<MTLBuffer> b_col = [g_mtl.device newBufferWithBytes:col length:size_t(w_dy) * sizeof(int32_t) options:MTLResourceStorageModeShared];
            id<MTLBuffer> b_qs = [g_mtl.device newBufferWithBytes:qs length:size_t(nq) * sizeof(int32_t) options:MTLResourceStorageModeShared];
            id<MTLBuffer> b_out = [g_mtl.device newBufferWithLength:size_t(nq) * sizeof(float) options:MTLResourceStorageModeShared];

            BatchCorrParamsCPU P{rows, w_dy, w_df, nq, slide_ulp1, dy_norm};
            id<MTLCommandBuffer> cb = [g_mtl.queue commandBuffer];
            id<MTLComputeCommandEncoder> enc = [cb computeCommandEncoder];
            [enc setComputePipelineState:g_mtl.p_batch_corr];
            [enc setBuffer:b_dy offset:0 atIndex:0];
            [enc setBuffer:b_df offset:0 atIndex:1];
            [enc setBuffer:b_col offset:0 atIndex:2];
            [enc setBuffer:b_qs offset:0 atIndex:3];
            [enc setBytes:&P length:sizeof(P) atIndex:4];
            [enc setBuffer:b_out offset:0 atIndex:5];
            [enc dispatchThreadgroups:MTLSizeMake(nq, 1, 1) threadsPerThreadgroup:MTLSizeMake(256, 1, 1)];
            [enc endEncoding];
            [cb commit];
            [cb waitUntilCompleted];
            if (cb.status == MTLCommandBufferStatusCompleted) {
                std::memcpy(out_corrs, b_out.contents, size_t(nq) * sizeof(float));
                return 1;
            }
        }
    }

    // Native C++ 10-core GCD fallback
    dispatch_apply(size_t(nq), dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^(size_t qi) {
        int32_t q = qs[qi];
        double dot = 0.0, norm2 = 0.0;
        if (slide_ulp1) {
            for (int32_t r = 0; r < rows; ++r) {
                const float* drow = dy + size_t(r) * w_dy;
                const float* frow = coarse_df + size_t(r) * w_df + q;
                for (int32_t c = 0; c < w_dy; ++c) {
                    double d = drow[c], f = frow[c];
                    dot += d * f;
                    norm2 += f * f;
                }
            }
        } else {
            for (int32_t r = 0; r < rows; ++r) {
                const float* drow = dy + size_t(r) * w_dy;
                const float* frow = coarse_df + size_t(r) * w_df;
                for (int32_t c = 0; c < w_dy; ++c) {
                    double d = drow[c], f = frow[col[c] + q];
                    dot += d * f;
                    norm2 += f * f;
                }
            }
        }
        out_corrs[qi] = float(dot / (double(dy_norm) * (std::sqrt(norm2) + 1e-8)));
    });
    return 1;
}

struct StripParamsCPU {
    int32_t strip_h;
    int32_t W;
    int32_t y_start;
    int32_t cfa_id;
    float shift;
    float a0, a1, a2;
    float b0, b1, b2;
    int32_t out_y0;
    int32_t out_rows;
    int32_t global_y0;
};

int rm_camera_rgb_cfa(const float* plane, float* out_rgb, int32_t H, int32_t W, int32_t cfa_id) {
    if (!g_mtl.initialized) rm_metal_init();
    size_t n_px = size_t(H) * size_t(W);

    if (g_mtl.metal_ok) {
        @autoreleasepool {
            id<MTLBuffer> b_plane = [g_mtl.device newBufferWithBytes:plane length:n_px * sizeof(float) options:MTLResourceStorageModeShared];
            id<MTLBuffer> b_G = [g_mtl.device newBufferWithLength:n_px * sizeof(float) options:MTLResourceStorageModePrivate];
            id<MTLBuffer> b_rgb = [g_mtl.device newBufferWithLength:n_px * 3 * sizeof(float) options:MTLResourceStorageModeShared];

            StripParamsCPU P{H, W, 0, cfa_id, 0.0f, 0, 0, 0, 0, 0, 0, 0, H, 0};
            id<MTLCommandBuffer> cb = [g_mtl.queue commandBuffer];
            MTLSize grid = MTLSizeMake(W, H, 1);
            MTLSize tg = MTLSizeMake(16, 16, 1);

            id<MTLComputeCommandEncoder> e1 = [cb computeCommandEncoder];
            [e1 setComputePipelineState:g_mtl.p_cfa_green];
            [e1 setBuffer:b_plane offset:0 atIndex:0];
            [e1 setBuffer:b_G offset:0 atIndex:1];
            [e1 setBytes:&P length:sizeof(P) atIndex:2];
            [e1 dispatchThreads:grid threadsPerThreadgroup:tg];
            [e1 endEncoding];

            id<MTLComputeCommandEncoder> e2 = [cb computeCommandEncoder];
            [e2 setComputePipelineState:g_mtl.p_cfa_rgb_out];
            [e2 setBuffer:b_plane offset:0 atIndex:0];
            [e2 setBuffer:b_G offset:0 atIndex:1];
            [e2 setBuffer:b_rgb offset:0 atIndex:2];
            [e2 setBytes:&P length:sizeof(P) atIndex:3];
            [e2 dispatchThreads:grid threadsPerThreadgroup:tg];
            [e2 endEncoding];

            [cb commit];
            [cb waitUntilCompleted];
            if (cb.status == MTLCommandBufferStatusCompleted) {
                std::memcpy(out_rgb, b_rgb.contents, n_px * 3 * sizeof(float));
                return 1;
            }
        }
    }

    std::vector<float> G(n_px);
    cpu_compute_green(plane, G.data(), H, W, cfa_id);
    const float* Gp = G.data();
    dispatch_apply(size_t(H), dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^(size_t y_s) {
        int y = int(y_s);
        for (int x = 0; x < W; ++x) {
            float r, g, b;
            cpu_eval_rgb(plane, Gp, y, x, H, W, cfa_id, r, g, b);
            size_t base = (size_t(y) * W + x) * 3;
            out_rgb[base + 0] = r;
            out_rgb[base + 1] = g;
            out_rgb[base + 2] = b;
        }
    });
    return 1;
}

static inline void cpu_zero_interval(double y_eff, double g, double a, double b, uint16_t& lo_out, uint16_t& hi_out) {
    double turn = (a > 0.0 && g < 0.0) ? std::clamp(a * g * g * 0.25 - b / a, 0.0, 65535.0) : 0.0;
    int m0 = int(std::floor(turn)), m1 = int(std::ceil(turn));
    double v0 = double(m0) + g * std::sqrt(a * double(m0) + b);
    double v1 = double(m1) + g * std::sqrt(a * double(m1) + b);
    int mid = (v0 <= v1) ? m0 : m1;
    if (!(std::min(v0, v1) < y_eff)) { lo_out = 1; hi_out = 0; return; }
    int l = -1, r = mid;
    for (int it = 0; it < 16; ++it) {
        int m = (l + r) >> 1;
        if (m >= 0 && (double(m) + g * std::sqrt(a * double(m) + b) < y_eff)) r = m; else l = m;
    }
    lo_out = uint16_t(r);
    l = mid; r = 65536;
    for (int it = 0; it < 16; ++it) {
        int m = (l + r) >> 1;
        if (double(m) + g * std::sqrt(a * double(m) + b) < y_eff) l = m; else r = m;
    }
    hi_out = uint16_t(l);
}

int rm_invert_bayer_adreno840(
    const uint16_t* orig, uint16_t* clean,
    uint16_t* lower_out, uint16_t* upper_out,
    int32_t H, int32_t W, float shift,
    const float* params6, int32_t cfa_id)
{
    if (!g_mtl.initialized) rm_metal_init();
    float a0 = params6[0] / 256.0f, a1 = params6[1] / 256.0f, a2 = params6[2] / 256.0f;
    float b0 = params6[3], b1 = params6[4], b2 = params6[5];
    int32_t write_iv = (lower_out != nullptr && upper_out != nullptr) ? 1 : 0;

    if (g_mtl.metal_ok) {
        std::lock_guard<std::mutex> pool_lk(g_pool_mutex);
        @autoreleasepool {
            // v4 single-command-buffer strip pipeline:
            // - Persistent reusable buffer pool (avoids per-image ~150-300 MB MTLBuffer alloc/free)
            // - Direct ushort reads in pass1 (eliminates k_u16_to_f32 & b_obs)
            // - Concurrent encoder for independent (p_gauss3 + p_cfa_green_u16), then 1 serial encoder
            const int32_t STRIP = 512; // even, paired with even halo=6 to preserve CFA parity
            const int32_t MAX_SH = STRIP + 12;
            size_t max_px = size_t(MAX_SH) * size_t(W);
            size_t total_px = size_t(H) * size_t(W);
            size_t u16_bytes = total_px * sizeof(uint16_t);

            id<MTLBuffer> b_orig  = ensure_mtl_buf(g_mtl.pool_orig,  u16_bytes, MTLResourceStorageModeShared);
            id<MTLBuffer> b_clean = ensure_mtl_buf(g_mtl.pool_clean, u16_bytes, MTLResourceStorageModeShared);
            id<MTLBuffer> b_lo    = ensure_mtl_buf(g_mtl.pool_lo,    write_iv ? u16_bytes : 16, MTLResourceStorageModeShared);
            id<MTLBuffer> b_hi    = ensure_mtl_buf(g_mtl.pool_hi,    write_iv ? u16_bytes : 16, MTLResourceStorageModeShared);
            id<MTLBuffer> b_field = ensure_mtl_buf(g_mtl.pool_field, max_px * 3 * sizeof(float), MTLResourceStorageModePrivate);
            id<MTLBuffer> b_G     = ensure_mtl_buf(g_mtl.pool_G,     max_px * sizeof(float), MTLResourceStorageModePrivate);
            id<MTLBuffer> b_cur   = ensure_mtl_buf(g_mtl.pool_cur,   max_px * sizeof(float), MTLResourceStorageModePrivate);

            std::memcpy(b_orig.contents, orig, u16_bytes);

            MTLSize tg = MTLSizeMake(16, 16, 1);
            id<MTLCommandBuffer> cb = [g_mtl.queue commandBuffer];

            for (int32_t y = 0; y < H; y += STRIP) {
                int32_t end = std::min(y + STRIP, H);
                int32_t lo = std::max(y - 6, 0);
                int32_t hi = std::min(H, end + 6);
                int32_t sh = hi - lo;

                StripParamsCPU P{sh, W, lo, cfa_id, shift, a0, a1, a2, b0, b1, b2, y - lo, end - y, y};
                MTLSize grid_s = MTLSizeMake(W, sh, 1);
                MTLSize grid_o = MTLSizeMake(W, end - y, 1);

                // Encoder 1 (concurrent): independent gauss3 field + pass1 Green from uint16 orig
                id<MTLComputeCommandEncoder> ec = [cb computeCommandEncoderWithDispatchType:MTLDispatchTypeConcurrent];
                [ec setComputePipelineState:g_mtl.p_gauss3];
                [ec setBuffer:b_field offset:0 atIndex:0];
                [ec setBuffer:cached_factors() offset:0 atIndex:2];
                [ec setBytes:&P length:sizeof(P) atIndex:1];
                [ec dispatchThreads:grid_s threadsPerThreadgroup:tg];

                [ec setComputePipelineState:g_mtl.p_cfa_green_u16];
                [ec setBuffer:b_orig offset:0 atIndex:0];
                [ec setBuffer:b_G offset:0 atIndex:1];
                [ec setBytes:&P length:sizeof(P) atIndex:2];
                [ec dispatchThreads:grid_s threadsPerThreadgroup:tg];
                [ec endEncoding];

                // Encoder 2 (serial): pass1 Picard -> pass2 Green -> pass2 exact df_rint solve
                id<MTLComputeCommandEncoder> es = [cb computeCommandEncoder];
                [es setComputePipelineState:g_mtl.p_inv_pass1];
                [es setBuffer:b_orig offset:0 atIndex:0];
                [es setBuffer:b_G offset:0 atIndex:1];
                [es setBuffer:b_field offset:0 atIndex:2];
                [es setBuffer:b_cur offset:0 atIndex:3];
                [es setBytes:&P length:sizeof(P) atIndex:4];
                [es dispatchThreads:grid_s threadsPerThreadgroup:tg];

                [es setComputePipelineState:g_mtl.p_cfa_green];
                [es setBuffer:b_cur offset:0 atIndex:0];
                [es setBuffer:b_G offset:0 atIndex:1];
                [es setBytes:&P length:sizeof(P) atIndex:2];
                [es dispatchThreads:grid_s threadsPerThreadgroup:tg];

                [es setComputePipelineState:g_mtl.p_inv_pass2];
                [es setBuffer:b_orig offset:0 atIndex:0];
                [es setBuffer:b_cur offset:0 atIndex:1];
                [es setBuffer:b_G offset:0 atIndex:2];
                [es setBuffer:b_field offset:0 atIndex:3];
                [es setBuffer:b_clean offset:0 atIndex:4];
                [es setBuffer:b_lo offset:0 atIndex:5];
                [es setBuffer:b_hi offset:0 atIndex:6];
                [es setBytes:&P length:sizeof(P) atIndex:7];
                [es setBytes:&write_iv length:sizeof(write_iv) atIndex:8];
                [es dispatchThreads:grid_o threadsPerThreadgroup:tg];
                [es endEncoding];
            }

            [cb commit];
            [cb waitUntilCompleted];
            if (cb.status == MTLCommandBufferStatusCompleted) {
                std::memcpy(clean, b_clean.contents, u16_bytes);
                if (write_iv) {
                    std::memcpy(lower_out, b_lo.contents, u16_bytes);
                    std::memcpy(upper_out, b_hi.contents, u16_bytes);
                }
                return 1;
            }
        }
    }

    // Native C++ 10-core GCD fallback (96-row strips with 6-row halo, exact double _det_gauss_f64)
    const int32_t STRIP = 96;
    int32_t n_strips = (H + STRIP - 1) / STRIP;
    dispatch_apply(size_t(n_strips), dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^(size_t si) {
        int32_t y0 = int32_t(si) * STRIP;
        int32_t end = std::min(y0 + STRIP, H);
        int32_t lo = std::max(y0 - 6, 0);
        int32_t hi = std::min(H, end + 6);
        int32_t sh = hi - lo;
        size_t npx = size_t(sh) * size_t(W);

        std::vector<float> obs(npx), G(npx), cur(npx), field(npx * 3);
        const uint16_t* raw_s = orig + size_t(lo) * size_t(W);
        for (size_t i = 0; i < npx; ++i) obs[i] = float(raw_s[i]);

        // Generate 3-channel deterministic Gauss/3 field
        for (int32_t r = 0; r < sh; ++r) {
            uint64_t row_base = uint64_t(lo + r) * uint64_t(W);
            for (int32_t x = 0; x < W; ++x) {
                float s = float(row_base + uint64_t(x)) + shift;
                size_t b = (size_t(r) * W + x) * 3;
                field[b + 0] = float(cpu_det_gauss_f64(cpu_pro_random_840(s + 1.0f), cpu_pro_random_840(s + 100.0f)) / 3.0);
                field[b + 1] = float(cpu_det_gauss_f64(cpu_pro_random_840(s + 2.0f), cpu_pro_random_840(s + 200.0f)) / 3.0);
                field[b + 2] = float(cpu_det_gauss_f64(cpu_pro_random_840(s + 3.0f), cpu_pro_random_840(s + 300.0f)) / 3.0);
            }
        }

        // Pass 1 Green + Picard
        for (int32_t r = 0; r < sh; ++r) {
            int ym1 = cpu_reflect_idx(r - 1, sh), yp1 = cpu_reflect_idx(r + 1, sh);
            int ym2 = cpu_reflect_idx(r - 2, sh), yp2 = cpu_reflect_idx(r + 2, sh);
            for (int32_t x = 0; x < W; ++x) {
                float c = obs[r * W + x];
                if (cpu_cfa_color(r, x, cfa_id) == 1) { G[r * W + x] = c; continue; }
                int xm1 = cpu_reflect_idx(x - 1, W), xp1 = cpu_reflect_idx(x + 1, W);
                int xm2 = cpu_reflect_idx(x - 2, W), xp2 = cpu_reflect_idx(x + 2, W);
                float l1 = obs[r * W + xm1], r1 = obs[r * W + xp1];
                float u1 = obs[ym1 * W + x], d1 = obs[yp1 * W + x];
                float l2 = obs[r * W + xm2], r2 = obs[r * W + xp2];
                float u2 = obs[ym2 * W + x], d2 = obs[yp2 * W + x];
                float gh = (l1 + r1) * 0.5f, gv = (u1 + d1) * 0.5f;
                float dh = std::fabs(l1 - r1) + std::fabs(2.0f * c - l2 - r2);
                float dv = std::fabs(u1 - d1) + std::fabs(2.0f * c - u2 - d2);
                float wh = 1.0f / (dh * dh + 16.0f), wv = 1.0f / (dv * dv + 16.0f);
                G[r * W + x] = (wh * gh + wv * gv) / (wh + wv);
            }
        }
        for (int32_t r = 0; r < sh; ++r) {
            for (int32_t x = 0; x < W; ++x) {
                float rv, gv, bv;
                cpu_eval_rgb(obs.data(), G.data(), r, x, sh, W, cfa_id, rv, gv, bv);
                size_t b = (size_t(r) * W + x) * 3;
                float d0 = std::sqrt(rv * a0 + b0) * field[b + 0];
                float d1 = std::sqrt(gv * a1 + b1) * field[b + 1];
                float d2 = std::sqrt(bv * a2 + b2) * field[b + 2];
                cur[r * W + x] = std::clamp(obs[r * W + x] - ((d0 + d1) + d2), 0.0f, 65535.0f);
            }
        }

        // Pass 2 Green + dual-root quadratic
        for (int32_t r = 0; r < sh; ++r) {
            int ym1 = cpu_reflect_idx(r - 1, sh), yp1 = cpu_reflect_idx(r + 1, sh);
            int ym2 = cpu_reflect_idx(r - 2, sh), yp2 = cpu_reflect_idx(r + 2, sh);
            for (int32_t x = 0; x < W; ++x) {
                float c = cur[r * W + x];
                if (cpu_cfa_color(r, x, cfa_id) == 1) { G[r * W + x] = c; continue; }
                int xm1 = cpu_reflect_idx(x - 1, W), xp1 = cpu_reflect_idx(x + 1, W);
                int xm2 = cpu_reflect_idx(x - 2, W), xp2 = cpu_reflect_idx(x + 2, W);
                float l1 = cur[r * W + xm1], r1 = cur[r * W + xp1];
                float u1 = cur[ym1 * W + x], d1 = cur[yp1 * W + x];
                float l2 = cur[r * W + xm2], r2 = cur[r * W + xp2];
                float u2 = cur[ym2 * W + x], d2 = cur[yp2 * W + x];
                float gh = (l1 + r1) * 0.5f, gv = (u1 + d1) * 0.5f;
                float dh = std::fabs(l1 - r1) + std::fabs(2.0f * c - l2 - r2);
                float dv = std::fabs(u1 - d1) + std::fabs(2.0f * c - u2 - d2);
                float wh = 1.0f / (dh * dh + 16.0f), wv = 1.0f / (dv * dv + 16.0f);
                G[r * W + x] = (wh * gh + wv * gv) / (wh + wv);
            }
        }

        for (int32_t r = y0 - lo; r < end - lo; ++r) {
            size_t row_off = size_t(lo + r) * size_t(W);
            uint16_t* dst_row = clean + row_off;
            uint16_t* lo_row = write_iv ? (lower_out + row_off) : nullptr;
            uint16_t* hi_row = write_iv ? (upper_out + row_off) : nullptr;
            for (int32_t x = 0; x < W; ++x) {
                if (write_iv) { lo_row[x] = 1; hi_row[x] = 0; }
                uint16_t rv_raw = raw_s[r * W + x];
                if (rv_raw == 65535) { dst_row[x] = 65535; continue; }
                float rv, gv, bv;
                cpu_eval_rgb(cur.data(), G.data(), r, x, sh, W, cfa_id, rv, gv, bv);
                size_t b = (size_t(r) * W + x) * 3;
                double d0 = std::sqrt(std::max(0.0, double(rv) * double(a0) + double(b0))) * double(field[b + 0]);
                double d1 = std::sqrt(std::max(0.0, double(gv) * double(a1) + double(b1))) * double(field[b + 1]);
                double d2 = std::sqrt(std::max(0.0, double(bv) * double(a2) + double(b2))) * double(field[b + 2]);
                int c0 = cpu_cfa_color(r, x, cfa_id);
                double d_other, g0, a_own, b_own;
                if (c0 == 0) { d_other = d1 + d2; g0 = field[b + 0]; a_own = a0; b_own = b0; }
                else if (c0 == 1) { d_other = d0 + d2; g0 = field[b + 1]; a_own = a1; b_own = b1; }
                else { d_other = d0 + d1; g0 = field[b + 2]; a_own = a2; b_own = b2; }
                double sol = cpu_solve_own_quad(double(rv_raw) - d_other, g0, a_own, b_own, double(cur[r * W + x]));
                if (write_iv && rv_raw == 0) {
                    uint16_t lv, hv;
                    cpu_zero_interval(1.0 - d_other, g0, a_own, b_own, lv, hv);
                    lo_row[x] = lv; hi_row[x] = hv;
                    if (lv <= hv) sol = std::clamp(std::rint(sol), double(lv), double(hv));
                }
                dst_row[x] = uint16_t(std::rint(std::clamp(sol, 0.0, 65535.0)));
            }
        }
    });
    return 1;
}

} // extern "C"
'''

_SPAN_SOURCE = r'''// Portable reference adapted from OPPO-RAW-MAX-Patch PR 7, rawmax_metal.mm.
// Non-Apple code, exact power-of-two scaling, C++20 bit operations.

#include <algorithm>
#include <bit>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <limits>

namespace rm840 {
using std::size_t;
using std::uint32_t;
using std::uint64_t;
static_assert(sizeof(float) == 4 && sizeof(double) == 8);
static_assert(std::numeric_limits<float>::is_iec559 && std::numeric_limits<double>::is_iec559);
inline float f32(uint32_t bits) { return std::bit_cast<float>(bits); }
inline uint32_t bits(float f) { return std::bit_cast<uint32_t>(f); }

inline float uniform(float x) {
    const float ax = std::abs(x);
    const auto e = std::max(0, int(bits(ax) >> 23) - 127);
    const uint64_t m = (bits(ax) & 0x7fffffu) | 0x800000u;
    const uint64_t hi = m * 0x517cc1b727ull;
    const uint64_t lo = m * (0x441529fc27ull >> (27 - e));
    const uint64_t t = (hi << e) + (lo >> 14);
    const uint64_t f = ((t >> 62) & 1 ? ~t : t) & 0x3fffffffffffffffull;
    const int shift = std::bit_width(uint32_t(f >> 32));
    const float half_pi = f32(0x3fc90fdbu);
    const float u = ax <= half_pi ? ax * f32(0x3f22f983u)
        : float(uint32_t(f >> shift)) * f32(uint32_t(shift + 65) << 23);
    const float r = u * half_pi;
    const float y = r * 0.5f;
    const float y2 = y * y;
    float p = f32(0x3a2e9c5bu) * y2 + f32(0xbc4fb223u);
    p = p * y2 + f32(0x3e08873eu);
    p = p * y2 + f32(0xbf2aaaa4u);
    const float sn = (p * y2) * r + r;
    const float signed_sn = bool(t >> 63) != std::signbit(x) ? -sn : sn;
    const auto fract = [](float z) { return std::min(z - std::floor(z), f32(0x3f7fffffu)); };
    return std::max(0.01f, fract(100.0f * fract(10000.0f * signed_sn)));
}

inline double radial_factor(float u) {
    const int exp = int((bits(u) + 0x004afb0du) >> 23) - 127;
    const double m = f32(bits(u) - (uint32_t(exp) << 23));
    const double z = (m - 1.0) / (m + 1.0);
    const double z2 = z * z;
    const double poly = (((((1.0/11.0 * z2 + 1.0/9.0) * z2 + 1.0/7.0) * z2
                           + 1.0/5.0) * z2 + 1.0/3.0) * z2 + 1.0);
    const double log_u = exp * 0.69314718055994530942 + (2.0 * z) * poly;
    return std::sqrt(std::max(0.0, -2.0 * log_u));
}

inline double cosine_factor(float v32) {
    const double v = v32 > 0.5 ? 1.0 - double(v32) : double(v32);
    const double t = v > 0.25 ? 0.5 - v : v;
    const double x = t * 6.2831853071795864769;
    const double x2 = x * x;
    const double c = ((((((1.0/87178291200.0 * x2 - 1.0/479001600.0) * x2
                         + 1.0/3628800.0) * x2 - 1.0/40320.0) * x2
                         + 1.0/720.0) * x2 - 1.0/24.0) * x2 + 0.5);
    const double cv = 1.0 - x2 * c;
    return v > 0.25 ? -cv : cv;
}

inline double gaussian(float u, float v32) {
    return radial_factor(u) * cosine_factor(v32);
}

}

#include <cstring>
#include <vector>
#include <array>
#include <mutex>
#include <string>
#ifdef _WIN32
#include <windows.h>
#define RMAPI extern "C" __declspec(dllexport)
#else
#include <dlfcn.h>
#define RMAPI extern "C"
#endif
#if defined(RM_NEON)
extern "C" void rm840_random_neon(const float*,float*,size_t);
#elif defined(RM_AVX2)
extern "C" void rm840_random_avx2(const float*,float*,size_t);
#endif
static bool span_uniform(const float* x,float* y,size_t n) {
    size_t done=0;
#ifdef RM_NEON
    done=n/4*4;
    if(done) rm840_random_neon(x,y,done/4);
#elif defined(RM_AVX2)
    if(__builtin_cpu_supports("avx2")) {
        done=n/8*8;
        if(done) rm840_random_avx2(x,y,done/8);
    }
#endif
    for(size_t i=done;i<n;i++) y[i]=rm840::uniform(x[i]);
    return true;
}
RMAPI const char *rm840_span_name(){
#ifdef RM_NEON
    return "NEON";
#elif defined(RM_AVX2)
    if(__builtin_cpu_supports("avx2")) return "AVX2";
#endif
    return "C++";
}
RMAPI int rm840_span_abi(){return 1;}
// Sequential RAW Max indices. The public arbitrary-input API remains unchanged.


namespace {
using namespace rm840;
constexpr int grid = 16384;
struct Factors {
    double radius[grid], cosine[grid];
    Factors() {
        for (int i=0;i<grid;++i) {
            float x = i == 0 ? 0.01f : float(i) / grid;
            radius[i] = radial_factor(x);
            cosine[i] = cosine_factor(x);
        }
    }
};
inline double normal(const Factors& tab,float u,float v) {
    float r = u==0.01f ? 0.0f : u*grid;
    float t = v==0.01f ? 0.0f : v*grid;
    int a = int(r), b = int(t);
    if (a<0 || a>=grid || b<0 || b>=grid || float(a)!=r || float(b)!=t) return gaussian(u,v);
    return tab.radius[a]*tab.cosine[b];
}

template<bool Integral, class T>
bool block(uint32_t first, size_t n, float phase, T* rgb, float* mean, const Factors& tab) {
    constexpr size_t maxn=2048;
    alignas(64) float s[maxn+320], u[maxn+320];
    const int base=int(float(first)+phase);
    // At most 4 units per conversion plus the channel offset of 300.
    for (size_t i=0;i<n+320;++i)
        s[i]=Integral ? float(base+int(i)) : float(first+uint32_t(i))+phase;
    // The caller checks that all padded inputs stay below 2^26.
    if(!span_uniform(s,u,n+320)) return false;
    float prev=0;
    for (size_t i=0;i<n;++i) {
        const float x = Integral ? float(first+uint32_t(i))+phase : s[i];
        if (Integral && i && x==prev) {
            if (rgb) for(int c=0;c<3;++c) rgb[3*i+c]=rgb[3*(i-1)+c];
            if (mean) mean[i]=mean[i-1];
            continue;
        }
        prev=x;
        auto sample=[&](int off) {
            float a=x+float(off);
            if constexpr(Integral) return u[int(a)-base];
            // Crossing an exponent boundary can alter the result by an ULP.
            return s[i+off]==a ? u[i+off] : uniform(a);
        };
        const double r=normal(tab,sample(1),sample(100));
        const double g=normal(tab,sample(2),sample(200));
        const double b=normal(tab,sample(3),sample(300));
        if(rgb){rgb[3*i]=T(r/3.0);rgb[3*i+1]=T(g/3.0);rgb[3*i+2]=T(b/3.0);}
        if(mean)mean[i]=float(((r+g)+b)/3.0);
    }
    return true;
}
}
template<class T> static int generate(uint32_t first, size_t n, float phase, T* rgb, float* mean) {
    if (!n) return 1;
    if ((!rgb && !mean) || !std::isfinite(phase) || std::abs(phase)>1024.0f ||
        first >= (1u<<26) || n > (1u<<26)-first ||
        float(first+uint32_t(n-1))+phase >= 0x1p26f-512.0f) return 0;
    static const Factors factors;
    while (n) {
        size_t step = std::min<size_t>(2048,n);
        bool ok = float(first)+phase>=0x1p23f ? block<true>(first,step,phase,rgb,mean,factors)
                                            : block<false>(first,step,phase,rgb,mean,factors);
        if (!ok) return 0;
        if (rgb) rgb+=3*step;
        if (mean) mean+=step;
        first+=uint32_t(step);
        n-=step;
    }
    return 1;
}

RMAPI int rm840_span(uint32_t first, size_t n, float phase, float* rgb, float* mean) {
    return generate(first,n,phase,rgb,mean);
}
RMAPI int rm840_span64(uint32_t first, size_t n, float phase, double* rgb) {
    return generate(first,n,phase,rgb,nullptr);
}


// Optional OpenCL 1.2 RGB generator. All input indices are arithmetic; no photo
// leaves the process. The integer argument reduction never uses the driver's sin().
namespace rm840cl {
using P=void*; using U=uint32_t; using L=uint64_t; using S=size_t;
#if defined(_WIN32) && !defined(_WIN64)
#define RMCL __stdcall
#else
#define RMCL
#endif
static const char* source=R"RMCLC(
#pragma OPENCL FP_CONTRACT OFF
inline float sine840(float x) {
    float ax=fabs(x);
    uint bits=as_uint(ax);
    int e=max(0,(int)(bits>>23)-127);
    ulong m=(bits&0x7fffffu)|0x800000u;
    ulong t=((m*0x517cc1b727UL)<<e)+((m*(0x441529fc27UL>>(27-e)))>>14);
    ulong f=(((t>>62)&1UL)?~t:t)&0x3fffffffffffffffUL;
    int shift=32-(int)clz((uint)(f>>32));
    float hp=as_float(0x3fc90fdbu);
    float u=ax<=hp ? ax*as_float(0x3f22f983u)
        : convert_float_rte((uint)(f>>shift))*as_float((uint)(shift+65)<<23);
    float r=u*hp,y=r*0.5f,y2=y*y;
    float p=as_float(0x3a2e9c5bu)*y2+as_float(0xbc4fb223u);
    p=p*y2+as_float(0x3e08873eu);
    p=p*y2+as_float(0xbf2aaaa4u);
    float sn=(p*y2)*r+r;
    return ((uint)(t>>63)^(as_uint(x)>>31)) ? -sn : sn;
}
inline float uniform840(float x) {
    float p;float sn=sine840(x);
    float u=fract(sn*10000.0f,&p);
    return clamp(fract(100.f*u,&p),0.01f,1.f);
}
inline int bin_index(float u) {
    if(u==0.01f)return 0;
    float r=u*16384.f;
    return r==floor(r) && r<16384.f ? (int)r : -1;
}
inline float channel(float x,float y,__global const float4* factors,uint ch,__private uint* mask) {
    int i=bin_index(uniform840(x));
    int j=bin_index(uniform840(y));
    if((i|j)<0){*mask|=ch;return 0.f;}
    float2 a=factors[i].xy,b=factors[j].zw;
    float hi=a.x*b.x;
    float lo=fma(a.x,b.x,-hi)+(a.x*b.y+a.y*b.x);
    float rounded=hi+lo;
    float rem=(hi-rounded)+lo;
    uint ax=as_uint(rounded)&0x7fffffffu;
    uint e=ax>>23;
    float half_ulp=as_float((max(e,24u)-24u)<<23);
    if ((ax&0x7fffffu)==0u && ((rounded>0.f)!=(rem>0.f)))half_ulp*=.5f;
    if(e<32u || fabs(fabs(rem)-half_ulp)<=half_ulp*0x1p-13f)*mask|=ch;
    return rounded;
}
__kernel void exact_field(__global const float4* factors, __global float4* out,
                          uint first,float shift) {
    uint idx=(uint)get_global_id(0);
    float s=convert_float_rte(first+idx)+shift;
    uint mask=0;
    float a=channel(s+1.f,s+100.f,factors,1u,&mask);
    float b=channel(s+2.f,s+200.f,factors,2u,&mask);
    float c=channel(s+3.f,s+300.f,factors,4u,&mask);
    out[idx]=(float4)(a,b,c,(float)mask);
}
)RMCLC";
struct Driver {
    P module=nullptr,device=nullptr,context=nullptr,queue=nullptr,program=nullptr;
    P kernel=nullptr,lut=nullptr,out=nullptr;
    std::string label;
    static constexpr U capacity=1<<18;
    std::vector<float> staging;
#define CALL(n,r,...) using T##n=r(RMCL*)(__VA_ARGS__); T##n n=nullptr
    CALL(clGetPlatformIDs,int,U,P*,U*);
    CALL(clGetDeviceIDs,int,P,L,U,P*,U*);
    CALL(clGetDeviceInfo,int,P,U,S,void*,S*);
    CALL(clCreateContext,P,const intptr_t*,U,const P*,void(RMCL*)(const char*,const void*,S,P),P,int*);
    CALL(clCreateCommandQueue,P,P,P,L,int*);
    CALL(clCreateProgramWithSource,P,P,U,const char**,const S*,int*);
    CALL(clBuildProgram,int,P,U,const P*,const char*,void(RMCL*)(P,P),P);
    CALL(clCreateKernel,P,P,const char*,int*);
    CALL(clCreateBuffer,P,P,L,S,P,int*);
    CALL(clSetKernelArg,int,P,U,S,const void*);
    CALL(clEnqueueReadBuffer,int,P,P,U,S,S,P,U,const P*,P*);
    CALL(clEnqueueNDRangeKernel,int,P,P,U,const S*,const S*,const S*,U,const P*,P*);
    CALL(clReleaseProgram,int,P); CALL(clReleaseKernel,int,P);
    CALL(clReleaseCommandQueue,int,P); CALL(clReleaseContext,int,P); CALL(clReleaseMemObject,int,P);
#undef CALL
    bool load() {
#ifdef _WIN32
        module=(P) LoadLibraryExW(L"OpenCL.dll",nullptr,LOAD_LIBRARY_SEARCH_SYSTEM32);
#define SYM(a) reinterpret_cast<T##a>(GetProcAddress((HMODULE)module,#a))
#else
#if defined(__ANDROID__)
        const char* names[]={"libOpenCL.so","/vendor/lib64/libOpenCL.so","/vendor/lib64/libOpenCL_adreno.so"};
#elif defined(__APPLE__)
        const char* names[]={"/System/Library/Frameworks/OpenCL.framework/OpenCL"};
#else
        const char* names[]={"libOpenCL.so.1","libOpenCL.so"};
#endif
        for(auto n:names) if((module=dlopen(n,RTLD_NOW|RTLD_LOCAL))) break;
#define SYM(a) reinterpret_cast<T##a>(dlsym(module,#a))
#endif
        if (!module) return false;
#define LD(a) if (!(a=SYM(a))) return false
        LD(clGetPlatformIDs); LD(clGetDeviceIDs); LD(clGetDeviceInfo); LD(clCreateContext);
        LD(clCreateCommandQueue); LD(clCreateProgramWithSource); LD(clBuildProgram); LD(clCreateKernel);
        LD(clCreateBuffer); LD(clSetKernelArg); LD(clEnqueueReadBuffer); LD(clEnqueueNDRangeKernel);
        LD(clReleaseProgram); LD(clReleaseKernel); LD(clReleaseCommandQueue); LD(clReleaseContext); LD(clReleaseMemObject);
#undef LD
#undef SYM
        return true;
    }
    void clear() {
        if(out) clReleaseMemObject(out);
        if(lut) clReleaseMemObject(lut);
        if(kernel) clReleaseKernel(kernel);
        if(program) clReleaseProgram(program);
        if(queue) clReleaseCommandQueue(queue);
        if(context) clReleaseContext(context);
        out=lut=kernel=program=queue=context=nullptr;
        label.clear();
    }
    ~Driver() {
        clear();
#ifdef _WIN32
        if(module) FreeLibrary((HMODULE)module);
#else
        if(module) dlclose(module);
#endif
    }
    bool open(P d) {
        int e=-1;
        device=d;
        L fp=0;
        if(clGetDeviceInfo(d,0x101b,sizeof(fp),&fp,nullptr) || !(fp&4)) return false;
        context=clCreateContext(nullptr,1,&device,nullptr,nullptr,&e);
        if(e || !context) return false;
        queue=clCreateCommandQueue(context,d,0,&e);
        if(e || !queue) return false;
        program=clCreateProgramWithSource(context,1,&source,nullptr,&e);
        if(e || !program || clBuildProgram(program,1,&device,"-cl-std=CL1.2",nullptr,nullptr)) return false;
        kernel=clCreateKernel(program,"exact_field",&e);
        if(e || !kernel) return false;
        std::vector<float> fac(16384*4);
        for(int i=0;i<16384;i++){
            float u=i?float(i)/16384:0.01f;
            double a=rm840::radial_factor(u),b=rm840::cosine_factor(u)/3.0;
            fac[4*i]=float(a); fac[4*i+1]=float(a-double(fac[4*i]));
            fac[4*i+2]=float(b); fac[4*i+3]=float(b-double(fac[4*i+2]));
        }
        lut=clCreateBuffer(context,4|32,fac.size()*sizeof(float),fac.data(),&e);
        if(e || !lut) return false;
        out=clCreateBuffer(context,2,capacity*4*sizeof(float),nullptr,&e);
        if(e || !out || clSetKernelArg(kernel,0,sizeof(P),&lut) || clSetKernelArg(kernel,1,sizeof(P),&out)) return false;
        staging.resize(capacity*4);
        constexpr U n=4096;
        std::vector<float> reference(n*3), result(n*3);
        const std::pair<U,float> probes[]={{0,56.258331298828125f},{430400,17.100622f},
            {(1u<<23)-1000,.25f},{(1u<<24)-1800,.5f},{(1u<<25)-2000,37.375f}};
        for(auto v:probes) {
            if(!run(v.first,n,v.second,result.data()) || !rm840_span(v.first,n,v.second,reference.data(),nullptr)
                || std::memcmp(result.data(),reference.data(),reference.size()*sizeof(float))) return false;
        }
        char name[256]={};
        if(clGetDeviceInfo(d,0x102b,sizeof(name)-1,name,nullptr)) return false;
        label=name;
        return true;
    }
    bool run(U first,S n,float phase,float* dest) {
        if(!dest || n>capacity || clSetKernelArg(kernel,2,sizeof(first),&first)
           || clSetKernelArg(kernel,3,sizeof(phase),&phase)) return false;
        if(clEnqueueNDRangeKernel(queue,kernel,1,nullptr,&n,nullptr,0,nullptr,nullptr)
           || clEnqueueReadBuffer(queue,out,1,0,n*4*sizeof(float),staging.data(),0,nullptr,nullptr)) return false;
        for(S i=0;i<n;i++) {
            const float* v=staging.data()+4*i;
            if(!(v[3]>=0 && v[3]<=7)) return false;
            const U mask=U(v[3]); if(float(mask)!=v[3]) return false;
            std::memcpy(dest+3*i,v,3*sizeof(float));
            if(mask) {
                const float s=float(first+U(i))+phase;
                for(int c=0;c<3;c++) if(mask&(1u<<c)) {
                    float a=rm840::uniform(s+float(c+1)),b=rm840::uniform(s+float(100*(c+1)));
                    dest[3*i+c]=float(rm840::gaussian(a,b)/3.0);
                }
            }
        }
        return true;
    }
    void select() {
        if(!load()) return;
        U n=0; if(clGetPlatformIDs(0,nullptr,&n) || !n || n>128) return;
        std::vector<P> ps(n);
        if(clGetPlatformIDs(n,ps.data(),nullptr)) return;
        for(auto pf:ps) {
            U m=0;
            if(clGetDeviceIDs(pf,4,0,nullptr,&m) || !m || m>128) continue;
            std::vector<P> ds(m);
            if(clGetDeviceIDs(pf,4,m,ds.data(),nullptr)) continue;
            for(auto d:ds) {
                if(open(d)) return;
                clear();
            }
        }
    }
};
static Driver& driver() {
    // Register this object's destructor after the ICD initializes its own globals.
    struct Ready : Driver { Ready(){ try { select(); } catch(...) { clear(); } } };
    static Ready d;
    return d;
}
static std::mutex queueLock;
}
RMAPI const char* rm840_opencl_name() {
    auto& d=rm840cl::driver();
    return d.label.empty()?nullptr:d.label.c_str();
}
RMAPI int rm840_opencl_rgb(uint32_t first,size_t n,float phase,float* rgb) {
    if(!rgb || !n || !std::isfinite(phase) || std::abs(phase)>1024.0f
       || first >= (1u<<26) || n>(1u<<26)-first ||
       float(first+uint32_t(n-1))+phase>=0x1p26f-512.0f) return 0;
    auto& d=rm840cl::driver();
    if(d.label.empty()) return 0;
    std::lock_guard<std::mutex> lock(rm840cl::queueLock);
    while(n) {
        size_t step=std::min<size_t>(n,d.capacity);
        if(!d.run(first,step,phase,rgb)) return 0;
        n-=step;first+=uint32_t(step);rgb+=3*step;
    }
    return 1;
}
'''

_NEON_SOURCE = r'''// AArch64 / Advanced SIMD. Leaf functions use only caller-saved registers.
// No FP contraction. Counts refer to complete vectors of 4 or 2 samples.
#ifdef __APPLE__
#define RANDOM _rm840_random_neon
#define GAUSS  _rm840_gauss_neon
#else
#define RANDOM rm840_random_neon
#define GAUSS  rm840_gauss_neon
#endif
.text
.p2align 4
.globl RANDOM
#ifdef __ELF__
.hidden RANDOM
.type RANDOM, %function
#endif
// v2.2s holds exponents and v3.2s holds mantissas. UMULL widens 32x32.
// Compute t = ((m * hi) << e) + ((m * (lo >> (27-e))) >> 14) mod 2^64.
.macro REDUCE
    ushll v4.2d, v2.2s, #0
    sub   v5.2d, v4.2d, v20.2d
    ushl  v5.2d, v21.2d, v5.2d
    umull v6.2d, v3.2s, v22.2s
    umull v7.2d, v3.2s, v23.2s
    shl   v7.2d, v7.2d, #32
    add   v6.2d, v6.2d, v7.2d
    ushl  v6.2d, v6.2d, v4.2d
    xtn   v4.2s, v5.2d
    shrn  v7.2s, v5.2d, #32
    umull v4.2d, v3.2s, v4.2s
    umull v7.2d, v3.2s, v7.2s
    shl   v7.2d, v7.2d, #32
    add   v4.2d, v4.2d, v7.2d
    usra  v6.2d, v4.2d, #14

    // Save the sign and reflect the fraction in quadrants 1 and 3.
    shrn  v18.2s, v6.2d, #32
    and   v18.8b, v18.8b, v24.8b
    shl   v5.2d, v6.2d, #1
    sshr  v5.2d, v5.2d, #63
    eor   v5.16b, v5.16b, v6.16b
    shl   v5.2d, v5.2d, #2
    ushr  v5.2d, v5.2d, #2

    // 32 - clz(high word) is zero for f < 2^32. Keep 32 bits before
    // UCVTF rounds to binary32, then rescale with an exact power of two.
    shrn  v6.2s, v5.2d, #32
    clz   v6.2s, v6.2s
    movi  v7.2s, #32
    sub   v6.2s, v7.2s, v6.2s
    ushll v7.2d, v6.2s, #0
    neg   v7.2d, v7.2d
    ushl  v5.2d, v5.2d, v7.2d
    xtn   v5.2s, v5.2d
    ucvtf v5.2s, v5.2s
    movi  v7.2s, #65
    add   v6.2s, v6.2s, v7.2s
    shl   v6.2s, v6.2s, #23
    fmul  v5.2s, v5.2s, v6.2s
    eor   v5.8b, v5.8b, v18.8b
.endm

RANDOM:
    cbz x2, Lrnd_done
    adr x9, Lrtab
    ldp q20, q21, [x9]
    ldp q22, q23, [x9,#32]
    ldp q25, q26, [x9,#64]
    ldp q27, q28, [x9,#96]
    ldp q29, q30, [x9,#128]
    ldr q31, [x9,#160]
    movi v24.4s, #128, lsl #24
    fmov v19.4s, #10.0
    fmul v19.4s, v19.4s, v19.4s
    .p2align 4
Lrnd_loop:
    ldr   q0, [x0], #16
    fabs  v1.4s, v0.4s
    ushr  v2.4s, v1.4s, #23
    movi  v4.4s, #127
    uqsub v2.4s, v2.4s, v4.4s
    shl   v3.4s, v1.4s, #9
    ushr  v3.4s, v3.4s, #9
    orr   v3.4s, #128, lsl #16
    REDUCE
    mov   v16.8b, v5.8b
    ext   v2.16b, v2.16b, v2.16b, #8
    ext   v3.16b, v3.16b, v3.16b, #8
    REDUCE
    mov   v16.d[1], v5.d[0]
    fcmge v4.4s, v25.4s, v1.4s
    fmul  v5.4s, v1.4s, v26.s[0]
    bsl   v4.16b, v5.16b, v16.16b
    fmul  v4.4s, v4.4s, v25.4s
    fmul  v5.4s, v4.4s, v26.s[1]
    fmul  v5.4s, v5.4s, v5.4s
    fmul  v6.4s, v5.4s, v26.s[2]
    fadd  v6.4s, v6.4s, v27.4s
    fmul  v6.4s, v6.4s, v5.4s
    fadd  v6.4s, v6.4s, v28.4s
    fmul  v6.4s, v6.4s, v5.4s
    fadd  v6.4s, v6.4s, v29.4s
    fmul  v6.4s, v6.4s, v5.4s
    fmul  v6.4s, v6.4s, v4.4s
    fadd  v6.4s, v6.4s, v4.4s
    eor   v0.16b, v0.16b, v1.16b
    eor   v6.16b, v6.16b, v0.16b
    fmul  v6.4s, v6.4s, v26.s[3]
    frintm v5.4s, v6.4s
    fsub  v6.4s, v6.4s, v5.4s
    fmin  v6.4s, v6.4s, v30.4s
    fmul  v6.4s, v6.4s, v19.4s
    frintm v5.4s, v6.4s
    fsub  v6.4s, v6.4s, v5.4s
    fmin  v6.4s, v6.4s, v30.4s
    fmax  v6.4s, v6.4s, v31.4s
    str   q6, [x1], #16
    subs x2, x2, #1
    b.ne Lrnd_loop
Lrnd_done:
    ret
#ifdef __ELF__
.size RANDOM, .-RANDOM
#endif

.macro HORNER acc, var, c
    fmul \acc, \acc, \var
    fadd \acc, \acc, \c
.endm

.p2align 4
.globl GAUSS
#ifdef __ELF__
.hidden GAUSS
.type GAUSS, %function
#endif
GAUSS:
    cbz x3, Lgauss_done
    adr x9, Lgtab
    ldp q16, q17, [x9]
    ldp q18, q19, [x9,#32]
    ldp q20, q21, [x9,#64]
    ldp q22, q23, [x9,#96]
    ldp q24, q25, [x9,#128]
    ldp q26, q27, [x9,#160]
    ldp q28, q29, [x9,#192]
    ldp q30, q31, [x9,#224]
    .p2align 4
Lgauss_loop:
    ldr d0, [x0], #8
    ldr d1, [x1], #8
    ldr d2, [x9,#256]
    movi v3.2s, #127
    add v2.2s, v0.2s, v2.2s
    ushr v2.2s, v2.2s, #23
    sub v2.2s, v2.2s, v3.2s
    shl v3.2s, v2.2s, #23
    sub v0.2s, v0.2s, v3.2s
    fcvtl v0.2d, v0.2s
    fcvtl v1.2d, v1.2s
    sshll v2.2d, v2.2s, #0
    scvtf v2.2d, v2.2d
    fsub v3.2d, v0.2d, v16.2d
    fadd v4.2d, v0.2d, v16.2d
    fdiv v3.2d, v3.2d, v4.2d
    fsub v5.2d, v16.2d, v1.2d
    fmin v1.2d, v1.2d, v5.2d
    fsub v5.2d, v17.2d, v1.2d
    fcmgt v6.2d, v1.2d, v5.2d
    fmin v1.2d, v1.2d, v5.2d
    fmul v1.2d, v1.2d, v19.2d
    fmul v5.2d, v1.2d, v1.2d
    fmul v4.2d, v3.2d, v3.2d
    fmul v2.2d, v2.2d, v18.2d
    mov v7.16b, v21.16b
    mov v0.16b, v26.16b
    HORNER v7.2d, v4.2d, v22.2d
    HORNER v0.2d, v5.2d, v27.2d
    HORNER v7.2d, v4.2d, v23.2d
    HORNER v0.2d, v5.2d, v28.2d
    HORNER v7.2d, v4.2d, v24.2d
    HORNER v0.2d, v5.2d, v29.2d
    HORNER v7.2d, v4.2d, v25.2d
    HORNER v0.2d, v5.2d, v30.2d
    HORNER v7.2d, v4.2d, v16.2d
    HORNER v0.2d, v5.2d, v31.2d
    fadd v3.2d, v3.2d, v3.2d
    fmul v7.2d, v7.2d, v3.2d
    fadd v7.2d, v7.2d, v2.2d
    fmul v7.2d, v7.2d, v20.2d
    movi v4.2d, #0
    fmax v7.2d, v7.2d, v4.2d
    fsqrt v7.2d, v7.2d
    HORNER v0.2d, v5.2d, v17.2d
    fmul v0.2d, v0.2d, v5.2d
    fsub v0.2d, v16.2d, v0.2d
    shl v6.2d, v6.2d, #63
    eor v0.16b, v0.16b, v6.16b
    fmul v0.2d, v0.2d, v7.2d
    str q0, [x2], #16
    subs x3, x3, #1
    b.ne Lgauss_loop
Lgauss_done:
    ret
#ifdef __ELF__
.size GAUSS, .-GAUSS
#endif

// PC-relative literal pools, no absolute addresses or text relocations.
.p2align 4
Lrtab:
    .quad 27,27
    .quad 0x441529fc27,0x441529fc27
    .fill 4,4,0x7cc1b727
    .fill 4,4,0x51
    .fill 4,4,0x3fc90fdb
    .long 0x3f22f983,0x3f000000,0x3a2e9c5b,0x461c4000
    .fill 4,4,0xbc4fb223
    .fill 4,4,0x3e08873e
    .fill 4,4,0xbf2aaaa4
    .fill 4,4,0x3f7fffff
    .fill 4,4,0x3c23d70a
Lgtab:
#define CONST64(label,bits) .quad bits,bits
// Binary64 coefficients in the evaluation order of rawmax_inverse.py.
CONST64(Done,  0x3ff0000000000000)
CONST64(Dhalf, 0x3fe0000000000000)
CONST64(Dln2,  0x3fe62e42fefa39ef)
CONST64(Dtau,  0x401921fb54442d18)
CONST64(Dneg2, 0xc000000000000000)
CONST64(Dlog0, 0x3fb745d1745d1746)
CONST64(Dlog1, 0x3fbc71c71c71c71c)
CONST64(Dlog2, 0x3fc2492492492492)
CONST64(Dlog3, 0x3fc999999999999a)
CONST64(Dlog4, 0x3fd5555555555555)
CONST64(Dcos0, 0x3da93974a8c07c9d)
CONST64(Dcos1, 0xbe21eed8eff8d898)
CONST64(Dcos2, 0x3e927e4fb7789f5c)
CONST64(Dcos3, 0xbefa01a01a01a01a)
CONST64(Dcos4, 0x3f56c16c16c16c17)
CONST64(Dcos5, 0xbfa5555555555555)
    .long 0x004afb0d,0x004afb0d
#ifdef __ELF__
.section .note.GNU-stack,"",%progbits
#endif
'''

_AVX_SOURCE = r'''// x86-64, AVX2. The two leaf functions take *block counts*, not pixel counts.
// Strict RN-even. Do not replace separate products and sums with FMA.
.intel_syntax noprefix
#ifdef __APPLE__
#define RANDOM _rm840_random_avx2
#define GAUSS  _rm840_gauss_avx2
#else
#define RANDOM rm840_random_avx2
#define GAUSS  rm840_gauss_avx2
#endif
#ifdef _WIN32
#define ARG1 rcx
#define ARG2 rdx
#define ARG3 r8
#define ARG4 r9
#else
#define ARG1 rdi
#define ARG2 rsi
#define ARG3 rdx
#define ARG4 rcx
#endif

.macro ENTER_FN sym
    .p2align 5
    .globl \sym
#ifdef __ELF__
    .type \sym, @function
    .hidden \sym
#endif
#ifdef _WIN32
    .seh_proc \sym
#endif
\sym:
#ifdef _WIN32
    sub rsp, 168
    .seh_stackalloc 168
    .irp i,6,7,8,9,10,11,12,13,14,15
        vmovaps [rsp + (\i-6)*16], xmm\i
        .seh_savexmm xmm\i, (\i-6)*16
    .endr
    .seh_endprologue
#endif
.endm

.macro LEAVE_FN sym
    vzeroupper
#ifdef _WIN32
    .irp i,6,7,8,9,10,11,12,13,14,15
        vmovaps xmm\i, [rsp + (\i-6)*16]
    .endr
    add rsp, 168
#endif
    ret
#ifdef _WIN32
    .seh_endproc
#endif
#ifdef __ELF__
    .size \sym, .-\sym
#endif
.endm

// Four 24-bit mantissas and exponents in xmm6 and xmm7.
// VPMULUDQ only multiplies low dwords. Split each 40-bit factor at bit 32.
.macro REDUCE dst
    vpmovzxdq ymm6, xmm6
    vpmovzxdq ymm7, xmm7
    vmovdqa   ymm8, [rip+L27]
    vpsubq    ymm8, ymm8, ymm7
    vmovdqa   ymm9, [rip+Llow]
    vpsrlvq   ymm9, ymm9, ymm8
    vpmuludq  ymm10, ymm6, [rip+Lhigh0]
    vpmuludq  ymm11, ymm6, [rip+Lhigh1]
    vpsllq    ymm11, ymm11, 32
    vpaddq    ymm10, ymm10, ymm11
    vpsllvq   ymm10, ymm10, ymm7
    vpsrlq    ymm8, ymm9, 32
    vpmuludq  ymm9, ymm6, ymm9
    vpmuludq  ymm8, ymm6, ymm8
    vpsllq    ymm8, ymm8, 32
    vpaddq    ymm9, ymm9, ymm8
    vpsrlq    ymm9, ymm9, 14
    vpaddq    ymm10, ymm10, ymm9

    // Bit 62 reflects the fraction, bit 63 gives the sine sign.
    vpsllq    ymm8, ymm10, 1
    vpsrad    ymm8, ymm8, 31
    vpshufd   ymm8, ymm8, 0xf5
    vpxor     ymm8, ymm8, ymm10
    vpand     ymm8, ymm8, [rip+Lfrac62]
    vpand     ymm10, ymm10, [rip+Lsign64]

    // sh = bit_length(f >> 32). Casting the high word via 2^52 is
    // exact, including values just below powers of two. Zero maps to 0.
    vpsrlq    ymm9, ymm8, 32
    vpor      ymm9, ymm9, ymm14
    vsubpd    ymm9, ymm9, ymm14
    vpsrlq    ymm9, ymm9, 52
    vpsubd    ymm9, ymm9, [rip+L1022]
    vpmaxsd   ymm9, ymm9, ymm15
    vpsrlvq   ymm8, ymm8, ymm9
    vpor      ymm8, ymm8, ymm14
    vsubpd    ymm8, ymm8, ymm14
    vpaddq    ymm9, ymm9, [rip+L961]
    vpsllq    ymm9, ymm9, 52
    vmulpd    ymm8, ymm8, ymm9
    vxorpd    ymm8, ymm8, ymm10
    vcvtpd2ps \dst, ymm8
.endm

ENTER_FN RANDOM
    test ARG3, ARG3
    jz Lrandom_done
    vmovdqa ymm14, [rip+Lmagic]
    vpxor ymm15, ymm15, ymm15
    .p2align 5
Lrandom_loop:
    vmovups ymm0, [ARG1]
    vandps  ymm1, ymm0, [rip+Labs32]
    vpsrld  ymm2, ymm1, 23
    vpsubd  ymm2, ymm2, [rip+L127]
    vpmaxsd ymm2, ymm2, ymm15
    vpand   ymm3, ymm1, [rip+Lmantissa]
    vpor    ymm3, ymm3, [rip+Limplicit]
    vmovaps xmm6, xmm3
    vmovaps xmm7, xmm2
    REDUCE xmm4
    vextracti128 xmm6, ymm3, 1
    vextracti128 xmm7, ymm2, 1
    REDUCE xmm5
    vinsertf128 ymm4, ymm4, xmm5, 1
    vmulps  ymm5, ymm1, [rip+Ltwo_over_pi]
    vcmpps  ymm6, ymm1, [rip+Lhalf_pi], 2
    vblendvps ymm4, ymm4, ymm5, ymm6
    vmulps  ymm4, ymm4, [rip+Lhalf_pi]
    vmulps  ymm5, ymm4, [rip+Lhalf]
    vmulps  ymm5, ymm5, ymm5
    vmulps  ymm6, ymm5, [rip+LC4]
    vaddps  ymm6, ymm6, [rip+LC3]
    vmulps  ymm6, ymm6, ymm5
    vaddps  ymm6, ymm6, [rip+LC2]
    vmulps  ymm6, ymm6, ymm5
    vaddps  ymm6, ymm6, [rip+LC1]
    vmulps  ymm6, ymm6, ymm5
    vmulps  ymm6, ymm6, ymm4
    vaddps  ymm6, ymm6, ymm4
    vxorps  ymm0, ymm0, ymm1
    vxorps  ymm6, ymm6, ymm0
    vmulps  ymm6, ymm6, [rip+L10000]
    vroundps ymm5, ymm6, 1
    vsubps  ymm6, ymm6, ymm5
    vminps  ymm6, ymm6, [rip+Lupper]
    vmulps  ymm6, ymm6, [rip+L100]
    vroundps ymm5, ymm6, 1
    vsubps  ymm6, ymm6, ymm5
    vminps  ymm6, ymm6, [rip+Lupper]
    vmaxps  ymm6, ymm6, [rip+Llower]
    vmovups [ARG2], ymm6
    add ARG1, 32
    add ARG2, 32
    dec ARG3
    jnz Lrandom_loop
Lrandom_done:
LEAVE_FN RANDOM

// Four deterministic Box-Muller samples in binary64, before division by 3.
// Evaluate the log and cosine polynomials independently, without libm.
.macro HORNER acc, var, coefficient
    vmulpd \acc, \acc, \var
    vaddpd \acc, \acc, [rip+\coefficient]
.endm
ENTER_FN GAUSS
    test ARG4, ARG4
    jz Lgauss_done
    vmovapd ymm12, [rip+Done]
    vmovapd ymm13, [rip+Dhalf]
    vxorpd  ymm15, ymm15, ymm15
    .p2align 5
Lgauss_loop:
    vmovups xmm0, [ARG1]
    vcvtps2pd ymm1, [ARG2]
    vpaddd  xmm2, xmm0, [rip+Ladj]
    vpsrld  xmm2, xmm2, 23
    vpsubd  xmm2, xmm2, [rip+L127]
    vpslld  xmm3, xmm2, 23
    vpsubd  xmm0, xmm0, xmm3
    vcvtdq2pd ymm2, xmm2
    vcvtps2pd ymm0, xmm0
    vsubpd  ymm3, ymm0, ymm12
    vaddpd  ymm4, ymm0, ymm12
    vdivpd  ymm3, ymm3, ymm4
    vsubpd  ymm5, ymm12, ymm1
    vminpd  ymm1, ymm1, ymm5
    vsubpd  ymm5, ymm13, ymm1
    vcmppd  ymm6, ymm5, ymm1, 1
    vminpd  ymm1, ymm1, ymm5
    vmulpd  ymm1, ymm1, [rip+Dtau]
    vmulpd  ymm5, ymm1, ymm1
    vmulpd  ymm4, ymm3, ymm3
    vmulpd  ymm2, ymm2, [rip+Dln2]
    vmovapd ymm7, [rip+Dlog0]
    vmovapd ymm8, [rip+Dcos0]
    HORNER ymm7, ymm4, Dlog1
    HORNER ymm8, ymm5, Dcos1
    HORNER ymm7, ymm4, Dlog2
    HORNER ymm8, ymm5, Dcos2
    HORNER ymm7, ymm4, Dlog3
    HORNER ymm8, ymm5, Dcos3
    HORNER ymm7, ymm4, Dlog4
    HORNER ymm8, ymm5, Dcos4
    HORNER ymm7, ymm4, Done
    HORNER ymm8, ymm5, Dcos5
    vaddpd  ymm3, ymm3, ymm3
    vmulpd  ymm7, ymm7, ymm3
    vaddpd  ymm7, ymm7, ymm2
    vmulpd  ymm7, ymm7, [rip+Dneg2]
    vmaxpd  ymm7, ymm7, ymm15
    vsqrtpd ymm7, ymm7
    HORNER ymm8, ymm5, Dhalf
    vmulpd  ymm8, ymm8, ymm5
    vsubpd  ymm8, ymm12, ymm8
    vandpd  ymm6, ymm6, [rip+Lsign64]
    vxorpd  ymm8, ymm8, ymm6
    vmulpd  ymm8, ymm8, ymm7
    vmovupd [ARG3], ymm8
    add ARG1, 16
    add ARG2, 16
    add ARG3, 32
    dec ARG4
    jnz Lgauss_loop
Lgauss_done:
LEAVE_FN GAUSS

#ifdef __APPLE__
.const
#elif defined(_WIN32)
.section .rdata,"dr"
#else
.section .rodata
#endif
.p2align 5
.macro WORD8 name, bits
\name:
    .rept 8
    .long \bits
    .endr
.endm
.macro QUAD4 name, bits
\name:
    .rept 4
    .quad \bits
    .endr
.endm
QUAD4 L27,       27
QUAD4 L1022,     1022
QUAD4 L961,      961
QUAD4 Lmagic,    0x4330000000000000
QUAD4 Llow,      0x441529fc27
QUAD4 Lhigh0,    0x7cc1b727
QUAD4 Lhigh1,    0x51
QUAD4 Lfrac62,   0x3fffffffffffffff
QUAD4 Lsign64,   0x8000000000000000
WORD8 Labs32,    0x7fffffff
WORD8 L127,      127
WORD8 Lmantissa, 0x007fffff
WORD8 Limplicit, 0x00800000
WORD8 Ladj,      0x004afb0d
WORD8 Ltwo_over_pi, 0x3f22f983
WORD8 Lhalf_pi,  0x3fc90fdb
WORD8 Lhalf,     0x3f000000
WORD8 LC4,       0x3a2e9c5b
WORD8 LC3,       0xbc4fb223
WORD8 LC2,       0x3e08873e
WORD8 LC1,       0xbf2aaaa4
WORD8 L10000,    0x461c4000
WORD8 L100,      0x42c80000
WORD8 Lupper,    0x3f7fffff
WORD8 Llower,    0x3c23d70a
#define CONST64(label,bits) QUAD4 label, bits
// Binary64 coefficients in the evaluation order of rawmax_inverse.py.
CONST64(Done,  0x3ff0000000000000)
CONST64(Dhalf, 0x3fe0000000000000)
CONST64(Dln2,  0x3fe62e42fefa39ef)
CONST64(Dtau,  0x401921fb54442d18)
CONST64(Dneg2, 0xc000000000000000)
CONST64(Dlog0, 0x3fb745d1745d1746)
CONST64(Dlog1, 0x3fbc71c71c71c71c)
CONST64(Dlog2, 0x3fc2492492492492)
CONST64(Dlog3, 0x3fc999999999999a)
CONST64(Dlog4, 0x3fd5555555555555)
CONST64(Dcos0, 0x3da93974a8c07c9d)
CONST64(Dcos1, 0xbe21eed8eff8d898)
CONST64(Dcos2, 0x3e927e4fb7789f5c)
CONST64(Dcos3, 0xbefa01a01a01a01a)
CONST64(Dcos4, 0x3f56c16c16c16c17)
CONST64(Dcos5, 0xbfa5555555555555)
#ifdef __ELF__
.section .note.GNU-stack,"",@progbits
#endif
'''


if __name__ == "__main__":
    main()
