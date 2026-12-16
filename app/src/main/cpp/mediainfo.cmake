# Exact MediaInfo output (MediaArea's MediaInfoLib + ZenLib, built as static code
# and wrapped by mediainfo_jni.cpp). Included from CMakeLists.txt.
# The two source folders sit next to this file: ./mediainfolib and ./zenlib
set(MI_DIR ${CMAKE_CURRENT_LIST_DIR})
set(MI_ROOT ${MI_DIR}/mediainfolib/Source)
set(ZL_ROOT ${MI_DIR}/zenlib/Source)

file(GLOB ZL_SRCS
        ${ZL_ROOT}/ZenLib/*.cpp
        ${ZL_ROOT}/ZenLib/Format/Html/*.cpp
        ${ZL_ROOT}/ZenLib/Format/Http/*.cpp)
list(FILTER ZL_SRCS EXCLUDE REGEX "PreComp\\.cpp$")

file(GLOB_RECURSE MI_SRCS ${MI_ROOT}/MediaInfo/*.cpp)
list(FILTER MI_SRCS EXCLUDE REGEX "PreComp\\.cpp$")

file(GLOB MI_3P_SRCS
        ${MI_ROOT}/ThirdParty/md5/*.c
        ${MI_ROOT}/ThirdParty/aes-gladman/*.c
        ${MI_ROOT}/ThirdParty/sha1-gladman/*.c
        ${MI_ROOT}/ThirdParty/sha2-gladman/*.c
        ${MI_ROOT}/ThirdParty/hmac-gladman/*.c
        ${MI_ROOT}/ThirdParty/tfsxml/*.c
        ${MI_ROOT}/ThirdParty/tfsxml/*.cpp
        ${MI_ROOT}/ThirdParty/fmt/format.cc)
# sample programs / x86-only intrinsics are not part of the library
list(FILTER MI_3P_SRCS EXCLUDE REGEX "(aesxam|tablegen|shasum|aes_ni)\\.c$")

add_library(mediainfo_static STATIC ${ZL_SRCS} ${MI_SRCS} ${MI_3P_SRCS})
set_target_properties(mediainfo_static PROPERTIES
        CXX_STANDARD 17 CXX_STANDARD_REQUIRED ON POSITION_INDEPENDENT_CODE ON)
target_include_directories(mediainfo_static PUBLIC
        ${MI_ROOT}
        ${ZL_ROOT}
        ${MI_ROOT}/ThirdParty
        ${MI_ROOT}/ThirdParty/md5
        ${MI_ROOT}/ThirdParty/base64
        ${MI_ROOT}/ThirdParty/aes-gladman
        ${MI_ROOT}/ThirdParty/sha1-gladman
        ${MI_ROOT}/ThirdParty/sha2-gladman
        ${MI_ROOT}/ThirdParty/hmac-gladman)
# Local files only: no network readers. Same unicode setup as ZenLib's own build.
target_compile_definitions(mediainfo_static PUBLIC
        UNICODE _UNICODE _FILE_OFFSET_BITS=64
        MEDIAINFO_LIBCURL_NO MEDIAINFO_LIBMMS_NO MEDIAINFO_GRAPHVIZ_NO FMT_UNICODE=0)
target_compile_options(mediainfo_static PRIVATE -w)
