#!/usr/bin/env bash
# SPDX-License-Identifier: BSD-3-Clause
# Reproducible Android arm64-v8a static prebuilt build for JPEG Lossless Transcoding (rawjxl_jt).
#
# What this builds:
#   7 static archives (.a) + public headers (include/jxl) + LICENSE.libjxl
#   Output layout expected by rawjxl CMake:
#     prebuilt/android/arm64-v8a/jxljt/
#       ├── lib/
#       │   ├── libjxl-internal.a
#       │   ├── libjxl_cms.a
#       │   ├── libjxl_threads.a
#       │   ├── libbrotlienc.a
#       │   ├── libbrotlidec.a
#       │   ├── libbrotlicommon.a
#       │   └── libhwy.a
#       ├── include/jxl/*.h   (public + generated export/version headers)
#       └── LICENSE.libjxl
#
# The .a files are ONLY used at link time. They never ship inside the APK:
# -Wl,--start-group ... -Wl,--end-group + --gc-sections + hidden visibility + version script
# links only reachable function/data sections of the JPEG transcoding codec and decoder.
#
# Source of libjxl (two verified options):
#   A) Adobe DNG SDK 1.7.1 bundled libjxl (includes third_party/brotli, highway, skcms — 100% offline):
#      /path/to/dng_sdk_1_7_1/libjxl/libjxl
#      Note: pass the inner directory containing libjxl's root CMakeLists.txt.
#   B) Upstream libjxl (https://github.com/libjxl/libjxl) with brotli/highway/skcms present in third_party.
#
# Usage:
#   ANDROID_NDK_HOME=/path/to/ndk/28.2.13676358 \
#   bash scripts/build_jxl_jt_prebuilt.sh \
#       /path/to/libjxl \
#       prebuilt/android/arm64-v8a/jxljt \
#       "$HOME/.cache/rawjxl_jt_build_tmp"

set -euo pipefail

if [ "$#" -lt 2 ]; then
    echo "Usage: $0 <libjxl_root_dir> <output_jxljt_dir> [build_dir]" >&2
    exit 1
fi

JXL_SRC="$1"
OUT_DIR="$2"
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK:-}}"
if [ -z "$NDK" ] && [ -n "${ANDROID_HOME:-}" ]; then
    NDK="$(ls -d "$ANDROID_HOME"/ndk/* 2>/dev/null | sort -V | tail -n 1)"
fi
if [ -z "$NDK" ] || [ ! -f "$NDK/build/cmake/android.toolchain.cmake" ]; then
    echo "ERROR: set ANDROID_NDK_HOME to a valid Android NDK (tested: 28.2.13676358)" >&2
    exit 1
fi
if [ ! -f "$JXL_SRC/CMakeLists.txt" ] || [ ! -f "$JXL_SRC/lib/include/jxl/encode.h" ]; then
    echo "ERROR: $JXL_SRC is not a libjxl source root (missing lib/include/jxl/encode.h)" >&2
    exit 1
fi

BUILD_DIR="${3:-}"
CLEAN_BUILD_DIR=0
if [ -z "$BUILD_DIR" ]; then
    BUILD_DIR="$(mktemp -d /tmp/rawjxl_jxl_jt_build.XXXXXX)"
    CLEAN_BUILD_DIR=1
fi

cleanup() {
    if [ "$CLEAN_BUILD_DIR" -eq 1 ] && [ -d "$BUILD_DIR" ]; then
        rm -rf "$BUILD_DIR"
    fi
}
trap cleanup EXIT
trap 'exit 130' INT TERM

mkdir -p "$BUILD_DIR" "$OUT_DIR/lib" "$OUT_DIR/include"

