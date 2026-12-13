#!/system/bin/sh
# 起動元のシェルに依存せず、KernelSU または Magisk の resetprop を使えるようにする。
PATH="/data/adb/ksu/bin:/data/adb/magisk:$PATH"
MODDIR=${0%/*}
stock=/vendor/lib64/libbluetooth_audio_session_aidl.so
target="$MODDIR/system$stock"
# マウントに失敗した場合は Bluetooth 側で有効と判定させない。
if [ -f "$target" ] && cmp -s "$stock" "$target" &&
   resetprop persist.vendor.qcom.bluetooth.aptxadaptiver2_1_support true; then
    resetprop persist.vendor.qcom.bluetooth.aptxadaptiver2_2_support true || true
    resetprop debug.galaxycodectools.aptx_ad_hal 1
else
    resetprop debug.galaxycodectools.aptx_ad_hal 0
fi
