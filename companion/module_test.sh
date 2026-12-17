#!/bin/sh
# 一時ディレクトリ内で先行マウントと純正 HAL の更新を再現する。
set -eu
if [ "$#" -eq 0 ]; then
    sh "$0" sh
    dash "$0" dash
    exit 0
fi
shell=$1
cd "$(dirname "$0")"
root=$(mktemp -d)
trap 'rm -rf "$root"' EXIT
export root GALAXY_CODEC_PROC="$root/proc" GALAXY_CODEC_SLEEP=0
mkdir -p "$GALAXY_CODEC_PROC"
export MODPATH="$root/module" ARCH=arm64 PATH="$root/bin:$PATH"
export props="$root/props" vendor_fp_mock=vendor1 system_fp_mock=system1
mkdir -p "$MODPATH/bin" "$root/bin" "$root/adb/ksu"
cp module/module.prop "$MODPATH/"
for script in customize post-fs-data service; do
    sed -e "s|/data/adb|$root/adb|g" \
        -e "s|^stock=.*|stock=$root/stock|" \
        -e 's|system\$stock|system/target|' "module/$script.sh" > "$MODPATH/$script.sh"
done
cat > "$MODPATH/bin/patch_bt_audio_hal" <<'PATCH'
#!/bin/sh
if [ "$1" = --verify-only ]; then
    grep -q '^patched:' "$2"
elif [ "$1" = --is-patched ]; then
    grep -Eq '^(old|patched):' "$2"
else
    sed -E 's/^(stock|old):/patched:/' "$1" > "$2"
fi
PATCH
cat > "$root/bin/getprop" <<'PROP'
#!/bin/sh
case "$1" in
    ro.vendor.build.fingerprint) printf '%s\r\n' "$vendor_fp_mock" ;;
    ro.build.fingerprint) printf '%s\r\n' "$system_fp_mock" ;;
esac
PROP
cat > "$root/bin/resetprop" <<'RESET'
#!/bin/sh
if [ "$1" = -n ]; then shift; fi
printf '%s\n' "$2" > "$props.$1"
RESET
printf '#!/bin/sh\nexit 0\n' > "$root/bin/chcon"
cat > "$root/bin/pidof" <<'PID'
#!/bin/sh
[ "$1" = audiohalservice.qti ] && [ -d "$GALAXY_CODEC_PROC/101" ] && echo 101
PID
cat > "$root/bin/kill" <<'KILL'
#!/bin/sh
set -eu
echo "$1" >> "$root/kills"
[ "$1" = 101 ] || exit 1
rm -rf "$GALAXY_CODEC_PROC/101"
if [ -d "$root/restarted" ]; then mv "$root/restarted" "$GALAXY_CODEC_PROC/202"; fi
KILL
cat > "$root/bin/nsenter" <<'NS'
#!/bin/sh
[ "$1 $2 $3 $4" = "-t 1 -m --" ] || exit 1
shift 4
[ ! -f "$root/no_ns" ] || exit 1
case "$1" in
    true) exit 0 ;;
    mount)
        [ "$2 $3" = "-o bind" ] && [ "$5" = "$root/stock" ] || exit 1
        echo bind >> "$root/binds"
        [ ! -f "$root/bind_failed" ] || exit 1
        cp "$4" "$root/init_stock" ;;
    cmp) cmp -s "$root/init_stock" "$4" ;;
    */patch_bt_audio_hal) "$1" --verify-only "$root/init_stock" ;;
    *) exit 1 ;;
