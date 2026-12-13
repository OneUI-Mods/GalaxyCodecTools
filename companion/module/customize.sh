#!/system/bin/sh
[ "$ARCH" = arm64 ] || abort "! This module requires arm64."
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
sha256sum "$stock" > "$MODPATH/stock.sha256" || abort "! Cannot hash stock HAL."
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
