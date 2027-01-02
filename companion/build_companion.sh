#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
# 明示指定、Gradle と同じ NDK 29、NDK 30、その他のインストール済み版の順に探す。
mac_sdk="$HOME/Library/Android/sdk"
sdk="${ANDROID_HOME:-$mac_sdk}"
for ndk in "${ANDROID_NDK_HOME:-/nonexistent}" \
           "$sdk"/ndk/29.* "$mac_sdk"/ndk/29.* \
           "$sdk"/ndk/30.* "$mac_sdk"/ndk/30.* \
           "$sdk"/ndk/* "$mac_sdk"/ndk/*; do
    for tools in "$ndk"/toolchains/llvm/prebuilt/*/bin; do
        compiler="$tools/aarch64-linux-android34-clang++"
        if [[ -x "$compiler" && -x "$tools/llvm-strip" ]]; then break 2; fi
    done
done
if [[ ! -x "$compiler" || ! -x "$tools/llvm-strip" ]]; then
    echo "arm64 用コンパイラと llvm-strip を含む Android NDK が見つかりません。ANDROID_NDK_HOME または ANDROID_HOME を指定してください。" >&2
    exit 1
fi
stage=$(mktemp -d)
trap 'rm -rf "$stage"' EXIT
cp -R module "$stage/module"
mkdir -p "$stage/module/bin" ../artifacts
binary="$stage/module/bin/codec_patcher"
"$compiler" -std=c++20 -Os -ffunction-sections -fdata-sections \
    -Wall -Wextra -Werror -static-libstdc++ -Wl,--gc-sections -Wl,-z,max-page-size=16384 \
    patcher/{codec_patcher,patch_bt_audio_hal,patch_bt_nvm,patch_audio_policy}.cpp -o "$binary"
"$tools/llvm-strip" "$binary"
chmod 0755 "$binary"
chmod 0755 "$stage"/module/*.sh
version=$(sed -n 's/^version=//p' module/module.prop)
(cd "$stage/module" && zip -Xq "$stage/companion.zip" module.prop *.sh bin/codec_patcher)
mv "$stage/companion.zip" "../artifacts/GalaxyCodecTools-AptXAdaptive-Companion-$version.zip"
