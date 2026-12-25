#!/system/bin/sh
# 導入・設定・起動の各処理で、同じ名前解決と検証を使う。呼び出し側のサブシェル内で読み込む。
export LC_ALL=C
qhs_flag=/data/adb/galaxy_codec_tools_qhs_enabled
qhs_cache=/data/adb/galaxy_codec_tools_qhs_nvm.name
qhs_pending=/data/adb/galaxy_codec_tools_qhs_boot_pending
qhs_current=/data/adb/modules/galaxy_codec_tools_aptx_adaptive
qhs_update=/data/adb/modules_update/galaxy_codec_tools_aptx_adaptive
qhs_dir=${GALAXY_CODEC_QHS_FW_DIR:-/vendor/firmware}
qhs_patcher="$MODDIR/bin/codec_patcher"
qhs_overlay="$MODDIR/system/vendor/firmware"
qhs_name=
qhs_bind=0

qhs_enabled() {
    [ -f "$qhs_flag" ] && [ "$(cat "$qhs_flag")" = 1 ]
}

qhs_safe_tree() {
    # 親ディレクトリがリンクに置換されているときは、モジュール外へ辿らない。
    [ ! -L "$1" ] && [ ! -L "$1/system" ] && [ ! -L "$1/system/vendor" ]
}

qhs_clear_overlay() {
    qhs_safe_tree "$1" && rm -rf "$1/system/vendor/firmware"
}

qhs_valid_name() {
    case "$1" in
        ''|[!A-Za-z0-9]*|*[!A-Za-z0-9._-]*|*..*|*.[mM][bB][nN]|*.[sS][oO]|*.[sS][oO].*) return 1 ;;
    esac
}

qhs_live_name() {
    # mksh のパターン展開を避け、最後の区切り以降を改行付きで sed に渡す。
    raw=$(getprop vendor.bluetooth_nv_ver | tr -d '\r\n' | sed 's/^[[:space:]]*//;s/[[:space:]]*$//')
    live=$(printf '%s\n' "$raw" | sed 's/.*|//;s/^[[:space:]]*//;s/[[:space:]]*$//')
    [ -z "$raw" ] || qhs_valid_name "$live"
}

qhs_resolve() {
    # 不正なライブ値をキャッシュで置き換えない。
    qhs_live_name || return 1
    qhs_name=$live
    if [ -z "$qhs_name" ]; then
        for cache in "$MODDIR/qhs_nvm.name" "$qhs_cache"; do
            [ -f "$cache" ] || continue
            candidate=$(cat "$cache") || continue
            if qhs_valid_name "$candidate"; then
                qhs_name=$candidate
                break
            fi
        done
    fi
    qhs_valid_name "$qhs_name"
}

qhs_save() {
    (umask 077; printf '%s\n' "$2" > "$1.tmp") && mv -f "$1.tmp" "$1"
}

qhs_remember() {
    qhs_save "$MODDIR/qhs_nvm.name" "$1" && qhs_save "$qhs_cache" "$1"
}

qhs_build_id() {
    build_id=$(getprop ro.vendor.build.fingerprint | tr -d '\r\n')
    [ -n "$build_id" ] || build_id=$(getprop ro.build.fingerprint | tr -d '\r\n')
    [ -n "$build_id" ]
}

qhs_publish() {
    resetprop -n debug.galaxycodectools.qhs_nvm_file "${qhs_name:-none}" &&
        resetprop -n debug.galaxycodectools.qhs_nvm_state "$1" &&
        resetprop -n debug.galaxycodectools.qhs_nvm "$2"
}

qhs_source() {
    qhs_stock="$qhs_dir/$qhs_name"
    qhs_target="$qhs_overlay/$qhs_name"
    [ -f "$qhs_stock" ] && [ ! -L "$qhs_stock" ] &&
        "$qhs_patcher" bt-nvm --check-compatible "$qhs_stock"
}

