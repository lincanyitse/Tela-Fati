# Downloads (cached) and builds static third-party codec/resampler libraries with plain CMake.
# No autotools / libtool / perl required — works with MSVC, MinGW (w64devkit), Clang, GCC.

include(CheckTypeSize)
check_type_size("long" SIZEOF_LONG)

set(TA_DEPS_CACHE_DIR "" CACHE PATH "Directory used to cache downloaded dependency source archives")
if(NOT TA_DEPS_CACHE_DIR)
    if(DEFINED ENV{USERPROFILE})
        set(TA_DEPS_CACHE_DIR "$ENV{USERPROFILE}/.cache/tela-audio-deps")
    elseif(DEFINED ENV{HOME})
        set(TA_DEPS_CACHE_DIR "$ENV{HOME}/.cache/tela-audio-deps")
    else()
        set(TA_DEPS_CACHE_DIR "${CMAKE_CURRENT_BINARY_DIR}/_deps/cache")
    endif()
endif()
file(MAKE_DIRECTORY "${TA_DEPS_CACHE_DIR}")

set(TA_DEPS_SHA256_FILE "${CMAKE_CURRENT_SOURCE_DIR}/cmake/deps.sha256" CACHE FILEPATH "SHA256 allowlist for dependency archives")
set(TA_DEPS_HASHES_CONTENT "")
if(EXISTS "${TA_DEPS_SHA256_FILE}")
    file(READ "${TA_DEPS_SHA256_FILE}" TA_DEPS_HASHES_CONTENT)
endif()

function(ta_lookup_sha256 filename explicit_sha out_var)
    if(explicit_sha)
        string(TOLOWER "${explicit_sha}" sha_out)
        set(${out_var} "${sha_out}" PARENT_SCOPE)
        return()
    endif()
    set(found "")
    string(REGEX MATCHALL "[^\r\n]+" lines "${TA_DEPS_HASHES_CONTENT}")
    foreach(line IN LISTS lines)
        string(STRIP "${line}" line_stripped)
        if(NOT line_stripped MATCHES "^#")
            string(FIND "${line_stripped}" "${filename}=" prefix_pos)
            if(prefix_pos EQUAL 0)
                string(REGEX REPLACE "^.*=" "" found_hash "${line_stripped}")
                string(STRIP "${found_hash}" found_hash)
                string(TOLOWER "${found_hash}" found)
            endif()
        endif()
    endforeach()
    string(LENGTH "${found}" found_len)
    if(NOT found_len EQUAL 64)
        message(FATAL_ERROR "[deps] ${filename}: 在 ${TA_DEPS_SHA256_FILE} 中未找到有效 SHA256 记录。长度=${found_len} 值=${found}。"
            "升级依赖版本请同步更新 deps.sha256（或通过 -DTA_<NAME>_SHA256=<hex> 指定）。")
    endif()
    set(${out_var} "${found}" PARENT_SCOPE)
endfunction()

# Allowed mirrors only — archives verified against deps.sha256 SHA256 allowlist.
function(ta_fetch_archive name filename explicit_sha)
    set(urls ${ARGN})
    ta_lookup_sha256("${filename}" "${explicit_sha}" expected_sha)
    set(cache_file "${TA_DEPS_CACHE_DIR}/${filename}")

    if(EXISTS "${cache_file}")
        file(SIZE "${cache_file}" fsize)
        if(fsize GREATER 10000)
            file(SHA256 "${cache_file}" actual_sha)
            string(TOLOWER "${actual_sha}" actual_sha)
            if(NOT actual_sha STREQUAL expected_sha)
                message(FATAL_ERROR "[deps] ${name}: cached ${cache_file} SHA256 mismatch (${actual_sha} != ${expected_sha})。请删除损坏缓存后重试。")
            endif()
            message(STATUS "[deps] ${name}: using verified cached archive ${cache_file}")
            return()
        endif()
    endif()

    set(tmp_file "${cache_file}.part")
    foreach(url IN LISTS urls)
        message(STATUS "[deps] ${name}: downloading ${url}")
        file(DOWNLOAD "${url}" "${tmp_file}" STATUS dl_status TIMEOUT 300 INACTIVITY_TIMEOUT 30 TLS_VERIFY ON)
        list(GET dl_status 0 rc)
        list(GET dl_status 1 msg)
        if(rc EQUAL 0)
            file(SIZE "${tmp_file}" fsize)
            if(fsize GREATER 10000)
                file(SHA256 "${tmp_file}" actual_sha)
                string(TOLOWER "${actual_sha}" actual_sha)
                if(actual_sha STREQUAL expected_sha)
                    file(RENAME "${tmp_file}" "${cache_file}")
                    return()
                endif()
                message(WARNING "[deps] ${name}: mirror SHA256 mismatch (${actual_sha} != ${expected_sha})，不采用该镜像产物")
            else()
                message(WARNING "[deps] ${name}: mirror file too small (${fsize} bytes)")
            endif()
        else()
            message(WARNING "[deps] ${name}: mirror failed (${msg}), trying next mirror if any")
        endif()
        file(REMOVE "${tmp_file}")
    endforeach()
    message(FATAL_ERROR "[deps] ${name}: could not download verified ${filename} from any configured mirror")
