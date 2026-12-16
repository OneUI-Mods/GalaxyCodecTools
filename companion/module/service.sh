#!/system/bin/sh
# 起動元のシェルに依存せず、KernelSU・APatch・Magisk の resetprop を使えるようにする。
PATH="/data/adb/ksu/bin:/data/adb/ap/bin:/data/adb/magisk:$PATH"
MODDIR=${0%/*}
stock=/vendor/lib64/libbluetooth_audio_session_aidl.so
target="$MODDIR/system$stock"
patcher="$MODDIR/bin/patch_bt_audio_hal"
log=/data/adb/galaxy_codec_tools_aptx_ad.log
if [ -f "$log" ] && [ "$(wc -c < "$log" | tr -d '[:space:]')" -ge 65536 ]; then
    mv -f "$log" "$log.prev"
fi
exec >> "$log" 2>&1

MOD_VER_CODE=$(sed -n 's/^versionCode=//p' "$MODDIR/module.prop" | tr -dc '0-9')
if [ -n "$MOD_VER_CODE" ]; then
    resetprop debug.galaxycodectools.aptx_ad_hal_ver "$MOD_VER_CODE" || true
fi

has_active_metamodule() {
    [ -d /data/adb/metamodule ] && [ ! -e /data/adb/metamodule/disable ] &&
        [ ! -e /data/adb/metamodule/remove ] && return 0
    # インストール待ちのメタモジュールはまだ有効ではない。
    for prop in /data/adb/modules/*/module.prop; do
        [ -f "$prop" ] || continue
        [ ! -e "${prop%/*}/disable" ] && [ ! -e "${prop%/*}/remove" ] || continue
        grep -Eq '^metamodule=(1|true)[[:space:]]*$' "$prop" && return 0
    done
    return 1
}

# マウントに失敗した場合は Bluetooth 側で有効と判定させない。
if [ -f "$target" ] && cmp -s "$stock" "$target" &&
   "$patcher" --verify-only "$stock" >/dev/null 2>&1 &&
   resetprop persist.vendor.qcom.bluetooth.aptxadaptiver2_1_support true; then
    resetprop persist.vendor.qcom.bluetooth.aptxadaptiver2_2_support true || true
    resetprop debug.galaxycodectools.aptx_ad_hal 1
    resetprop debug.galaxycodectools.aptx_ad_hal_state active || true
else
    resetprop debug.galaxycodectools.aptx_ad_hal 0
    if [ ! -f "$target" ] || ! "$patcher" --verify-only "$target" >/dev/null 2>&1; then
        echo "patch_failed: patched HAL missing or invalid"
        resetprop debug.galaxycodectools.aptx_ad_hal_state patch_failed || true
    elif { [ -d /data/adb/ksu ] || [ -d /data/adb/ap ]; } && ! has_active_metamodule; then
        echo "no_metamodule: no active mount metamodule"
        resetprop debug.galaxycodectools.aptx_ad_hal_state no_metamodule || true
    else
        echo "mount_failed: HAL verification or R2.1 setup failed"
        resetprop debug.galaxycodectools.aptx_ad_hal_state mount_failed || true
    fi
fi