qhs_stage() {
    qhs_safe_tree "$MODDIR" && qhs_build_id || return 1
    if "$qhs_patcher" bt-nvm --is-patched "$qhs_stock" >/dev/null 2>&1; then
        # 先行マウントで純正が隠れた場合、更新前のビルドと純正ハッシュを引き継ぐ。
        previous=$MODDIR
        if [ ! -f "$previous/qhs_stock.build" ] && [ -f "$qhs_current/qhs_stock.build" ]; then
            previous=$qhs_current
        fi
        if [ -f "$previous/qhs_stock.build" ]; then
            [ "$(cat "$previous/qhs_stock.build")" = "$build_id" ] || return 1
        fi
        if [ "$previous" != "$MODDIR" ] && [ -f "$previous/qhs_stock.sha256" ] &&
           [ "$(cat "$previous/qhs_nvm.name")" = "$qhs_name" ]; then
            cp "$previous/qhs_stock.sha256" "$MODDIR/qhs_stock.sha256" || return 1
        fi
    else
        # 純正が見えている起動では毎回再生成し、構造が同じ OTA でも古い内容を残さない。
        sha256sum "$qhs_stock" > "$MODDIR/qhs_stock.sha256.tmp" || return 1
        if ! cmp -s "$MODDIR/qhs_stock.sha256.tmp" "$MODDIR/qhs_stock.sha256"; then
            echo "QHS 用の純正 NVM を新たに検出しました"
        fi
        mv -f "$MODDIR/qhs_stock.sha256.tmp" "$MODDIR/qhs_stock.sha256" || return 1
    fi
    qhs_save "$MODDIR/qhs_stock.build" "$build_id" || return 1
    # 同名の先行マウントがある場合はディレクトリを維持し、最後にファイルだけを差し替える。
    if [ -L "$qhs_overlay" ] || [ ! -f "$MODDIR/qhs_nvm.name" ] ||
       [ "$(cat "$MODDIR/qhs_nvm.name")" != "$qhs_name" ]; then
        qhs_clear_overlay "$MODDIR" || return 1
    fi
    mkdir -p "$qhs_overlay" && [ ! -d "$qhs_target" ] && [ ! -L "$qhs_target" ] || return 1
    # 置換ファイルはモジュール内だけに生成し、必要な権限とラベルを設定してから公開する。
    prepared="$MODDIR/qhs_prepared"
    "$qhs_patcher" bt-nvm "$qhs_stock" "$prepared" &&
        chmod 0644 "$prepared" &&
        chcon u:object_r:vendor_firmware_file:s0 "$prepared" &&
        "$qhs_patcher" bt-nvm --verify-only "$prepared" &&
        mv -f "$prepared" "$qhs_target" && qhs_remember "$qhs_name"
}

# アプリからの事前確認では互換性が確定するまで既存の設定に触れない。
qhs_enable() {
    qhs_resolve && { [ -z "$1" ] || [ "$1" = "$qhs_name" ]; } || {
        echo GCT_QHS_UNRESOLVED
        return 1
    }
    qhs_source || {
        echo GCT_QHS_INCOMPATIBLE
        return 1
    }
    qhs_stage && rm -f "$qhs_pending" && qhs_save "$qhs_flag" 1 || {
        qhs_clear_overlay "$MODDIR"
        rm -f "$MODDIR/qhs_prepared"
        return 1
    }
}

qhs_customize() {
    chmod 0755 "$qhs_patcher" || return 1
    if ! qhs_enabled; then
        if qhs_live_name && [ -n "$live" ]; then
            qhs_remember "$live" || true
        fi
        qhs_clear_overlay "$MODDIR"
        return
    fi
    if [ -e "$qhs_pending" ]; then
        qhs_clear_overlay "$MODDIR"
        return
    fi
    qhs_resolve && qhs_source && qhs_stage || {
        qhs_clear_overlay "$MODDIR"
        rm -f "$MODDIR/qhs_prepared"
        return 1
    }
}

qhs_rollback() {
    rm -f "$qhs_flag" "$qhs_pending"
    qhs_clear_overlay "$qhs_update"
}

