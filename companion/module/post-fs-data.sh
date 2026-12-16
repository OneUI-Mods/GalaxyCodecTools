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
    resetprop -n debug.galaxycodectools.aptx_ad_hal_ver "$MOD_VER_CODE" || true
fi

fallback() {
    rm -f "$target" "$MODDIR/stock.sha256.tmp"
    resetprop -n debug.galaxycodectools.aptx_ad_hal 0 || true
    resetprop -n debug.galaxycodectools.aptx_ad_hal_state patch_failed || true
    exit 0
}

[ -f "$stock" ] || fallback
if "$patcher" --verify-only "$stock" >/dev/null 2>&1; then
    # マウント済みの HAL を純正として記録せず、旧版が誤記録したハッシュだけを消す。
    if [ -f "$MODDIR/stock.sha256" ]; then
        mounted_sha=$(sha256sum "$stock") || fallback
        # sha256sum の出力形式やファイル名に左右されないよう、先頭の値を比較する。
        saved_sha=$(cat "$MODDIR/stock.sha256") || fallback
        if [ "${saved_sha%%[[:space:]]*}" = "${mounted_sha%%[[:space:]]*}" ]; then
            rm -f "$MODDIR/stock.sha256" || fallback
        fi
    fi
    echo "post-fs-data: stock already patched (mounted); skipping stock hash update"
    if ! "$patcher" --verify-only "$target" >/dev/null 2>&1; then
        "$patcher" "$stock" "$target" || fallback
    fi
else
    # マウント前に純正 HAL の更新と置換ファイルの破損を検出する。
    sha256sum "$stock" > "$MODDIR/stock.sha256.tmp" || fallback
    if ! cmp -s "$MODDIR/stock.sha256.tmp" "$MODDIR/stock.sha256" ||
       ! "$patcher" --verify-only "$target" >/dev/null 2>&1; then
        "$patcher" "$stock" "$target" || fallback
    fi
    mv -f "$MODDIR/stock.sha256.tmp" "$MODDIR/stock.sha256" || fallback
fi
chmod 0644 "$target" || fallback
chcon u:object_r:vendor_file:s0 "$target" || fallback
resetprop -n persist.vendor.qcom.bluetooth.aptxadaptiver2_1_support true || fallback
# R2.2 を有効にできない端末でも、R2.1 は引き続き利用する。
resetprop -n persist.vendor.qcom.bluetooth.aptxadaptiver2_2_support true || true
resetprop -n debug.galaxycodectools.aptx_ad_hal 1 || fallback
resetprop -n debug.galaxycodectools.aptx_ad_hal_state pending_mount || true
