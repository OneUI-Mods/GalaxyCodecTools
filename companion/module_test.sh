#!/bin/sh
# 一時ディレクトリ内で先行マウントと純正 HAL の更新を再現する。
set -eu
if [ "$#" -eq 0 ]; then
    sh "$0" sh
    if command -v dash >/dev/null 2>&1; then dash "$0" dash; fi
    exit 0
fi
shell=$1
cd "$(dirname "$0")"
root=$(mktemp -d)
trap 'rm -rf "$root"' EXIT
export root GALAXY_CODEC_PROC="$root/proc" GALAXY_CODEC_SLEEP=0 GALAXY_CODEC_HAL_DIR="$root/hal"
mkdir -p "$GALAXY_CODEC_PROC" "$GALAXY_CODEC_HAL_DIR"
export standard="$GALAXY_CODEC_HAL_DIR/libbluetooth_audio_session_aidl.so"
export seh="$GALAXY_CODEC_HAL_DIR/libsehbluetooth_audio_session_aidl.so"
export MODPATH="$root/module" ARCH=arm64 PATH="$root/bin:$PATH"
export GALAXY_CODEC_APM_STOCK="$root/apm_stock"
export props="$root/props" vendor_fp_mock=vendor1 system_fp_mock=system1
mkdir -p "$MODPATH/bin" "$root/bin" "$root/adb/ksu"
cp module/module.prop "$MODPATH/"
for script in customize post-fs-data service apm qhs audio live_apply uninstall; do
    sed -e "s|/data/adb|$root/adb|g" \
        -e "s|/data/local/tmp|$root/local/tmp|g" \
        -e "s| /system/vendor ]| $root/system/vendor ]|g" \
        -e "s| /vendor ]| $root/vendor ]|g" "module/$script.sh" > "$MODPATH/$script.sh"
done
cat > "$MODPATH/bin/codec_patcher" <<'PATCH'
#!/bin/sh
[ "$#" = 3 ] || exit 2
command=$1
shift
case "$command" in
    audio-hal)
        if [ "$1" = --verify-only ]; then
            case "$2" in */map_files/*) echo "$2" >> "$root/verified_maps" ;; esac
            grep -q '^patched:' "$2"
        elif [ "$1" = --verify-sbc ]; then
            grep -q '^patched:[0-9]' "$2"
        elif [ "$1" = --is-patched ]; then
            grep -Eq '^(old|patched):' "$2"
        else
            grep -Eq '^(stock|old|patched):' "$1" || exit 1
            sed -E 's/^(stock|old):/patched:/' "$1" > "$2"
        fi ;;
    audio-policy)
        case "$1" in
            --check-compatible) grep -Eq '^(apm|fast|partial):' "$2" ;;
            --is-patched) grep -Eq '^(fast|partial):' "$2" ;;
            --verify-only) grep -q '^fast:' "$2" ;;
            *) grep -Eq '^(apm|fast|partial):' "$1" && sed -E 's/^(apm|partial):/fast:/' "$1" > "$2" ;;
        esac ;;
    bt-nvm)
        case "$1" in
            --check-compatible) grep -Eq '^(nvm|qhs):' "$2" ;;
            --is-patched|--verify-only) grep -q '^qhs:' "$2" ;;
            *) [ ! -e "$root/patch_error" ] && sed 's/^nvm:/qhs:/' "$1" > "$2" ;;
        esac ;;
    *) exit 2 ;;
esac
PATCH
cat > "$root/bin/getprop" <<'PROP'
#!/bin/sh
case "$1" in
    vendor.bluetooth_nv_ver) printf '%s\n' "${nv_ver:-}" ;;
    sys.boot_completed) printf '%s\r\n' "${boot_completed:-1}" ;;
    debug.galaxycodectools.*|persist.vendor.qcom.bluetooth.*) cat "$props.$1" 2>/dev/null || true ;;
    ro.vendor.build.fingerprint) printf '%s\r\n' "$vendor_fp_mock" ;;
    ro.build.fingerprint) printf '%s\r\n' "$system_fp_mock" ;;
esac
PROP
cat > "$root/bin/resetprop" <<'RESET'
#!/bin/sh
case "${0##*/}:$1" in
    resetprop:-n) echo "$*" >> "$root/prop_calls"; shift ;;
    resetprop:-p)
        [ ! -e "$root/no_persistent_delete" ] || exit 1
        [ "$2" = --delete ] && [ "$#" = 3 ] || exit 1
        echo "$3" >> "$root/prop_deleted"
        rm -f "$props.$3"
        exit ;;
    resetprop:--delete)
        [ "$#" = 2 ] || exit 1
        rm -f "$props.$2"
        exit ;;
    setprop:debug.*) ;;
    *) echo "$*" >> "$root/unexpected_props"; exit 1 ;;
esac
if [ "$1" = "${fail_prop:-}" ]; then
    echo "$1" >> "$root/prop_errors"
    exit 1
fi
printf '%s\n' "$2" > "$props.$1"
RESET
printf '#!/bin/sh\necho "$@" >> "$root/contexts"\n' > "$root/bin/chcon"
cat > "$root/bin/pidof" <<'PID'
#!/bin/sh
if [ -n "${trace_pid:-}" ]; then echo "$1" >> "$root/pid_trace"; fi
if [ "${second_hal:-}" = 1 ] && [ "$1" = android.hardware.bluetooth-service-qti ]; then
    count=$(cat "$root/second_count" 2>/dev/null || echo 0)
    echo $((count + 1)) > "$root/second_count"
    case "$count" in
        0) echo "449 450" ;;
        1) echo 450 ;;
        *) echo "旧 HAL 終了" >> "$root/events"; echo 451 ;;
    esac
    exit
fi
if [ "$1" = "${bt_live:-android.hardware.bluetooth@aidl-service-qti}" ]; then
    count=$(cat "$root/pid_count" 2>/dev/null || echo 0)
    echo $((count + 1)) > "$root/pid_count"
    case "${bt_health:-}" in
        loop) echo $((400 + count)) ;;
        once) if [ "$count" = 0 ]; then echo 400; else echo 401; fi ;;
        exit) [ "$count" = 0 ] && echo 400 ;;
        off) exit 1 ;;
        stable) cat "$root/bt_pid" 2>/dev/null || echo 400 ;;
        delayed)
            case "$count" in
                0|1) echo 400 ;;
                2) exit 1 ;;
                3) echo "新しい HAL" >> "$root/events"; echo 401 ;;
                *) echo 401 ;;
            esac ;;
        *) echo 400 ;;
    esac
    exit
fi
if [ "$1" = com.android.bluetooth ]; then
    [ -e "$root/bluetooth" ] && echo 500
    exit
fi
if [ "${audio_alias:-}" = 1 ]; then exit 1; fi
if [ "$1" = audioserver ] && [ -d "$GALAXY_CODEC_PROC/422" ]; then echo 422; exit; fi
if [ "$1" = "${audio_service:-audiohalservice.qti}" ] && [ -d "$GALAXY_CODEC_PROC/202" ]; then echo 202; exit; fi
if [ "$1" = audioserver ] && [ -d "$GALAXY_CODEC_PROC/411" ]; then echo 411; exit; fi
[ "$1" = "${audio_service:-audiohalservice.qti}" ] && [ -d "$GALAXY_CODEC_PROC/101" ] && echo 101
PID
cat > "$root/bin/kill" <<'KILL'
#!/bin/sh
set -eu
if [ "$1" = -0 ]; then
    echo "$2" >> "$root/probes"
    [ "$2" != "${vanished_pid:-}" ]
    exit
fi
echo "$1" >> "$root/kills"
[ "$1" != "${vanished_pid:-}" ] && [ "$1" != "${denied_pid:-}" ] || exit 1
if [ "${bt_health:-}" = stable ] && [ "$1" = "$(cat "$root/bt_pid" 2>/dev/null || echo 400)" ]; then
    echo $(($1 + 1)) > "$root/bt_pid"
    exit 0
fi
case "$1" in 4[0-9][0-9]|500) if [ "$1" != 411 ] && [ "$1" != 412 ]; then exit 0; fi ;; esac
if [ "$1" = 411 ] || [ "$1" = 412 ]; then
    rm -rf "$GALAXY_CODEC_PROC/$1"
    if [ -d "$root/apm_restarted" ]; then mv "$root/apm_restarted" "$GALAXY_CODEC_PROC/422"; fi
    exit 0
fi
[ "$1" = 101 ] || exit 1
rm -rf "$GALAXY_CODEC_PROC/101"
if [ -d "$root/restarted" ]; then mv "$root/restarted" "$GALAXY_CODEC_PROC/202"; fi
KILL
cat > "$root/bin/nsenter" <<'NS'
#!/bin/sh
[ "$1 $2 $3 $4" = "-t 1 -m --" ] || exit 1
shift 4
[ ! -f "$root/no_ns" ] || exit 1
if [ -f "$root/live_test" ]; then
    case "$1" in
        true) exit 0 ;;
        mount|umount|cmp|*/codec_patcher) exec "$@" ;;
        *) exit 1 ;;
    esac
fi
case "$1" in
    true) exit 0 ;;
    sha256sum)
        if [ "$2" = "$GALAXY_CODEC_APM_STOCK" ]; then
            digest=$(sha256sum "$root/init_apm") || exit 1
        elif [ "$2" = "${expected_hal:-$standard}" ]; then
            digest=$(sha256sum "$root/init_stock") || exit 1
        else
            digest=$(sha256sum "$root/init_nvm") || exit 1
        fi
        printf '%s  %s\n' "${digest%% *}" "$2" ;;
    umount)
        if [ -f "$root/ota_test" ]; then
            echo "$*" >> "$root/ota_calls"
            [ -f "$MODPATH/system/vendor/lib64/${standard##*/}" ] || exit 1
            [ "$2" = -l ] && [ "$3" = "$standard" ] || exit 1
            cp "$root/underlying_hal" "$root/init_stock"
            exit
        fi
        if [ "$2" = "${expected_hal:-$standard}" ]; then
            echo umount >> "$root/binds"
            cp "$root/underlying_hal" "$root/init_stock"
            exit
        fi
        if [ "$2" = "$GALAXY_CODEC_APM_STOCK" ]; then
            echo umount >> "$root/apm_mounts"
            cp "$root/underlying_apm" "$root/init_apm"
            exit
        fi
        [ "$2" = "$nvm" ] || exit 1
        echo umount >> "$root/qhs_mounts"
        : > "$GALAXY_CODEC_PROC/1/mountinfo"
        cp "$nvm" "$root/init_nvm" ;;
    mount)
        if [ "$5" = "$GALAXY_CODEC_APM_STOCK" ]; then
            [ "$2 $3" = "-o bind" ] || exit 1
            echo bind >> "$root/apm_mounts"
            [ ! -f "$root/apm_bind_failed" ] && cp "$4" "$root/init_apm"
            exit
        fi
        if [ "$5" = "${nvm:-}" ]; then
            [ "$2 $3" = "-o bind" ] || exit 1
            echo bind >> "$root/qhs_mounts"
            [ ! -f "$root/bind_failed" ] || exit 1
            mkdir -p "$GALAXY_CODEC_PROC/1"
            source=$4
            if [ -L "$MODPATH/system/vendor" ]; then source="$MODPATH/vendor/firmware/${4##*/}"; fi
            echo "17 1 0:1 $source $5 rw - ext4 /dev/data rw" > "$GALAXY_CODEC_PROC/1/mountinfo"
            cp "$4" "$root/init_nvm"
            exit
        fi
        [ "$2 $3" = "-o bind" ] && [ "$5" = "${expected_hal:-$standard}" ] || exit 1
        echo bind >> "$root/binds"
        [ ! -f "$root/bind_failed" ] || exit 1
        cp "$root/init_stock" "$root/underlying_hal"
        [ ! -f "$root/bad_hal_mount" ] || exit 0
        cp "$4" "$root/init_stock" ;;
    cmp)
        if [ "$3" = "$GALAXY_CODEC_APM_STOCK" ]; then cmp -s "$root/init_apm" "$4"
        elif [ "$3" = "${nvm:-}" ]; then cmp -s "$root/init_nvm" "$4"
        else cmp -s "$root/init_stock" "$4"; fi ;;
    */codec_patcher)
        case "$2" in
            audio-policy)
                if [ "$3" = "$GALAXY_CODEC_APM_STOCK" ]; then "$1" "$2" "$root/init_apm" "$4"
                else "$1" "$2" "$3" "$root/init_apm"; fi ;;
            bt-nvm) "$1" "$2" "$3" "$root/init_nvm" ;;
            audio-hal) "$1" "$2" "$3" "$root/init_stock" ;;
            *) exit 1 ;;
        esac ;;
    *) exit 1 ;;
