#!/bin/sh
# Remove only the three submenu files from the known green-menu v2 trial.
set -u
case "$0" in */*) here=${0%/*} ;; *) here=. ;; esac
app=${P1002_APP_ROOT:-/mnt/app}
engdefs=${P1002_ENGDEFS_ROOT:-/eso/hmi/engdefs}
source=$here/../Custom/GreenMenu/p1002-carplay.esd
entry=$engdefs/p1002-carplay.esd
temporary=$entry.p1002-restore.$$
fail() { echo "$*" >&2; exit 1; }
checksum() { cksum < "$1"; }
[ "$(checksum "$source")" = '339157565 1015' ] || fail P1002_UNEXPECTED_FLAT_GREEN_MENU
if [ -e "$entry" ]; then
    case "$(checksum "$entry")" in '3064885436 37'|'339157565 1015') ;; *) fail "P1002_UNKNOWN_GREEN_MENU $entry" ;; esac
fi
for record in 'cursor 3677119211 662' 'incident 1390921902 522' 'performance 2671423843 1478'; do
    set -- $record
    target=$engdefs/p1002-carplay-$1.esd
    [ ! -e "$target" ] || [ "$(checksum "$target")" = "$2 $3" ] || fail "P1002_UNKNOWN_GREEN_MENU $target"
done
cleanup() {
    rc=$?
    trap - 0
    trap '' 1 2 15
    rm -f "$temporary"
    sync
    mount -ur "$app" || { echo P1002_APP_READ_ONLY_REMOUNT_FAILED >&2; rc=1; }
    if [ "$rc" -eq 0 ]; then echo P1002_FLAT_GREEN_MENU_RESTORED; fi
    exit "$rc"
}
trap cleanup 0
trap 'exit 1' 1 2 15
mount -uw "$app" || fail P1002_APP_WRITABLE_REMOUNT_FAILED
cp "$source" "$temporary" && [ "$(checksum "$temporary")" = '339157565 1015' ] &&
    mv -f "$temporary" "$entry" || fail P1002_GREEN_MENU_RESTORE_FAILED
for section in cursor incident performance; do
    rm -f "$engdefs/p1002-carplay-$section.esd" || fail P1002_GREEN_MENU_SUBMENU_REMOVE_FAILED
done
