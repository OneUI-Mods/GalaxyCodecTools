#!/system/bin/sh
# 起動元のシェルに依存せず、KernelSU または Magisk の resetprop を使えるようにする。
PATH="/data/adb/ksu/bin:/data/adb/magisk:$PATH"
MODDIR=${0%/*}
stock=/vendor/lib64/libbluetooth_audio_session_aidl.so
target="$MODDIR/system$stock"
patcher="$MODDIR/bin/patch_bt_audio_hal"
exec >> /data/adb/galaxy_codec_tools_aptx_ad.log 2>&1

MOD_VER_CODE=$(sed -n 's/^versionCode=//p' "$MODDIR/module.prop" | tr -dc '0-9')
if [ -n "$MOD_VER_CODE" ]; then
    resetprop -n debug.galaxycodectools.aptx_ad_hal_ver "$MOD_VER_CODE" || true
fi

fallback() {
    rm -f "$target" "$MODDIR/stock.sha256.tmp"
    resetprop -n debug.galaxycodectools.aptx_ad_hal 0
    resetprop -n debug.galaxycodectools.aptx_ad_hal_state patch_failed || true
    exit 0
}

# マウント前に旧版の置換ファイルと破損したファイルを除外する。
sha256sum "$stock" > "$MODDIR/stock.sha256.tmp" || fallback
if ! cmp -s "$MODDIR/stock.sha256.tmp" "$MODDIR/stock.sha256" ||
   ! "$patcher" --verify-only "$target"; then
    "$patcher" "$stock" "$target" || fallback
fi
mv -f "$MODDIR/stock.sha256.tmp" "$MODDIR/stock.sha256" || fallback
chmod 0644 "$target" || fallback
chcon u:object_r:vendor_file:s0 "$target" || fallback
resetprop -n persist.vendor.qcom.bluetooth.aptxadaptiver2_1_support true || fallback
# R2.2 を有効にできない端末でも、R2.1 は引き続き利用する。
resetprop -n persist.vendor.qcom.bluetooth.aptxadaptiver2_2_support true || true
resetprop -n debug.galaxycodectools.aptx_ad_hal 1 || fallback
resetprop -n debug.galaxycodectools.aptx_ad_hal_state pending_mount || true