esac
NS
touch "$root/no_ns"
chmod +x "$root"/bin/*
abort() { echo "$*" >&2; exit 1; }
set_perm() { :; }
ui_print() { :; }
run_module() {
    # 組み込みの kill より優先される関数でテスト用コマンドへ転送する。
    "$shell" -c 'kill() { "$root/bin/kill" "$@"; }; . "$0"' "$MODPATH/$1.sh"
}
check_state() {
    [ "$(cat "$props.debug.galaxycodectools.aptx_ad_hal")" = "$1" ]
    [ "$(cat "$props.debug.galaxycodectools.aptx_ad_hal_state")" = "$2" ]
}

hash="$MODPATH/stock.sha256"
build="$MODPATH/stock.build"
echo stock:1 > "$root/stock"
. "$MODPATH/customize.sh"
[ "$(cat "$build")" = vendor1 ]
[ "$(cat "$hash")" = "$(sha256sum "$stock")" ]
original=$(cat "$hash")

# aptX Adaptive だけの旧版がマウント中でも、導入時と起動時に純正のハッシュを保持する。
prev="$root/adb/modules/galaxy_codec_tools_aptx_adaptive"
mkdir -p "$prev"
cp "$hash" "$prev/stock.sha256"
echo old:1 > "$stock"
. "$MODPATH/customize.sh"
[ "$(cat "$hash")" = "$original" ]
[ "$(cat "$target")" = patched:1 ]
cp "$stock" "$target"
run_module post-fs-data
check_state 1 pending_mount
[ "$(cat "$hash")" = "$original" ]
[ "$(cat "$target")" = patched:1 ]
[ "$(cat "$stock")" = old:1 ]
cp "$target" "$stock"
run_module post-fs-data
[ "$(cat "$build")" = vendor1 ]
[ "$(cat "$hash")" = "$original" ]
cmp "$stock" "$target"
check_state 1 pending_mount
run_module service
check_state 1 active

# 旧版から移行する場合は汚染されたハッシュだけを破棄する。
rm "$build"
sha256sum "$stock" > "$hash"
run_module post-fs-data
[ ! -e "$hash" ]
[ "$(cat "$build")" = vendor1 ]
printf '%s\n' "$original" > "$hash"
vendor_fp_mock=vendor2
run_module post-fs-data
check_state 0 patch_failed
[ ! -e "$target" ]
[ ! -e "$hash" ]
[ ! -e "$build" ]
grep -q 'vendor build changed (vendor1 -> vendor2)' "$root/adb/galaxy_codec_tools_aptx_ad.log"
run_module service
check_state 0 patch_failed
[ "$(cat "$props.debug.galaxycodectools.aptx_ad_hal_proc")" = none ]

# 次回起動で純正 HAL が見えれば再生成し、以後の更新にも追随する。
echo stock:2 > "$stock"
run_module post-fs-data
check_state 1 pending_mount
[ "$(cat "$target")" = patched:2 ]
[ "$(cat "$hash")" = "$(sha256sum "$stock")" ]
[ "$(cat "$build")" = vendor2 ]
vendor_fp_mock=''
system_fp_mock=system3
echo stock:3 > "$stock"
run_module post-fs-data
[ "$(cat "$target")" = patched:3 ]
[ "$(cat "$hash")" = "$(sha256sum "$stock")" ]
[ "$(cat "$build")" = system3 ]
run_module service
check_state 0 no_metamodule
[ ! -e "$root/binds" ]

library=libbluetooth_audio_session_aidl.so
patched="$root/patched/$library"
original="$root/original/$library (deleted)"
mkdir -p "$root/patched" "$root/original"
cp "$target" "$patched"
cp "$stock" "$original"

mock_process() {
    mkdir -p "$1/map_files"
    echo "1000-2000 r--p 00000000 00:00 1 $2" > "$1/maps"
    echo audiohalservice.qti > "$1/comm"
    ln -s "$2" "$1/map_files/1000-2000"
}
check_process() {
    rm -f "$root/kills" "$root/binds" "$props.debug.galaxycodectools.aptx_ad_hal_proc"
    run_module service
    check_state "$1" "$2"
    [ "$(cat "$props.debug.galaxycodectools.aptx_ad_hal_proc")" = "$3" ]
    [ "$(cat "$root/kills" 2>/dev/null || true)" = "${4:-}" ]
    [ "$(cat "$root/binds" 2>/dev/null || true)" = "${5:-}" ]
    rm -rf "$GALAXY_CODEC_PROC"/[0-9]*
}

# メタモジュールなしでは名前空間を切り替えられても未マウントを救済しない。
rm "$root/no_ns"
cp "$stock" "$root/init_stock"
check_process 0 no_metamodule none
cp "$target" "$stock"
cp "$target" "$root/init_stock"
mock_process "$GALAXY_CODEC_PROC/101" "$patched"
rm "$GALAXY_CODEC_PROC/101/maps"
check_process 1 active verified

# 同じ PID を二重に終了せず、再起動後は maps だけから別名の実装を検出する。
mock_process "$GALAXY_CODEC_PROC/101" "$original"
mock_process "$root/restarted" "$patched"
mock_process "$GALAXY_CODEC_PROC/303" "$patched"
check_process 1 active restarted_verified 101
mock_process "$GALAXY_CODEC_PROC/101" "$original"
mock_process "$root/restarted" "$original"
check_process 0 mount_failed unpatched_in_proc 101
grep -q "proc_unpatched:" "$root/adb/galaxy_codec_tools_aptx_ad.log"

# 再起動先で読み取りが禁止されても未パッチと断定しない。
mock_process "$GALAXY_CODEC_PROC/101" "$original"
mock_process "$root/restarted" "$patched"
rm -rf "$root/restarted/map_files"
check_process 1 active unreadable 101
check_process 1 active not_running
mock_process "$GALAXY_CODEC_PROC/101" "$original"
rm -rf "$GALAXY_CODEC_PROC/101/map_files"
check_process 1 active unreadable
mock_process "$GALAXY_CODEC_PROC/101" "$root/missing/$library"
check_process 1 active unreadable

# 自シェルだけが置換済みの場合は init 側の再マウント後に一度だけ再起動する。
cp "$original" "$root/init_stock"
mock_process "$GALAXY_CODEC_PROC/101" "$original"
mock_process "$root/restarted" "$patched"
check_process 1 active bind_restarted_verified 101 bind
cp "$original" "$root/init_stock"
touch "$root/bind_failed"
check_process 0 mount_failed none "" bind
rm "$root/bind_failed"
mkdir "$root/adb/metamodule"
cp "$original" "$stock"
mock_process "$GALAXY_CODEC_PROC/101" "$patched"
check_process 1 active bind_verified "" bind
echo "$shell OK"
