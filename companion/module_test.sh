#!/bin/sh
# 一時ディレクトリ内で先行マウントと純正 HAL の更新を再現する。
set -eu
if [ "$#" -eq 0 ]; then
    sh "$0" sh
    dash "$0" dash
    exit 0
fi
shell=$1
cd "$(dirname "$0")"
root=$(mktemp -d)
trap 'rm -rf "$root"' EXIT
export root GALAXY_CODEC_PROC="$root/proc" GALAXY_CODEC_SLEEP=0
mkdir -p "$GALAXY_CODEC_PROC"
export MODPATH="$root/module" ARCH=arm64 PATH="$root/bin:$PATH"
export GALAXY_CODEC_APM_STOCK="$root/apm_stock"
export props="$root/props" vendor_fp_mock=vendor1 system_fp_mock=system1
mkdir -p "$MODPATH/bin" "$root/bin" "$root/adb/ksu"
cp module/module.prop "$MODPATH/"
for script in customize post-fs-data service apm qhs uninstall; do
    sed -e "s|/data/adb|$root/adb|g" \
        -e "s|^stock=/vendor/.*|stock=$root/stock|" \
        -e 's|system\$stock|system/target|' "module/$script.sh" > "$MODPATH/$script.sh"
done
cat > "$MODPATH/bin/codec_patcher" <<'PATCH'
#!/bin/sh
[ "$#" = 3 ] || exit 2
command=$1
shift
case "$command" in
    audio-hal)
        if [ "$1" = --verify-only ]; then
            grep -q '^patched:' "$2"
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
    debug.galaxycodectools.*) cat "$props.$1" 2>/dev/null || true ;;
    ro.vendor.build.fingerprint) printf '%s\r\n' "$vendor_fp_mock" ;;
    ro.build.fingerprint) printf '%s\r\n' "$system_fp_mock" ;;
esac
PROP
cat > "$root/bin/resetprop" <<'RESET'
#!/bin/sh
if [ "$1" = -n ]; then shift; fi
printf '%s\n' "$2" > "$props.$1"
RESET
printf '#!/bin/sh\necho "$@" >> "$root/contexts"\n' > "$root/bin/chcon"
cat > "$root/bin/pidof" <<'PID'
#!/bin/sh
if [ -n "${trace_pid:-}" ]; then echo "$1" >> "$root/pid_trace"; fi
if [ "$1" = "${bt_live:-android.hardware.bluetooth@aidl-service-qti}" ]; then
    count=$(cat "$root/pid_count" 2>/dev/null || echo 0)
    echo $((count + 1)) > "$root/pid_count"
    case "${bt_health:-}" in
        loop) echo $((400 + count)) ;;
        once) if [ "$count" = 0 ]; then echo 400; else echo 401; fi ;;
        exit) [ "$count" = 0 ] && echo 400 ;;
        off) exit 1 ;;
        *) echo 400 ;;
    esac
    exit
fi
if [ "$1" = audioserver ] && [ -d "$GALAXY_CODEC_PROC/411" ]; then echo 411; exit; fi
[ "$1" = audiohalservice.qti ] && [ -d "$GALAXY_CODEC_PROC/101" ] && echo 101
PID
cat > "$root/bin/kill" <<'KILL'
#!/bin/sh
set -eu
echo "$1" >> "$root/kills"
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
case "$1" in
    true) exit 0 ;;
    sha256sum)
        if [ "$2" = "$GALAXY_CODEC_APM_STOCK" ]; then
            digest=$(sha256sum "$root/init_apm") || exit 1
        else
            digest=$(sha256sum "$root/init_nvm") || exit 1
        fi
        printf '%s  %s\n' "${digest%% *}" "$2" ;;
    umount)
        if [ "$2" = "$GALAXY_CODEC_APM_STOCK" ]; then
            echo umount >> "$root/apm_mounts"
            cp "$root/underlying_apm" "$root/init_apm"
            exit
        fi
        [ "$2" = "$nvm" ] || exit 1
        echo umount >> "$root/qhs_mounts"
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
            [ ! -f "$root/bind_failed" ] && cp "$4" "$root/init_nvm"
            exit
        fi
        [ "$2 $3" = "-o bind" ] && [ "$5" = "$root/stock" ] || exit 1
        echo bind >> "$root/binds"
        [ ! -f "$root/bind_failed" ] || exit 1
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
    # 組み込みの kill より優先される関数でテスト用コマンドへ転送する。
    "$shell" -c 'kill() { "$root/bin/kill" "$@"; }; . "$0"' "$MODPATH/$1.sh"
}
check_state() {
    [ "$(cat "$props.debug.galaxycodectools.aptx_ad_hal")" = "$1" ]
    [ "$(cat "$props.debug.galaxycodectools.aptx_ad_hal_state")" = "$2" ]
}

