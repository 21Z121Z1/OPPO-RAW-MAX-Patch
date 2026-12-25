# Prebuilt JPEG XL static archives (arm64-v8a)

These archives are the link-time libjxl dependency for `rawjxl_jt` (JPEG Lossless
Transcoding).  They are **not** shipped as separate shared libraries in the APK:
`-Wl,--gc-sections`, hidden visibility and the linker version script fold only the
reachable code into `librawjxl_jni.so`.

- Source: libjxl 0.11.2 (headers in `include/jxl/`, BSD-3-Clause; see `LICENSE.libjxl`).
  Built from the libjxl copy bundled with Adobe DNG SDK 1.7.1 or from upstream
  libjxl 0.11.2 with its brotli / highway / skcms submodules present.
- Toolchain: Android NDK 28.2.13676358 (`arm64-v8a`, `android-29`, `c++_static`),
  CMake 3.22.1, `-Os -g0 -ffunction-sections -fdata-sections`.
- Rebuild: `scripts/build_jxl_jt_prebuilt.sh <libjxl-root> <output-dir>`
  (the script adds `-ffile-prefix-map` and strips debug info so no local build
  paths are recorded).
- The committed archives were stripped with `llvm-strip --strip-debug`;
  verify them with `shasum -a 256 -c SHA256SUMS` from this directory.