endfunction()

function(ta_extract_dep name archive_path out_src_dir)
    set(extract_root "${CMAKE_CURRENT_BINARY_DIR}/_deps/src/${name}")
    set(stamp "${extract_root}/.extract-stamp")
    if(NOT EXISTS "${stamp}" OR "${archive_path}" IS_NEWER_THAN "${stamp}")
        file(REMOVE_RECURSE "${extract_root}")
        file(MAKE_DIRECTORY "${extract_root}")
        message(STATUS "[deps] ${name}: extracting ${archive_path}")
        execute_process(
            COMMAND "${CMAKE_COMMAND}" -E tar xf "${archive_path}"
            WORKING_DIRECTORY "${extract_root}"
            RESULT_VARIABLE tar_rc
        )
        if(NOT tar_rc EQUAL 0)
            message(FATAL_ERROR "[deps] ${name}: failed to extract ${archive_path}")
        endif()
        file(GLOB entries RELATIVE "${extract_root}" "${extract_root}/*")
        set(found_dir "")
        foreach(entry IN LISTS entries)
            if(IS_DIRECTORY "${extract_root}/${entry}")
                set(found_dir "${extract_root}/${entry}")
                break()
            endif()
        endforeach()
        if(found_dir STREQUAL "")
            set(found_dir "${extract_root}")
        endif()
        file(WRITE "${stamp}" "ok\n")
        file(WRITE "${extract_root}/.src-dir" "${found_dir}")
    else()
        file(READ "${extract_root}/.src-dir" found_dir)
        string(STRIP "${found_dir}" found_dir)
    endif()
    set(${out_src_dir} "${found_dir}" PARENT_SCOPE)
endfunction()

# Global C flags for CMake policy compatibility with CMake 4.x
if(NOT DEFINED CMAKE_POLICY_VERSION_MINIMUM)
    set(CMAKE_POLICY_VERSION_MINIMUM "3.5" CACHE STRING "" FORCE)
endif()
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)

function(ta_thirdparty_warnings target)
    if(MSVC)
        target_compile_options(${target} PRIVATE /W0 /wd4244 /wd4267 /wd4305 /wd4311 /wd4996)
    else()
        target_compile_options(${target} PRIVATE
            -Wno-unused-parameter -Wno-sign-compare -Wno-unused-variable
            -Wno-implicit-fallthrough -Wno-parentheses -Wno-format-truncation
            -Wno-stringop-overflow -Wno-array-bounds -Wno-maybe-uninitialized)
    endif()
endfunction()

if(MSVC)
    add_compile_options(/utf-8)
endif()