hash="$MODPATH/stock.sha256"
build="$MODPATH/stock.build"
echo stock:1 > "$root/stock"
. "$MODPATH/customize.sh"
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
cp "$target" "$stock"
run_module post-fs-data
[ "$(cat "$build")" = vendor1 ]
[ "$(cat "$hash")" = "$original" ]
cmp "$stock" "$target"
check_state 1 pending_mount
run_module service
check_state 1 active

# 旧版から移行する場合は汚染されたハッシュだけを破棄する。
rm "$build"
sha256sum "$stock" > "$hash"
run_module post-fs-data
[ ! -e "$hash" ]
[ "$(cat "$build")" = vendor1 ]
printf '%s\n' "$original" > "$hash"
vendor_fp_mock=vendor2
run_module post-fs-data
check_state 0 patch_failed
[ ! -e "$target" ]
[ ! -e "$hash" ]
[ ! -e "$build" ]
grep -q 'vendor build changed (vendor1 -> vendor2)' "$root/adb/galaxy_codec_tools_aptx_ad.log"
run_module service
check_state 0 patch_failed
[ "$(cat "$props.debug.galaxycodectools.aptx_ad_hal_proc")" = none ]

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
    echo audiohalservice.qti > "$1/comm"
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
rm "$root/no_ns"
cp "$stock" "$root/init_stock"
check_process 0 no_metamodule none
cp "$target" "$stock"
cp "$target" "$root/init_stock"
mock_process "$GALAXY_CODEC_PROC/101" "$patched"
rm "$GALAXY_CODEC_PROC/101/maps"
check_process 1 active verified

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
enable_qhs "$name"
[ "$(cat "$flag")" = 1 ]
[ "$(cat "$cache")" = "$name" ]
[ "$(cat "$overlay/$name")" = qhs:1 ]
. "$MODPATH/customize.sh"
nv_ver=''
run_module post-fs-data
check_qhs 0 pending_mount "$name"
[ -f "$pending" ]
[ "$(cat "$MODPATH/qhs_stock.sha256")" = "$(sha256sum "$nvm")" ]
[ "$(cat "$MODPATH/qhs_stock.build")" = system3 ]
cp "$overlay/$name" "$root/init_nvm"
run_module service
check_state 1 active
check_qhs 1 active "$name"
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
run_module service
check_qhs 1 active "$name"
[ "$(cat "$root/qhs_mounts")" = bind ]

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

# 連続再起動・初回起動直後の消滅では、自分の bind を外して設定も戻す。
export bt_health
for bt_health in loop exit; do
    rm -f "$root/pid_count" "$root/qhs_mounts"
    echo 1 > "$flag"
    run_module post-fs-data
    run_module service
    check_state 1 active
    check_qhs 0 bt_failed "$name"
    [ "$(cat "$root/qhs_mounts")" = "$(printf 'bind\numount')" ]
    [ ! -e "$flag" ]
    [ ! -e "$pending" ]
    [ ! -e "$overlay" ]
    cmp "$nvm" "$root/init_nvm"
done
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
GALAXY_CODEC_BT_HAL_BIN=custom.qti check_bt custom.qti once 0 0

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
if ( . "$MODPATH/customize.sh" ) 2>/dev/null; then exit 1; fi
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

touch "$pending" "$MODPATH/apm_prepared" "$MODPATH/apm_prepared.123456" "$apm_sha.tmp" "$apm_id.tmp"
run_module uninstall
[ ! -e "$MODPATH/apm_prepared" ]
[ ! -e "$MODPATH/apm_prepared.123456" ]
[ ! -e "$apm_sha.tmp" ]
[ ! -e "$apm_id.tmp" ]
[ ! -e "$flag" ]
[ ! -e "$cache" ]
[ ! -e "$pending" ]
echo "$shell OK"
