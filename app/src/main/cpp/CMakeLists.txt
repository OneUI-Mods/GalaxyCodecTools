cmake_minimum_required(VERSION 3.22.1)
# 指定の NDK 29 は API 35 までのため、ネイティブ側だけ同梱の最新 API を使う。
set(ANDROID_PLATFORM latest)
project(galaxycodectools LANGUAGES CXX)
add_library(galaxycodectools SHARED BluetoothCodecHook.cpp ElfScanner.cpp AacSinkDecoder.cpp)
target_compile_features(galaxycodectools PRIVATE cxx_std_20)
target_compile_options(galaxycodectools PRIVATE -Wall -Wextra -Werror -fvisibility=hidden
    $<$<CONFIG:Release,RelWithDebInfo,MinSizeRel>:-ffunction-sections> $<$<CONFIG:Release,RelWithDebInfo,MinSizeRel>:-fdata-sections>)
target_link_options(galaxycodectools PRIVATE -Wl,-z,max-page-size=16384
    $<$<CONFIG:Release,RelWithDebInfo,MinSizeRel>:-Wl,--gc-sections>)
target_link_libraries(galaxycodectools PRIVATE log dl mediandk)