# ---------------- Opus ----------------
if(TA_WITH_OPUS)
    ta_fetch_archive(opus "opus-${OPUS_VER}.tar.gz" "${TA_OPUS_SHA256}"
        "https://downloads.xiph.org/releases/opus/opus-${OPUS_VER}.tar.gz"
        "https://codeload.github.com/xiph/opus/tar.gz/refs/tags/v${OPUS_VER}")
    ta_extract_dep(opus "${TA_DEPS_CACHE_DIR}/opus-${OPUS_VER}.tar.gz" OPUS_SRC_DIR)

    set(OPUS_BUILD_SHARED_LIBRARY OFF CACHE BOOL "" FORCE)
    set(OPUS_BUILD_TESTING OFF CACHE BOOL "" FORCE)
    set(OPUS_BUILD_PROGRAMS OFF CACHE BOOL "" FORCE)
    set(OPUS_INSTALL_PKG_CONFIG_MODULE OFF CACHE BOOL "" FORCE)
    set(OPUS_INSTALL_CMAKE_CONFIG_MODULE OFF CACHE BOOL "" FORCE)
    add_subdirectory("${OPUS_SRC_DIR}" "${CMAKE_BINARY_DIR}/_deps/build/opus" EXCLUDE_FROM_ALL)
    target_include_directories(opus PUBLIC "${OPUS_SRC_DIR}/include")
    file(MAKE_DIRECTORY "${CMAKE_BINARY_DIR}/_deps/gen/include/opus")
    file(COPY "${OPUS_SRC_DIR}/include/" DESTINATION "${CMAKE_BINARY_DIR}/_deps/gen/include/opus" FILES_MATCHING PATTERN "*.h")
endif()

