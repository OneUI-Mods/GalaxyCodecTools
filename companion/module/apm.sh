#!/system/bin/sh
# 呼び出し側のサブシェル内だけで HAL と共通の照合処理の対象を切り替える。
library=libaudiopolicymanagerdefault.so
process_name=audioserver
stock=${GALAXY_CODEC_APM_STOCK:-/system/lib64/libaudiopolicymanagerdefault.so}
target="$MODDIR/system/lib64/$library"
patcher="$MODDIR/bin/codec_patcher"
patch_command=audio-policy
apm_previous=/data/adb/modules/galaxy_codec_tools_aptx_adaptive
apm_hash="$MODDIR/apm_stock.sha256"
apm_build="$MODDIR/apm_stock.build"
apm_prepared="$MODDIR/apm_prepared"
apm_context=u:object_r:system_lib_file:s0
apm_ns=0
PROC_ROOT=${GALAXY_CODEC_PROC:-/proc}

apm_publish() {
    resetprop -n debug.galaxycodectools.apm_fast_switch_proc "$3" || true
    resetprop -n debug.galaxycodectools.apm_fast_switch_state "$2" || true
    resetprop -n debug.galaxycodectools.apm_fast_switch "$1" || true
}

apm_safe_tree() {
    [ ! -L "$MODDIR" ] && [ ! -L "$MODDIR/system" ] && [ ! -L "$MODDIR/system/lib64" ]
}

apm_clear() {
    apm_safe_tree || return 1
    rm -f "$target" "$apm_prepared" "$apm_hash.tmp" "$apm_build.tmp"
}

apm_same_ns() {
    self_ns=$(readlink "$PROC_ROOT/self/ns/mnt") && [ -n "$self_ns" ] &&
        [ "$self_ns" = "$(readlink "$PROC_ROOT/1/ns/mnt")" ]
}

apm_source() {
    if [ "$apm_ns" = 1 ]; then
        nsenter -t 1 -m -- "$@"
    else
        "$@"
    fi
}

apm_file_mount() {
    awk -v path="$stock" '$5 == path { found=1 } END { exit !found }' "$PROC_ROOT/1/mountinfo" 2>/dev/null
}

apm_uncover() {
    # OTA 後に旧版を純正として再登録しない。ディレクトリ単位のマウントには触れない。
    if nsenter -t 1 -m -- true >/dev/null 2>&1; then
        apm_ns=1
    else
        apm_same_ns || return 1
    fi
    if apm_source "$patcher" "$patch_command" --is-patched "$stock" >/dev/null 2>&1; then
        apm_file_mount && apm_source cmp -s "$stock" "$target" &&
            { apm_source umount "$stock" || apm_source umount -l "$stock"; } || return 1
    fi
    apm_source "$patcher" "$patch_command" --check-compatible "$stock" &&
        ! apm_source "$patcher" "$patch_command" --is-patched "$stock" >/dev/null 2>&1
}

