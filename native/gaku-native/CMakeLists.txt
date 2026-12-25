cmake_minimum_required(VERSION 3.22.1)
project(gaku_native LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

option(GAKU_BUILD_TESTS "Build host unit tests and microbenchmarks" ON)

# Vendored official BSD-3-Clause single-file Zstd 1.5.6 library (compressor + decompressor + zdict).
# 100% hermetic offline across Android NDK (arm64-v8a, armeabi-v7a, x86_64) and host Linux.
add_library(gaku_zstd STATIC
    third_party/zstd/zstd.c
)
target_include_directories(gaku_zstd PUBLIC
    ${CMAKE_CURRENT_SOURCE_DIR}/third_party/zstd
)
target_compile_options(gaku_zstd PRIVATE
    -O3
    -fPIC
    -fvisibility=hidden
    -ffunction-sections
    -fdata-sections
    -Wno-unused-function
    -Wno-sign-compare
    -Wno-unused-parameter
)
if(ANDROID)
    target_compile_definitions(gaku_zstd PRIVATE ZSTD_DISABLE_ASM=1)
endif()

set(GAKU_CORE_SOURCES
    src/frame_diff.cpp
    src/ocr_preproc.cpp
    src/ocr_postproc.cpp
    src/jp_lex.cpp
    src/yomitan_ast.cpp
    src/gdict_index.cpp
    src/gdict_builder.cpp
    src/kirin_probe.cpp
)

set(GAKU_CXX_FLAGS
    -O3
    -fno-exceptions
    -fno-rtti
    -fPIC
    -fvisibility=hidden
    -ffunction-sections
    -fdata-sections
    -Wall
    -Wextra
    -Wno-unused-parameter
)

add_library(gaku_native_core STATIC ${GAKU_CORE_SOURCES})
target_include_directories(gaku_native_core PUBLIC
    ${CMAKE_CURRENT_SOURCE_DIR}/include
)
target_link_libraries(gaku_native_core PUBLIC gaku_zstd)
target_compile_options(gaku_native_core PRIVATE ${GAKU_CXX_FLAGS})

if(ANDROID)
    add_library(gaku_native SHARED src/jni_bridge.cpp)
    target_link_libraries(gaku_native PRIVATE gaku_native_core dl log)
    target_compile_options(gaku_native PRIVATE ${GAKU_CXX_FLAGS})
    # Android 15+ 16 KB ELF page alignment compliance
    target_link_options(gaku_native PRIVATE
        -Wl,--gc-sections
        -Wl,-z,max-page-size=16384
        -Wl,-z,common-page-size=16384
    )
else()
    target_link_libraries(gaku_native_core PUBLIC dl pthread)

    find_package(JNI QUIET)
    if(JNI_FOUND)
        add_library(gaku_native SHARED src/jni_bridge.cpp)
        target_include_directories(gaku_native PRIVATE ${JNI_INCLUDE_DIRS})
        target_link_libraries(gaku_native PRIVATE gaku_native_core dl pthread)
        target_compile_options(gaku_native PRIVATE ${GAKU_CXX_FLAGS})
    endif()

    if(GAKU_BUILD_TESTS)
        add_executable(test_gaku_native tests/test_gaku_native.cpp)
        target_link_libraries(test_gaku_native PRIVATE gaku_native_core dl pthread)
        target_compile_options(test_gaku_native PRIVATE -O3 -fno-exceptions -fno-rtti -Wall -Wextra)

        add_executable(bench_kernels bench/bench_kernels.cpp)
        target_link_libraries(bench_kernels PRIVATE gaku_native_core dl pthread)
        target_compile_options(bench_kernels PRIVATE -O3 -fno-exceptions -fno-rtti -Wall -Wextra)
    endif()
endif()
