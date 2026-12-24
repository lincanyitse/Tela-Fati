cmake_minimum_required(VERSION 3.16)
project(tela_audio C)

set(CMAKE_C_STANDARD 99)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_C_VISIBILITY_PRESET hidden)

option(TA_WITH_OPUS "Build Opus codec support (libopus)" ON)
option(TA_WITH_SPEEX "Build Speex and SpeexDSP support" ON)
option(TA_WITH_SOXR "Build libsoxr resampler backend" ON)
option(TA_WITH_LAME "Build MP3 encoder (libmp3lame); MP3 decode via minimp3 is always enabled" ON)
option(TA_BUILD_TESTS "Build native C test binary test_ta" ON)

# 依赖版本唯一来源：根目录 deps.env（避免 CMake 与脚本版本漂移）
set(TA_DEPS_ENV_FILE "${CMAKE_CURRENT_SOURCE_DIR}/../deps.env" CACHE FILEPATH "Path to deps.env")
if(NOT EXISTS "${TA_DEPS_ENV_FILE}")
    message(FATAL_ERROR "deps.env not found at ${TA_DEPS_ENV_FILE}; pass -DTA_DEPS_ENV_FILE=<path>")
endif()
file(STRINGS "${TA_DEPS_ENV_FILE}" TA_DEPS_LINES REGEX "^[A-Z0-9_]+ *[:]?=.*")
foreach(LINE IN LISTS TA_DEPS_LINES)
    string(REGEX REPLACE "[:]?=.*" "" K "${LINE}")
    string(REGEX REPLACE ".*[:]?= *" "" V "${LINE}")
    string(STRIP "${K}" K)
    string(STRIP "${V}" V)
    set(${K} "${V}")
endforeach()
foreach(VAR OPUS_VER SPEEX_VER SPEEXDSP_VER SOXR_VER LAME_VER)
    if(NOT ${VAR})
        message(FATAL_ERROR "deps.env missing required key: ${VAR}")
    endif()
endforeach()
message(STATUS "deps.env versions: opus=${OPUS_VER}, soxr=${SOXR_VER}, speex=${SPEEX_VER}, speexdsp=${SPEEXDSP_VER}, lame=${LAME_VER}")

include("${CMAKE_CURRENT_SOURCE_DIR}/cmake/ThirdParty.cmake")

set(TA_SOURCES
    src/ta_util.c
    src/ta_api.c
    src/codecs/ta_opus.c
    src/codecs/ta_mp3.c
    src/codecs/ta_wav.c
    src/resample/ta_resampler.c
)

if(TA_WITH_SPEEX)
    list(APPEND TA_SOURCES src/codecs/ta_speex.c src/dsp/ta_preprocess.c)
else()
    # Minimal stubs not needed because ta_has_codec gates create, but link symbols must exist.
    list(APPEND TA_SOURCES src/codecs/ta_speex_stub.c)
endif()

# Generate export control files from tela_audio.h so ONLY ta_* symbols are visible in the shared library.
file(READ "${CMAKE_CURRENT_SOURCE_DIR}/include/tela_audio.h" TA_HEADER_TEXT)
string(REGEX MATCHALL "ta_[a-zA-Z0-9_]+[ \t\r\n]*\\(" TA_DECL_MATCHES "${TA_HEADER_TEXT}")
set(TA_EXPORT_NAMES "")
foreach(M IN LISTS TA_DECL_MATCHES)
    string(REGEX REPLACE "\\(" "" FN "${M}")
    string(STRIP "${FN}" FN)
    list(APPEND TA_EXPORT_NAMES "${FN}")
endforeach()
list(REMOVE_DUPLICATES TA_EXPORT_NAMES)
list(SORT TA_EXPORT_NAMES)

set(TA_GEN_EXPORT_DIR "${CMAKE_CURRENT_BINARY_DIR}/exports")
file(MAKE_DIRECTORY "${TA_GEN_EXPORT_DIR}")

set(TA_DEF_CONTENT "LIBRARY tela_audio\nEXPORTS\n")
set(TA_MAC_CONTENT "")
foreach(FN IN LISTS TA_EXPORT_NAMES)
    string(APPEND TA_DEF_CONTENT "  ${FN}\n")
    string(APPEND TA_MAC_CONTENT "_${FN}\n")