apm_stage() {
    apm_safe_tree && [ -f "$stock" ] && [ ! -L "$target" ] && [ ! -d "$target" ] || return 1
    mkdir -p "${target%/*}" && rm -f "$apm_hash.tmp" "$apm_build.tmp" || return 1
    fingerprint=$(getprop ro.build.fingerprint | tr -d '\r\n')
    [ -n "$fingerprint" ] || return 1
    previous=$MODDIR
    if [ ! -f "$apm_build" ] && [ -f "$apm_previous/apm_stock.build" ]; then
        previous=$apm_previous
    fi
    saved_build=$(cat "$previous/apm_stock.build" 2>/dev/null) || saved_build=
    mounted=0
    if "$patcher" "$patch_command" --is-patched "$stock" >/dev/null 2>&1; then
        mounted=1
    fi
    # 自シェルに純正が見えても、init だけが旧版をマウントしている場合がある。
    if [ -n "$saved_build" ] && [ "$saved_build" != "$fingerprint" ]; then
        if [ "$1" = customize ]; then
            [ "$mounted" = 0 ] || return 1
        elif [ "$mounted" = 1 ] || apm_file_mount; then
            echo "システムビルドの変更を検出しました。APM の先行マウントを確認します。"
            apm_uncover || return 1
            mounted=0
        fi
    fi
    regenerate=1
    if [ "$mounted" = 1 ]; then
        # 先行マウント中の再導入では、パッチ済みのハッシュを純正として保存しない。
        actual=$(sha256sum "$stock") || return 1
        saved=$(cat "$previous/apm_stock.sha256" 2>/dev/null) || saved=
        if [ -n "$saved" ] && [ "${saved%%[[:space:]]*}" != "${actual%%[[:space:]]*}" ]; then
            printf '%s\n' "$saved" > "$apm_hash.tmp" || return 1
        else
            rm -f "$apm_hash" "$apm_hash.tmp" || return 1
        fi
        if cmp -s "$stock" "$target" && "$patcher" "$patch_command" --verify-only "$target" >/dev/null 2>&1; then
            regenerate=0
        fi
    else
        apm_source sha256sum "$stock" > "$apm_hash.tmp" || return 1
        if [ "$saved_build" = "$fingerprint" ] && cmp -s "$apm_hash.tmp" "$apm_hash" &&
           "$patcher" "$patch_command" --verify-only "$target" >/dev/null 2>&1; then
            regenerate=0
        fi
    fi
    prepared=$target
    if [ "$regenerate" = 1 ]; then
        apm_source "$patcher" "$patch_command" "$stock" "$apm_prepared" || return 1
        prepared=$apm_prepared
    fi
    if [ "$1" = customize ]; then
        set_perm "$prepared" 0 0 0644 "$apm_context" || return 1
    else
        chmod 0644 "$prepared" && chcon "$apm_context" "$prepared" || return 1
    fi
    if [ "$regenerate" = 1 ]; then
        mv -f "$prepared" "$target" || return 1
    fi
    if [ -f "$apm_hash.tmp" ]; then
        mv -f "$apm_hash.tmp" "$apm_hash" || return 1
    fi
    printf '%s\n' "$fingerprint" > "$apm_build.tmp" && mv -f "$apm_build.tmp" "$apm_build"
}

apm_customize() {
    chmod 0755 "$patcher" && apm_stage customize || {
        apm_clear
        return 1
    }
}

apm_post() {
    if apm_stage post; then
        apm_publish 0 pending_mount none
    else
        apm_clear
        apm_publish 0 patch_failed none
    fi
}

apm_fail() {
    echo "APM の適用を確認できません（$1）"
    if [ "$bind_mounted" = 1 ]; then
        run_in_init_ns umount "$stock" || run_in_init_ns umount -l "$stock" ||
            echo "APM の bind を解除できません。通常再起動が必要です。"
    fi
    apm_publish 0 "$1" none
    exit 0
}

apm_service() {
    bind_mounted=0
    fingerprint=$(getprop ro.build.fingerprint | tr -d '\r\n')
    apm_safe_tree && [ -f "$target" ] && [ ! -L "$target" ] && [ -n "$fingerprint" ] &&
        [ -f "$apm_build" ] && [ "$fingerprint" = "$(cat "$apm_build")" ] &&
        "$patcher" "$patch_command" --verify-only "$target" >/dev/null 2>&1 ||
        apm_fail patch_failed
    [ "$use_ns" = 1 ] || apm_same_ns || apm_fail mount_failed
    if ! verify_mount; then
        if ! cmp -s "$stock" "$target" && { [ -d /data/adb/ksu ] || [ -d /data/adb/ap ]; } &&
           ! has_active_metamodule; then
            apm_fail no_metamodule
        fi
        # 異なるビルドや別モジュールによる置換を古い APM で覆わない。
        actual=$(run_in_init_ns sha256sum "$stock") || apm_fail mount_failed
        [ -f "$apm_hash" ] && expected=$(cat "$apm_hash") || apm_fail patch_failed
        [ -n "$actual" ] && [ "${actual%%[[:space:]]*}" = "${expected%%[[:space:]]*}" ] ||
            apm_fail patch_failed
        run_in_init_ns mount -o bind "$target" "$stock" || apm_fail mount_failed
        bind_mounted=1
        verify_mount || apm_fail mount_failed
    fi
    verify_processes && verify_mount || apm_fail mount_failed
    if [ "$bind_mounted" = 1 ]; then
        case "$proc_state" in verified|restarted_verified) proc_state=bind_$proc_state ;; esac
    fi
    apm_publish 1 active "$proc_state"
}