qhs_detach() {
    # 自分で追加した bind か、同じ置換ファイルの単独マウントだけを外す。
    if [ "$qhs_bind" = 1 ]; then
        run_in_init_ns umount "$qhs_stock" || run_in_init_ns umount -l "$qhs_stock" ||
            echo "QHS の bind を解除できません。通常再起動が必要です。"
    elif qhs_safe_tree "$MODDIR" && [ ! -L "$qhs_overlay" ] &&
         qhs_valid_name "$1" && [ -f "$qhs_overlay/$1" ] &&
         awk -v path="$qhs_dir/$1" '$5 == path { found=1 } END { exit !found }' /proc/1/mountinfo 2>/dev/null &&
         nsenter -t 1 -m -- cmp -s "$qhs_dir/$1" "$qhs_overlay/$1"; then
        nsenter -t 1 -m -- umount "$qhs_dir/$1" || nsenter -t 1 -m -- umount -l "$qhs_dir/$1" ||
            echo "QHS の先行マウントを解除できません。通常再起動が必要です。"
    fi
}

qhs_fail() {
    # ライブ値が変わっても、撤去するのは起動時に実際に配置したファイル。
    if [ -n "${qhs_target:-}" ]; then
        qhs_detach "${qhs_target##*/}"
    elif [ -f "$MODDIR/qhs_nvm.name" ]; then
        qhs_detach "$(cat "$MODDIR/qhs_nvm.name")"
    fi
    qhs_clear_overlay "$MODDIR"
    rm -f "$MODDIR/qhs_prepared" "$MODDIR/qhs_stock.sha256.tmp"
    [ -n "${2:-}" ] || rm -f "$qhs_pending"
    resetprop -n debug.galaxycodectools.qhs_nvm 0 || true
    qhs_publish "$1" 0 || true
    exit 0
}

qhs_post() {
    resetprop -n debug.galaxycodectools.qhs_nvm 0 || true
    if [ -e "$qhs_pending" ]; then
        qhs_rollback
        qhs_fail auto_rollback
    fi
    qhs_enabled || qhs_fail disabled
    qhs_resolve || qhs_fail unresolved_nvm
    if [ -f "$MODDIR/qhs_nvm.name" ]; then
        previous_name=$(cat "$MODDIR/qhs_nvm.name")
        [ "$previous_name" = "$qhs_name" ] || qhs_detach "$previous_name"
    fi
    qhs_save "$qhs_pending" 1 || qhs_fail patch_failed
    qhs_source && qhs_stage || qhs_fail patch_failed
    qhs_publish pending_mount 0 || qhs_fail patch_failed
}

qhs_check_live() {
    qhs_live_name || qhs_fail unresolved_nvm
    if [ -n "$live" ] && [ "$live" != "$qhs_name" ]; then
        qhs_remember "$live" || true
        qhs_name=$live
        qhs_fail unresolved_nvm
    fi
}

qhs_verify_mount() {
    run_in_init_ns cmp -s "$qhs_stock" "$qhs_target" &&
        run_in_init_ns "$qhs_patcher" bt-nvm --verify-only "$qhs_stock"
}

qhs_mount() {
    [ -f "$qhs_target" ] && "$qhs_patcher" bt-nvm --verify-only "$qhs_target" || qhs_fail patch_failed
    # 同じ名前空間であると確認できた場合を除き、必ず init 側で照合する。
    if [ "$use_ns" != 1 ]; then
        self_ns=$(readlink /proc/self/ns/mnt) || qhs_fail mount_failed
        [ "$self_ns" = "$(readlink /proc/1/ns/mnt)" ] || qhs_fail mount_failed
    fi
    qhs_verify_mount && return 0
    if { [ -d /data/adb/ksu ] || [ -d /data/adb/ap ]; } && ! has_active_metamodule; then
        qhs_fail no_metamodule
    fi
    # init 側に別の純正ファイルが見えている場合は古い内容で覆わない。
    [ "$use_ns" = 1 ] || qhs_fail mount_failed
    actual=$(run_in_init_ns sha256sum "$qhs_stock") || qhs_fail mount_failed
    expected=$(cat "$MODDIR/qhs_stock.sha256") || qhs_fail patch_failed
    [ -n "$actual" ] && [ "${actual%%[[:space:]]*}" = "${expected%%[[:space:]]*}" ] || qhs_fail patch_failed
    run_in_init_ns mount -o bind "$qhs_target" "$qhs_stock" || qhs_fail mount_failed
    qhs_bind=1
    qhs_verify_mount || qhs_fail mount_failed
}