endforeach()
file(WRITE "${TA_GEN_EXPORT_DIR}/tela_audio.def" "${TA_DEF_CONTENT}")
file(WRITE "${TA_GEN_EXPORT_DIR}/exports_macos.txt" "${TA_MAC_CONTENT}")
file(WRITE "${TA_GEN_EXPORT_DIR}/exports_linux.map" "{\n  global:\n    ta_*;\n  local:\n    *;\n};\n")

add_library(tela_audio SHARED ${TA_SOURCES})
target_compile_definitions(tela_audio PRIVATE TA_BUILDING_LIBRARY)
if(TA_WITH_OPUS)
    target_compile_definitions(tela_audio PRIVATE TA_WITH_OPUS)
endif()
if(TA_WITH_SPEEX)
    target_compile_definitions(tela_audio PRIVATE TA_WITH_SPEEX TA_WITH_SPEEXDSP)
endif()
if(TA_WITH_SOXR)
    target_compile_definitions(tela_audio PRIVATE TA_WITH_SOXR)
endif()
if(TA_WITH_LAME)
    target_compile_definitions(tela_audio PRIVATE TA_WITH_LAME)
endif()

target_include_directories(tela_audio PUBLIC "${CMAKE_CURRENT_SOURCE_DIR}/include" PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}/src")
target_include_directories(tela_audio PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}/third_party" "${CMAKE_CURRENT_BINARY_DIR}/_deps/gen/include")

# 自有 C 代码严格告警零容忍（第三方静态库保持各自的抑制设置）
if(MSVC)
    target_compile_options(tela_audio PRIVATE /W4 /WX /wd4127)
else()
    target_compile_options(tela_audio PRIVATE -Wall -Wextra -Werror -Wno-unused-parameter)
endif()

set(TA_LINK_LIBS "")
if(TA_WITH_OPUS)
    list(APPEND TA_LINK_LIBS opus)
endif()
if(TA_WITH_SPEEX)
    list(APPEND TA_LINK_LIBS ta_speex ta_speexdsp)
endif()
if(TA_WITH_SOXR)
    list(APPEND TA_LINK_LIBS soxr)
endif()
if(TA_WITH_LAME)
    list(APPEND TA_LINK_LIBS ta_lame)
endif()
if(NOT MSVC)
    list(APPEND TA_LINK_LIBS m)
endif()

target_link_libraries(tela_audio PRIVATE ${TA_LINK_LIBS})

if(WIN32)
    target_sources(tela_audio PRIVATE "${TA_GEN_EXPORT_DIR}/tela_audio.def")
    if(MINGW)
        target_link_options(tela_audio PRIVATE "-Wl,--exclude-libs,ALL")
    endif()
elseif(APPLE)
    target_link_options(tela_audio PRIVATE "-Wl,-exported_symbols_list,${TA_GEN_EXPORT_DIR}/exports_macos.txt")
    set_target_properties(tela_audio PROPERTIES INSTALL_NAME_DIR "@rpath" BUILD_RPATH "@loader_path")
else()
    target_link_options(tela_audio PRIVATE
        "-Wl,--version-script=${TA_GEN_EXPORT_DIR}/exports_linux.map"
        "-Wl,--exclude-libs,ALL")
    set_target_properties(tela_audio PROPERTIES BUILD_RPATH "$ORIGIN" INSTALL_RPATH "$ORIGIN")
endif()

set_target_properties(tela_audio PROPERTIES
    OUTPUT_NAME "tela_audio"
    PREFIX "${CMAKE_SHARED_LIBRARY_PREFIX}"
    SUFFIX "${CMAKE_SHARED_LIBRARY_SUFFIX}"
)

# Prefix naming convention on Windows (JNA expects tela_audio.dll or libtela_audio.dll — keep default tela_audio.dll on Windows, libtela_audio.so on Linux, libtela_audio.dylib on macOS)
if(WIN32)
    set_target_properties(tela_audio PROPERTIES PREFIX "")
endif()

if(TA_BUILD_TESTS)
    enable_testing()
    add_executable(test_ta tests/test_ta.c)
    target_include_directories(test_ta PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}/include")
    target_link_libraries(test_ta PRIVATE tela_audio)
    if(NOT MSVC)
        target_link_libraries(test_ta PRIVATE m)
    endif()
    if(MINGW)
        target_link_options(test_ta PRIVATE "-Wl,--exclude-libs,ALL")
    endif()
    add_test(NAME test_ta COMMAND test_ta)
endif()

install(TARGETS tela_audio RUNTIME DESTINATION bin LIBRARY DESTINATION lib ARCHIVE DESTINATION lib)
install(FILES include/tela_audio.h DESTINATION include)
