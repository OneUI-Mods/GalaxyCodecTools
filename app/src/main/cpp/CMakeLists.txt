cmake_minimum_required(VERSION 3.22.1)
# ネイティブ側も Gradle から渡される minSdk に合わせる。
project(galaxycodectools LANGUAGES C CXX)
set(CMAKE_CXX_EXTENSIONS OFF)
add_library(lhdcv5_encoder_rust STATIC IMPORTED)
set_target_properties(lhdcv5_encoder_rust PROPERTIES IMPORTED_LOCATION
    "${CMAKE_CURRENT_SOURCE_DIR}/../../../build/rust/aarch64-linux-android/release/liblhdcv5_encoder_rust.a")
add_library(lhdcv5_bt STATIC third_party/lhdcv5/src/lhdcv5BT_enc.c)
target_include_directories(lhdcv5_bt PUBLIC third_party/lhdcv5/include)
target_compile_options(lhdcv5_bt PRIVATE -fvisibility=hidden -ffunction-sections -fdata-sections)
add_library(galaxycodectools SHARED BluetoothCodecHook.cpp ElfScanner.cpp Lhdcv5RuntimePatch.cpp
    AptxAdaptiveCodec.cpp AptxLlCodec.cpp Lhdcv5SoftwareCodec.cpp AacSinkDecoder.cpp)
target_compile_features(galaxycodectools PRIVATE cxx_std_20)
target_compile_options(galaxycodectools PRIVATE -Wall -Wextra -Werror -fvisibility=hidden -fvisibility-inlines-hidden
    $<$<CONFIG:Release,RelWithDebInfo,MinSizeRel>:-ffunction-sections> $<$<CONFIG:Release,RelWithDebInfo,MinSizeRel>:-fdata-sections>)
target_link_options(galaxycodectools PRIVATE -Wl,-z,max-page-size=16384
    -Wl,--gc-sections -Wl,--exclude-libs,ALL -Wl,--icf=safe
    "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/exports.map")
set_target_properties(galaxycodectools PROPERTIES LINK_DEPENDS "${CMAKE_CURRENT_SOURCE_DIR}/exports.map")
target_link_libraries(galaxycodectools PRIVATE lhdcv5_bt lhdcv5_encoder_rust log dl mediandk)