# ---------------- soxr ----------------
if(TA_WITH_SOXR)
    ta_fetch_archive(soxr "soxr-${SOXR_VER}.tar.gz" "${TA_SOXR_SHA256}"
        "https://codeload.github.com/chirlu/soxr/tar.gz/refs/tags/${SOXR_VER}"
        "https://downloads.sourceforge.net/project/soxr/soxr/${SOXR_VER}/soxr-${SOXR_VER}-Source.tar.xz")
    ta_extract_dep(soxr "${TA_DEPS_CACHE_DIR}/soxr-${SOXR_VER}.tar.gz" SOXR_SRC_DIR)

    set(BUILD_TESTS OFF CACHE BOOL "" FORCE)
    set(BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
    set(WITH_OPENMP OFF CACHE BOOL "" FORCE)
    set(WITH_LSR_BINDINGS OFF CACHE BOOL "" FORCE)
    set(WITH_AVFFT OFF CACHE BOOL "" FORCE)
    set(WITH_PFFFT OFF CACHE BOOL "" FORCE)
    set(WITH_CR32S OFF CACHE BOOL "" FORCE)
    set(WITH_CR64S OFF CACHE BOOL "" FORCE)
    list(APPEND CMAKE_MODULE_PATH "${SOXR_SRC_DIR}/cmake/Modules")
    add_subdirectory("${SOXR_SRC_DIR}" "${CMAKE_BINARY_DIR}/_deps/build/soxr" EXCLUDE_FROM_ALL)
    target_include_directories(soxr PUBLIC "${SOXR_SRC_DIR}/src")
    ta_thirdparty_warnings(soxr)
endif()

# ---------------- Speex + SpeexDSP ----------------
if(TA_WITH_SPEEX)
    ta_fetch_archive(speex "speex-${SPEEX_VER}.tar.gz" "${TA_SPEEX_SHA256}"
        "https://downloads.xiph.org/releases/speex/speex-${SPEEX_VER}.tar.gz")
    ta_extract_dep(speex "${TA_DEPS_CACHE_DIR}/speex-${SPEEX_VER}.tar.gz" SPEEX_SRC_DIR)

    ta_fetch_archive(speexdsp "speexdsp-${SPEEXDSP_VER}.tar.gz" "${TA_SPEEXDSP_SHA256}"
        "https://downloads.xiph.org/releases/speex/speexdsp-${SPEEXDSP_VER}.tar.gz")
    ta_extract_dep(speexdsp "${TA_DEPS_CACHE_DIR}/speexdsp-${SPEEXDSP_VER}.tar.gz" SPEEXDSP_SRC_DIR)

    set(TA_GEN_INCLUDE_DIR "${CMAKE_BINARY_DIR}/_deps/gen/include")
    set(TA_GEN_CONFIG_DIR "${CMAKE_BINARY_DIR}/_deps/gen/config")
    file(MAKE_DIRECTORY "${TA_GEN_INCLUDE_DIR}/speex" "${TA_GEN_CONFIG_DIR}")

    set(INCLUDE_STDINT "#include <stdint.h>")
    set(SIZE16 "int16_t")
    set(USIZE16 "uint16_t")
    set(SIZE32 "int32_t")
    set(USIZE32 "uint32_t")
    configure_file("${SPEEX_SRC_DIR}/include/speex/speex_config_types.h.in"
                   "${TA_GEN_INCLUDE_DIR}/speex/speex_config_types.h" @ONLY)
    configure_file("${SPEEXDSP_SRC_DIR}/include/speex/speexdsp_config_types.h.in"
                   "${TA_GEN_INCLUDE_DIR}/speex/speexdsp_config_types.h" @ONLY)
    file(COPY "${SPEEX_SRC_DIR}/include/speex/" DESTINATION "${TA_GEN_INCLUDE_DIR}/speex" FILES_MATCHING PATTERN "*.h")
    file(COPY "${SPEEXDSP_SRC_DIR}/include/speex/" DESTINATION "${TA_GEN_INCLUDE_DIR}/speex" FILES_MATCHING PATTERN "*.h")

    if(NOT WIN32)
        set(HAVE_UNISTD_H 1)
        set(HAVE_ALLOCA_H 1)
        set(HAVE_ALLOCA 1)
        set(HAVE_GETTIMEOFDAY 1)
        set(HAVE_FCNTL_H 1)
    endif()
    set(HAVE_STRCHR 1)
    set(HAVE_STRDUP 1)
    set(USE_FAST_LOG10 1)
    configure_file("${CMAKE_CURRENT_SOURCE_DIR}/cmake/config.h.in" "${TA_GEN_CONFIG_DIR}/config.h" @ONLY)

    set(SPEEX_LIB_DIR "${SPEEX_SRC_DIR}/libspeex")
    set(SPEEX_CODEC_SOURCES
        cb_search.c exc_10_32_table.c exc_8_128_table.c filters.c gain_table.c hexc_table.c
        high_lsp_tables.c lsp.c ltp.c speex.c stereo.c vbr.c vq.c bits.c exc_10_16_table.c
        exc_20_32_table.c exc_5_256_table.c exc_5_64_table.c gain_table_lbr.c hexc_10_32_table.c
        lpc.c lsp_tables_nb.c modes.c modes_wb.c nb_celp.c quant_lsp.c sb_celp.c
        speex_callbacks.c speex_header.c window.c)
    list(TRANSFORM SPEEX_CODEC_SOURCES PREPEND "${SPEEX_LIB_DIR}/")

    add_library(ta_speex STATIC ${SPEEX_CODEC_SOURCES})
    target_compile_definitions(ta_speex PRIVATE HAVE_CONFIG_H)
    if(MSVC)
        target_compile_definitions(ta_speex PRIVATE USE_ALLOCA)
    else()
        target_compile_definitions(ta_speex PRIVATE VAR_ARRAYS)
    endif()
    # Linux 等非 Windows/Apple 平台的 speex_types.h 会 #include "speex_config_types.h"；
    # 生成头在 _deps/gen/include/speex，而 libspeex 编译走源码 include/，必须把生成目录加入搜索路径。
    target_include_directories(ta_speex
        PRIVATE "${TA_GEN_CONFIG_DIR}" "${TA_GEN_INCLUDE_DIR}/speex" "${SPEEX_LIB_DIR}" "${SPEEX_SRC_DIR}/include"
        PUBLIC "${TA_GEN_INCLUDE_DIR}")
    if(NOT MSVC)
        target_link_libraries(ta_speex PUBLIC m)
    endif()
    set_target_properties(ta_speex PROPERTIES C_VISIBILITY_PRESET hidden POSITION_INDEPENDENT_CODE ON)
    ta_thirdparty_warnings(ta_speex)

    set(SPEEXDSP_LIB_DIR "${SPEEXDSP_SRC_DIR}/libspeexdsp")
    set(SPEEXDSP_SOURCES
        preprocess.c jitter.c mdf.c fftwrap.c filterbank.c resample.c buffer.c scal.c smallft.c)
    list(TRANSFORM SPEEXDSP_SOURCES PREPEND "${SPEEXDSP_LIB_DIR}/")

    add_library(ta_speexdsp STATIC ${SPEEXDSP_SOURCES})
    target_compile_definitions(ta_speexdsp
        PRIVATE HAVE_CONFIG_H USE_SMALLFT
        PUBLIC RANDOM_PREFIX=tela_sp)
    if(MSVC)
        target_compile_definitions(ta_speexdsp PRIVATE USE_ALLOCA)
    else()
        target_compile_definitions(ta_speexdsp PRIVATE VAR_ARRAYS)
    endif()
    target_include_directories(ta_speexdsp
        PRIVATE "${TA_GEN_CONFIG_DIR}" "${TA_GEN_INCLUDE_DIR}/speex" "${SPEEXDSP_LIB_DIR}" "${SPEEXDSP_SRC_DIR}/include" "${SPEEX_SRC_DIR}/include"
        PUBLIC "${TA_GEN_INCLUDE_DIR}")
    target_link_libraries(ta_speexdsp PUBLIC ta_speex)
    if(NOT MSVC)
        target_link_libraries(ta_speexdsp PUBLIC m)
    endif()
    set_target_properties(ta_speexdsp PROPERTIES C_VISIBILITY_PRESET hidden POSITION_INDEPENDENT_CODE ON)
    ta_thirdparty_warnings(ta_speexdsp)
endif()

# ---------------- LAME (libmp3lame static, C sources only, no NASM / no mpglib decoder) ----------------
if(TA_WITH_LAME)
    ta_fetch_archive(lame "lame-${LAME_VER}.tar.gz" "${TA_LAME_SHA256}"
        "https://downloads.sourceforge.net/project/lame/lame/${LAME_VER}/lame-${LAME_VER}.tar.gz"
        "https://netcologne.dl.sourceforge.net/project/lame/lame/${LAME_VER}/lame-${LAME_VER}.tar.gz")
    ta_extract_dep(lame "${TA_DEPS_CACHE_DIR}/lame-${LAME_VER}.tar.gz" LAME_SRC_DIR)

    set(TA_LAME_CONFIG_DIR "${CMAKE_BINARY_DIR}/_deps/gen/lame")
    file(MAKE_DIRECTORY "${TA_LAME_CONFIG_DIR}")
    if(NOT WIN32)
        set(HAVE_UNISTD_H 1)
        set(HAVE_ALLOCA_H 1)
        set(HAVE_ALLOCA 1)
        set(HAVE_GETTIMEOFDAY 1)
        set(HAVE_FCNTL_H 1)
    endif()
    set(HAVE_STRCHR 1)
    set(HAVE_STRDUP 1)
    set(USE_FAST_LOG10 "")
    configure_file("${CMAKE_CURRENT_SOURCE_DIR}/cmake/config.h.in" "${TA_LAME_CONFIG_DIR}/config.h" @ONLY)

    set(LAME_LIB_DIR "${LAME_SRC_DIR}/libmp3lame")
    set(LAME_SOURCES
        VbrTag.c bitstream.c encoder.c fft.c gain_analysis.c id3tag.c lame.c newmdct.c
        presets.c psymodel.c quantize.c quantize_pvt.c reservoir.c set_get.c tables.c
        takehiro.c util.c vbrquantize.c version.c mpglib_interface.c)
    list(TRANSFORM LAME_SOURCES PREPEND "${LAME_LIB_DIR}/")

    add_library(ta_lame STATIC ${LAME_SOURCES})
    target_compile_definitions(ta_lame PRIVATE HAVE_CONFIG_H)
    target_include_directories(ta_lame
        PRIVATE "${TA_LAME_CONFIG_DIR}" "${LAME_LIB_DIR}"
        PUBLIC "${LAME_SRC_DIR}/include")
    if(NOT MSVC)
        target_link_libraries(ta_lame PUBLIC m)
    endif()
    set_target_properties(ta_lame PROPERTIES C_VISIBILITY_PRESET hidden POSITION_INDEPENDENT_CODE ON)
    ta_thirdparty_warnings(ta_lame)
    if(CMAKE_C_COMPILER_ID MATCHES "GNU")
        target_compile_options(ta_lame PRIVATE -std=gnu99 -fno-strict-aliasing)
    endif()
endif()