qhs_bt_healthy() {
    bt_bin=${GALAXY_CODEC_BT_HAL_BIN:-}
    previous_pid=
    changes=0
    sample=0
    while [ "$sample" -lt 6 ]; do
        # Bluetooth がオフで一度も起動しない場合と、起動直後の消滅を区別する。
        if [ -n "$bt_bin" ]; then
            pid=$(pidof "$bt_bin" 2>/dev/null) || pid=
        else
            # 最初に稼働を確認した実装だけを追跡し、消滅時に別の HAL へ乗り換えない。
            for candidate in android.hardware.bluetooth@aidl-service-qti android.hardware.bluetooth-service-qti \
                             android.hardware.bluetooth@1.1-service-qti android.hardware.bluetooth@1.0-service-qti; do
                pid=$(pidof "$candidate" 2>/dev/null) || pid=
                if [ -n "$pid" ]; then
                    bt_bin=$candidate
                    break
                fi
            done
        fi
        if [ -n "$previous_pid" ] && [ "$pid" != "$previous_pid" ]; then
            [ -n "$pid" ] || return 1
            changes=$((changes + 1))
            [ "$changes" -lt 2 ] || return 1
        fi
        previous_pid=$pid
        sample=$((sample + 1))
        [ "$sample" = 6 ] || [ "$SLEEP_SEC" = 0 ] || sleep "$SLEEP_SEC"
    done
    return 0
}

qhs_wait_for_boot() {
    remaining=${GALAXY_CODEC_BOOT_WAIT:-90}
    [ "$remaining" != 0 ] || return 0
    while [ "$(getprop sys.boot_completed | tr -d '\r\n')" != 1 ]; do
        [ "$remaining" -gt 0 ] || return 1
        remaining=$((remaining - 1))
        [ "$SLEEP_SEC" = 0 ] || sleep "$SLEEP_SEC"
    done
    return 0
}

qhs_service() {
    # 起動前の失敗理由や自動復帰を上書きせず、設定操作だけで今の起動を有効にしない。
    if [ ! -e "$qhs_pending" ]; then
        if qhs_enabled && [ "$(getprop debug.galaxycodectools.qhs_nvm_state)" = unresolved_nvm ] &&
           qhs_wait_for_boot && qhs_live_name && [ -n "$live" ]; then
            qhs_remember "$live"
        fi
        return 0
    fi
    qhs_enabled || qhs_fail disabled
    qhs_name=$(cat "$MODDIR/qhs_nvm.name") || qhs_fail unresolved_nvm
    qhs_valid_name "$qhs_name" || { qhs_name=; qhs_fail unresolved_nvm; }
    qhs_stock="$qhs_dir/$qhs_name"
    qhs_target="$qhs_overlay/$qhs_name"
    # 起動未完了のまま期限を超えた場合は次回の復帰ガードを残す。
    qhs_wait_for_boot || qhs_fail mount_failed keep_pending
    qhs_enabled && [ -e "$qhs_pending" ] || qhs_fail disabled
    qhs_check_live
    qhs_mount
    if ! qhs_bt_healthy; then
        qhs_rollback
        qhs_fail bt_failed
    fi
    qhs_check_live
    qhs_enabled && [ -e "$qhs_pending" ] || qhs_fail disabled
    qhs_verify_mount || qhs_fail mount_failed
    qhs_publish active 1 || qhs_fail mount_failed
    rm -f "$qhs_pending"
}
