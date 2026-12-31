cmake_minimum_required(VERSION 3.22.1)
project(codec_tests LANGUAGES C CXX)
set(CMAKE_CXX_EXTENSIONS OFF)

# ホスト側でのみ実行する。Android アプリにはテスト用コードを含めない。
enable_testing()
find_package(JNI REQUIRED)
set(native_dir ../../main/cpp)
foreach(test IN ITEMS AptxAdaptiveCodecTest AptxLlCodecTest Lhdcv5SoftwareCodecTest Lhdcv5AutoPolicyTest AvdtTransientRetryTest ElfScannerTest Lhdcv5RuntimePatchTest
        SbcXqCodecTest SinkCodecTest AacLatmParserTest AacSinkDecoderTest)
    add_executable(${test} ${test}.cpp)
    target_include_directories(${test} PRIVATE ${native_dir})
    target_compile_features(${test} PRIVATE cxx_std_20)
    target_compile_options(${test} PRIVATE -Wall -Wextra -Werror -UNDEBUG)
    add_test(NAME ${test} COMMAND ${test})
endforeach()
target_sources(ElfScannerTest PRIVATE ${native_dir}/ElfScanner.cpp)
target_sources(Lhdcv5RuntimePatchTest PRIVATE ${native_dir}/Lhdcv5RuntimePatch.cpp ${native_dir}/ElfScanner.cpp)
target_sources(AptxAdaptiveCodecTest PRIVATE ${native_dir}/AptxAdaptiveCodec.cpp)
target_sources(AptxLlCodecTest PRIVATE ${native_dir}/AptxLlCodec.cpp)
# プロセス内のレイアウトが一度だけ確定するため、旧 ABI は別に実行する。
add_test(NAME AptxLlLegacyTest COMMAND AptxLlCodecTest legacy)
target_sources(SinkCodecTest PRIVATE ${native_dir}/AptxLlCodec.cpp ${native_dir}/AptxAdaptiveCodec.cpp
    ${native_dir}/ElfScanner.cpp ${native_dir}/Lhdcv5RuntimePatch.cpp)
target_include_directories(SinkCodecTest PRIVATE ${JNI_INCLUDE_DIRS})
target_sources(AacSinkDecoderTest PRIVATE ${native_dir}/AacSinkDecoder.cpp)
target_include_directories(AacSinkDecoderTest PRIVATE fakes)
# 手元に検証対象がある場合だけ、読み取り専用の実機照合を追加する。
if(GCT_S26_JNI)
    add_test(NAME Lhdcv5SnapdragonTest COMMAND Lhdcv5RuntimePatchTest "${GCT_S26_JNI}")
endif()
# 各世代の libbluetooth_jni.so はセミコロン区切りで複数指定できる。
foreach(version IN ITEMS 70 80 85 90)
    set(index 0)
    foreach(image IN LISTS GCT_ONEUI_${version}_JNI)
        math(EXPR index "${index} + 1")
        add_test(NAME PlaybackOneUi${version}_${index} COMMAND Lhdcv5RuntimePatchTest "${image}" ${version})
    endforeach()
endforeach()

# 実際のエンコーダーを使い、生成物をテストのビルドディレクトリに閉じ込める。
find_program(CARGO cargo HINTS "$ENV{HOME}/.cargo/bin" REQUIRED)
set(lhdc_dir "${CMAKE_CURRENT_SOURCE_DIR}/${native_dir}/third_party/lhdcv5")
set(rust_archive "${CMAKE_BINARY_DIR}/rust/release/liblhdcv5_encoder_rust.a")
file(GLOB_RECURSE rust_sources CONFIGURE_DEPENDS "${lhdc_dir}/src/*.rs")
add_custom_command(OUTPUT "${rust_archive}"
    COMMAND "${CARGO}" build --offline --release --locked --target-dir "${CMAKE_BINARY_DIR}/rust"
    WORKING_DIRECTORY "${lhdc_dir}"
    DEPENDS ${rust_sources} "${lhdc_dir}/Cargo.toml" "${lhdc_dir}/Cargo.lock" "${lhdc_dir}/.cargo/config.toml"
    VERBATIM)
add_custom_target(lhdc_rust DEPENDS "${rust_archive}")
add_library(lhdc_sw STATIC ${native_dir}/Lhdcv5SoftwareCodec.cpp ${lhdc_dir}/src/lhdcv5BT_enc.c)
add_dependencies(lhdc_sw lhdc_rust)
target_include_directories(lhdc_sw PRIVATE ${lhdc_dir}/include)
target_compile_features(lhdc_sw PRIVATE cxx_std_20)
target_compile_options(lhdc_sw PRIVATE "$<$<COMPILE_LANGUAGE:CXX>:-Wall;-Wextra;-Werror>")
target_link_libraries(lhdc_sw PUBLIC "${rust_archive}" ${CMAKE_DL_LIBS})
target_link_libraries(SinkCodecTest PRIVATE lhdc_sw)
target_include_directories(Lhdcv5SoftwareCodecTest PRIVATE ${lhdc_dir}/include)
target_link_libraries(Lhdcv5SoftwareCodecTest PRIVATE lhdc_sw)
