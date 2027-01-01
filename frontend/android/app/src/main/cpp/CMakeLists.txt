# SPDX-License-Identifier: GPL-3.0-only
# Adapted from kyoro1123/Baybook, app/src/main/cpp (08f3acbe16ff38150d1826379477c64141d25bfe).
# WildString changes: Android CPU-only, isolated builds and per-paragraph JNI.

cmake_minimum_required(VERSION 3.26)
project(wildstring_reader LANGUAGES C CXX)

if(NOT ANDROID_ABI STREQUAL "arm64-v8a")
    return()
endif()

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_C_VISIBILITY_PRESET hidden)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_VISIBILITY_INLINES_HIDDEN ON)
set_property(GLOBAL PROPERTY JOB_POOLS compile=4)
set(CMAKE_JOB_POOL_COMPILE compile)

get_filename_component(THIRD_PARTY "${CMAKE_CURRENT_SOURCE_DIR}/../../../../../../third_party" ABSOLUTE)
set(ZONOS3 "${THIRD_PARTY}/zonos3")
set(RUNTIME "${ZONOS3}/servers/ggml")
set(ZONOS3_SRC "${RUNTIME}/src")
set(LLAMA "${THIRD_PARTY}/llama.cpp")
set(TEXTNORM_DIR "${ZONOS3}/third_party/zyphra-textnorm")
foreach(source "${RUNTIME}/ggml/CMakeLists.txt" "${LLAMA}/CMakeLists.txt" "${TEXTNORM_DIR}/Cargo.toml")
    if(NOT EXISTS "${source}")
        message(FATAL_ERROR "Missing ${source}. Run git submodule update --init --recursive.")
    endif()
endforeach()

# ZAC uses ggml_conv_1d_implicit from the runtime's Metal patch even on a CPU build.
# Patch a private copy so Gradle variants never edit a shared submodule checkout.
find_package(Git REQUIRED)
set(GGML_SRC "${CMAKE_CURRENT_BINARY_DIR}/zonos3-ggml")
set(GGML_STAGE "${CMAKE_CURRENT_BINARY_DIR}/ggml-patch")
set(PATCHES "${RUNTIME}/patches/metal-conv1d-implicit.patch"
            "${CMAKE_CURRENT_SOURCE_DIR}/patches/cpu-f32-block-matmul.patch")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS ${PATCHES})
file(COPY "${RUNTIME}/ggml/" DESTINATION "${GGML_STAGE}" PATTERN ".git" EXCLUDE)
execute_process(
    COMMAND "${CMAKE_COMMAND}" -E env "GIT_CEILING_DIRECTORIES=${CMAKE_CURRENT_BINARY_DIR}"
            "${GIT_EXECUTABLE}" apply ${PATCHES}
    WORKING_DIRECTORY "${GGML_STAGE}"
    COMMAND_ERROR_IS_FATAL ANY)
# Preserve patched header timestamps on reconfiguration, or every ggml object recompiles.
execute_process(COMMAND "${CMAKE_COMMAND}" -E copy_directory_if_different "${GGML_STAGE}" "${GGML_SRC}"
                COMMAND_ERROR_IS_FATAL ANY)
file(REMOVE_RECURSE "${GGML_STAGE}")

set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE ON CACHE BOOL "" FORCE)
set(GGML_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(GGML_CPU_ARM_ARCH "armv8.6-a+dotprod+i8mm+fp16" CACHE STRING "" FORCE)
add_subdirectory("${GGML_SRC}" ggml EXCLUDE_FROM_ALL)

# The registries the runtime shares with Zyphra's Python package, compiled in as
# headers exactly as its own CMakeLists does (zonos3_embed_json there).
set(ZONOS3_GENERATED "${CMAKE_CURRENT_BINARY_DIR}/zonos3-generated")
function(zonos3_embed_json source symbol header)
    set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS ${source})
    file(READ ${source} hex HEX)
    string(LENGTH "${hex}" hex_len)
    math(EXPR ZONOS3_EMBED_LEN "${hex_len} / 2")
    string(REGEX REPLACE "([0-9a-f][0-9a-f])" "0x\\1," ZONOS3_EMBED_BYTES "${hex}")
    set(ZONOS3_EMBED_SOURCE ${source})
    set(ZONOS3_EMBED_SYMBOL ${symbol})
    configure_file("${ZONOS3_SRC}/embed-json.h.in" "${ZONOS3_GENERATED}/${header}" @ONLY)