cmake -S "$JXL_SRC" -B "$BUILD_DIR" \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a \
    -DANDROID_PLATFORM=android-29 \
    -DANDROID_STL=c++_static \
    -DCMAKE_BUILD_TYPE=MinSizeRel \
    -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
    -DCMAKE_CXX_FLAGS="-Os -g0 -ffunction-sections -fdata-sections -ffile-prefix-map=$JXL_SRC=libjxl -ffile-prefix-map=$BUILD_DIR=build" \
    -DCMAKE_C_FLAGS="-Os -g0 -ffunction-sections -fdata-sections -ffile-prefix-map=$JXL_SRC=libjxl -ffile-prefix-map=$BUILD_DIR=build" \
    -DCMAKE_EXE_LINKER_FLAGS="-Wl,--gc-sections -Wl,-z,max-page-size=16384" \
    -DCMAKE_SHARED_LINKER_FLAGS="-Wl,--gc-sections -Wl,-z,max-page-size=16384" \
    -DBUILD_SHARED_LIBS=OFF \
    -DBUILD_TESTING=OFF \
    -DJPEGXL_ENABLE_TOOLS=OFF \
    -DJPEGXL_ENABLE_DEVTOOLS=OFF \
    -DJPEGXL_ENABLE_JPEGLI=OFF \
    -DJPEGXL_ENABLE_JPEGLI_LIBJPEG=OFF \
    -DJPEGXL_ENABLE_DOXYGEN=OFF \
    -DJPEGXL_ENABLE_MANPAGES=OFF \
    -DJPEGXL_ENABLE_BENCHMARK=OFF \
    -DJPEGXL_ENABLE_EXAMPLES=OFF \
    -DJPEGXL_ENABLE_FUZZERS=OFF \
    -DJPEGXL_ENABLE_JNI=OFF \
    -DJPEGXL_ENABLE_SJPEG=OFF \
    -DJPEGXL_ENABLE_OPENEXR=OFF \
    -DJPEGXL_ENABLE_VIEWERS=OFF \
    -DJPEGXL_ENABLE_TCMALLOC=OFF \
    -DJPEGXL_ENABLE_SKCMS=ON \
    -DJPEGXL_ENABLE_TRANSCODE_JPEG=ON \
    -DJPEGXL_ENABLE_BOXES=ON

# Building jxl-internal pulls in jxl_cms, jxl_threads, brotli and highway dependencies automatically.
cmake --build "$BUILD_DIR" --target jxl-internal jxl_threads jxl_cms --parallel "$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 6)"

# Collect static archives from build lib directory (avoiding any *_static duplicate names if present).
# Archives are stripped of debug info so no build-host paths (e.g. /Users/<name>/...) leak into git.
STRIP_BIN="$(find "$NDK" -path '*/bin/llvm-strip' -type f 2>/dev/null | head -n 1 || true)"
for name in libjxl-internal.a libjxl_cms.a libjxl_threads.a libbrotlienc.a libbrotlidec.a libbrotlicommon.a libhwy.a; do
    found="$(find "$BUILD_DIR" -name "$name" -type f | head -n 1)"
    if [ -z "$found" ] || [ ! -f "$found" ]; then
        echo "ERROR: expected archive not found after build: $name" >&2
        exit 1
    fi
    cp -f "$found" "$OUT_DIR/lib/$name"
    if [ -n "$STRIP_BIN" ]; then
        "$STRIP_BIN" --strip-debug "$OUT_DIR/lib/$name"
    fi
done

# Copy public headers from source and generated headers from build dir into include/jxl/.
rm -rf "$OUT_DIR/include/jxl.tmp"
mkdir -p "$OUT_DIR/include/jxl"
cp -f "$JXL_SRC"/lib/include/jxl/*.h "$OUT_DIR/include/jxl/"

for gen_dir in "$BUILD_DIR/lib/include/jxl" "$BUILD_DIR/include/jxl"; do
    if [ -d "$gen_dir" ]; then
        cp -f "$gen_dir"/*.h "$OUT_DIR/include/jxl/" 2>/dev/null || true
    fi
done
# Some libjxl versions generate version.h and *_export.h directly under build lib/ or lib/include.
find "$BUILD_DIR" -name 'version.h' -path '*jxl*' -exec cp -f {} "$OUT_DIR/include/jxl/version.h" \;
find "$BUILD_DIR" \( -name 'jxl_export.h' -o -name 'jxl_cms_export.h' -o -name 'jxl_threads_export.h' \) -exec cp -f {} "$OUT_DIR/include/jxl/" \;

cp -f "$JXL_SRC/LICENSE" "$OUT_DIR/LICENSE.libjxl" || cp -f "$JXL_SRC/LICENSE.libjxl" "$OUT_DIR/LICENSE.libjxl"

echo "=== Built prebuilt JPEG JT static libraries ==="
ls -lh "$OUT_DIR/lib"
ls "$OUT_DIR/include/jxl/version.h"
echo "Done. Output: $OUT_DIR"
