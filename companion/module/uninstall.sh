#!/system/bin/sh
rm -f /data/adb/galaxy_codec_tools_aptx_ad.log /data/adb/galaxy_codec_tools_aptx_ad.log.prev
rm -f /data/adb/galaxy_codec_tools_qhs_enabled /data/adb/galaxy_codec_tools_qhs_nvm.name \
    /data/adb/galaxy_codec_tools_qhs_boot_pending
# パッチ生成中に起動が中断された場合の一時ファイルもモジュール内だけで掃除する。
MODDIR=${0%/*}
if [ -f "$MODDIR/apm.sh" ] && [ ! -L "$MODDIR" ]; then
    rm -f "$MODDIR/apm_prepared" "$MODDIR/apm_prepared."?????? \
        "$MODDIR/apm_stock.sha256.tmp" "$MODDIR/apm_stock.build.tmp"
fi
