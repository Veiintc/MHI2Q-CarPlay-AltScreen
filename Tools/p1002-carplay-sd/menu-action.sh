#!/bin/sh
# Locate this exact SD layout from an installed Toolbox green menu shortcut.
set -eu
action=${1:-}
PATH=${PATH:-/bin:/usr/bin}:/proc/boot:/eso/bin:/mnt/app/armle/bin:/mnt/app/armle/usr/bin
export PATH
if [ "$action" = status ]; then
    status=${P1002_USAGE_TMP:-/tmp}/.p1002-collect.status
    if [ -r "$status" ]; then cat "$status"; else echo P1002_NO_CAPTURE_THIS_BOOT; fi
    exit 0
fi
volume=
for root in "${P1002_MMX_SD_ROOT:-/net/mmx/fs}" "${P1002_LOCAL_SD_ROOT:-/fs}"; do
    for slot in sda0 sda1 sdb0 sdb1; do
        candidate=$root/$slot
        [ -f "$candidate/P1002-CarPlay/P1002-SD-V1" ] || continue
        test -z "$volume" || { echo P1002_MULTIPLE_PACKAGE_VOLUMES >&2; exit 1; }
        volume=$candidate
    done
    [ -z "$volume" ] || break
done
[ -n "$volume" ] || { echo P1002_INSERT_PACKAGE_SD >&2; exit 1; }
home=$volume/P1002-CarPlay
case "$action" in
    install|restore)
        # The JAR installer reads its payload from SD.
        exec /bin/sh "$home/CURSOR.sh" "$action"
        ;;
    incident|idle|wired|wireless-pairing|wireless-use)
        export P1002_SD_VOLUME="$volume"
        if [ "$action" != incident ] && [ "${P1002_BACKGROUND:-1}" = 1 ]; then
            export P1002_BACKGROUND=1
        fi
        exec /bin/sh "$home/COLLECT.sh" "$action"
        ;;
    *) exit 2 ;;
esac