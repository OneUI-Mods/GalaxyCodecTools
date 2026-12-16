#!/system/bin/sh
[ "$ARCH" = arm64 ] || abort "! This module requires arm64."
vendor_build_id() {
    fingerprint=$(getprop ro.vendor.build.fingerprint | tr -d '\r\n')
    if [ -n "$fingerprint" ]; then
        printf '%s' "$fingerprint"
    else
        getprop ro.build.fingerprint | tr -d '\r\n'
    fi
}

stock=/vendor/lib64/libbluetooth_audio_session_aidl.so
target="$MODPATH/system$stock"
patcher="$MODPATH/bin/patch_bt_audio_hal"
[ -f "$stock" ] || abort "! Bluetooth Audio AIDL HAL was not found."
mkdir -p "${target%/*}" || abort "! Cannot create module directory."
chmod 0755 "$patcher" || abort "! Cannot prepare patcher."
err=$("$patcher" "$stock" "$target" 2>&1) || {
    [ -n "$err" ] && ui_print "! $err"
    abort "! Unsupported Bluetooth Audio AIDL HAL. Stock HAL unchanged."
}
if "$patcher" --verify-only "$stock" >/dev/null 2>&1; then
    # 上書き時はマウント中の HAL と異なるハッシュだけを旧版から引き継ぐ。
    prev_sha=/data/adb/modules/galaxy_codec_tools_aptx_adaptive/stock.sha256
    mounted_sha=$(sha256sum "$stock") || abort "! Cannot hash mounted HAL."
    if [ -f "$prev_sha" ] && saved_sha=$(cat "$prev_sha") && [ -n "$saved_sha" ] &&
       [ "${saved_sha%%[[:space:]]*}" != "${mounted_sha%%[[:space:]]*}" ]; then
        if [ "$prev_sha" != "$MODPATH/stock.sha256" ]; then
            cp "$prev_sha" "$MODPATH/stock.sha256" || abort "! Cannot preserve stock HAL hash."
        fi
    else
        rm -f "$MODPATH/stock.sha256" || abort "! Cannot clear stale HAL hash."
    fi
else
    sha256sum "$stock" > "$MODPATH/stock.sha256" || abort "! Cannot hash stock HAL."
fi
vendor_fp=$(vendor_build_id)
if [ -n "$vendor_fp" ]; then
    printf '%s\n' "$vendor_fp" > "$MODPATH/stock.build" || abort "! Cannot save vendor build."
fi
set_perm "$target" 0 0 0644 u:object_r:vendor_file:s0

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
        ui_print "! WARNING: No mount metamodule (e.g. Hybrid Mount) detected."
        ui_print "! On metamodule-based KernelSU, /vendor/lib64 will not be mounted without Hybrid Mount."
    fi
fi
ui_print "- Perform a full reboot (not a soft reboot) to apply the patched HAL."
