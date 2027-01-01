#!/system/bin/sh
# 通常のモジュール更新領域と分け、次の起動まで bind 元を保持する。
PATH="/data/adb/ksu/bin:/data/adb/ap/bin:/data/adb/magisk:$PATH"
umask 077
MODDIR=${0%/*}
LIVE_DIR=${GALAXY_CODEC_LIVE_DIR:-/data/adb/galaxy_codec_tools_live}
if [ -z "${GALAXY_CODEC_LIVE_DIR:-}" ] && ! mkdir -p "$LIVE_DIR" 2>/dev/null; then
    LIVE_DIR=/data/local/tmp/galaxy_codec_tools_live
fi
[ ! -L "$LIVE_DIR" ] && mkdir -p "$LIVE_DIR" || exit 1
# 実機では root、非 root のテストでは実行ユーザーの所有に限定する。
live_uid=$(id -u) || exit 1
live_owner=$(stat -c '%u' "$LIVE_DIR" 2>/dev/null || stat -f '%u' "$LIVE_DIR" 2>/dev/null) || exit 1
[ "$live_owner" = "$live_uid" ] || exit 1
# 同時実行による二重のマウントや、他の処理の一時ファイルの置換を防ぐ。
mkdir "$LIVE_DIR/.lock" 2>/dev/null || { echo "ライブ適用のロックを取得できません" >&2; exit 1; }
prepared="$LIVE_DIR/.prepared.$$"
trap 'rm -f "$prepared"; rmdir "$LIVE_DIR/.lock"' EXIT
trap 'exit 1' HUP INT TERM
. "$MODDIR/audio.sh" || exit 1
. "$MODDIR/apm.sh" || exit 1
. "$MODDIR/qhs.sh" || exit 1
SLEEP_SEC=${GALAXY_CODEC_SLEEP:-1}

prop_set() {
    if command -v resetprop >/dev/null 2>&1; then
        resetprop -n "$1" "$2"
    elif [ "${1#persist.}" != "$1" ]; then
        # setprop で永続化しない。既に有効ならそのまま使用する。
        [ "$(getprop "$1" | tr -d '\r\n')" = "$2" ]
    elif [ -x /system/bin/setprop ]; then
        /system/bin/setprop "$1" "$2"
    else
        setprop "$1" "$2"
    fi
}

# 実行中のプロセスが参照する inode は書き換えず、検証済みの新しいファイルだけを公開する。
prepare_file() {
    [ ! -L "$prepared" ] && [ ! -L "$3" ] && [ ! -d "$3" ] &&
        run_in_init_ns "$patcher" "$1" "$2" "$prepared" &&
        chmod 0644 "$prepared" && chcon "$4" "$prepared" &&
        "$patcher" "$1" --verify-only "$prepared"
}

apply_audio() {
    target="$LIVE_DIR/$library"
    bind_mounted=0
    audio_error=mount_failed
    if file_mount "$stock" "$target"; then
        detach_file "$stock" "$target" || return 1
    fi
    audio_error=patch_failed
    prepare_file "$patch_command" "$stock" "$target" "$1" && mv -f "$prepared" "$target" || return 1
    audio_error=mount_failed
    if ! run_in_init_ns cmp -s "$stock" "$target"; then
        run_in_init_ns mount -o bind "$target" "$stock" || return 1
        bind_mounted=1
    fi
    verify_mount || return 1
    if [ "$patch_command" = audio-hal ]; then
        prop_set persist.vendor.qcom.bluetooth.aptxadaptiver2_1_support true || return 1
        # R2.2 の設定に対応しない端末でも、起動時と同様に R2.1 を有効にする。
        prop_set persist.vendor.qcom.bluetooth.aptxadaptiver2_2_support true || true
    fi
    # 再起動対象の診断ログを標準出力の結果マーカーと分ける。
    verify_processes >&2 && verify_mount || return 1
    case "$proc_state" in verified|restarted_verified|not_running) ;; *) return 1 ;; esac
    prop_set "debug.galaxycodectools.${audio_key}_proc" "live_$proc_state" &&
        prop_set "debug.galaxycodectools.${audio_key}_state" active &&
        prop_set "debug.galaxycodectools.$audio_key" 1
}

audio_failed() {
    if [ "$bind_mounted" = 1 ]; then
        detach_file "$stock" "$target" || echo "$library の bind を解除できません" >&2
    fi
    prop_set "debug.galaxycodectools.$audio_key" 0
    prop_set "debug.galaxycodectools.${audio_key}_state" "$audio_error"
    prop_set "debug.galaxycodectools.${audio_key}_proc" none
}

# 結果マーカーだけを標準出力に残し、失敗した処理と対象を標準エラーに記録する。
qhs_error() {
    echo "QHS $1 failed${2:+ ($2)}" >&2
}

publish_qhs() {
    prop_set debug.galaxycodectools.qhs_nvm_file "${qhs_name:-none}" &&
        prop_set debug.galaxycodectools.qhs_nvm_state "$1" &&
        prop_set debug.galaxycodectools.qhs_nvm "$2" || { qhs_error publish_qhs "$1"; return 1; }
}

clear_qhs() {
    [ -d /data/adb ] || return 0
    rm -f "$qhs_flag" "$qhs_pending" &&
        qhs_clear_overlay "$qhs_current" && qhs_clear_overlay "$qhs_update" ||
        { qhs_error clear_qhs; return 1; }
}

stage_qhs() (
    umask 022
    MODDIR=$1
    qhs_overlay="$MODDIR/system/vendor/firmware"
    qhs_target="$qhs_overlay/$qhs_name"
    qhs_stage >&2 && cmp -s "$qhs_target" "$2"
)

persist_qhs() {
    qhs_save "$LIVE_DIR/qhs_nvm.name" "$qhs_name" || { qhs_error persist_qhs "$LIVE_DIR"; return 1; }
    [ -d /data/adb ] || return 0
    for module in "$qhs_update" "$qhs_current"; do
        [ -d "$module" ] || continue
        # 初回起動前は更新印と module.prop だけの現行側を飛ばす。起動済みの旧版があれば両側に保存する。
        if [ -d "$qhs_update" ] && [ "$module" = "$qhs_current" ] &&
           [ -e "$qhs_current/update" ] && [ ! -f "$qhs_current/qhs.sh" ]; then
            continue
        fi
        stage_qhs "$module" "$1" || { qhs_error persist_qhs "$module"; return 1; }
    done
    qhs_save "$qhs_cache" "$qhs_name" && rm -f "$qhs_pending" && qhs_save "$qhs_flag" 1 ||
        { qhs_error persist_qhs; return 1; }
}

resolve_qhs() {
    qhs_resolve && { [ -z "$1" ] || [ "$1" = "$qhs_name" ]; } || {
        echo GCT_QHS_UNRESOLVED
        return 1
    }
    # NVM 名を作業領域のスクリプトや管理ファイルと衝突させない。
    case "$qhs_name" in
        *.sh|module.prop|bin|qhs_nvm.name|qhs_nvm.name.tmp) echo GCT_QHS_UNRESOLVED; return 1 ;;
    esac
    qhs_source && { [ "$use_ns" = 0 ] || run_in_init_ns "$patcher" bt-nvm --check-compatible "$qhs_stock"; } || {
        echo GCT_QHS_INCOMPATIBLE
        return 1
    }
    qhs_target="$LIVE_DIR/$qhs_name"
}

rollback_qhs() {
    if [ -n "${2:-}" ]; then qhs_error "$2" "$qhs_stock"; fi
    # 下層のマウントを残し、今回追加した bind だけを戻す。
    restored=1
    if [ "$qhs_bind" = 1 ]; then
        detach_file "$qhs_stock" "$qhs_target" || { qhs_error detach_file "$qhs_stock"; restored=0; }
    fi
    clear_qhs || restored=0
    bt_resume || { qhs_error bt_resume; restored=0; }
    publish_qhs "$1" 0 || restored=0
    if [ "$restored" = 1 ] && [ "$1" = bt_failed ]; then
        echo GCT_QHS_BT_FAILED
    fi
    return 1
}

live_qhs_on() {
    resolve_qhs "$1" || return 1
    # 同一の bind があれば、その参照元を上書きせず、永続設定だけを同期する。
    if qhs_verify_mount >/dev/null 2>&1; then
        persist_qhs "$qhs_target" && publish_qhs active 1
        return
    fi
    prepare_file bt-nvm "$qhs_stock" "$qhs_target" u:object_r:vendor_firmware_file:s0 ||
        { qhs_error prepare_file "$qhs_stock"; return 1; }
    persist_qhs "$prepared" || { clear_qhs; return 1; }
    if run_in_init_ns cmp -s "$qhs_stock" "$prepared"; then
        mv -f "$prepared" "$qhs_target" || { qhs_error mv "$qhs_target"; return 1; }
        publish_qhs active 1
        return
    fi

    bt_pause
    # 先にファイルを差し替えると、mountinfo の参照元に削除済みの印が付いてしまう。
    if file_mount "$qhs_stock" "$qhs_target"; then
        detach_file "$qhs_stock" "$qhs_target" || { rollback_qhs mount_failed detach_file; return 1; }
    fi
    mv -f "$prepared" "$qhs_target" || { rollback_qhs mount_failed mv; return 1; }
    run_in_init_ns mount -o bind "$qhs_target" "$qhs_stock" ||
        { rollback_qhs mount_failed "bind mount"; return 1; }
    qhs_bind=1
    qhs_verify_mount || { rollback_qhs mount_failed "mount verification"; return 1; }
    if ! qhs_resume_and_check; then
        rollback_qhs bt_failed
        return 1
    fi
    publish_qhs active 1
}

live_qhs_off() {
    # 次回起動用のファイルを消す前に、init が現在参照しているファイルを判定する。
    if ! resolve_qhs "" >/dev/null; then
        clear_qhs || return 1
        # 未適用なら、Bluetooth がオフで NVM 名が不明でも予約の解除だけで完了する。
        if [ "$(getprop debug.galaxycodectools.qhs_nvm 2>/dev/null | tr -d '\r\n')" != 1 ]; then
            qhs_name=none
            publish_qhs disabled 0 && echo GCT_LIVE_APPLIED
            return
        fi
        echo GCT_QHS_UNRESOLVED
        return 1
    fi
    if file_mount "$qhs_stock"; then
        # Magic Mount の空ファイルを露出させず、次回起動で純正に戻す。
        if parent_tmpfs "$qhs_stock"; then
            clear_qhs || return 1
            echo GCT_NEEDS_REBOOT
            return 0
        fi
        set -- "$qhs_stock"
    elif file_mount "$qhs_stock" "$qhs_target"; then
        set -- "$qhs_stock" "$qhs_target"
    else
        set --
    fi
    if [ "$#" -gt 0 ]; then
        bt_pause
        if ! detach_file "$@"; then
            qhs_error detach_file "$qhs_stock"
            bt_resume || qhs_error bt_resume
            return 1
        fi
        bt_resume || { qhs_error bt_resume; return 1; }
        run_in_init_ns "$patcher" bt-nvm --check-compatible "$qhs_stock" ||
            { qhs_error "compatibility check" "$qhs_stock"; return 1; }
    fi
    # 解除や互換性確認が失敗した場合は、次回起動の有効化設定を維持する。
    if run_in_init_ns "$patcher" bt-nvm --is-patched "$qhs_stock" >/dev/null 2>&1; then
        clear_qhs || return 1
        echo GCT_NEEDS_REBOOT
        return 0
    fi
    clear_qhs || return 1
    publish_qhs disabled 0 && echo GCT_LIVE_APPLIED
}

# init 側を確認できない場合は、現在の名前空間で検証し次回起動用の設定だけを更新する。
stage_qhs_change() {
    case "$1" in
        qhs-on)
            resolve_qhs "${2:-}" || return 1
            prepare_file bt-nvm "$qhs_stock" "$qhs_target" u:object_r:vendor_firmware_file:s0 ||
                { qhs_error prepare_file "$qhs_stock"; return 1; }
            persist_qhs "$prepared" || { rm -f "$prepared"; return 1; }
            rm -f "$prepared" || return 1 ;;
        qhs-off) clear_qhs || return 1 ;;
        *) return 1 ;;
    esac
    echo GCT_NEEDS_REBOOT
}

apply_all() {
    applied=0
    refresh_bt=0
    select_audio_hal "$MODDIR"
    audio_key=aptx_ad_hal
    sbc=0
    if apply_audio u:object_r:vendor_file:s0; then
        applied=1
        if [ "$bind_mounted" = 1 ] || [ "$proc_state" = restarted_verified ]; then refresh_bt=1; fi
        "$patcher" audio-hal --verify-sbc "$target" >/dev/null 2>&1 && sbc=1
    else
        audio_failed
    fi
    prop_set debug.galaxycodectools.sbc_xq_hal "$sbc" || true

    library=libaudiopolicymanagerdefault.so
    stock=${GALAXY_CODEC_APM_STOCK:-/system/lib64/libaudiopolicymanagerdefault.so}
    process_name=audioserver
    patch_command=audio-policy
    audio_key=apm_fast_switch
    if apply_audio "$apm_context"; then applied=1; else audio_failed; fi
    [ "$applied" = 1 ] || return 1
    version=$(sed -n 's/^versionCode=//p' "$MODDIR/module.prop")
    case "$version" in ''|*[!0-9]*) return 1 ;; esac
    prop_set debug.galaxycodectools.aptx_ad_hal_ver "$version" || return 1

    # QHS の失敗だけで検証済みの HAL / APM を再起動待ちにしない。
    if qhs_enabled; then
        if live_qhs_on ""; then
            echo GCT_QHS_ACTIVE
        else
            echo "QHS の即時適用に失敗しました" >&2
        fi
    fi
    if [ "$refresh_bt" = 1 ] && [ "$bt_cycled" = 0 ]; then
        restart_running com.android.bluetooth || return 1
    fi
    echo GCT_LIVE_APPLIED
}

select_init_ns
if [ "$use_ns" != 1 ] && ! apm_same_ns; then
    if [ -d "$qhs_update" ] || [ -d "$qhs_current" ]; then
        case "${1:-}" in
            qhs-on|qhs-off) stage_qhs_change "$@"; exit $? ;;
        esac
    fi
    echo "init のマウント名前空間を確認できません" >&2
    exit 1
fi

case "${1:-}" in
    apply) apply_all ;;
    qhs-on) live_qhs_on "${2:-}" && echo GCT_LIVE_APPLIED ;;
    qhs-off) live_qhs_off ;;
    *) echo "使い方：live_apply.sh apply | qhs-on [対象名] | qhs-off" >&2; exit 2 ;;
esac
