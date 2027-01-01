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

qhs_vendor_link() {
    # 独立パーティション向けにインストーラが作る、モジュール直下の実ディレクトリへのリンクだけを許可する。
    [ -d "$1/system" ] && [ ! -L "$1/vendor" ] && [ -d "$1/vendor" ] || return 1
    # コマンド置換でリンク先に含まれる末尾の改行を落とさないよう、終端に印を付ける。
    vendor_link=$(readlink -n "$1/system/vendor" 2>/dev/null && printf '.') || return 1
    vendor_link=${vendor_link%.}
    case "$vendor_link" in
        ../vendor|./../vendor) return 0 ;;
        /*) [ "$vendor_link" = "$1/vendor" ] ;;
        *) return 1 ;;
    esac
}

qhs_safe_tree() {
    [ ! -L "$1" ] && [ ! -L "$1/system" ] || return 1
    [ ! -L "$1/system/vendor" ] || qhs_vendor_link "$1"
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
    # APM だけで導入した端末では、独立した vendor 用の構造を初回の有効化時に補う。
    if { [ "$MODDIR" = "$qhs_current" ] || [ "$MODDIR" = "$qhs_update" ]; } &&
       [ ! -e "$MODDIR/system/vendor" ] && [ ! -L "$MODDIR/system/vendor" ] &&
       [ ! -e "$MODDIR/vendor" ] && [ ! -L "$MODDIR/vendor" ] &&
       [ -L /system/vendor ] && [ -d /vendor ] && [ ! -L /vendor ]; then
        mkdir -p "$MODDIR/vendor" "$MODDIR/system" &&
            chmod 0755 "$MODDIR/vendor" "$MODDIR/system" &&
            chcon u:object_r:vendor_file:s0 "$MODDIR/vendor" &&
            ln -s ../vendor "$MODDIR/system/vendor" || {
                rmdir "$MODDIR/vendor" 2>/dev/null || true
                return 1
            }
    fi
    mkdir -p "$qhs_overlay" || return 1
    # 呼び出し元の umask にかかわらず、次回起動時に Bluetooth HAL が参照できる権限とラベルに揃える。
    [ ! -d "$MODDIR/system" ] || chmod 0755 "$MODDIR/system" || return 1
    [ -L "$MODDIR/system/vendor" ] || [ ! -d "$MODDIR/system/vendor" ] || chmod 0755 "$MODDIR/system/vendor" || return 1
    [ -L "$MODDIR/vendor" ] || [ ! -d "$MODDIR/vendor" ] || chmod 0755 "$MODDIR/vendor" || return 1
    chmod 0755 "$qhs_overlay" && chcon u:object_r:vendor_firmware_file:s0 "$qhs_overlay" || return 1
    [ ! -L "$qhs_target" ] && [ ! -d "$qhs_target" ] || return 1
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

# 参照元を指定した場合は最上段だけを照合し、指定がない場合は単独マウントに限定する。
file_mount() {
    [ -f "$1" ] && [ ! -L "$1" ] &&
        awk -v path="$1" -v source="${2:-}" '
            $5 == path {
                count++
                top=$4
            }
            END {
                if (source == "") exit (count != 1)
                # /data が別パーティションなら第4列は /adb 等から始まる。
                exit !(count && (top == source || (source ~ /^\/data\// && top == substr(source, 6))))
            }
        ' "${GALAXY_CODEC_PROC:-/proc}/1/mountinfo" 2>/dev/null
}

# 親を覆う最長のマウントポイントを探す。同じ深さなら最後の行を優先する。
parent_tmpfs() {
    awk -v parent="${1%/*}" '
        ($5 == "/" || $5 == parent || index(parent, $5 "/") == 1) && length($5) >= longest {
            longest=length($5)
            for (i=7; i<NF; i++) {
                if ($i == "-") { fs=$(i+1); break }
            }
        }
        END { exit (fs != "tmpfs") }
    ' "${GALAXY_CODEC_PROC:-/proc}/1/mountinfo" 2>/dev/null
}

detach_file() {
    file_mount "$@" || return 1
    run_in_init_ns umount "$1" || { file_mount "$@" && run_in_init_ns umount -l "$1"; }
}

# 先行マウントの下に空ファイルがある場合や、別の置換元が見える場合は外さない。
detach_matching_mount() (
    [ -f "$2" ] && [ ! -L "$2" ] && file_mount "$1" && ! parent_tmpfs "$1" || return 0
    select_init_ns
    qhs_can_check_init && run_in_init_ns cmp -s "$1" "$2" || return 0
    run_in_init_ns umount "$1" ||
        { file_mount "$1" && ! parent_tmpfs "$1" && run_in_init_ns cmp -s "$1" "$2" &&
            run_in_init_ns umount -l "$1"; }
)

qhs_detach() {
    # 自分で追加した bind か、同じ置換ファイルの単独マウントだけを外す。
    if [ "$qhs_bind" = 1 ]; then
        detach_file "$qhs_stock" "$qhs_target" ||
            echo "QHS の bind を解除できません。通常再起動が必要です。"
    elif qhs_safe_tree "$MODDIR" && [ ! -L "$qhs_overlay" ] && qhs_valid_name "$1"; then
        detach_matching_mount "$qhs_dir/$1" "$qhs_overlay/$1" ||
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
    # 起動後に HAL を切り替えた場合だけ、解除後の純正 NVM で復帰させる。
    if [ "$qhs_bind" = 1 ] && [ -n "${bt_enabled:-}" ]; then
        bt_resume || echo "Bluetooth HAL を復帰できません。通常再起動が必要です。"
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

qhs_load_target() {
    qhs_name=$(cat "$MODDIR/qhs_nvm.name" 2>/dev/null) || return 1
    qhs_valid_name "$qhs_name" || { qhs_name=; return 1; }
    qhs_stock="$qhs_dir/$qhs_name"
    qhs_target="$qhs_overlay/$qhs_name"
    # 独立した vendor では mountinfo に記録されるリンク解決後の参照元で照合する。
    if [ -L "$MODDIR/system/vendor" ]; then
        qhs_vendor_link "$MODDIR" || return 1
        qhs_target="$MODDIR/vendor/firmware/$qhs_name"
    fi
}

qhs_can_check_init() {
    # 名前空間を切り替えられない場合は、現在の名前空間が init と同じことを確認する。
    [ "$use_ns" = 1 ] && return 0
    self_ns=$(readlink "${GALAXY_CODEC_PROC:-/proc}/self/ns/mnt") && [ -n "$self_ns" ] &&
        [ "$self_ns" = "$(readlink "${GALAXY_CODEC_PROC:-/proc}/1/ns/mnt")" ]
}

qhs_verify_mount() {
    run_in_init_ns cmp -s "$qhs_stock" "$qhs_target" &&
        run_in_init_ns "$qhs_patcher" bt-nvm --verify-only "$qhs_stock"
}

qhs_mount() {
    [ -f "$qhs_target" ] && "$qhs_patcher" bt-nvm --verify-only "$qhs_target" || qhs_fail patch_failed
    qhs_can_check_init || qhs_fail mount_failed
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

# 再起動と経過観察で対象の実装を揃える。
qhs_bt_services="${GALAXY_CODEC_BT_HAL_BIN:-android.hardware.bluetooth@aidl-service-qti android.hardware.bluetooth-service-qti android.hardware.bluetooth@1.1-service-qti android.hardware.bluetooth@1.0-service-qti}"

# 数字の PID に限定し、init やプロセスグループ宛てのシグナルを防ぐ。
restart_running() {
    for service_pid in $(pidof "$1" 2>/dev/null); do
        case "$service_pid" in ''|*[!0-9]*|0*|1) continue ;; esac
        if ! kill "$service_pid" 2>/dev/null; then
            # 列挙後に自発的に終了した場合は、残りのプロセスの処理を続ける。
            if kill -0 "$service_pid" 2>/dev/null; then return 1; fi
            continue
        fi
        if [ "${2:-}" = bt ]; then
            # 実装ごとに複数の PID が返る場合も、終了を要求した組をすべて保持する。
            killed_bt_pids="$killed_bt_pids $1:$service_pid"
        fi
    done
}

bt_wait_state() {
    command -v cmd >/dev/null 2>&1 || return 1
    if command -v timeout >/dev/null 2>&1; then
        timeout "$1" cmd bluetooth_manager "wait-for-state:$2" >/dev/null 2>&1
    else
        cmd bluetooth_manager "wait-for-state:$2" >/dev/null 2>&1
    fi
}

bt_cycled=0
bt_pause() {
    bt_enabled=0
    # One UI ではオフでも BLE スキャン用のプロセスが残るため、設定値を優先する。
    bt_setting=$(settings get global bluetooth_on 2>/dev/null | tr -d '\r\n')
    case "$bt_setting" in
        1) ;;
        0) return 0 ;;
        *) [ -n "$(pidof com.android.bluetooth 2>/dev/null)" ] || return 0 ;;
    esac
    bt_enabled=1
    bt_cycled=1
    cmd bluetooth_manager disable >/dev/null 2>&1 || svc bluetooth disable >/dev/null 2>&1 || true
    if ! bt_wait_state 6 STATE_OFF; then
        remaining=5
        while [ "$remaining" -gt 0 ]; do
            [ "$(settings get global bluetooth_on 2>/dev/null | tr -d '\r\n')" = 0 ] && break
            [ -n "$(pidof com.android.bluetooth 2>/dev/null)" ] || break
            [ "$SLEEP_SEC" = 0 ] || sleep "$SLEEP_SEC"
            remaining=$((remaining - 1))
        done
    fi
}

bt_hal_ready() {
    new_bt_pid=
    for service in $qhs_bt_services; do
        for current_pid in $(pidof "$service" 2>/dev/null); do
            case "$current_pid" in ''|*[!0-9]*|0*|1) continue ;; esac
            case " $killed_bt_pids " in
                *" $service:$current_pid "*)
                    if kill -0 "$current_pid" 2>/dev/null; then return 1; fi ;;
                *) new_bt_pid=$current_pid ;;
            esac
        done
    done
    [ -n "$new_bt_pid" ]
}

bt_resume() {
    killed_bt_pids=
    restart_status=0
    for service in $qhs_bt_services; do
        restart_running "$service" bt || restart_status=1
    done
    # 終了途中の旧 HAL を健全性確認の初回サンプルに含めない。
    if [ -n "$killed_bt_pids" ]; then
        remaining=5
        while [ "$remaining" -gt 0 ] && ! bt_hal_ready; do
            [ "$SLEEP_SEC" = 0 ] || sleep "$SLEEP_SEC"
            remaining=$((remaining - 1))
        done
    fi
    if [ "$bt_enabled" = 1 ]; then
        cmd bluetooth_manager enable >/dev/null 2>&1 || svc bluetooth enable >/dev/null 2>&1 || true
        bt_wait_state 8 STATE_ON || true
    fi
    return "$restart_status"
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
            for candidate in $qhs_bt_services; do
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

qhs_resume_and_check() {
    bt_resume && qhs_bt_healthy || return 1
    # 有効だった HAL が再起動後に一度も現れない場合も、健全とは判定しない。
    [ "$bt_enabled" != 1 ] || [ -z "$killed_bt_pids" ] || [ -n "$previous_pid" ]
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

qhs_recovery_ready() {
    # 確認中に設定やライブ名が変わっても、既存の状態や次回起動用のファイルには触れない。
    [ ! -e "$qhs_pending" ] && qhs_enabled &&
        qhs_state=$(getprop debug.galaxycodectools.qhs_nvm_state) && [ -z "$qhs_state" ] &&
        qhs_live_name && { [ -z "$live" ] || [ "$live" = "$qhs_name" ]; } &&
        [ -f "$qhs_target" ] && qhs_verify_mount >/dev/null 2>&1
}

qhs_service() {
    if [ ! -e "$qhs_pending" ]; then
        qhs_enabled || return 0
        qhs_state=$(getprop debug.galaxycodectools.qhs_nvm_state) || return 0
        if [ "$qhs_state" = unresolved_nvm ] &&
           qhs_wait_for_boot && qhs_live_name && [ -n "$live" ]; then
            qhs_remember "$live"
        # 更新直後に post-fs-data が省略された場合、先行マウントを確認できたときだけ公開する。
        elif [ -z "$qhs_state" ] && qhs_load_target && qhs_wait_for_boot && qhs_can_check_init &&
             qhs_recovery_ready && qhs_bt_healthy && qhs_recovery_ready; then
            qhs_publish active 1 || true
        fi
        return 0
    fi
    qhs_enabled || qhs_fail disabled
    qhs_load_target || qhs_fail unresolved_nvm
    # 起動未完了のまま期限を超えた場合は次回の復帰ガードを残す。
    qhs_wait_for_boot || qhs_fail mount_failed keep_pending
    qhs_enabled && [ -e "$qhs_pending" ] || qhs_fail disabled
    qhs_check_live
    qhs_mount
    if [ "$qhs_bind" = 1 ]; then
        # 起動後に追加した bind は、既に純正 NVM を読んだ HAL に再読み込みさせる。
        bt_pause
        qhs_resume_and_check
    else
        qhs_bt_healthy
    fi || {
        qhs_rollback
        qhs_fail bt_failed
    }
    qhs_check_live
    qhs_enabled && [ -e "$qhs_pending" ] || qhs_fail disabled
    qhs_verify_mount || qhs_fail mount_failed
    qhs_publish active 1 || qhs_fail mount_failed
    rm -f "$qhs_pending"
}
