cmake_minimum_required(VERSION 3.22.1)
project(rawjxl_jni_combined LANGUAGES CXX)

# Single self-contained librawjxl_jni.so:
# - Core JXL DNG writer / reader / OPPO --restore (vendored from rawjxl-android-core, Apache-2.0)
# - Vendored self-developed v7-fast JXL math-lossless encoder (effort 1..4 all -d 0 lossless, max_leaves up to 450, WP)
# - Vendored v3 OPPO forward reversible denoise (fast phase-shift search) + DNG 1.7.1 writer (22 core JNI methods)
# - Extension JNI: 8-bit RGB / luma-Gray lossless JXL encoding from Android Bitmap pixels
# - JPEG Lossless Transcoding (JPEG Recompression) module (rawjxl_jt + JNI, coefficient-level VarDCT + jbrd)
set(CORE_DIR ${CMAKE_CURRENT_SOURCE_DIR}/core)
set(JXL_JT_PREBUILT_DIR ${CORE_DIR}/prebuilt/android/${ANDROID_ABI}/jxljt)
file(GLOB JXL_JT_STATIC_LIBS "${JXL_JT_PREBUILT_DIR}/lib/*.a")
if(NOT JXL_JT_STATIC_LIBS)
    message(FATAL_ERROR "Missing JPEG Lossless Transcoding prebuilt static libs in ${JXL_JT_PREBUILT_DIR}/lib")
endif()

set(RAWJXL_SOURCES
    ${CORE_DIR}/jni/rawjxl_jni.cpp
    ${CORE_DIR}/src/rawjxl_hash.cpp
    ${CORE_DIR}/src/rawjxl_ljpeg.cpp
    ${CORE_DIR}/src/rawjxl_oppo.cpp
    ${CORE_DIR}/src/rawjxl_dng.cpp
    ${CORE_DIR}/src/rawjxl_jxl_fp16.cpp
    ${CORE_DIR}/src/vendor/jxl_max_enc.cpp
    ${CORE_DIR}/src/rawjxl_jt.cpp
    ${CMAKE_CURRENT_SOURCE_DIR}/rawjxl_ext_jni.cpp
    ${CMAKE_CURRENT_SOURCE_DIR}/rawjxl_jt_jni.cpp
)

add_library(rawjxl_jni SHARED ${RAWJXL_SOURCES})

target_include_directories(rawjxl_jni PRIVATE
    ${CORE_DIR}/include
    ${CORE_DIR}/src
    ${CORE_DIR}/src/vendor
    ${JXL_JT_PREBUILT_DIR}/include
    ${CMAKE_CURRENT_SOURCE_DIR}
)

target_compile_features(rawjxl_jni PRIVATE cxx_std_17)
target_compile_definitions(rawjxl_jni PRIVATE JXL_MAX_ENC_LIB=1 JXL_STATIC_DEFINE=1)

target_compile_options(rawjxl_jni PRIVATE
    -O3
    -ffp-contract=off
    -fno-fast-math
    -fvisibility=hidden
    -fvisibility-inlines-hidden
    -ffunction-sections
    -fdata-sections
    -Wall
    -Wno-unused-variable
    -Wno-unused-function
    -Wno-unused-parameter
)

set_source_files_properties(${CORE_DIR}/src/vendor/jxl_max_enc.cpp PROPERTIES
    COMPILE_OPTIONS "-Wno-unused-variable;-Wno-unused-function;-Wno-unused-parameter"
)

find_library(lib_z z)
find_library(lib_log log)
find_library(lib_jnigraphics jnigraphics)

target_link_libraries(rawjxl_jni PRIVATE
    ${lib_z}
    ${lib_log}
    ${lib_jnigraphics}
    "-Wl,--start-group"
    ${JXL_JT_STATIC_LIBS}
    "-Wl,--end-group"
)

target_link_options(rawjxl_jni PRIVATE
    "-Wl,--version-script=${CORE_DIR}/cmake/rawjxl_jni.map"
    "-Wl,--gc-sections"
    "-Wl,-z,max-page-size=16384"
    "-Wl,-z,common-page-size=16384"
    "-static-libstdc++"
)

set_target_properties(rawjxl_jni PROPERTIES
    CXX_VISIBILITY_PRESET hidden
    VISIBILITY_INLINES_HIDDEN YES
)