esac
NS
touch "$root/no_ns"
chmod +x "$root"/bin/*
abort() { echo "$*" >&2; exit 1; }
set_perm() { chmod "$4" "$1" && chcon "$5" "$1"; }
ui_print() { :; }
run_module() {
    if [ "$1" = post-fs-data ] && [ -f "$GALAXY_CODEC_PROC/1/mountinfo" ] && [ ! -f "$root/live_test" ]; then
        # 新しい起動に前回のサービスが追加した NVM の bind は引き継がれない。
        if grep -q '^17 ' "$GALAXY_CODEC_PROC/1/mountinfo"; then : > "$GALAXY_CODEC_PROC/1/mountinfo"; fi
    fi
    # 組み込みの kill より優先される関数でテスト用コマンドへ転送する。
    "$shell" -c 'kill() { "$root/bin/kill" "$@"; }; . "$0"' "$MODPATH/$1.sh"
}
check_state() {
    [ "$(cat "$props.debug.galaxycodectools.aptx_ad_hal")" = "$1" ]
    [ "$(cat "$props.debug.galaxycodectools.aptx_ad_hal_state")" = "$2" ]
    [ "$(cat "$props.debug.galaxycodectools.sbc_xq_hal")" = "${3:-$1}" ]
}

mkdir -p "$GALAXY_CODEC_PROC/1/ns" "$GALAXY_CODEC_PROC/self/ns"
ln -s 'mnt:[12]' "$GALAXY_CODEC_PROC/1/ns/mnt"
ln -s 'mnt:[12]' "$GALAXY_CODEC_PROC/self/ns/mnt"
hash="$MODPATH/stock.sha256"
build="$MODPATH/stock.build"
echo stock:1 > "$standard"
echo stock:1480 > "$seh"
. "$MODPATH/customize.sh"
[ "$stock" = "$standard" ]
[ "$target" = "$MODPATH/system/vendor/lib64/${standard##*/}" ]
[ ! -e "$MODPATH/system/vendor/lib64/${seh##*/}" ]
[ "$(cat "$build")" = vendor1 ]
[ "$(cat "$hash")" = "$(sha256sum "$stock")" ]
original=$(cat "$hash")

# aptX Adaptive だけの旧版がマウント中でも、導入時と起動時に純正のハッシュを保持する。
prev="$root/adb/modules/galaxy_codec_tools_aptx_adaptive"
mkdir -p "$prev"
cp "$hash" "$prev/stock.sha256"
echo old:1 > "$stock"
. "$MODPATH/customize.sh"
[ "$(cat "$hash")" = "$original" ]
[ "$(cat "$target")" = patched:1 ]
cp "$stock" "$target"
run_module post-fs-data
check_state 1 pending_mount
[ "$(cat "$hash")" = "$original" ]
[ "$(cat "$target")" = patched:1 ]
[ "$(cat "$stock")" = old:1 ]
# 置換先の親ディレクトリも消失した場合は起動処理で復元する。
rm "$target"
rmdir "${target%/*}"
run_module post-fs-data
check_state 1 pending_mount
[ "$(cat "$hash")" = "$original" ]
[ "$(cat "$target")" = patched:1 ]
[ "$(cat "$stock")" = old:1 ]
cp "$target" "$stock"
run_module post-fs-data
[ "$(cat "$build")" = vendor1 ]
[ "$(cat "$hash")" = "$original" ]
cmp "$stock" "$target"
check_state 1 pending_mount
r21=persist.vendor.qcom.bluetooth.aptxadaptiver2_1_support
r22=persist.vendor.qcom.bluetooth.aptxadaptiver2_2_support
: > "$root/prop_calls"
run_module service
check_state 1 active
for key in "$r21" "$r22"; do grep -Fxq -- "-n $key true" "$root/prop_calls"; done
vendor_fp_mock=vendor2
run_module service
check_state 0 patch_failed
vendor_fp_mock=vendor1
rm "$GALAXY_CODEC_PROC/self/ns/mnt"
ln -s 'mnt:[99]' "$GALAXY_CODEC_PROC/self/ns/mnt"
run_module service
check_state 0 mount_failed
rm "$GALAXY_CODEC_PROC/self/ns/mnt"
ln -s 'mnt:[12]' "$GALAXY_CODEC_PROC/self/ns/mnt"

# 旧版から移行する場合は汚染されたハッシュだけを破棄する。
rm "$build"
sha256sum "$stock" > "$hash"
run_module post-fs-data
[ ! -e "$hash" ]
[ "$(cat "$build")" = vendor1 ]
printf '%s\n' "$original" > "$hash"
vendor_fp_mock=vendor2

# OTA 時は init 側と内容が一致する単独マウントだけを、置換元の削除前に解除する。
touch "$root/ota_test"
rm "$root/no_ns"
echo stock:2 > "$root/underlying_hal"
for mode in different tmpfs stacked single; do
    echo vendor1 > "$build"
    cp "$stock" "$target"
    cp "$target" "$root/init_stock"
    echo "10 1 0:2 $target $stock rw - ext4 /dev/data rw" > "$GALAXY_CODEC_PROC/1/mountinfo"
    case "$mode" in
        different) echo patched:other > "$root/init_stock" ;;
        tmpfs) echo "11 1 0:3 / $GALAXY_CODEC_HAL_DIR rw - tmpfs tmpfs rw" >> "$GALAXY_CODEC_PROC/1/mountinfo" ;;
        stacked) echo "12 1 0:4 / $stock rw - ext4 /dev/data rw" >> "$GALAXY_CODEC_PROC/1/mountinfo" ;;
    esac
    run_module post-fs-data
    check_state 0 patch_failed
    [ ! -e "$target" ]
    if [ "$mode" = single ]; then
        [ "$(cat "$root/ota_calls")" = "$(printf 'umount %s\numount -l %s' "$stock" "$stock")" ]
        cmp "$root/underlying_hal" "$root/init_stock"
    else
        [ ! -e "$root/ota_calls" ]
    fi
done
rm "$root/ota_test" "$GALAXY_CODEC_PROC/1/mountinfo"
touch "$root/no_ns"
[ ! -e "$target" ]
[ ! -e "$hash" ]
[ ! -e "$build" ]
grep -q 'vendor build changed (vendor1 -> vendor2)' "$root/adb/galaxy_codec_tools_aptx_ad.log"
run_module service
check_state 0 patch_failed
[ "$(cat "$props.debug.galaxycodectools.aptx_ad_hal_proc")" = none ]

# SBC 非対応の場合は、起動時もマウント後も以前の成功値を残さない。
echo stock:unknown > "$stock"
resetprop -n debug.galaxycodectools.sbc_xq_hal 1
run_module post-fs-data
check_state 1 pending_mount 0
cp "$target" "$stock"
resetprop -n debug.galaxycodectools.sbc_xq_hal 1
run_module service
check_state 1 active 0

# 次回起動で純正 HAL が見えれば再生成し、以後の更新にも追随する。
echo stock:2 > "$stock"
run_module post-fs-data
check_state 1 pending_mount
[ "$(cat "$target")" = patched:2 ]
[ "$(cat "$hash")" = "$(sha256sum "$stock")" ]
[ "$(cat "$build")" = vendor2 ]
vendor_fp_mock=''
system_fp_mock=system3
echo stock:3 > "$stock"
run_module post-fs-data
[ "$(cat "$target")" = patched:3 ]
[ "$(cat "$hash")" = "$(sha256sum "$stock")" ]
[ "$(cat "$build")" = system3 ]
run_module service
check_state 0 no_metamodule
[ ! -e "$root/binds" ]

library=libbluetooth_audio_session_aidl.so
patched="$root/patched/$library"
original="$root/original/$library (deleted)"
mkdir -p "$root/patched" "$root/original"
cp "$target" "$patched"
cp "$stock" "$original"

mock_process() {
    mkdir -p "$1/map_files"
    echo "1000-2000 r--p 00000000 00:00 1 $2" > "$1/maps"
    case "$2" in
        */libaudiopolicymanagerdefault.so*) mock_exe=/system/bin/audioserver ;;
        *) mock_exe=/vendor/bin/hw/audiohalservice.qti ;;
    esac
    mock_exe=${3:-$mock_exe}
    echo "${mock_exe##*/}" > "$1/comm"
    ln -s "$mock_exe" "$1/exe"
    ln -s "$2" "$1/map_files/1000-2000"
}
check_process() {
    rm -f "$root/kills" "$root/binds" "$props.debug.galaxycodectools.aptx_ad_hal_proc"
    run_module service
    check_state "$1" "$2"
    [ "$(cat "$props.debug.galaxycodectools.aptx_ad_hal_proc")" = "$3" ]
    [ "$(cat "$root/kills" 2>/dev/null || true)" = "${4:-}" ]
    [ "$(cat "$root/binds" 2>/dev/null || true)" = "${5:-}" ]
    rm -rf "$GALAXY_CODEC_PROC"/[0-9]*
}

# メタモジュールなしでは名前空間を切り替えられても未マウントを救済しない。
rm "$root/no_ns" "$GALAXY_CODEC_PROC/self/ns/mnt"
cp "$stock" "$root/init_stock"
check_process 0 no_metamodule none
cp "$target" "$stock"
cp "$target" "$root/init_stock"
mock_process "$GALAXY_CODEC_PROC/101" "$patched"
rm "$GALAXY_CODEC_PROC/101/maps"
ln -s "$patched" "$GALAXY_CODEC_PROC/101/map_files/2000-3000"
check_process 1 active verified
[ "$(cat "$root/verified_maps")" = "$GALAXY_CODEC_PROC/101/map_files/1000-2000" ]

# 両方のサービスが動いていても、選択しなかった SEH だけを使うプロセスは対象にしない。
mock_process "$GALAXY_CODEC_PROC/101" "$seh" /vendor/bin/hw/secaudiohalaidl
mock_process "$GALAXY_CODEC_PROC/303" "$patched" /vendor/bin/hw/android.hardware.audio.service
(export audio_service=secaudiohalaidl; check_process 1 active verified)

