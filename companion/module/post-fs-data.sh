#!/system/bin/sh
# 起動元のシェルに依存せず、KernelSU・APatch・Magisk の resetprop を使えるようにする。
PATH="/data/adb/ksu/bin:/data/adb/ap/bin:/data/adb/magisk:$PATH"
MODDIR=${0%/*}
vendor_build_id() {
    fingerprint=$(getprop ro.vendor.build.fingerprint | tr -d '\r\n')
    if [ -n "$fingerprint" ]; then
        printf '%s' "$fingerprint"
    else
        getprop ro.build.fingerprint | tr -d '\r\n'
    fi
}

stock=/vendor/lib64/libbluetooth_audio_session_aidl.so
target="$MODDIR/system$stock"
patcher="$MODDIR/bin/codec_patcher"
log=/data/adb/galaxy_codec_tools_aptx_ad.log
if [ -f "$log" ] && [ "$(wc -c < "$log" | tr -d '[:space:]')" -ge 65536 ]; then
    mv -f "$log" "$log.prev"
fi
exec >> "$log" 2>&1

MOD_VER_CODE=$(sed -n 's/^versionCode=//p' "$MODDIR/module.prop" | tr -dc '0-9')
if [ -n "$MOD_VER_CODE" ]; then
    resetprop -n debug.galaxycodectools.aptx_ad_hal_ver "$MOD_VER_CODE" || true
fi

prepare_hal() (
    fallback() {
        rm -f "$target" "$MODDIR/stock.sha256.tmp" "$MODDIR/stock.build.tmp"
        resetprop -n debug.galaxycodectools.aptx_ad_hal 0 || true
        resetprop -n debug.galaxycodectools.aptx_ad_hal_state patch_failed || true
        exit 0
    }

    [ -f "$stock" ] || fallback
    vendor_fp=$(vendor_build_id)
    if "$patcher" audio-hal --is-patched "$stock" >/dev/null 2>&1; then
        # マウント済みの HAL を純正として記録せず、旧版が誤記録したハッシュだけを消す。
        if [ -f "$MODDIR/stock.sha256" ]; then
            mounted_sha=$(sha256sum "$stock") || fallback
            # sha256sum の出力形式やファイル名に左右されないよう、先頭の値を比較する。
            saved_sha=$(cat "$MODDIR/stock.sha256") || fallback
            if [ "${saved_sha%%[[:space:]]*}" = "${mounted_sha%%[[:space:]]*}" ]; then
                rm -f "$MODDIR/stock.sha256" || fallback
            fi
        fi
        # 先行マウントで純正ファイルが隠れている場合はビルド識別子で更新を検出する。
        if [ -n "$vendor_fp" ]; then
            if [ -f "$MODDIR/stock.build" ]; then
                saved_build=$(cat "$MODDIR/stock.build") || fallback
                if [ -n "$saved_build" ] && [ "$saved_build" != "$vendor_fp" ]; then
                    echo "HAL の先行マウント中にビルドが変わったため置換を解除します [vendor build changed ($saved_build -> $vendor_fp)]"
                    rm -f "$MODDIR/stock.sha256" "$MODDIR/stock.build"
                    fallback
                fi
            else
                printf '%s\n' "$vendor_fp" > "$MODDIR/stock.build" || fallback
            fi
        fi
        echo "HAL の先行マウントを検出したため純正ハッシュを維持します"
        if ! "$patcher" audio-hal --verify-only "$target" >/dev/null 2>&1; then
            "$patcher" audio-hal "$stock" "$target" || fallback
        fi
    else
        # マウント前に純正 HAL の更新と置換ファイルの破損を検出する。
        sha256sum "$stock" > "$MODDIR/stock.sha256.tmp" || fallback
        if ! cmp -s "$MODDIR/stock.sha256.tmp" "$MODDIR/stock.sha256" ||
           ! "$patcher" audio-hal --verify-only "$target" >/dev/null 2>&1; then
            "$patcher" audio-hal "$stock" "$target" || fallback
        fi
        mv -f "$MODDIR/stock.sha256.tmp" "$MODDIR/stock.sha256" || fallback
        if [ -n "$vendor_fp" ]; then
            printf '%s\n' "$vendor_fp" > "$MODDIR/stock.build.tmp" || fallback
            mv -f "$MODDIR/stock.build.tmp" "$MODDIR/stock.build" || fallback
        fi
    fi
    chmod 0644 "$target" || fallback
    chcon u:object_r:vendor_file:s0 "$target" || fallback
    resetprop -n persist.vendor.qcom.bluetooth.aptxadaptiver2_1_support true || fallback
    # R2.2 を有効にできない端末でも、R2.1 は引き続き利用する。
    resetprop -n persist.vendor.qcom.bluetooth.aptxadaptiver2_2_support true || true
    resetprop -n debug.galaxycodectools.aptx_ad_hal 1 || fallback
    resetprop -n debug.galaxycodectools.aptx_ad_hal_state pending_mount || true
)

prepare_apm() (
    . "$MODDIR/apm.sh"
    apm_post
)

prepare_qhs() (
    . "$MODDIR/qhs.sh"
    qhs_post
)

prepare_hal || true
prepare_apm || true
prepare_qhs || true
