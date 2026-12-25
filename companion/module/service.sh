#!/system/bin/sh
# 起動元のシェルに依存せず、KernelSU・APatch・Magisk の resetprop を使えるようにする。
PATH="/data/adb/ksu/bin:/data/adb/ap/bin:/data/adb/magisk:$PATH"
MODDIR=${0%/*}
stock=/vendor/lib64/libbluetooth_audio_session_aidl.so
target="$MODDIR/system$stock"
patcher="$MODDIR/bin/codec_patcher"
patch_command=audio-hal
log=/data/adb/galaxy_codec_tools_aptx_ad.log
if [ -f "$log" ] && [ "$(wc -c < "$log" | tr -d '[:space:]')" -ge 65536 ]; then
    mv -f "$log" "$log.prev"
fi
exec >> "$log" 2>&1

MOD_VER_CODE=$(sed -n 's/^versionCode=//p' "$MODDIR/module.prop" | tr -dc '0-9')
if [ -n "$MOD_VER_CODE" ]; then
    resetprop debug.galaxycodectools.aptx_ad_hal_ver "$MOD_VER_CODE" || true
fi

has_active_metamodule() {
    [ -d /data/adb/metamodule ] && [ ! -e /data/adb/metamodule/disable ] &&
        [ ! -e /data/adb/metamodule/remove ] && return 0
    # インストール待ちのメタモジュールはまだ有効ではない。
    for prop in /data/adb/modules/*/module.prop; do
        [ -f "$prop" ] || continue
        [ ! -e "${prop%/*}/disable" ] && [ ! -e "${prop%/*}/remove" ] || continue
        grep -Eq '^metamodule=(1|true)[[:space:]]*$' "$prop" && return 0
    done
    return 1
}

PROC_ROOT=${GALAXY_CODEC_PROC:-/proc}
SLEEP_SEC=${GALAXY_CODEC_SLEEP:-1}
library=libbluetooth_audio_session_aidl.so
process_name=audiohalservice.qti
use_ns=0
bind_mounted=0

fail_hal() {
    echo "$1: $2"
    resetprop debug.galaxycodectools.aptx_ad_hal 0
    resetprop debug.galaxycodectools.aptx_ad_hal_state "$1" || true
    resetprop debug.galaxycodectools.aptx_ad_hal_proc "${3:-none}" || true
    exit 0
}

run_in_init_ns() {
    if [ "$use_ns" = 1 ]; then
        nsenter -t 1 -m -- "$@"
    else
        "$@"
    fi
}

verify_mount() {
    run_in_init_ns cmp -s "$stock" "$target" &&
        run_in_init_ns "$patcher" "$patch_command" --verify-only "$stock" >/dev/null 2>&1
}

# maps は候補の列挙にだけ使い、実際に読み込まれたファイルをリンク越しに検証する。
check_mapping() {
    mapping=unreadable
    # 大きなプロセスでは無関係な全マッピングに対する readlink の起動を避ける。
    ranges=$(awk -v lib="$library" 'index($0, lib) && $1 ~ /^[0-9a-f]+-[0-9a-f]+$/ {printf "%s ", $1}' \
        "$PROC_ROOT/$1/maps" 2>/dev/null)
    for entry in "$PROC_ROOT/$1/map_files/"*; do
        if [ -n "$ranges" ]; then
            case " $ranges" in
                *" ${entry##*/} "*) ;;
                *) continue ;;
            esac
        fi
        link=$(readlink "$entry" 2>/dev/null) || continue
        case "${link##*/}" in "$library"|"$library (deleted)") ;; *) continue ;; esac
        # SELinux でリンク先を開けない場合は不一致と区別し、再起動しない。
        [ -r "$entry" ] && true 2>/dev/null < "$entry" || continue
        result=0
        cmp -s "$entry" "$target" || result=$?
        [ "$result" -le 1 ] || continue
        if [ "$result" = 1 ]; then
            # 同名の別ライブラリや、照合中にアクセスできなくなった APM は再起動の根拠にしない。
            if [ "$process_name" = audioserver ]; then
                "$patcher" "$patch_command" --check-compatible "$entry" >/dev/null 2>&1 || continue
            fi
            mapping=unpatched
            return
        fi
        "$patcher" "$patch_command" --verify-only "$entry" >/dev/null 2>&1 || continue
        mapping=verified
    done
}