# 同じ PID を二重に終了せず、再起動後は maps だけから別名の実装を検出する。
mock_process "$GALAXY_CODEC_PROC/101" "$original"
mock_process "$root/restarted" "$patched"
mock_process "$GALAXY_CODEC_PROC/303" "$patched"
check_process 1 active restarted_verified 101
mock_process "$GALAXY_CODEC_PROC/101" "$original"
mock_process "$root/restarted" "$original"
check_process 0 mount_failed unpatched_in_proc 101
grep -q "proc_unpatched:" "$root/adb/galaxy_codec_tools_aptx_ad.log"

# 再起動先で読み取りが禁止されても未パッチと断定しない。
mock_process "$GALAXY_CODEC_PROC/101" "$original"
mock_process "$root/restarted" "$patched"
rm -rf "$root/restarted/map_files"
check_process 1 active unreadable 101
check_process 1 active not_running
mock_process "$GALAXY_CODEC_PROC/101" "$original"
rm -rf "$GALAXY_CODEC_PROC/101/map_files"
check_process 1 active unreadable
mock_process "$GALAXY_CODEC_PROC/101" "$root/missing/$library"
check_process 1 active unreadable

# 起動途中に純正ファイルが変わった場合はマウントせず、マウント後の照合失敗では解除する。
echo stock:changed > "$root/init_stock"
check_process 0 patch_failed none
cp "$original" "$root/init_stock"
touch "$root/bad_hal_mount"
check_process 0 mount_failed none "" "$(printf 'bind\numount')"
rm "$root/bad_hal_mount"
cmp "$original" "$root/init_stock"

# 自シェルだけが置換済みの場合は init 側の再マウント後に一度だけ再起動する。
cp "$original" "$root/init_stock"
mock_process "$GALAXY_CODEC_PROC/101" "$original"
mock_process "$root/restarted" "$patched"
check_process 1 active bind_restarted_verified 101 bind
cp "$original" "$root/init_stock"
touch "$root/bind_failed"
check_process 0 mount_failed none "" bind
rm "$root/bind_failed"
mkdir "$root/adb/metamodule"
cp "$original" "$stock"
mock_process "$GALAXY_CODEC_PROC/101" "$patched"
check_process 1 active bind_verified "" bind

# 標準版がない端末では導入、起動時の再生成、マウント、再起動後の照合をすべて SEH で行う。
mv "$standard" "$standard.saved"
(
    export expected_hal="$seh" audio_service=secaudiohalaidl
    MODPATH="$root/seh_module"
    mkdir "$MODPATH"
    cp -R "$root/module/bin" "$root/module/"*.sh "$root/module/module.prop" "$MODPATH/"
    . "$MODPATH/customize.sh"
    [ "$stock" = "$seh" ] && [ "$library" = "${seh##*/}" ] || exit 1
    [ "$target" = "$MODPATH/system/vendor/lib64/$library" ]
    [ "$(cat "$target")" = patched:1480 ]
    echo stock:1481 > "$seh"
    run_module post-fs-data
    check_state 1 pending_mount
    [ "$(cat "$target")" = patched:1481 ]
    [ "$(cat "$MODPATH/stock.sha256")" = "$(sha256sum "$seh")" ]
    cp "$seh" "$root/init_stock"
    mock_process "$GALAXY_CODEC_PROC/101" "$seh" /vendor/bin/hw/secaudiohalaidl
    mock_process "$root/restarted" "$target" /vendor/bin/hw/secaudiohalaidl
    rm "$GALAXY_CODEC_PROC/101/maps" "$root/restarted/maps"
    check_process 1 active bind_restarted_verified 101 bind
    cmp "$root/init_stock" "$target"

    # pidof が返しても、保護対象の名前または実行ファイルならシグナルを送らない。
    mock_process "$GALAXY_CODEC_PROC/101" "$seh" /vendor/bin/hw/secaudiohalaidl
    echo system_server > "$GALAXY_CODEC_PROC/101/comm"
    mock_process "$GALAXY_CODEC_PROC/302" "$seh" /vendor/bin/zygote64
    mock_process "$GALAXY_CODEC_PROC/303" "$seh" /system/bin/app_process64
    mock_process "$GALAXY_CODEC_PROC/304" "$seh" /vendor/bin/hw/secaudiohalaidl
    rm "$GALAXY_CODEC_PROC/304/exe"
    check_process 1 active not_running
)
mv "$standard.saved" "$standard"
cp "$patched" "$root/init_stock"
rm "$seh"

# 以下は音声 HAL と別に、無線の NVM と init の名前空間を再現する。
export GALAXY_CODEC_QHS_FW_DIR="$root/firmware" GALAXY_CODEC_BOOT_WAIT=0
mkdir "$GALAXY_CODEC_QHS_FW_DIR"
name=gngbtnv20.b3f
export nvm="$GALAXY_CODEC_QHS_FW_DIR/$name" nv_ver
nv_ver=$(printf '  WCN7881 | 20\r\n  | \t%s  \r\n' "$name")
# キャッシュなしで、空白・改行を含む複数の区切りから最後の名前だけを取り出す。
check_live_name() {
    "$1" -c 'MODDIR=$MODPATH; . "$MODDIR/qhs.sh"; qhs_live_name && [ "$live" = "$1" ]' sh "$name"
}
check_live_name "$shell"
if command -v mksh >/dev/null 2>&1; then check_live_name mksh; fi
flag="$root/adb/galaxy_codec_tools_qhs_enabled"
cache="$root/adb/galaxy_codec_tools_qhs_nvm.name"
pending="$root/adb/galaxy_codec_tools_qhs_boot_pending"
overlay="$MODPATH/system/vendor/firmware"
echo nvm:1 > "$nvm"
cp "$nvm" "$root/init_nvm"
check_qhs() {
    [ "$(cat "$props.debug.galaxycodectools.qhs_nvm")" = "$1" ]
    [ "$(cat "$props.debug.galaxycodectools.qhs_nvm_state")" = "$2" ]
    [ "$(cat "$props.debug.galaxycodectools.qhs_nvm_file")" = "${3:-none}" ]
}

run_module post-fs-data
run_module service
check_state 1 active
check_qhs 0 disabled
[ ! -e "$flag" ] && [ ! -e "$overlay" ] && [ ! -e "$pending" ] || exit 1

# オフで導入した場合は、オーバーレイを作らずに NVM の名前だけを保存する。
. "$MODPATH/customize.sh"
[ "$(cat "$MODPATH/qhs_nvm.name")" = "$name" ]
[ "$(cat "$cache")" = "$name" ]
[ ! -e "$flag" ] && [ ! -e "$overlay" ] && [ ! -e "$pending" ] || exit 1

# 最初の起動でキャッシュがない場合、ライブ値は次回用にだけ保存する。
rm "$MODPATH/qhs_nvm.name" "$cache"
echo 1 > "$flag"
nv_ver=''
run_module post-fs-data
check_qhs 0 unresolved_nvm
nv_ver="WCN7881 | 20 | $name  "
run_module service
check_qhs 0 unresolved_nvm
[ "$(cat "$cache")" = "$name" ]
[ ! -e "$overlay" ]
rm "$flag"

# アプリからの互換確認では非対応ファイルも別の候補も有効にしない。
enable_qhs() (
    MODDIR=$MODPATH
    . "$MODPATH/qhs.sh"
    qhs_enable "$1"
)
echo signed > "$nvm"
if enable_qhs "$name"; then exit 1; fi
[ ! -e "$flag" ]
echo nvm:1 > "$nvm"
if enable_qhs wrong.name; then exit 1; fi
(umask 077; enable_qhs "$name")
[ "$(cat "$flag")" = 1 ]
[ "$(cat "$cache")" = "$name" ]
[ "$(cat "$overlay/$name")" = qhs:1 ]
for dir in "$MODPATH/system" "$MODPATH/system/vendor" "$overlay"; do
    [ "$(LC_ALL=C ls -ld "$dir" | cut -c1-10)" = drwxr-xr-x ]
done
grep -Fxq "u:object_r:vendor_firmware_file:s0 $overlay" "$root/contexts"

# モジュール内の実ディレクトリを指す既知のリンクだけを許可し、外部のファイルや権限を変更しない。
(
    MODDIR="$root/link_test"
    . "$MODPATH/qhs.sh"
    qhs_patcher="$MODPATH/bin/codec_patcher"
    qhs_name=$name
    qhs_source
    outside="$root/outside"
    mkdir -p "$MODDIR/system" "$MODDIR/vendor" "$outside/firmware"
    echo original > "$outside/firmware/$name"
    chmod 0700 "$outside" "$outside/firmware"
    reject_tree() {
        if qhs_safe_tree "$MODDIR" || qhs_stage || qhs_clear_overlay "$MODDIR"; then exit 1; fi
        [ "$(cat "$outside/firmware/$name")" = original ]
        [ "$(LC_ALL=C ls -ld "$outside" | cut -c1-10)" = drwx------ ]
        [ "$(LC_ALL=C ls -ld "$outside/firmware" | cut -c1-10)" = drwx------ ]
    }
    for link in ../vendor ./../vendor "$MODDIR/vendor"; do
        ln -s "$link" "$MODDIR/system/vendor"
        qhs_safe_tree "$MODDIR"
        rm "$MODDIR/system/vendor"
    done
    # コマンド置換でリンク先の末尾の改行が消える場合も完全一致にしない。
    for link in ../../outside "$outside" ../../vendor ../vendor/ "../vendor
"; do
        ln -s "$link" "$MODDIR/system/vendor"
        reject_tree
        rm "$MODDIR/system/vendor"
    done
    rmdir "$MODDIR/vendor"
    ln -s ../vendor "$MODDIR/system/vendor"
    reject_tree
    for link in "$outside" ./system/vendor; do
        ln -s "$link" "$MODDIR/vendor"
        reject_tree
        rm "$MODDIR/vendor"
    done
    rm "$MODDIR/system/vendor"
    rmdir "$MODDIR/system"
    ln -s "$outside" "$MODDIR/system"
    reject_tree
    rm "$MODDIR/system"
    rmdir "$MODDIR"
    ln -s "$outside" "$MODDIR"
    reject_tree
)

# 設定直後は次回起動用のファイルを残し、純正の NVM に bind しない。
qhs_prop="$props.debug.galaxycodectools.qhs_nvm"
rm -f "$qhs_prop" "${qhs_prop}_state" "${qhs_prop}_file"
check_qhs_unpublished() {
    run_module service
    [ ! -e "$qhs_prop" ]
    [ ! -e "${qhs_prop}_state" ]
    [ ! -e "${qhs_prop}_file" ]
    [ ! -e "$root/qhs_mounts" ]
    [ ! -e "$pending" ]
    [ "$(cat "$flag")" = 1 ]
    [ "$(cat "$MODPATH/qhs_nvm.name")" = "$name" ]
    [ "$(cat "$overlay/$name")" = "${1:-qhs:1}" ]
}
check_qhs_unpublished
[ "$(cat "$root/init_nvm")" = nvm:1 ]

# 内容が一致しても純正のまま、またはパッチ済みでも内容が異なる場合は公開しない。
cp "$nvm" "$overlay/$name"
check_qhs_unpublished nvm:1
echo qhs:1 > "$overlay/$name"
echo qhs:2 > "$root/init_nvm"
check_qhs_unpublished

