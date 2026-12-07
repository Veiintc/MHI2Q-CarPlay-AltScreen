#!/bin/sh
# Run from the diagnostic SD package. Omit the argument to install, use restore to return to r4.
set -u
case "$0" in */*) HERE=${0%/*} ;; *) HERE=. ;; esac
APP=${P1002_APP_ROOT:-/mnt/app}
JAR=$APP/eso/hmi/lsd/jars/carplay_hook.jar
HELPER=$APP/root/carplay-altscreen/bin/mirror/altscreen_config.sh
CMP=${P1002_CMP:-/mnt/app/armle/usr/bin/cmp}
LOCK=${P1002_LOCK_PATH:-/tmp/.p1002-console-trial.lock}
same() { [ -f "$1" ] && "$CMP" "$1" "$2" >/dev/null 2>&1; }
mode=${1:-install}
case "$mode" in
    install) before=$HERE/payload/r4.jar; after=$HERE/payload/diagnostic.jar ;;
    restore) before=$HERE/payload/diagnostic.jar; after=$HERE/payload/r4.jar ;;
    *) echo 'Usage: UPDATE.sh [install|restore]' >&2; exit 2 ;;
esac
same "$HELPER" "$HERE/payload/altscreen_config.sh" || { echo 'REFUSED settings helper changed' >&2; exit 1; }
if same "$JAR" "$after"; then before=$after
elif ! same "$JAR" "$before"; then echo 'REFUSED unexpected active HMI JAR' >&2; exit 1; fi
prefix=/tmp/.p1002-cursor-stage-$$
cp "$before" "$prefix.jar.before" && cp "$after" "$prefix.jar.after" &&
    cp "$HERE/payload/altscreen_config.sh" "$prefix.helper.before" &&
    cp "$HERE/payload/altscreen_config.sh" "$prefix.helper.after" || exit 1
for name in jar.before jar.after helper.before helper.after; do echo 1 > "$prefix.$name.present" || exit 1; done
set -- "$prefix" "$JAR" "$HELPER" "$APP" "$LOCK"
. "$HERE/transaction.sh"
