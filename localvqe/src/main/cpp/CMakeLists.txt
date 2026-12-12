# Neural echo canceller: LocalVQE's C++ engine (Apache-2.0, on ggml, MIT) plus a small JNI bridge.
# LocalVQE and its pinned ggml submodule are fetched during configure, so the first native build
# needs git and network access, as for the :sendspin module.
cmake_minimum_required(VERSION 3.22.1)
project(vaca_localvqe LANGUAGES C CXX)

include(FetchContent)

# LocalVQE main, 2026-11 ("README: add LocalAI attribution and badge"). Its ggml submodule is
# pinned by this commit. LocalVQE's own configure applies its ggml patch (the fused GRU op the
# GTCRN model needs) to the fetched ggml.
FetchContent_Declare(
    localvqe
    GIT_REPOSITORY https://github.com/localai-org/LocalVQE.git
    GIT_TAG        7f61cd05095d42e56a135b303f5bb4d761da22b9
    GIT_SUBMODULES ggml/vendor/ggml
)
FetchContent_GetProperties(localvqe)
if(NOT localvqe_POPULATED)
    FetchContent_Populate(localvqe)
endif()

set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(LOCALVQE_BUILD_SHARED OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)

# 32-bit ARM: ggml's NEON float code wants fused multiply-add, which 32-bit ARM has from VFPv4 on
# (every ARMv8 CPU running 32-bit code, and Cortex-A7/A15 and later). LocalVqe.kt checks the CPU
# for it before loading this library. Applies to the targets created below, so only to LocalVQE,
# ggml and the bridge.
if(ANDROID_ABI STREQUAL "armeabi-v7a")
    add_compile_options(-mfpu=neon-vfpv4)
endif()
# Speed over the default -O0/-O2 of a debug build: the debug APK runs this on the device too.
add_compile_options(-O3)

add_subdirectory("${localvqe_SOURCE_DIR}/ggml" "${CMAKE_BINARY_DIR}/localvqe" EXCLUDE_FROM_ALL)

add_library(vaca_localvqe SHARED
    localvqe_jni.cpp
    "${localvqe_SOURCE_DIR}/ggml/localvqe_api.cpp")
target_include_directories(vaca_localvqe PRIVATE "${localvqe_SOURCE_DIR}/ggml")
target_compile_features(vaca_localvqe PRIVATE cxx_std_17)
target_compile_definitions(vaca_localvqe PRIVATE LOCALVQE_BUILD)
# Only the JNI entry points need to be visible.
target_compile_options(vaca_localvqe PRIVATE -fvisibility=hidden)
find_library(log-lib log)
target_link_libraries(vaca_localvqe PRIVATE dvqe_graph ${log-lib})
target_link_options(vaca_localvqe PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)