# 先行マウント済みでも起動未完了、ライブ名の不一致、HAL の異常では撤去も公開もしない。
cp "$overlay/$name" "$root/init_nvm"
(export GALAXY_CODEC_BOOT_WAIT=1 boot_completed=0; check_qhs_unpublished)
(export nv_ver="chip | other.b3f"; check_qhs_unpublished)
(export bt_health=loop; check_qhs_unpublished)

# 更新直後に post-fs-data が省略されても、init 側の先行マウントから状態を復元する。
[ ! -e "$pending" ]
(export GALAXY_CODEC_BOOT_WAIT=1 boot_completed=1; run_module service)
check_qhs 1 active "$name"
[ ! -e "$pending" ]
[ ! -e "$root/qhs_mounts" ]
[ "$(cat "$nvm")" = nvm:1 ]

# 起動時に記録された失敗や無効化の理由は先行マウントがあっても上書きしない。
resetprop -n debug.galaxycodectools.qhs_nvm 0
for reason in auto_rollback patch_failed disabled; do
    resetprop -n debug.galaxycodectools.qhs_nvm_state "$reason"
    run_module service
    check_qhs 0 "$reason" "$name"
done
cp "$nvm" "$root/init_nvm"
. "$MODPATH/customize.sh"
nv_ver=''
run_module post-fs-data
check_qhs 0 pending_mount "$name"
[ -f "$pending" ]
[ "$(cat "$MODPATH/qhs_stock.sha256")" = "$(sha256sum "$nvm")" ]
[ "$(cat "$MODPATH/qhs_stock.build")" = system3 ]
cp "$overlay/$name" "$root/init_nvm"
rm -f "$root/kills"
run_module service
check_state 1 active
check_qhs 1 active "$name"
[ ! -e "$root/kills" ]
[ ! -e "$pending" ]
[ "$(cat "$nvm")" = nvm:1 ]

# 先行マウント中に同じ版を再導入しても、純正のハッシュを記録し直さない。
stock_hash=$(cat "$MODPATH/qhs_stock.sha256")
cp "$overlay/$name" "$nvm"
. "$MODPATH/customize.sh"
run_module post-fs-data
run_module service
check_qhs 1 active "$name"
[ "$(cat "$MODPATH/qhs_stock.sha256")" = "$stock_hash" ]

# 純正更新の再生成と永続キャッシュからの復元。必要な場合だけ bind する。
rm "$MODPATH/qhs_nvm.name"
echo nvm:2 > "$nvm"
cp "$nvm" "$root/init_nvm"
run_module post-fs-data
[ "$(cat "$overlay/$name")" = qhs:2 ]
[ "$(cat "$MODPATH/qhs_stock.sha256")" = "$(sha256sum "$nvm")" ]
# 設定や制御コマンドのない環境でも、起動後の bind では稼働中の HAL を入れ替える。
(export bt_health=stable; run_module service)
check_qhs 1 active "$name"
[ "$(cat "$root/qhs_mounts")" = bind ]
[ "$(cat "$root/kills")" = 400 ]
[ "$(cat "$root/bt_pid")" = 401 ]
rm "$root/kills" "$root/bt_pid"

# NVM の破損と生成失敗があっても音声 HAL の導入・起動を完了する。
touch "$root/patch_error"
. "$MODPATH/customize.sh"
run_module post-fs-data
check_state 1 pending_mount
run_module service
check_state 1 active
check_qhs 0 patch_failed "$name"
[ ! -e "$overlay" ]
[ ! -e "$pending" ]
rm "$root/patch_error"
echo signed > "$nvm"
run_module post-fs-data
run_module service
check_qhs 0 patch_failed "$name"
check_state 1 active
echo nvm:2 > "$nvm"
for invalid in '' '  ' '../bad' 'bad..file' 'sub/file' '.hidden' 'bad name' 'gngbtfw20.mbn' 'aptx_adaptive_enc_module.so.1'; do
    nv_ver="chip | $invalid"
    run_module post-fs-data
    check_qhs 0 unresolved_nvm
done
nv_ver=''
run_module post-fs-data
check_qhs 0 pending_mount "$name"
run_module post-fs-data
run_module service
check_qhs 0 auto_rollback
check_state 1 active
[ ! -e "$flag" ]
[ ! -e "$pending" ]
[ ! -e "$overlay" ]

# 先行マウント時のビルド変更は純正の識別子を更新せずに拒否する。
echo 1 > "$flag"
echo qhs:2 > "$nvm"
vendor_fp_mock=vendor4
run_module post-fs-data
run_module service
check_qhs 0 patch_failed "$name"
check_state 1 active
[ ! -e "$overlay" ]
[ ! -e "$pending" ]
[ "$(cat "$MODPATH/qhs_stock.build")" = system3 ]
echo nvm:3 > "$nvm"
cp "$nvm" "$root/init_nvm"
run_module post-fs-data
nv_ver="chip | other.b3f"
run_module service
check_qhs 0 unresolved_nvm other.b3f
[ "$(cat "$cache")" = other.b3f ]
[ "$(cat "$MODPATH/qhs_nvm.name")" = other.b3f ]
[ ! -e "$overlay" ]
nv_ver="chip | $name"
touch "$root/adb/metamodule/disable"
run_module post-fs-data
run_module service
check_qhs 0 no_metamodule "$name"
rm "$root/adb/metamodule/disable"
touch "$root/bind_failed"
run_module post-fs-data
run_module service
check_qhs 0 mount_failed "$name"
rm "$root/bind_failed"

# init 側に別の純正が現れた場合は古い生成物で覆わない。
echo nvm:4 > "$root/init_nvm"
run_module post-fs-data
run_module service
check_qhs 0 patch_failed "$name"
[ "$(cat "$root/init_nvm")" = nvm:4 ]
cp "$nvm" "$root/init_nvm"

# 起動未完了で待機期限を超えた場合は、次回の復帰ガードを残す。
export GALAXY_CODEC_BOOT_WAIT=1 boot_completed=0
run_module post-fs-data
run_module service
check_qhs 0 mount_failed "$name"
[ -e "$pending" ]
run_module post-fs-data
check_qhs 0 auto_rollback
boot_completed=1

cat > "$root/bin/cmd" <<'CMD'
#!/bin/sh
[ "$1" = bluetooth_manager ] || exit 1
echo "$2" >> "$root/events"
# One UI 9 のコマンドが標準出力に書き込む実行通知を再現する。
echo "ShellCommand: Exec $2"
case "$2" in
    disable)
        touch "$root/bt_disabled"
        [ "${ble_resident:-}" = 1 ] || rm -f "$root/bluetooth" ;;
    enable) rm -f "$root/bt_disabled"; touch "$root/bluetooth" ;;
    wait-for-state:STATE_OFF|wait-for-state:STATE_ON) [ "${wait_failed:-}" != 1 ] ;;
    *) exit 1 ;;
esac
CMD
cat > "$root/bin/timeout" <<'TIMEOUT'
#!/bin/sh
echo "$1 $4" >> "$root/timeouts"
shift
exec "$@"
TIMEOUT
cat > "$root/bin/settings" <<'SETTINGS'
#!/bin/sh
[ "$*" = "get global bluetooth_on" ] || exit 1
if [ -e "$root/bt_disabled" ]; then
    printf '0\r\n'
else
    printf '%s\r\n' "${bt_setting-null}"
fi
SETTINGS
chmod +x "$root/bin/cmd" "$root/bin/settings" "$root/bin/timeout"

# 有効な Bluetooth を復帰し、次の先行マウント時には一切再起動しない。
echo 1 > "$flag"
touch "$root/bluetooth"
export bt_health=stable
run_module post-fs-data
run_module service
check_qhs 1 active "$name"
[ "$(cat "$root/kills")" = 400 ]
[ "$(cat "$root/bt_pid")" = 401 ]
[ "$(cat "$root/events")" = "$(printf 'disable\nwait-for-state:STATE_OFF\nenable\nwait-for-state:STATE_ON')" ]
[ -f "$root/bluetooth" ]
rm "$root/kills" "$root/bt_pid" "$root/events"
run_module post-fs-data
run_module service
check_qhs 1 active "$name"
[ ! -e "$root/kills" ] && [ ! -e "$root/events" ] || exit 1
cp "$nvm" "$root/init_nvm"

# 連続再起動・初回起動直後の消滅では、自分の bind を外して設定も戻す。
for bt_health in loop exit; do
    if [ "$bt_health" = exit ]; then
        mv "$MODPATH/system/vendor" "$MODPATH/vendor"
        ln -s ../vendor "$MODPATH/system/vendor"
    fi
    rm -f "$root/pid_count" "$root/qhs_mounts" "$root/events" "$root/kills"
    echo 1 > "$flag"
    run_module post-fs-data
    run_module service
    check_state 1 active
    check_qhs 0 bt_failed "$name"
    [ "$(cat "$root/qhs_mounts")" = "$(printf 'bind\numount')" ]
    [ "$(head -1 "$root/kills")" = 400 ]
    [ "$(grep -c '^enable$' "$root/events")" = 2 ]
    [ -f "$root/bluetooth" ]
    [ ! -e "$flag" ]
    [ ! -e "$pending" ]
    [ ! -e "$overlay" ]
    cmp "$nvm" "$root/init_nvm"
done
rm "$MODPATH/system/vendor"
mv "$MODPATH/vendor" "$MODPATH/system/vendor"
rm "$root/bluetooth" "$root/timeouts" "$root/events" "$root/kills"
bt_health=off
echo 1 > "$flag"
run_module post-fs-data
run_module service
check_qhs 1 active "$name"
# 既定の AIDL 以外も列挙し、稼働中の HAL が見つかった後はその実装のみを監視する。
check_bt() (
    MODDIR=$MODPATH
    SLEEP_SEC=0
    . "$MODDIR/qhs.sh"
    export bt_live="$1" bt_health="$2" trace_pid=1
    rm -f "$root/pid_count" "$root/pid_trace"
    status=0
    qhs_bt_healthy || status=$?
    [ "$status" = "$3" ]
    [ "$bt_bin" = "$bt_live" ]
    [ "$(grep -vc "^$bt_live$" "$root/pid_trace" || true)" = "$4" ]
    [ "$(tail -1 "$root/pid_trace")" = "$bt_live" ]
)
skipped=0
for service in android.hardware.bluetooth@aidl-service-qti android.hardware.bluetooth-service-qti \
               android.hardware.bluetooth@1.1-service-qti android.hardware.bluetooth@1.0-service-qti; do
    check_bt "$service" once 0 "$skipped"
    check_bt "$service" exit 1 "$skipped"
    check_bt "$service" loop 1 "$skipped"
    skipped=$((skipped + 1))
done
(GALAXY_CODEC_BT_HAL_BIN=custom.qti check_bt custom.qti once 0 0)

