#!/system/bin/sh
PATH="/data/adb/ksu/bin:/data/adb/ap/bin:/data/adb/magisk:$PATH"
# 旧版で永続化された値も含め、対象の二つだけを取り除く。
if command -v resetprop >/dev/null 2>&1; then
    for key in persist.vendor.qcom.bluetooth.aptxadaptiver2_1_support \
               persist.vendor.qcom.bluetooth.aptxadaptiver2_2_support; do
        resetprop -p --delete "$key" || resetprop --delete "$key" || true
    done
fi
for live_dir in /data/adb/galaxy_codec_tools_live /data/local/tmp/galaxy_codec_tools_live; do
    if [ -d "$live_dir" ] && [ ! -L "$live_dir" ]; then
        rm -rf "$live_dir"
    fi
done
rm -f /data/adb/galaxy_codec_tools_aptx_ad.log /data/adb/galaxy_codec_tools_aptx_ad.log.prev
rm -f /data/adb/galaxy_codec_tools_qhs_enabled /data/adb/galaxy_codec_tools_qhs_nvm.name \
    /data/adb/galaxy_codec_tools_qhs_boot_pending
# パッチ生成中に起動が中断された場合の一時ファイルもモジュール内だけで掃除する。
MODDIR=${0%/*}
if [ -f "$MODDIR/apm.sh" ] && [ ! -L "$MODDIR" ]; then
    rm -f "$MODDIR/apm_prepared" "$MODDIR/apm_prepared."?????? \
        "$MODDIR/apm_stock.sha256.tmp" "$MODDIR/apm_stock.build.tmp"
fi