scan_processes() {
    pids=
    unpatched=
    unreadable=
    replacement=
    # プロセスごとに grep を起動せず、名前が異なる実装もまとめて検出する。
    mapped=$(grep -lF "$library" "$PROC_ROOT"/[0-9]*/maps 2>/dev/null | sed 's|/maps$||; s|.*/||')
    for pid in $(pidof "$process_name" 2>/dev/null) $mapped; do
        case "$pid" in ''|*[!0-9]*|0*|1) continue ;; esac
        case " $pids " in *" $pid "*) continue ;; esac
        [ -d "$PROC_ROOT/$pid" ] || continue
        pids="$pids $pid"
        check_mapping "$pid"
        case "$mapping" in
            unpatched) unpatched="$unpatched $pid" ;;
            unreadable) unreadable=1 ;;
            verified)
                case " $initial " in *" $pid "*) ;; *) replacement=1 ;; esac
                ;;
        esac
    done
}

verify_processes() {
    initial=
    scan_processes
    if [ -n "$unpatched" ]; then
        initial=$pids
        for pid in $unpatched; do
            # 列挙中に終了・再起動したプロセスへ誤ってシグナルを送らない。
            check_mapping "$pid"
            [ "$mapping" = unpatched ] || continue
            name=$(cat "$PROC_ROOT/$pid/comm" 2>/dev/null)
            echo "$library のマッピングが一致しません（pid=$pid comm=$name）"
            kill "$pid" || true
        done
        # 再起動要求は各 PID に一度だけ。既存の別プロセスを後継と取り違えない。
        attempt=0
        while [ "$attempt" -lt 8 ]; do
            attempt=$((attempt + 1))
            [ "$SLEEP_SEC" = 0 ] || sleep "$SLEEP_SEC"
            scan_processes
            [ -n "$replacement" ] && [ -z "$unpatched$unreadable" ] && break
        done
        if [ -n "$unpatched" ]; then
            echo "proc_unpatched: pids=$unpatched"
            proc_state=unpatched_in_proc
            return 1
        fi
        if [ -z "$replacement$unreadable" ] && [ -n "$pids" ]; then
            proc_state=none
            return 1
        fi
        proc_state=restarted_verified
    else
        proc_state=verified
    fi
    if [ -z "$pids" ]; then
        proc_state=not_running
    elif [ -n "$unreadable" ]; then
        proc_state=unreadable
    fi
    return 0
}

verify_hal() (
    # 置換元を確認してから、サービスを起動する init と同じ名前空間で照合する。
    [ -f "$target" ] && "$patcher" "$patch_command" --verify-only "$target" >/dev/null 2>&1 ||
        fail_hal patch_failed "パッチ済み HAL が存在しないか不正です"
    if ! verify_mount; then
        if ! cmp -s "$stock" "$target" && { [ -d /data/adb/ksu ] || [ -d /data/adb/ap ]; } &&
           ! has_active_metamodule; then
            fail_hal no_metamodule "有効なマウント用メタモジュールがありません"
        fi
        [ "$use_ns" = 1 ] && run_in_init_ns mount -o bind "$target" "$stock" && verify_mount ||
            fail_hal mount_failed "init 名前空間での HAL 検証に失敗しました"
        bind_mounted=1
    fi
    resetprop persist.vendor.qcom.bluetooth.aptxadaptiver2_1_support true ||
        fail_hal mount_failed "R2.1 を設定できませんでした"

    verify_processes || fail_hal mount_failed "再起動後の HAL の適用を確認できません" "$proc_state"
    if [ "$bind_mounted" = 1 ]; then
        case "$proc_state" in verified|restarted_verified) proc_state=bind_$proc_state ;; esac
    fi
    resetprop debug.galaxycodectools.aptx_ad_hal_proc "$proc_state" || true
    resetprop persist.vendor.qcom.bluetooth.aptxadaptiver2_2_support true || true
    resetprop debug.galaxycodectools.aptx_ad_hal 1
    resetprop debug.galaxycodectools.aptx_ad_hal_state active || true
)

verify_apm() (
    . "$MODDIR/apm.sh"
    apm_service
)

verify_qhs() (
    . "$MODDIR/qhs.sh"
    qhs_service
)

if command -v nsenter >/dev/null 2>&1 && nsenter -t 1 -m -- true >/dev/null 2>&1; then
    use_ns=1
fi
verify_hal || true
verify_apm || true
verify_qhs || true