apm_lib=libaudiopolicymanagerdefault.so
apm_file="$MODPATH/system/lib64/$apm_lib"
apm_props="$props.debug.galaxycodectools.apm_fast_switch"
apm_sha="$MODPATH/apm_stock.sha256"
apm_id="$MODPATH/apm_stock.build"
apm_input=$GALAXY_CODEC_APM_STOCK
check_apm() {
    [ "$(cat "$apm_props")" = "$1" ]
    [ "$(cat "${apm_props}_state")" = "$2" ]
    [ "$(cat "${apm_props}_proc")" = "$3" ]
}
check_apm_service() {
    rm -f "$root/kills" "$root/apm_mounts"
    run_module service
    check_apm "$1" "$2" "$3"
    [ "$(cat "$root/kills" 2>/dev/null || true)" = "${4:-}" ]
    [ "$(cat "$root/apm_mounts" 2>/dev/null || true)" = "${5:-}" ]
    rm -rf "$GALAXY_CODEC_PROC/411" "$GALAXY_CODEC_PROC/412" "$GALAXY_CODEC_PROC/422"
}

# APM 非対応でも HAL と QHS の状態を変更しない。
echo unsupported > "$apm_input"
. "$MODPATH/customize.sh"
run_module post-fs-data
run_module service
check_apm 0 patch_failed none
check_state 1 active
check_qhs 1 active "$name"
[ ! -e "$apm_file" ]

# HAL 非対応時も APM と QHS を独立に準備する。両方非対応なら導入しない。
echo unsupported > "$stock"
mkdir -p "$MODPATH/system/vendor/lib64"
if ( . "$MODPATH/customize.sh" ) 2>/dev/null; then exit 1; fi
[ ! -e "$MODPATH/system/vendor/lib64" ]
[ -f "$overlay/$name" ]
echo apm:1 > "$apm_input"
cp "$apm_input" "$root/init_apm"
. "$MODPATH/customize.sh"
[ ! -f "$target" ]
[ "$(cat "$apm_file")" = fast:1 ]
[ "$(cat "$apm_id")" = system3 ]
[ "$(cat "$apm_sha")" = "$(sha256sum "$apm_input")" ]
[ "$(LC_ALL=C ls -l "$apm_file" | cut -c1-10)" = -rw-r--r-- ]
grep -q 'u:object_r:system_lib_file:s0' "$root/contexts"
run_module post-fs-data
check_state 0 patch_failed
check_apm 0 pending_mount none
check_apm_service 1 active not_running "" bind
check_state 0 patch_failed
check_qhs 1 active "$name"
cmp "$apm_file" "$root/init_apm"
echo stock:3 > "$stock"

# マウント中の上書き導入と vendor だけの変更では純正ハッシュとシステムビルドを保持する。
apm_original=$(cat "$apm_sha")
mv "$apm_sha" "$prev/apm_stock.sha256"
mv "$apm_id" "$prev/apm_stock.build"
cp "$apm_file" "$apm_input"
vendor_fp_mock=vendor5
. "$MODPATH/customize.sh"
run_module post-fs-data
check_apm 0 pending_mount none
[ "$(cat "$apm_sha")" = "$apm_original" ]
[ "$(cat "$apm_id")" = system3 ]
check_apm_service 1 active not_running
check_state 1 active
rm "$prev/apm_stock.sha256" "$prev/apm_stock.build"

# OTA で隠された純正 APM を init 側で取り出し、同じ起動中に再生成する。
mkdir -p "$GALAXY_CODEC_PROC/1"
echo "123 1 0:1 / $apm_input rw - tmpfs tmpfs rw" > "$GALAXY_CODEC_PROC/1/mountinfo"
# 親が tmpfs の単独マウントは、空ファイルが露出するため解除しない。
echo "124 1 0:2 / $root rw shared:1 - tmpfs tmpfs rw" >> "$GALAXY_CODEC_PROC/1/mountinfo"
(
    MODDIR=$MODPATH
    . "$MODDIR/qhs.sh"
    . "$MODDIR/apm.sh"
    if apm_uncover; then exit 1; fi
    [ ! -e "$root/apm_mounts" ]
    cmp "$root/init_apm" "$apm_file"
)
echo "125 1 0:3 / $root rw - ext4 /dev/data rw" >> "$GALAXY_CODEC_PROC/1/mountinfo"
echo apm:2 > "$root/underlying_apm"
system_fp_mock=system4
run_module post-fs-data
check_apm 0 pending_mount none
[ "$(cat "$root/apm_mounts")" = umount ]
[ "$(cat "$apm_file")" = fast:2 ]
[ "$(cat "$apm_id")" = system4 ]
cp "$root/underlying_apm" "$apm_input"
[ "$(cat "$apm_sha")" = "$(sha256sum "$apm_input")" ]
check_apm_service 1 active not_running "" bind

# 自シェルで既に純正が見えていても init 側の古い単独マウントを解除する。
system_fp_mock=system4b
echo apm:2b > "$apm_input"
cp "$apm_input" "$root/underlying_apm"
rm "$root/apm_mounts"
run_module post-fs-data
[ "$(cat "$root/apm_mounts")" = umount ]
[ "$(cat "$apm_file")" = fast:2b ]
check_apm_service 1 active not_running "" bind

# ディレクトリのマウントは外さず、旧版を撤去して次回の純正検出まで待つ。
rm "$GALAXY_CODEC_PROC/1/mountinfo"
cp "$apm_file" "$apm_input"
system_fp_mock=system5
rm -f "$root/apm_mounts"
run_module post-fs-data
check_apm 0 patch_failed none
[ ! -e "$apm_file" ]
[ ! -e "$root/apm_mounts" ]
check_apm_service 0 patch_failed none
check_state 1 active
echo apm:3 > "$apm_input"
run_module post-fs-data
check_apm 0 pending_mount none
[ "$(cat "$apm_file")" = fast:3 ]
[ "$(cat "$apm_id")" = system5 ]
cp "$apm_file" "$root/init_apm"
check_apm_service 1 active not_running
# ビルドが変わらなくてもハッシュの変化と破損を検出する。
echo apm:4 > "$apm_input"
run_module post-fs-data
[ "$(cat "$apm_file")" = fast:4 ]
cp "$apm_file" "$root/init_apm"
check_apm_service 1 active not_running
echo broken > "$apm_file"
run_module post-fs-data
[ "$(cat "$apm_file")" = fast:4 ]
echo apm:other > "$root/init_apm"
check_apm_service 0 patch_failed none
[ "$(cat "$root/init_apm")" = apm:other ]
cp "$apm_input" "$root/init_apm"
touch "$root/adb/metamodule/disable"
check_apm_service 0 no_metamodule none
rm "$root/adb/metamodule/disable"
touch "$root/apm_bind_failed"
check_apm_service 0 mount_failed none "" bind
rm "$root/apm_bind_failed"

# ビルド情報や純正ハッシュが欠けている場合は、cat のエラーを残さず bind を中止する。
for metadata in "$apm_id" "$apm_sha"; do
    mv "$metadata" "$metadata.saved"
    check_apm_service 0 patch_failed none
    mv "$metadata.saved" "$metadata"
done
if grep -E 'cat: .*apm_stock\.(build|sha256)' "$root/adb/galaxy_codec_tools_aptx_ad.log"; then exit 1; fi

# audioserver と別名のプロセス、読み取れないマッピング、再起動の成功と失敗。
apm_old="$root/original/$apm_lib (deleted)"
apm_fast="$root/patched/$apm_lib"
cp "$apm_input" "$apm_old"
cp "$apm_file" "$apm_fast"
mock_process "$GALAXY_CODEC_PROC/411" "$apm_fast"
check_apm_service 1 active bind_verified "" bind
mock_process "$GALAXY_CODEC_PROC/411" "$apm_fast"
rm "$GALAXY_CODEC_PROC/411/maps"
check_apm_service 1 active verified
mock_process "$GALAXY_CODEC_PROC/411" "$apm_old"
rm -rf "$GALAXY_CODEC_PROC/411/map_files"
check_apm_service 1 active unreadable
mkdir -p "$root/unrelated"
echo unknown > "$root/unrelated/$apm_lib"
mock_process "$GALAXY_CODEC_PROC/412" "$root/unrelated/$apm_lib"
check_apm_service 1 active unreadable
mock_process "$GALAXY_CODEC_PROC/411" "$apm_old"
mock_process "$root/apm_restarted" "$apm_fast"
check_apm_service 1 active restarted_verified 411
mock_process "$GALAXY_CODEC_PROC/412" "$apm_old"
mock_process "$root/apm_restarted" "$apm_fast"
check_apm_service 1 active restarted_verified 412

# bind 後に audioserver を再起動し、後継プロセスの検証が済んでから有効にする。
cp "$apm_input" "$root/init_apm"
run_module post-fs-data
check_apm 0 pending_mount none
mock_process "$GALAXY_CODEC_PROC/411" "$apm_old"
mock_process "$root/apm_restarted" "$apm_fast"
check_apm_service 1 active bind_restarted_verified 411 bind

mock_process "$GALAXY_CODEC_PROC/411" "$apm_old"
mock_process "$root/apm_restarted" "$apm_old"
cp "$apm_input" "$root/init_apm"
cp "$apm_input" "$root/underlying_apm"
check_apm_service 0 mount_failed none 411 "$(printf 'bind\numount')"
check_state 1 active
check_qhs 1 active "$name"
cmp "$apm_input" "$root/init_apm"

# 旧版の永続値とライブ作業領域を削除し、無関係のプロパティは残す。
mkdir -p "$root/adb/galaxy_codec_tools_live" "$root/local/tmp/galaxy_codec_tools_live"
touch "$root/adb/galaxy_codec_tools_live/.prepared.123" "$root/local/tmp/galaxy_codec_tools_live/hal"
touch "$props.$r21" "$props.$r22" "$props.$r22.other"
touch "$pending" "$MODPATH/apm_prepared" "$MODPATH/apm_prepared.123456" "$apm_sha.tmp" "$apm_id.tmp"
run_module uninstall
[ "$(cat "$root/prop_deleted")" = "$(printf '%s\n%s' "$r21" "$r22")" ]
[ ! -e "$props.$r21" ] && [ ! -e "$props.$r22" ] && [ -e "$props.$r22.other" ] || exit 1
[ ! -e "$root/adb/galaxy_codec_tools_live" ]
[ ! -e "$root/local/tmp/galaxy_codec_tools_live" ]
[ ! -e "$MODPATH/apm_prepared" ]
[ ! -e "$MODPATH/apm_prepared.123456" ]
[ ! -e "$apm_sha.tmp" ]
[ ! -e "$apm_id.tmp" ]
[ ! -e "$flag" ]
[ ! -e "$cache" ]
[ ! -e "$pending" ]

# 初回の APM 単独導入で HAL 用の空ディレクトリを残さない。
(
    MODPATH="$root/apm_only"
    mkdir -p "$MODPATH/system/vendor/lib64"
    cp -R "$root/module/bin" "$MODPATH/"
    cp "$root/module/customize.sh" "$root/module/audio.sh" "$root/module/apm.sh" "$root/module/qhs.sh" "$MODPATH/"
    echo unsupported > "$standard"
    . "$MODPATH/customize.sh"
    [ -f "$MODPATH/system/lib64/$apm_lib" ]
    [ ! -e "$MODPATH/system/vendor" ]
)

