cmake_minimum_required(VERSION 3.22.1)

project(native_audio LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# CMake 4.x compatibility guard for vendored libsoxr (declares cmake_minimum_required 3.1).
set(CMAKE_POLICY_VERSION_MINIMUM 3.5 CACHE STRING "" FORCE)

# Static libsoxr options (verified against third_party/soxr/CMakeLists.txt).
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(BUILD_LSR_TESTS OFF CACHE BOOL "" FORCE)
set(WITH_OPENMP OFF CACHE BOOL "" FORCE)
set(WITH_LSR_BINDINGS OFF CACHE BOOL "" FORCE)
set(WITH_VR32 OFF CACHE BOOL "" FORCE)
set(WITH_CR32 ON CACHE BOOL "" FORCE)
set(WITH_CR64 ON CACHE BOOL "" FORCE)
set(WITH_CR32S ON CACHE BOOL "" FORCE)
set(WITH_CR64S ON CACHE BOOL "" FORCE)
set(WITH_PFFFT ON CACHE BOOL "" FORCE)
set(WITH_AVFFT OFF CACHE BOOL "" FORCE)

# vendored soxr/CMakeLists.txt:87 appends ${CMAKE_SOURCE_DIR}/cmake/Modules instead of
# ${CMAKE_CURRENT_SOURCE_DIR}/cmake/Modules, so expose its module path for add_subdirectory().
list(APPEND CMAKE_MODULE_PATH ${CMAKE_CURRENT_SOURCE_DIR}/third_party/soxr/cmake/Modules)

add_subdirectory(
    ${CMAKE_CURRENT_SOURCE_DIR}/third_party/soxr
    ${CMAKE_CURRENT_BINARY_DIR}/soxr
    EXCLUDE_FROM_ALL
)

# Phase 4a: link ported pure C++17 DSP kernels (no LP EQ, no crossfade overlap, no mono fold).
add_library(
    native-audio
    SHARED
    native_audio_engine.cpp
    jni_bridge.cpp
    dsp/parametric_eq_dsp.cpp
    dsp/iso226_loudness_dsp.cpp
    dsp/stereo_width_dsp.cpp
    dsp/dattorro_reverb_dsp.cpp
)

target_include_directories(
    native-audio
    PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${CMAKE_CURRENT_SOURCE_DIR}/dsp
    ${CMAKE_CURRENT_SOURCE_DIR}/third_party/soxr/src
)

target_compile_options(
    native-audio
    PRIVATE
    -Wall
    -Wextra
    -fno-fast-math
)

# Ensure 16 KB ELF page alignment for Android 15 (API 35) emulator compatibility.
target_link_options(
    native-audio
    PRIVATE
    "-Wl,-z,max-page-size=16384"
)

target_link_libraries(
    native-audio
    PRIVATE
    soxr
    log
    m
)
