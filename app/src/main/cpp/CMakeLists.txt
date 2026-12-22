cmake_minimum_required(VERSION 3.22.1)
# ネイティブ側も Gradle から渡される minSdk に合わせる。
project(galaxycodectools LANGUAGES CXX)
set(CMAKE_CXX_EXTENSIONS OFF)
add_library(galaxycodectools SHARED BluetoothCodecHook.cpp ElfScanner.cpp AptxAdaptiveCodec.cpp AptxLlCodec.cpp AacSinkDecoder.cpp)
target_compile_features(galaxycodectools PRIVATE cxx_std_20)
target_compile_options(galaxycodectools PRIVATE -Wall -Wextra -Werror -fvisibility=hidden
    $<$<CONFIG:Release,RelWithDebInfo,MinSizeRel>:-ffunction-sections> $<$<CONFIG:Release,RelWithDebInfo,MinSizeRel>:-fdata-sections>)
target_link_options(galaxycodectools PRIVATE -Wl,-z,max-page-size=16384
    $<$<CONFIG:Release,RelWithDebInfo,MinSizeRel>:-Wl,--gc-sections>)
target_link_libraries(galaxycodectools PRIVATE log dl mediandk)
