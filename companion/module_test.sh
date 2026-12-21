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
export props="$root/props" vendor_fp_mock=vendor1 system_fp_mock=system1
mkdir -p "$MODPATH/bin" "$root/bin" "$root/adb/ksu"
cp module/module.prop "$MODPATH/"
for script in customize post-fs-data service qhs uninstall; do
    sed -e "s|/data/adb|$root/adb|g" \
        -e "s|^stock=.*|stock=$root/stock|" \
        -e 's|system\$stock|system/target|' "module/$script.sh" > "$MODPATH/$script.sh"
done
cat > "$MODPATH/bin/patch_bt_audio_hal" <<'PATCH'
#!/bin/sh
if [ "$1" = --verify-only ]; then
    grep -q '^patched:' "$2"
elif [ "$1" = --is-patched ]; then
    grep -Eq '^(old|patched):' "$2"
else
    sed -E 's/^(stock|old):/patched:/' "$1" > "$2"
fi
PATCH
cat > "$MODPATH/bin/patch_bt_nvm" <<'PATCH'
#!/bin/sh
case "$1" in
    --check-compatible) grep -Eq '^(nvm|qhs):' "$2" ;;
    --is-patched|--verify-only) grep -q '^qhs:' "$2" ;;
    *) [ ! -e "$root/patch_error" ] && sed 's/^nvm:/qhs:/' "$1" > "$2" ;;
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
printf '#!/bin/sh\nexit 0\n' > "$root/bin/chcon"
cat > "$root/bin/pidof" <<'PID'
#!/bin/sh
if [ "$1" = android.hardware.bluetooth@aidl-service-qti ]; then
    count=$(cat "$root/pid_count" 2>/dev/null || echo 0)
    echo $((count + 1)) > "$root/pid_count"
    case "${bt_health:-}" in
        loop) echo $((400 + count)) ;;
        exit) [ "$count" = 0 ] && echo 400 ;;
        off) exit 1 ;;
        *) echo 400 ;;
    esac
    exit
fi
[ "$1" = audiohalservice.qti ] && [ -d "$GALAXY_CODEC_PROC/101" ] && echo 101
PID
cat > "$root/bin/kill" <<'KILL'
#!/bin/sh
set -eu
echo "$1" >> "$root/kills"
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
        digest=$(sha256sum "$root/init_nvm") || exit 1
        printf '%s  %s\n' "${digest%% *}" "$2" ;;
    umount)
        [ "$2" = "$nvm" ] || exit 1
        echo umount >> "$root/qhs_mounts"
        cp "$nvm" "$root/init_nvm" ;;
    mount)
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
        if [ "$3" = "${nvm:-}" ]; then cmp -s "$root/init_nvm" "$4"
        else cmp -s "$root/init_stock" "$4"; fi ;;
    */patch_bt_nvm) "$1" --verify-only "$root/init_nvm" ;;
    */patch_bt_audio_hal) "$1" --verify-only "$root/init_stock" ;;
    *) exit 1 ;;
esac
NS
touch "$root/no_ns"
chmod +x "$root"/bin/*
abort() { echo "$*" >&2; exit 1; }
set_perm() { :; }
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
touch "$pending"
run_module uninstall
[ ! -e "$flag" ]
[ ! -e "$cache" ]
[ ! -e "$pending" ]
echo "$shell OK"
