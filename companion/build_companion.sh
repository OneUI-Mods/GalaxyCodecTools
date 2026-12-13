#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
for ndk in "${ANDROID_NDK_HOME:-/nonexistent}" "${ANDROID_HOME:-/nonexistent}"/ndk/29.* "$HOME"/Library/Android/sdk/ndk/29.*; do
    for tools in "$ndk"/toolchains/llvm/prebuilt/*/bin; do
        compiler="$tools/aarch64-linux-android34-clang++"
        if [[ -x "$compiler" && -x "$tools/llvm-strip" ]]; then break 2; fi
    done
done
[[ -x "$compiler" ]] || { echo "Android NDK 29 が見つかりません" >&2; exit 1; }
stage=$(mktemp -d)
trap 'rm -rf "$stage"' EXIT
cp -R module "$stage/module"
mkdir -p "$stage/module/bin" ../artifacts
binary="$stage/module/bin/patch_bt_audio_hal"
"$compiler" -std=c++20 -O2 -Wall -Wextra -Werror -static-libstdc++ -Wl,-z,max-page-size=16384 \
    patcher/patch_bt_audio_hal.cpp -o "$binary"
"$tools/llvm-strip" "$binary"
chmod 0755 "$binary" "$stage"/module/*.sh
version=$(sed -n 's/^version=//p' module/module.prop)
(cd "$stage/module" && zip -Xq "$stage/companion.zip" module.prop *.sh bin/patch_bt_audio_hal)
mv "$stage/companion.zip" "../artifacts/GalaxyCodecTools-AptXAdaptive-Companion-$version.zip"