# ライブ適用では、単独 bind とディレクトリ overlay を mountinfo の別エントリで再現する。
export mountinfo="$GALAXY_CODEC_PROC/1/mountinfo"
export live_dir="$root/adb/galaxy_codec_tools_live" fallback="$root/local/tmp/galaxy_codec_tools_live"
mkdir -p "$root/local/tmp" "$GALAXY_CODEC_PROC/1"
echo "10 1 0:2 / $GALAXY_CODEC_QHS_FW_DIR rw - overlay overlay rw" > "$mountinfo"
echo "11 1 0:3 / $nvm.other rw - tmpfs tmpfs rw" >> "$mountinfo"
cp "$mountinfo" "$root/shared"
touch "$root/live_test"
cat > "$root/bin/mount" <<'MOUNT'
#!/bin/sh
set -eu
[ "$1 $2" = "-o bind" ] && [ -f "$3" ] || exit 1
case "$4" in "$standard"|"$seh"|"$GALAXY_CODEC_APM_STOCK"|"$nvm") ;; *) exit 1 ;; esac
[ ! -e "$4.original" ] && [ ! -e "$root/bind_failed" ] || exit 1
cp "$4" "$4.original"
cp "$3" "$4"
if [ -e "$root/bad_mount" ]; then echo invalid > "$4"; fi
echo "20 1 0:1 $3 $4 rw - ext4 /dev/data rw" >> "$mountinfo"
echo "bind $4" >> "$root/events"
MOUNT
cat > "$root/bin/umount" <<'UMOUNT'
#!/bin/sh
set -eu
echo "umount $*" >> "$root/events"
[ ! -e "$root/umount_failed" ] || exit 1
if [ "$1" = -l ]; then shift; elif [ -e "$root/lazy" ]; then exit 1; fi
[ -f "$1.original" ] || exit 1
mv "$1.original" "$1"
# 多段マウントでは対象の最上段だけを外す。
awk -v path="$1" 'NR == FNR { if ($5 == path) top=NR; next } FNR != top' \
    "$mountinfo" "$mountinfo" > "$mountinfo.tmp"
mv "$mountinfo.tmp" "$mountinfo"
UMOUNT
chmod +x "$root"/bin/*
rm -f "$root/kills" "$root/events"
rm -rf "$GALAXY_CODEC_PROC/422" "$GALAXY_CODEC_PROC/101" "$GALAXY_CODEC_PROC/202"
run_live() {
    "$shell" -c 'kill() { "$root/bin/kill" "$@"; }; . "$0"' "$MODPATH/live_apply.sh" "$@"
}
live_ok() {
    output=$(run_live "$@") || { echo "$output" >&2; exit 1; }
    [ "$output" = GCT_LIVE_APPLIED ] ||
        [ "$output" = "$(printf 'GCT_QHS_ACTIVE\nGCT_LIVE_APPLIED')" ] ||
        { echo "$output" >&2; exit 1; }
}
live_failure() {
    marker=$1
    shift
    if output=$(run_live "$@"); then exit 1; fi
    [ "$output" = "$marker" ] || exit 1
}
live_error() {
    reason=$1
    shift
    live_failure "" "$@" 2>"$root/live_error"
    grep -Fxq "QHS $reason" "$root/live_error"
}

# 別ユーザーが用意した作業領域は、処理やファイル作成の前に拒否する。
printf '#!/bin/sh\necho %s\n' "$(( $(id -u) + 1 ))" > "$root/bin/stat"
chmod +x "$root/bin/stat"
live_failure "" qhs-on "$name"
[ ! -e "$live_dir/.lock" ]
[ -z "$(find "$live_dir" -name '.prepared*' -print)" ]
rm "$root/bin/stat"

# 競合する呼び出しが先行処理のロックや一時ファイルを消さないことを確認する。
mkdir "$live_dir/.lock"
touch "$live_dir/.prepared.123"
live_failure "" apply 2>"$root/lock_error"
[ -f "$live_dir/.prepared.123" ]
rmdir "$live_dir/.lock"
rm "$live_dir/.prepared.123"
check_clean_live() {
    [ ! -e "$live_dir/.lock" ]
    [ -z "$(find "$live_dir" -name '.prepared*' -print)" ]
}

# プロセスの起動前はマウント確認を必須にし、失敗時には正常とみなさない。
echo stock:3 > "$standard"
echo apm:4 > "$apm_input"
touch "$root/bad_mount"
live_failure "" apply
check_state 0 mount_failed
check_clean_live
rm "$root/bad_mount"
: > "$root/prop_calls"
live_ok apply
check_state 1 active
check_apm 1 active live_not_running
[ "$(cat "$props.debug.galaxycodectools.aptx_ad_hal_proc")" = live_not_running ]
for key in "$r21" "$r22"; do grep -Fxq -- "-n $key true" "$root/prop_calls"; done
grep -Eq '/[.]prepared[.][0-9]+$' "$root/contexts"
check_clean_live
umount "$standard"
umount "$apm_input"
cmp "$mountinfo" "$root/shared"
rm "$root/events"

# ライブ適用でも SEH の名前で bind し、実際に古いライブラリを使うサービスだけを再起動する。
mv "$standard" "$standard.saved"
(
    export audio_service=android.hardware.audio.service GALAXY_CODEC_LIVE_DIR="$root/live_seh"
    echo unsupported > "$apm_input"
    echo stock:1480 > "$seh"
    cp "$seh" "$root/original/${seh##*/}"
    echo patched:1480 > "$root/patched/${seh##*/}"
    mock_process "$GALAXY_CODEC_PROC/101" "$root/original/${seh##*/}" /vendor/bin/hw/android.hardware.audio.service
    mock_process "$root/restarted" "$root/patched/${seh##*/}" /vendor/bin/hw/android.hardware.audio.service
    mock_process "$GALAXY_CODEC_PROC/301" "$root/original/${seh##*/}" /system/bin/app_process64
    mock_process "$GALAXY_CODEC_PROC/302" "$root/original/${seh##*/}" /vendor/bin/hw/zygote
    mock_process "$GALAXY_CODEC_PROC/303" "$root/original/${seh##*/}" /vendor/bin/hw/android.hardware.audio.service
    echo system_server > "$GALAXY_CODEC_PROC/303/comm"
    rm "$GALAXY_CODEC_PROC/101/maps"
    live_ok apply
    check_state 1 active
    [ "$(cat "$props.debug.galaxycodectools.aptx_ad_hal_proc")" = live_restarted_verified ]
    [ "$(cat "$root/kills")" = 101 ]
    cmp "$seh" "$GALAXY_CODEC_LIVE_DIR/${seh##*/}"
    [ ! -e "$GALAXY_CODEC_LIVE_DIR/${standard##*/}" ]
    umount "$seh"
    cmp "$mountinfo" "$root/shared"
    rm -rf "$GALAXY_CODEC_PROC/202" "$GALAXY_CODEC_PROC/30"[123]
    rm "$root/kills" "$root/events"
)
mv "$standard.saved" "$standard"

# 無関係な同名ライブラリの利用者はそのままに、未パッチの対象だけを再起動する。
echo stock:3 > "$stock"
echo apm:4 > "$apm_input"
echo nvm:3 > "$nvm"
mock_process "$GALAXY_CODEC_PROC/101" "$original"
mock_process "$GALAXY_CODEC_PROC/303" "$original" /system/bin/app_process64
mock_process "$root/restarted" "$patched"
mock_process "$GALAXY_CODEC_PROC/411" "$apm_old"
mock_process "$root/apm_restarted" "$apm_fast"
touch "$root/bluetooth" "$root/no_ns"
if run_live apply; then exit 1; fi
[ ! -e "$root/kills" ]
rm "$root/no_ns"
live_ok apply
check_state 1 active
check_apm 1 active live_restarted_verified
[ "$(cat "$props.debug.galaxycodectools.aptx_ad_hal_proc")" = live_restarted_verified ]
[ "$(cat "$props.debug.galaxycodectools.aptx_ad_hal_ver")" = "$(sed -n 's/^versionCode=//p' "$MODPATH/module.prop")" ]
[ "$(cat "$props.persist.vendor.qcom.bluetooth.aptxadaptiver2_1_support")" = true ]
[ "$(cat "$props.persist.vendor.qcom.bluetooth.aptxadaptiver2_2_support")" = true ]
[ "$(cat "$root/kills")" = "$(printf '101\n411\n500')" ]
cmp "$stock" "$patched"
cmp "$apm_input" "$apm_fast"
for file in "$live_dir/$library" "$live_dir/$apm_lib"; do
    [ "$(LC_ALL=C ls -l "$file" | cut -c1-10)" = -rw-r--r-- ]
done

# 再適用では古い bind を一度だけ外し、検証済みの音声デーモンを終了しない。
rm "$root/kills" "$root/events"
mv "$root/bin/resetprop" "$root/bin/setprop"
rm "$props.debug.galaxycodectools.aptx_ad_hal"
live_ok apply
check_state 1 active
check_apm 1 active live_verified
[ "$(cat "$props.debug.galaxycodectools.aptx_ad_hal_proc")" = live_verified ]
[ "$(cat "$root/kills")" = 500 ]
[ "$(cat "$root/events")" = "$(printf 'umount %s\nbind %s\numount %s\nbind %s' "$stock" "$stock" "$apm_input" "$apm_input")" ]
umount "$stock"
umount "$apm_input"
cmp "$mountinfo" "$root/shared"

# 下層にファイルのマウントがあっても、自前の最上段だけを再適用・失敗時に解除する。
echo "15 1 0:5 /lower $stock rw - ext4 /dev/data rw" >> "$mountinfo"
cp "$mountinfo" "$root/lower"
rm "$root/bluetooth"
live_ok apply
rm "$root/events"
live_ok apply
[ "$(grep -Fxc "umount $stock" "$root/events")" = 1 ]
[ "$(awk -v path="$stock" '$5 == path {n++} END {print n}' "$mountinfo")" = 2 ]
# resetprop がなければ未設定の永続値を setprop で作らず、HAL だけを解除する。
mv "$props.$r21" "$root/saved_r21"
live_ok apply
[ ! -e "$props.$r21" ]
mv "$root/saved_r21" "$props.$r21"
check_state 0 mount_failed
umount "$apm_input"
cmp "$mountinfo" "$root/lower"
cp "$root/shared" "$mountinfo"
touch "$root/bluetooth"

# root 管理ツールと /data/adb が使えず、init と同じ名前空間で直接実行する場合。
mkdir -p "$GALAXY_CODEC_PROC/1/ns" "$GALAXY_CODEC_PROC/self/ns"
ln -s 'mnt:[12]' "$GALAXY_CODEC_PROC/1/ns/mnt"
ln -s 'mnt:[12]' "$GALAXY_CODEC_PROC/self/ns/mnt"
touch "$root/no_ns"
mv "$root/adb" "$root/saved_adb"
touch "$root/adb"
rm "$root/bluetooth" "$root/kills"
live_ok apply
check_state 1 active
check_apm 1 active live_verified
[ -f "$fallback/$library" ]
[ ! -e "$root/kills" ]
live_ok qhs-on "$name"
check_qhs 1 active "$name"
live_ok qhs-off
check_qhs 0 disabled "$name"
[ ! -e "$root/bluetooth" ]
umount "$stock"
umount "$apm_input"
rm "$root/adb" "$root/no_ns"
mv "$root/saved_adb" "$root/adb"
mv "$root/bin/setprop" "$root/bin/resetprop"

