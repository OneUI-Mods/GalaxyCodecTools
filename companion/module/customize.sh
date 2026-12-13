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
