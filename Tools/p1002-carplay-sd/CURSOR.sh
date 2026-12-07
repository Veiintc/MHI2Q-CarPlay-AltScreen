#!/bin/sh
# Update the P1002 HMI and its paired settings helper, or restore timer-fix.
set -u
case "$0" in */*) HERE=${0%/*} ;; *) HERE=. ;; esac
APP=${P1002_APP_ROOT:-/mnt/app}
JAR=$APP/eso/hmi/lsd/jars/carplay_hook.jar
HELPER=$APP/root/carplay-altscreen/bin/mirror/altscreen_config.sh
CMP=${P1002_CMP:-/mnt/app/armle/usr/bin/cmp}
LOCK=${P1002_LOCK_PATH:-/tmp/.p1002-console-trial.lock}
PAYLOAD=$HERE/payload
fail() { echo "$*" >&2; exit 1; }
same() { [ -f "$1" ] && "$CMP" "$1" "$2" >/dev/null 2>&1; }
case "${1:-install}" in
    install) jar_after=gesture-trace.jar; helper_after=altscreen_config_display.sh ;;
    restore) jar_after=timerfix.jar; helper_after=altscreen_config.sh ;;
    *) exit 2 ;;
esac
for item in timerfix.jar gesture-trace.jar previous-trial.jar previous-settings.jar previous-display.jar altscreen_config.sh altscreen_config_display.sh; do
    expected=$(cat "$PAYLOAD/$item.cksum") || fail "P1002_CHECKSUM_MISSING $item"
    actual=$(cksum < "$PAYLOAD/$item" | awk '{print $1 " " $2}') || fail "P1002_READ_FAILED $item"
    [ "$actual" = "$expected" ] || fail "P1002_CHECKSUM_MISMATCH $item"
done

writable=no
jar_published=no
helper_published=no
umask 077
(set -C; : > "$LOCK") 2>/dev/null || fail TRANSACTION_ALREADY_RUNNING
rollback() {
    restored=yes
    if [ "$jar_published" = yes ]; then
        if mv -f "$JAR.p1002.previous" "$JAR"; then jar_published=no; else restored=no; fi
    fi
    if [ "$helper_published" = yes ]; then
        if mv -f "$HELPER.p1002.previous" "$HELPER"; then helper_published=no; else restored=no; fi
    fi
    if [ "$restored" = yes ]; then echo TRANSACTION_RESTORED >&2
    else echo P1002_ROLLBACK_INCOMPLETE >&2; fi
}
cleanup() {
    status=$?
    trap - 0
    trap '' 1 2 15
    if [ "$writable" = yes ]; then
        if [ "$status" -ne 0 ] && { [ "$jar_published" = yes ] || [ "$helper_published" = yes ]; }; then
            rollback
        fi
        rm -f "$JAR.p1002.new" "$HELPER.p1002.new"
        sync
        if ! mount -ur "$APP"; then
            echo P1002_APP_READ_ONLY_REMOUNT_FAILED >&2
            status=1
            if [ "$jar_published" = yes ] || [ "$helper_published" = yes ]; then rollback; fi
            sync
            mount -ur "$APP" || echo P1002_APP_STILL_WRITABLE >&2
        fi
    fi
    rm -f "$LOCK"
    if [ "$status" -eq 0 ] && { [ "$jar_published" = yes ] || [ "$helper_published" = yes ]; }; then
        echo P1002_CURSOR_FILES_VERIFIED
    fi
    exit "$status"
}
trap cleanup 0
trap 'exit 1' 1 2 15

known_version() {
    file=$1; shift
    for version do
        if same "$file" "$PAYLOAD/$version"; then printf '%s\n' "$version"; return 0; fi
    done
    return 1
}
stage() {
    file=$1; from=$2; to=$3
    cp -p "$file" "$file.p1002.previous" && same "$file.p1002.previous" "$PAYLOAD/$from" ||
        fail "P1002_BACKUP_FAILED $file"
    cp -p "$file" "$file.p1002.new" && cat "$PAYLOAD/$to" > "$file.p1002.new" &&
        same "$file.p1002.new" "$PAYLOAD/$to" || fail "P1002_STAGE_FAILED $file"
}

helper_before=$(known_version "$HELPER" altscreen_config.sh altscreen_config_display.sh) ||
    fail P1002_SETTINGS_HELPER_CHANGED
jar_before=$(known_version "$JAR" timerfix.jar gesture-trace.jar previous-trial.jar previous-settings.jar previous-display.jar) ||
    fail P1002_UNEXPECTED_ACTIVE_HMI
if [ "$jar_before" = "$jar_after" ] && [ "$helper_before" = "$helper_after" ]; then
    echo P1002_CURSOR_ALREADY_AT_REQUESTED_VERSION
    exit 0
fi
writable=yes
mount -uw "$APP" || fail P1002_APP_WRITABLE_REMOUNT_FAILED
if [ "$helper_before" != "$helper_after" ]; then stage "$HELPER" "$helper_before" "$helper_after"; fi
if [ "$jar_before" != "$jar_after" ]; then stage "$JAR" "$jar_before" "$jar_after"; fi
# Stage both files first. Mark each before rename so signal cleanup can recover it.
if [ "$helper_before" != "$helper_after" ]; then
    helper_published=yes
    mv -f "$HELPER.p1002.new" "$HELPER" || fail P1002_PUBLISH_SETTINGS_FAILED
fi
if [ "$jar_before" != "$jar_after" ]; then
    jar_published=yes
    mv -f "$JAR.p1002.new" "$JAR" || fail P1002_PUBLISH_HMI_FAILED
fi
same "$JAR" "$PAYLOAD/$jar_after" && same "$HELPER" "$PAYLOAD/$helper_after" || fail P1002_READBACK_FAILED