# 片方のみ対応する場合は続行。両方が失敗したときやマッピングを読めないときは成功を返さない。
echo unsupported > "$stock"
live_ok apply
check_state 0 patch_failed
check_apm 1 active live_verified
umount "$apm_input"
echo unsupported > "$apm_input"
if run_live apply; then exit 1; fi
echo stock:3 > "$stock"
live_ok apply
check_state 1 active
check_apm 0 patch_failed none
mv "$GALAXY_CODEC_PROC/202/map_files" "$root/hidden"
if run_live apply; then exit 1; fi
[ ! -e "$root/kills" ]
mv "$root/hidden" "$GALAXY_CODEC_PROC/202/map_files"

# pidof で見つからない HAL と audioserver も、実行ファイルと読み込み先を再確認する。
rm -rf "$GALAXY_CODEC_PROC/202" "$GALAXY_CODEC_PROC/422"
mock_process "$GALAXY_CODEC_PROC/101" "$original" /vendor/bin/hw/android.hardware.audio.service-aidl
mock_process "$root/restarted" "$patched" /vendor/bin/hw/android.hardware.audio.service-aidl
mock_process "$GALAXY_CODEC_PROC/304" "$original" /data/app/example/bin/audio
mock_process "$GALAXY_CODEC_PROC/411" "$apm_old"
mock_process "$root/apm_restarted" "$apm_fast"
mock_process "$GALAXY_CODEC_PROC/412" "$apm_old" /vendor/bin/hw/android.hardware.audio.service-aidl
echo apm:4 > "$apm_input"
(export audio_alias=1; live_ok apply)
check_state 1 active
check_apm 1 active live_restarted_verified
[ "$(cat "$props.debug.galaxycodectools.aptx_ad_hal_proc")" = live_restarted_verified ]
[ "$(cat "$root/kills")" = "$(printf '101\n411')" ]
cmp "$stock" "$patched"
cmp "$apm_input" "$apm_fast"
umount "$apm_input"
echo unsupported > "$apm_input"
rm "$root/kills" "$GALAXY_CODEC_PROC/202/exe"
ln -s /odm/bin/hw/audio-hal "$GALAXY_CODEC_PROC/202/exe"
(export audio_alias=1; live_ok apply)
[ "$(cat "$props.debug.galaxycodectools.aptx_ad_hal_proc")" = live_verified ]
[ ! -e "$root/kills" ]

# R2.2 だけが書き込めない端末では R2.1 を維持し、必須の R2.1 が失敗した場合は解除する。
rm -f "$props.$r21" "$props.$r22"
(export fail_prop="$r22"; live_ok apply)
check_state 1 active
[ "$(cat "$root/prop_errors")" = "$r22" ]
[ "$(cat "$props.$r21")" = true ]
[ ! -e "$props.$r22" ]
if (export fail_prop="$r21"; run_live apply); then exit 1; fi
check_state 0 mount_failed
[ "$(tail -1 "$root/prop_errors")" = "$r21" ]
[ "$(cat "$stock")" = stock:3 ]

# Bluetooth が列挙直後に終了した場合は成功とし、生存したままの終了失敗は無視しない。
touch "$root/bluetooth"
(export vanished_pid=500; live_ok apply)
check_state 1 active
[ "$(cat "$root/probes")" = 500 ]
if (export denied_pid=500; run_live apply); then exit 1; fi
[ "$(cat "$root/probes")" = "$(printf '500\n500')" ]
[ "$(cat "$root/kills")" = "$(printf '500\n500')" ]
rm "$root/probes" "$root/kills" "$root/bluetooth"
umount "$stock"
echo apm:4 > "$apm_input"

# KSU の新規導入直後は更新先だけが本体で、初回起動までは現行側に管理用の二つのファイルしかない。
update="$root/adb/modules_update/galaxy_codec_tools_aptx_adaptive"
mv "$prev" "$root/previous_module"
mkdir -p "$prev" "$update/system/vendor/lib64"
cp "$MODPATH/module.prop" "$prev/"
touch "$prev/update"
cp "$MODPATH/module.prop" "$MODPATH/qhs.sh" "$update/"
cp "$patched" "$update/system/vendor/lib64/$library"
mv "$update/system/vendor" "$update/vendor"
ln -sf ../vendor "$update/system/vendor"
chmod 0700 "$update/system" "$update/vendor"
live_ok apply
[ "$output" = GCT_LIVE_APPLIED ]
check_state 1 active
[ ! -e "$flag" ]
live_ok qhs-on "$name"
[ "$output" = GCT_LIVE_APPLIED ]
check_qhs 1 active "$name"
[ "$(cat "$flag")" = 1 ]
[ "$(cat "$update/vendor/firmware/$name")" = qhs:3 ]
cmp "$nvm" "$update/system/vendor/firmware/$name"
for dir in "$update/system" "$update/vendor" "$update/vendor/firmware"; do
    [ "$(LC_ALL=C ls -ld "$dir" | cut -c1-10)" = drwxr-xr-x ]
done
grep -Fxq "u:object_r:vendor_firmware_file:s0 $update/system/vendor/firmware" "$root/contexts"
[ "$(LC_ALL=C ls -A "$prev")" = "$(printf 'module.prop\nupdate')" ]
live_ok qhs-off
[ "$output" = GCT_LIVE_APPLIED ]
check_qhs 0 disabled "$name"
[ ! -e "$flag" ]
[ ! -e "$update/vendor/firmware" ]
[ "$(readlink "$update/system/vendor")" = ../vendor ]
cmp "$patched" "$update/vendor/lib64/$library"
[ ! -e "$prev/system" ]

# 起動済みの本体があれば両側に保存し、正規リンク経由でも同じ内容の単独マウントを解除できる。
cp "$MODPATH/qhs.sh" "$prev/"
live_ok qhs-on "$name"
cmp "$nvm" "$prev/system/vendor/firmware/$name"
cmp "$nvm" "$update/vendor/firmware/$name"
(
    MODDIR=$update
    . "$MODDIR/qhs.sh"
    qhs_detach "$name"
)
[ "$(cat "$nvm")" = nvm:3 ]
live_ok qhs-off

# nsenter を使えなければ、init と名前空間が一致する場合だけ直接解除する。
live_ok qhs-on "$name"
(
    MODDIR=$update
    . "$MODDIR/qhs.sh"
    touch "$root/no_ns"
    rm "$GALAXY_CODEC_PROC/self/ns/mnt"
    ln -s 'mnt:[99]' "$GALAXY_CODEC_PROC/self/ns/mnt"
    qhs_detach "$name"
    [ "$(cat "$nvm")" = qhs:3 ]
    rm "$GALAXY_CODEC_PROC/self/ns/mnt"
    ln -s 'mnt:[12]' "$GALAXY_CODEC_PROC/self/ns/mnt"
    touch "$root/lazy"
    qhs_detach "$name"
    [ "$(cat "$nvm")" = nvm:3 ]
    rm "$root/no_ns" "$root/lazy"
)
live_ok qhs-off

# マーカーのない失敗は標準エラーに処理名を残し、失敗後にも解除をやり直せる。
touch "$root/patch_error"
live_error "prepare_file failed ($nvm)" qhs-on "$name"
rm "$root/patch_error"
rm "$update/system/vendor"
ln -s "$root/outside" "$update/system/vendor"
live_error "persist_qhs failed ($update)" qhs-on "$name"
check_clean_live
live_error "clear_qhs failed" qhs-off
[ "$(cat "$root/outside/firmware/$name")" = original ]
rm "$update/system/vendor"
ln -s ../vendor "$update/system/vendor"
touch "$root/bad_mount"
live_error "mount verification failed ($nvm)" qhs-on "$name"
rm "$root/bad_mount"
[ "$(cat "$nvm")" = nvm:3 ]
[ ! -e "$flag" ]
live_ok qhs-on "$name"
touch "$root/umount_failed"
live_error "detach_file failed ($nvm)" qhs-off
[ "$(cat "$flag")" = 1 ]
check_qhs 1 active "$name"
cmp "$nvm" "$update/vendor/firmware/$name"
rm "$root/umount_failed"
live_ok qhs-off
[ "$(cat "$nvm")" = nvm:3 ]
live_ok qhs-on "$name"
echo invalid > "$nvm.original"
live_error "compatibility check failed ($nvm)" qhs-off
[ "$(cat "$flag")" = 1 ]
[ -f "$update/vendor/firmware/$name" ]
echo nvm:3 > "$nvm"
live_ok qhs-off
[ ! -e "$flag" ]
umount "$stock"
umount "$apm_input"
cmp "$mountinfo" "$root/shared"
rm -rf "$prev" "$update"

# 別の名前空間で init を確認できなければ、導入先がある場合だけ次回の変更を予約する。
rm "$GALAXY_CODEC_PROC/self/ns/mnt"
ln -s 'mnt:[99]' "$GALAXY_CODEC_PROC/self/ns/mnt"
touch "$root/no_ns"
rm -f "$root/events" "$root/kills"
live_failure "" qhs-on "$name"
live_failure "" qhs-off
mkdir -p "$root/system" "$root/vendor"
ln -s ../vendor "$root/system/vendor"
for module in "$update" "$prev"; do
    mkdir -p "$module/system/lib64"
    live_failure "" apply
    live_failure GCT_QHS_UNRESOLVED qhs-on wrong.name
    echo signed > "$nvm"
    live_failure GCT_QHS_INCOMPATIBLE qhs-on "$name"
    [ ! -e "$flag" ]
    echo nvm:3 > "$nvm"
    [ "$(run_live qhs-on "$name")" = GCT_NEEDS_REBOOT ]
    [ "$(cat "$flag")" = 1 ]
    [ "$(readlink "$module/system/vendor")" = ../vendor ]
    [ "$(cat "$module/vendor/firmware/$name")" = qhs:3 ]
    grep -Fxq "u:object_r:vendor_file:s0 $module/vendor" "$root/contexts"
    check_clean_live
    [ "$(run_live qhs-off)" = GCT_NEEDS_REBOOT ]
    [ ! -e "$flag" ]
    [ ! -e "$module/vendor/firmware" ]
    [ "$(cat "$nvm")" = nvm:3 ]
    check_qhs 0 disabled "$name"
    cmp "$mountinfo" "$root/shared"
    [ ! -e "$root/events" ] && [ ! -e "$root/kills" ] || exit 1
    rm -rf "$module"
done
rm "$root/no_ns" "$root/system/vendor" "$GALAXY_CODEC_PROC/self/ns/mnt"
ln -s 'mnt:[12]' "$GALAXY_CODEC_PROC/self/ns/mnt"
mv "$root/previous_module" "$prev"

# 親が tmpfs の単独マウントを外すと、下にある空ファイルが露出する。
echo "12 1 0:4 / $GALAXY_CODEC_QHS_FW_DIR rw shared:1 - tmpfs tmpfs rw" >> "$mountinfo"
echo "13 1 0:5 / $root rw - ext4 /dev/data rw" >> "$mountinfo"
echo "14 1 0:5 /lower $nvm rw - ext4 /dev/data rw" >> "$mountinfo"
echo qhs:3 > "$nvm"
: > "$nvm.original"
cp "$mountinfo" "$root/lower"
echo 1 > "$flag"
resetprop -n debug.galaxycodectools.qhs_nvm 1
[ "$(run_live qhs-off)" = GCT_NEEDS_REBOOT ]
[ ! -e "$flag" ]
[ "$(cat "$nvm")" = qhs:3 ]
cmp "$mountinfo" "$root/lower"
[ ! -e "$root/events" ] && [ ! -e "$root/kills" ] || exit 1
rm "$nvm.original"

