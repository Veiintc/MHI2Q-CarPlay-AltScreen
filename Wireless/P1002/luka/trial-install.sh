#!/bin/sh
set -eu
PATH=/proc/boot:/bin:/usr/bin:/usr/sbin:/sbin:/mnt/app/armle/bin:/mnt/app/armle/usr/bin:$PATH
export PATH
OPENSSL_CONF=/dev/null
export OPENSSL_CONF
umask 077
case $0 in */*) package=${0%/*} ;; *) package=. ;; esac
package=$(cd "$package" && pwd)
action=${1:-}
case "$action" in preflight|install|rollback) ;; *) echo 'usage: TRIAL.sh preflight|install|rollback' >&2; exit 2 ;; esac
root=${P1002_TRIAL_TEST_ROOT:-}
if [ -n "$root" ]; then
    [ -d "$root/mnt/persist" ] && [ "$(uname -s)" != QNX ] || exit 2
else
    [ "$(uname -s)" = QNX ] && [ -x /mnt/app/armle/usr/bin/openssl ] || exit 2
    export LD_LIBRARY_PATH=/mnt/app/armle/lib:/mnt/app/armle/usr/lib:/mnt/app/eso/lib:/eso/lib
fi
backup=$root/mnt/persist/.p1002-luka-rollback
lock=$root/mnt/persist/.p1002-luka-install.lock

fail() { echo "P1002-LuKa: $*" >&2; return 1; }
sha() {
    result=$(openssl dgst -sha256 "$1") || return 1
    echo "${result##* }"
}
check_path() {
    path=$1 expected=$2
    if [ "$expected" = absent ]; then
        [ ! -e "$path" ] && [ ! -L "$path" ]
    else
        [ -f "$path" ] && [ ! -L "$path" ] && [ "$(sha "$path")" = "$expected" ]
    fi
}
check_inputs() {
    while read -r expected location; do
        check_path "$root/$location" "$expected" || { fail "current $location differs from the P1002 input"; return 1; }
    done < "$package/vehicle-checks.txt"
}
check_payload() {
    while read -r new old mode location; do
        case "$location" in ''|/*|*..*|*//*|*'\'*) fail "invalid path: $location"; return 1 ;; esac
        case "$location" in
            mnt/app/root/hooks/*|mnt/app/root/si-wireless/*|mnt/app/root/rc.local|\
            mnt/app/eso/bin/apps/btstack|mnt/app/eso/bin/apps/smartphone_integrator|\
            mnt/system/etc/eso/production/smartphone_integrator.json|\
            mnt/system/etc/eso/production/dio_manager.json|mnt/system/etc/boot/boot.sh|\
            mnt/system/etc/pf.conf|mnt/system/etc/pf.ecm0.conf|mnt/system/etc/pf.mlan0.conf|mnt/system/etc/pf.ppp0.conf) ;;
            *) fail "unexpected wireless trial destination: $location"; return 1 ;;
        esac
        check_path "$package/payload/$location" "$new" || { fail "payload mismatch: $location"; return 1; }
    done < "$package/file-map.txt"
}
check_before_install() {
    [ ! -e "$backup" ] && [ ! -L "$backup" ] || { fail 'rollback snapshot already exists'; return 1; }
    check_inputs || return 1
    while read -r new old mode location; do
        check_path "$root/$location" "$old" || { fail "unexpected current file: $location"; return 1; }
    done < "$package/file-map.txt"
}
atomic_write() (
    from=$1 to=$2 mode=$3 expected=$4
    mkdir -p "${to%/*}"
    tmp=${to%/*}/.p1002-luka-write.$$
    trap 'rm -f "$tmp"' 0
    [ ! -e "$tmp" ] && [ ! -L "$tmp" ] || exit 1
    cp -p "$from" "$tmp" && chmod "$mode" "$tmp" &&
        check_path "$tmp" "$expected" && mv -f "$tmp" "$to"
)
make_backup() {
    mkdir "$backup" && chmod 700 "$backup" || return 1
    while read -r new old mode location; do
        [ "$old" = absent ] && continue
        atomic_write "$root/$location" "$backup/$location" "$mode" "$old" || return 1
    done < "$package/file-map.txt"
    cp "$package/file-map.txt" "$backup/file-map.txt" && : > "$backup/ready"
}
rollback() {
    [ -f "$backup/ready" ] && [ "$(sha "$backup/file-map.txt")" = "$(sha "$package/file-map.txt")" ] || {
        fail 'matching rollback snapshot not available'; return 1;
    }
    while read -r new old mode location; do
        if ! check_path "$root/$location" "$old" && ! check_path "$root/$location" "$new"; then
            fail "rollback stopped for externally changed file: $location"; return 1
        fi
        [ "$old" = absent ] || check_path "$backup/$location" "$old" || return 1
    done < "$package/file-map.txt"
    # Restore the original startup and SI entry points before removing their new dependencies.
    while read -r new old mode location; do
        [ "$old" = absent ] && continue
        atomic_write "$backup/$location" "$root/$location" "$mode" "$old" || return 1
    done < "$package/file-map.txt"
    while read -r new old mode location; do
        if [ "$old" = absent ]; then rm -f "$root/$location" || return 1; fi
    done < "$package/file-map.txt"
    mv "$backup" "$backup.restored.$(date +%s)"
}

check_payload
if [ "$action" = preflight ]; then
    check_before_install
    echo 'P1002_LUKA_PREFLIGHT_OK'
    exit 0
fi
mkdir "$lock" || fail 'another trial install is active'
changed=0
app_rw=0
system_rw=0
finish() {
    result=$?
    trap - 0
    trap '' 1 2 15
    if [ "$changed" -eq 1 ]; then rollback || echo 'Rollback incomplete, retain SD and snapshot' >&2; fi
    sync
    if [ "$system_rw" -eq 1 ]; then mount -ur /mnt/system || result=1; fi
    if [ "$app_rw" -eq 1 ]; then mount -ur /mnt/app || result=1; fi
    rmdir "$lock" || result=1
    exit "$result"
}
trap finish 0
trap 'exit 1' 1 2 15
if [ "$action" = install ]; then check_before_install; fi
if [ -z "$root" ]; then
    mount -uw /mnt/app && app_rw=1
    mount -uw /mnt/system && system_rw=1
    [ "$app_rw" -eq 1 ] && [ "$system_rw" -eq 1 ]
fi
if [ "$action" = rollback ]; then
    rollback
    echo 'P1002_LUKA_ROLLBACK_OK'
else
    make_backup
    changed=1
    while read -r new old mode location; do
        if [ -n "$root" ] && [ "${P1002_TEST_FAIL_FILE:-}" = "$location" ]; then exit 1; fi
        atomic_write "$package/payload/$location" "$root/$location" "$mode" "$new"
    done < "$package/file-map.txt"
    changed=0
    echo 'P1002_LUKA_INSTALL_OK'
fi
