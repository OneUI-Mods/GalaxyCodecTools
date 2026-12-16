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
else
    sed 's/^stock:/patched:/' "$1" > "$2"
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
chmod +x "$root"/bin/*
abort() { echo "$*" >&2; exit 1; }
set_perm() { :; }
ui_print() { :; }
run_module() {
    "$shell" "$MODPATH/$1.sh"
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
echo "$shell OK"