# 同じ親で二段なら自前の最上段を外せる。参照元の省略や下層との一致は許さない。
echo nvm:3 > "$nvm"
touch "$root/bad_mount"
live_error "mount verification failed ($nvm)" qhs-on "$name"
rm "$root/bad_mount"
cmp "$mountinfo" "$root/lower"
[ "$(cat "$nvm")" = nvm:3 ]
live_ok qhs-on "$name"
(
    MODDIR=$MODPATH
    . "$MODDIR/qhs.sh"
    if file_mount "$nvm" || file_mount "$nvm" /lower; then exit 1; fi
    file_mount "$nvm" "$live_dir/$name"
    file_mount "$nvm" "/data$live_dir/$name"
)
echo qhs:lower > "$nvm.original"
[ "$(run_live qhs-off)" = GCT_NEEDS_REBOOT ]
[ "$(cat "$nvm")" = qhs:lower ]
[ ! -e "$flag" ]
cmp "$mountinfo" "$root/lower"
cp "$root/shared" "$mountinfo"
echo nvm:3 > "$nvm"
live_ok qhs-off

# 名前と互換性を確認するまでは、フラグも稼働中の Bluetooth も変更しない。
rm -f "$root/events"
live_failure GCT_QHS_UNRESOLVED qhs-on wrong.name
echo signed > "$nvm"
live_failure GCT_QHS_INCOMPATIBLE qhs-on "$name"
[ ! -e "$root/events" ]
[ ! -e "$flag" ]
echo nvm:3 > "$nvm"
mkdir -p "$update"
touch "$pending" "$root/bluetooth"
bt_health=stable
export bt_setting=1
live_ok qhs-on "$name"
check_qhs 1 active "$name"
[ "$(cat "$flag")" = 1 ]
[ ! -e "$pending" ]
[ "$(cat "$root/events")" = "$(printf 'disable\nwait-for-state:STATE_OFF\nbind %s\nenable\nwait-for-state:STATE_ON' "$nvm")" ]
[ "$(cat "$root/timeouts")" = "$(printf '6 wait-for-state:STATE_OFF\n8 wait-for-state:STATE_ON')" ]
[ "$(cat "$root/kills")" = 400 ]
[ "$(cat "$nvm")" = qhs:3 ]
cmp "$nvm" "$prev/system/vendor/firmware/$name"
cmp "$nvm" "$update/system/vendor/firmware/$name"
cmp "$nvm" "$live_dir/$name"
grep -q "u:object_r:vendor_firmware_file:s0 $live_dir/" "$root/contexts"
rm "$root/events" "$root/kills"
live_ok qhs-on
[ ! -e "$root/events" ]
[ ! -e "$root/kills" ]
live_ok qhs-off
check_qhs 0 disabled "$name"
[ "$(cat "$root/events")" = "$(printf 'disable\nwait-for-state:STATE_OFF\numount %s\nenable\nwait-for-state:STATE_ON' "$nvm")" ]
[ "$(cat "$root/kills")" = 401 ]
[ "$(cat "$nvm")" = nvm:3 ]
[ ! -e "$flag" ]
[ ! -e "$prev/system/vendor/firmware" ]
[ ! -e "$update/system/vendor/firmware" ]
cmp "$mountinfo" "$root/shared"

# 設定済みなら導入時にも QHS を適用し、Bluetooth の二重再起動を避ける。
echo 1 > "$flag"
rm "$root/events" "$root/kills"
live_ok apply
printf '%s\n' "$output" | grep -Fxq GCT_QHS_ACTIVE
check_qhs 1 active "$name"
[ "$(cat "$root/kills")" = 402 ]
[ "$(grep -c '^disable$' "$root/events")" = 1 ]
live_ok qhs-off
umount "$stock"
umount "$apm_input"

# 終了要求後も旧 PID が一度残り、いったん空になってから後継が起動する。
rm "$root/pid_count" "$root/kills" "$root/events"
bt_health=delayed
live_ok qhs-on "$name"
check_qhs 1 active "$name"
[ "$(cat "$root/kills")" = 400 ]
[ "$(cat "$root/probes")" = 400 ]
[ "$(cat "$root/events")" = "$(printf 'disable\nwait-for-state:STATE_OFF\nbind %s\n新しい HAL\nenable\nwait-for-state:STATE_ON' "$nvm")" ]
[ "$(cat "$flag")" = 1 ]
[ "$(cat "$nvm")" = qhs:3 ]
bt_health=stable
live_ok qhs-off

# 先に新しい HAL が現れても、別の実装に旧 PID が一つでも残っていれば待つ。
rm "$root/events" "$root/kills" "$root/probes" "$root/bt_pid"
(export second_hal=1; live_ok qhs-on "$name")
check_qhs 1 active "$name"
[ "$(cat "$root/kills")" = "$(printf '400\n449\n450')" ]
[ "$(cat "$root/probes")" = 450 ]
[ "$(cat "$root/events")" = "$(printf 'disable\nwait-for-state:STATE_OFF\nbind %s\n旧 HAL 終了\nenable\nwait-for-state:STATE_ON' "$nvm")" ]
live_ok qhs-off

# BLE が常駐していても、明示的にオフなら HAL とマウントだけを更新する。
rm "$root/events" "$root/kills" "$root/probes" "$root/bt_pid" "$root/timeouts"
bt_setting=0
[ -f "$root/bluetooth" ]
live_ok qhs-on "$name"
check_qhs 1 active "$name"
[ "$(cat "$root/kills")" = 400 ]
[ "$(cat "$root/events")" = "bind $nvm" ]
[ "$(cat "$nvm")" = qhs:3 ]
live_ok qhs-off
check_qhs 0 disabled "$name"
[ "$(cat "$root/kills")" = "$(printf '400\n401')" ]
[ "$(cat "$root/events")" = "$(printf 'bind %s\numount %s' "$nvm" "$nvm")" ]
[ ! -e "$root/timeouts" ]
[ -f "$root/bluetooth" ]
cmp "$mountinfo" "$root/shared"

# 設定が取得できなければプロセスで判定する。待機コマンド非対応でも設定がオフなら待ち続けない。
rm -f "$root/events" "$root/pid_trace"
(export bt_setting=null ble_resident=1 wait_failed=1 trace_pid=1; live_ok qhs-on "$name")
check_qhs 1 active "$name"
[ "$(grep -Fxc com.android.bluetooth "$root/pid_trace")" = 1 ]
[ "$(cat "$root/events")" = "$(printf 'disable\nwait-for-state:STATE_OFF\nbind %s\nenable\nwait-for-state:STATE_ON' "$nvm")" ]
bt_setting=1
live_ok qhs-off

# 異常時は遅延解除も試し、元の Bluetooth 設定と純正 NVM を復元する。
rm "$root/events" "$root/kills" "$root/pid_count"
bt_health=loop
touch "$root/lazy"
live_failure GCT_QHS_BT_FAILED qhs-on "$name"
check_qhs 0 bt_failed "$name"
[ "$(cat "$nvm")" = nvm:3 ]
[ ! -e "$flag" ]
[ ! -e "$pending" ]
[ ! -e "$prev/system/vendor/firmware" ]
[ ! -e "$update/system/vendor/firmware" ]
[ -f "$root/bluetooth" ]
[ "$(wc -l < "$root/kills" | tr -d ' ')" = 2 ]
grep -Fxq "umount -l $nvm" "$root/events"
cmp "$mountinfo" "$root/shared"
bt_health=stable
rm "$root/lazy" "$root/kills" "$root/events"

# 設定だけオンで、終了させた HAL が確認開始前に消滅した場合にも復元する。
rm "$root/bluetooth" "$root/pid_count"
export bt_setting=1
bt_health=exit
live_failure GCT_QHS_BT_FAILED qhs-on "$name"
check_qhs 0 bt_failed "$name"
# 終了対象の取得、最大 5 回の待機、6 回の健全性確認、復元時の再取得。
[ "$(cat "$root/pid_count")" = 13 ]
[ -f "$root/bluetooth" ]
[ "$(cat "$nvm")" = nvm:3 ]
[ ! -e "$flag" ]
cmp "$mountinfo" "$root/shared"
bt_health=stable
unset bt_setting
rm "$root/kills" "$root/events"

# bind 自体の失敗でも Bluetooth を復帰させ、未適用の状態を保存しない。
touch "$root/bind_failed"
live_error "bind mount failed ($nvm)" qhs-on "$name"
check_qhs 0 mount_failed "$name"
[ -f "$root/bluetooth" ]
[ ! -e "$flag" ]
[ ! -e "$update/system/vendor/firmware" ]
cmp "$mountinfo" "$root/shared"
rm "$root/bind_failed" "$root/kills" "$root/events"

# 共有 overlay での起動後は、ディレクトリにも似た名前の別マウントにも一切触れない。
echo qhs:3 > "$nvm"
live_ok qhs-on "$name"
touch "$pending"
[ "$(run_live qhs-off)" = GCT_NEEDS_REBOOT ]
[ ! -e "$flag" ]
[ ! -e "$pending" ]
[ ! -e "$prev/system/vendor/firmware" ]
[ ! -e "$update/system/vendor/firmware" ]
check_qhs 1 active "$name"
echo nvm:3 > "$nvm"
live_ok qhs-off
check_qhs 0 disabled "$name"
cmp "$mountinfo" "$root/shared"
[ ! -e "$root/kills" ]
[ ! -e "$root/events" ]

# NVM 名が未取得でオフにしたときは、適用中の場合だけ対象不明のエラーを返す。
nv_ver=''
rm -f "$MODPATH/qhs_nvm.name" "$live_dir/qhs_nvm.name" "$cache" "$root/bluetooth"
touch "$flag" "$pending"
mkdir -p "$prev/system/vendor/firmware" "$update/system/vendor/firmware"
live_ok qhs-off
[ "$output" = GCT_LIVE_APPLIED ]
check_qhs 0 disabled
[ ! -e "$flag" ]
[ ! -e "$pending" ]
[ ! -e "$prev/system/vendor/firmware" ]
[ ! -e "$update/system/vendor/firmware" ]
printf '1\r\n' > "$qhs_prop"
touch "$flag" "$pending"
live_failure GCT_QHS_UNRESOLVED qhs-off
[ ! -e "$flag" ]
[ ! -e "$pending" ]
[ "$(getprop debug.galaxycodectools.qhs_nvm | tr -d '\r\n')" = 1 ]
[ ! -e "$root/events" ]
[ ! -e "$root/kills" ]
cmp "$mountinfo" "$root/shared"

# 通常起動で作業領域を掃除し、リンクや通常ファイルならそのまま残す。
run_module post-fs-data
[ ! -e "$live_dir" ]
[ ! -e "$fallback" ]
ln -s "$root/shared_dir" "$fallback"
mkdir "$root/shared_dir"
touch "$root/shared_dir/keep" "$live_dir"
run_module post-fs-data
[ -L "$fallback" ]
[ -f "$root/shared_dir/keep" ]
[ -f "$live_dir" ]
touch "$root/no_persistent_delete" "$props.$r21" "$props.$r22"
run_module uninstall
[ ! -e "$props.$r21" ]
[ ! -e "$props.$r22" ]
[ -L "$fallback" ]
[ -f "$root/shared_dir/keep" ]
[ -f "$live_dir" ]
[ ! -e "$root/unexpected_props" ]
echo "$shell OK"