endfunction()
set(ZONOS3_REGISTRIES "${ZONOS3}/model/src/zonos3/registries")
zonos3_embed_json("${ZONOS3_REGISTRIES}/languages.json" zonos3_languages_json zonos3-languages-json.h)
zonos3_embed_json("${ZONOS3_REGISTRIES}/generation.json" zonos3_generation_json zonos3-generation-json.h)
zonos3_embed_json("${ZONOS3_REGISTRIES}/short_text.json" zonos3_short_text_json zonos3-short-text-json.h)

add_library(zonos3-lmdb STATIC
    "${RUNTIME}/vendor/lmdb/mdb.c"
    "${RUNTIME}/vendor/lmdb/midl.c")
target_include_directories(zonos3-lmdb PUBLIC "${RUNTIME}/vendor/lmdb")
target_compile_options(zonos3-lmdb PRIVATE -w)

add_library(zonos3-core STATIC
    "${ZONOS3_SRC}/zonos3-text.cpp"
    "${ZONOS3_SRC}/zonos3.cpp"
    "${ZONOS3_SRC}/zonos3-graph.cpp"
    "${ZONOS3_SRC}/zonos3-sampler.cpp"
    "${ZONOS3_SRC}/zonos3-prompt.cpp"
    "${ZONOS3_SRC}/zonos3-tokenizer.cpp"
    "${ZONOS3_SRC}/zonos3-steer.cpp"
    "${ZONOS3_SRC}/zonos3-languages.cpp"
    "${ZONOS3_SRC}/zonos3-generation.cpp"
    "${ZONOS3_SRC}/zonos3-phonemes.cpp"
    "${ZONOS3_SRC}/zonos3-laci.cpp"
    "${ZONOS3_SRC}/zonos3-span-follow.cpp"
    "${ZONOS3_SRC}/zonos3-short-text.cpp"
    "${ZONOS3_SRC}/zonos3-accent.cpp"
    "${ZONOS3_SRC}/zonos3-edit.cpp"
    "${ZONOS3_SRC}/wav.cpp"
    "${ZONOS3_SRC}/zac.cpp")
target_include_directories(zonos3-core
    PUBLIC "${ZONOS3_SRC}" "${GGML_SRC}/include"
    PRIVATE "${RUNTIME}/vendor" "${ZONOS3_GENERATED}")
target_link_libraries(zonos3-core PUBLIC ggml zonos3-lmdb ${CMAKE_DL_LIBS})
# Allow reassociation in the codec so Clang vectorizes the resampler's dot product.
set_source_files_properties("${ZONOS3_SRC}/zac.cpp" PROPERTIES
    COMPILE_OPTIONS "-O3;-fassociative-math;-fno-signed-zeros;-fno-trapping-math")

# rustup reads rust-toolchain.toml in the working directory.
find_program(CARGO cargo HINTS "$ENV{CARGO_HOME}/bin" "$ENV{HOME}/.cargo/bin" REQUIRED)
set(TEXTNORM_TARGET_DIR "${CMAKE_CURRENT_BINARY_DIR}/textnorm")
set(TEXTNORM_LIB "${TEXTNORM_TARGET_DIR}/aarch64-linux-android/release/libzyphra_textnorm.a")
file(GLOB_RECURSE TEXTNORM_SOURCES CONFIGURE_DEPENDS "${TEXTNORM_DIR}/src/*.rs" "${TEXTNORM_DIR}/data/*")
add_custom_command(
    OUTPUT "${TEXTNORM_LIB}"
    COMMAND "${CARGO}" rustc --release --locked --lib -p zyphra-textnorm
        --no-default-features --features capi,prepass,lang-zh,lang-en --crate-type staticlib
        --target aarch64-linux-android
        --manifest-path "${TEXTNORM_DIR}/Cargo.toml" --target-dir "${TEXTNORM_TARGET_DIR}"
    WORKING_DIRECTORY "${CMAKE_CURRENT_SOURCE_DIR}"
    DEPENDS "${CMAKE_CURRENT_SOURCE_DIR}/rust-toolchain.toml" ${TEXTNORM_SOURCES} "${TEXTNORM_DIR}/Cargo.toml" "${TEXTNORM_DIR}/Cargo.lock"
    COMMENT "cargo build zyphra-textnorm"
    USES_TERMINAL
    VERBATIM)
