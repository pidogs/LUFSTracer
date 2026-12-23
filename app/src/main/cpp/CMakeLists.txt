cmake_minimum_required(VERSION 3.22.1)
project(lufs_ffmpeg LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(FFMPEG_ABI_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party/ffmpeg/${ANDROID_ABI}")

if(NOT EXISTS "${FFMPEG_ABI_DIR}/lib/libavformat.a")
    message(FATAL_ERROR
        "Prebuilt FFmpeg static libraries not found for ABI '${ANDROID_ABI}' at:\n"
        "  ${FFMPEG_ABI_DIR}/lib/\n"
        "Run './scripts/buildFfmpegAndroid.sh' first."
    )
endif()

add_library(avformat STATIC IMPORTED)
set_target_properties(avformat PROPERTIES IMPORTED_LOCATION "${FFMPEG_ABI_DIR}/lib/libavformat.a")

add_library(avcodec STATIC IMPORTED)
set_target_properties(avcodec PROPERTIES IMPORTED_LOCATION "${FFMPEG_ABI_DIR}/lib/libavcodec.a")

add_library(swresample STATIC IMPORTED)
set_target_properties(swresample PROPERTIES IMPORTED_LOCATION "${FFMPEG_ABI_DIR}/lib/libswresample.a")

add_library(avutil STATIC IMPORTED)
set_target_properties(avutil PROPERTIES IMPORTED_LOCATION "${FFMPEG_ABI_DIR}/lib/libavutil.a")

add_library(lufs_ffmpeg SHARED lufs_ffmpeg_jni.cpp)

target_include_directories(lufs_ffmpeg PRIVATE "${FFMPEG_ABI_DIR}/include")

target_compile_options(lufs_ffmpeg PRIVATE
    -O3
    -fvisibility=hidden
    -ffunction-sections
    -fdata-sections
)

target_link_options(lufs_ffmpeg PRIVATE
    -Wl,--gc-sections
    -Wl,-z,max-page-size=16384
    -Wl,--exclude-libs,ALL
)

target_link_libraries(lufs_ffmpeg
    avformat
    avcodec
    swresample
    avutil
    z
    m
    log
)
