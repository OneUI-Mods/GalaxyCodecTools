#!/system/bin/sh
[ "$ARCH" = arm64 ] || abort "! このモジュールには arm64 が必要です。"
vendor_build_id() {
    fingerprint=$(getprop ro.vendor.build.fingerprint | tr -d '\r\n')
    if [ -n "$fingerprint" ]; then
        printf '%s' "$fingerprint"
    else
        getprop ro.build.fingerprint | tr -d '\r\n'
    fi
}

. "$MODPATH/audio.sh" || abort "! 音声 HAL の共通処理を読み込めません。"
select_audio_hal "$MODPATH"
patcher="$MODPATH/bin/codec_patcher"
customize_hal() (
    hal_error() {
        ui_print "$1"
        exit 1
    }
    [ -f "$stock" ] || hal_error "! Bluetooth Audio AIDL HAL が見つかりません。"
    mkdir -p "${target%/*}" || hal_error "! モジュールのディレクトリを作成できません。"
    chmod 0755 "$patcher" || hal_error "! パッチャーを準備できません。"
    err=$("$patcher" audio-hal "$stock" "$target" 2>&1) || {
        [ -n "$err" ] && ui_print "! $err"
        hal_error "! 非対応の Bluetooth Audio AIDL HAL です。純正 HAL は変更していません。"
    }
    if "$patcher" audio-hal --is-patched "$stock" >/dev/null 2>&1; then
        # 上書き時はマウント中の HAL と異なるハッシュだけを旧版から引き継ぐ。
        prev_sha=/data/adb/modules/galaxy_codec_tools_aptx_adaptive/stock.sha256
        mounted_sha=$(sha256sum "$stock") || hal_error "! マウント中の HAL のハッシュを計算できません。"
        if [ -f "$prev_sha" ] && saved_sha=$(cat "$prev_sha") && [ -n "$saved_sha" ] &&
           [ "${saved_sha%%[[:space:]]*}" != "${mounted_sha%%[[:space:]]*}" ]; then
            if [ "$prev_sha" != "$MODPATH/stock.sha256" ]; then
                cp "$prev_sha" "$MODPATH/stock.sha256" || hal_error "! 純正 HAL のハッシュを引き継げません。"
            fi
        else
            rm -f "$MODPATH/stock.sha256" || hal_error "! 古い HAL のハッシュを削除できません。"
        fi
    else
        sha256sum "$stock" > "$MODPATH/stock.sha256" || hal_error "! 純正 HAL のハッシュを計算できません。"
    fi
    vendor_fp=$(vendor_build_id)
    if [ -n "$vendor_fp" ]; then
        printf '%s\n' "$vendor_fp" > "$MODPATH/stock.build" || hal_error "! ベンダービルドを保存できません。"
    fi
    set_perm "$target" 0 0 0644 u:object_r:vendor_file:s0
)

customize_apm() (
    MODDIR=$MODPATH
    . "$MODDIR/apm.sh"
    apm_customize
)

installed=0
if customize_hal; then
    installed=1
else
    rm -f "$target"
    rmdir "$MODPATH/system/vendor/lib64" "$MODPATH/system/vendor" "$MODPATH/system" 2>/dev/null || true
    ui_print "! Bluetooth Audio HAL のパッチを省略します。"
fi
if customize_apm; then
    installed=1
else
    ui_print "! kHz 高速切替用の APM パッチを省略します。"
fi
[ "$installed" = 1 ] || abort "! HAL と APM の両方を準備できませんでした。"

has_mount_metamodule() {
    [ -d /data/adb/metamodule ] && [ ! -e /data/adb/metamodule/disable ] &&
        [ ! -e /data/adb/metamodule/remove ] && return 0
    # 同じ再起動で有効になるインストール待ちのメタモジュールも含める。
    for prop in /data/adb/modules/*/module.prop /data/adb/modules_update/*/module.prop; do
        [ -f "$prop" ] || continue
        [ ! -e "${prop%/*}/disable" ] && [ ! -e "${prop%/*}/remove" ] || continue
        grep -Eq '^metamodule=(1|true)[[:space:]]*$' "$prop" && return 0
    done
    return 1
}

if [ "${KSU:-false}" = "true" ] || [ "${APATCH:-false}" = "true" ]; then
    if ! has_mount_metamodule; then
        ui_print "! Hybrid Mount などのマウント用メタモジュールが見つかりません。"
        ui_print "! メタモジュール方式の KernelSU ではライブラリのマウントに Hybrid Mount などが必要です。"
    fi
fi
ui_print "- パッチの適用には端末の通常再起動が必要です（ソフトリブート不可）。"

# QHS の失敗だけで既存の音声 HAL の導入を中断しない。
(
    MODDIR=$MODPATH
    . "$MODDIR/qhs.sh"
    qhs_customize
) || ui_print "! QHS 用 NVM を準備できません。純正の設定を使用します。"