add_custom_target(zyphra-textnorm-build DEPENDS "${TEXTNORM_LIB}")
add_library(zyphra-textnorm STATIC IMPORTED GLOBAL)
set_target_properties(zyphra-textnorm PROPERTIES
    IMPORTED_LOCATION "${TEXTNORM_LIB}"
    INTERFACE_INCLUDE_DIRECTORIES "${TEXTNORM_DIR}/include")
add_dependencies(zyphra-textnorm zyphra-textnorm-build)

add_library(wildstring_tts SHARED tts_jni.cpp)
set(ZONOS3_LACI_HEADS "${ZONOS3}/assets/laci_heads")
zonos3_embed_json("${ZONOS3_LACI_HEADS}/zonos3_mini_heads_zh.json" laci_heads_zh_json laci-heads-zh.h)
zonos3_embed_json("${ZONOS3_LACI_HEADS}/zonos3_mini_heads.json" laci_heads_en_json laci-heads-en.h)
target_include_directories(wildstring_tts PRIVATE "${ZONOS3_GENERATED}")
target_link_libraries(wildstring_tts PRIVATE zonos3-core zyphra-textnorm log dl)

# llama.cpp has an independent ggml revision with identical target and symbol names.
include(ExternalProject)
file(TO_CMAKE_PATH "${CMAKE_MAKE_PROGRAM}" APP_NINJA)
set(LLAMA_BUILD "${CMAKE_CURRENT_BINARY_DIR}/llama-build")
set(LLAMA_LIBS
    "${LLAMA_BUILD}/src/libllama.a"
    "${LLAMA_BUILD}/ggml/src/libggml.a"
    "${LLAMA_BUILD}/ggml/src/libggml-cpu.a"
    "${LLAMA_BUILD}/ggml/src/libggml-base.a")
ExternalProject_Add(llama-ext
    SOURCE_DIR "${LLAMA}"
    BINARY_DIR "${LLAMA_BUILD}"
    CMAKE_GENERATOR "${CMAKE_GENERATOR}"
    CMAKE_ARGS
        "-DCMAKE_TOOLCHAIN_FILE=${CMAKE_TOOLCHAIN_FILE}"
        "-DCMAKE_MAKE_PROGRAM=${APP_NINJA}"
        "-DANDROID_ABI=${ANDROID_ABI}"
        "-DANDROID_PLATFORM=${ANDROID_PLATFORM}"
        "-DANDROID_STL=${ANDROID_STL}"
        "-DCMAKE_BUILD_TYPE=${CMAKE_BUILD_TYPE}"
        -DBUILD_SHARED_LIBS=OFF
        -DGGML_NATIVE=OFF
        -DGGML_OPENMP=OFF
        "-DGGML_CPU_ARM_ARCH=${GGML_CPU_ARM_ARCH}"
        -DCMAKE_C_VISIBILITY_PRESET=hidden
        -DCMAKE_CXX_VISIBILITY_PRESET=hidden
        -DLLAMA_BUILD_COMMON=OFF
        -DLLAMA_BUILD_TESTS=OFF
        -DLLAMA_BUILD_TOOLS=OFF
        -DLLAMA_BUILD_EXAMPLES=OFF
        -DLLAMA_BUILD_SERVER=OFF
        -DLLAMA_BUILD_APP=OFF
        -DLLAMA_OPENSSL=OFF
    BUILD_COMMAND "${CMAKE_COMMAND}" --build "${LLAMA_BUILD}" --target llama --parallel 4
    BUILD_ALWAYS TRUE
    BUILD_BYPRODUCTS ${LLAMA_LIBS}
    INSTALL_COMMAND "")

add_library(wildstring_mt SHARED mt_jni.cpp "${ZONOS3_SRC}/zonos3-text.cpp")
add_dependencies(wildstring_mt llama-ext)
target_include_directories(wildstring_mt PRIVATE "${ZONOS3_SRC}" "${LLAMA}/include" "${LLAMA}/ggml/include")
target_link_libraries(wildstring_mt PRIVATE ${LLAMA_LIBS} log m)

foreach(target wildstring_tts wildstring_mt)
    target_link_options(${target} PRIVATE -Wl,--exclude-libs,ALL -Wl,--gc-sections)
endforeach()
