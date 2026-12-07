#!/bin/sh
# Install the reviewed P1002 HMI and QNX-compatible settings helper from SD.
set -u

APP=${P1002_APP_ROOT:-/mnt/app}
JAR=$APP/eso/hmi/lsd/jars/carplay_hook.jar
HELPER=$APP/root/carplay-altscreen/bin/mirror/altscreen_config.sh
LOCK=${P1002_LOCK_PATH:-/tmp/p1002-console-keys.install.lock}
CMP=${P1002_CMP:-/mnt/app/armle/usr/bin/cmp}
RUNTIME=$APP/root/carplay-altscreen

fail() { echo "$1" >&2; exit 1; }
same() { [ -f "$1" ] && "$CMP" "$1" "$2" >/dev/null 2>&1; }

case "$0" in */*) HERE=${0%/*} ;; *) HERE=. ;; esac
[ -x "$CMP" ] || fail 'REFUSED missing QNX cmp utility'
[ -f "$HERE/payload/carplay_hook.original.jar" ] || fail 'REFUSED original JAR missing from SD'
[ -f "$HERE/payload/carplay_hook.trial.jar" ] || fail 'REFUSED trial JAR missing from SD'
[ -f "$HERE/payload/altscreen_config.sh" ] || fail 'REFUSED settings helper missing from SD'

if same "$JAR" "$HERE/payload/carplay_hook.trial.jar" && same "$HELPER" "$HERE/payload/altscreen_config.sh"; then
    mount -ur "$APP" || fail 'READ_ONLY_REMOUNT_FAILED'
    echo 'INSTALL_ALREADY_PRESENT'
    exit 0
fi
same "$JAR" "$HERE/payload/carplay_hook.original.jar" || fail 'REFUSED active JAR differs from reviewed original'
[ ! -e "$HELPER" ] || fail 'REFUSED unexpected active settings helper'
[ -d "$RUNTIME/bin/mirror" ] || fail 'REFUSED expected MMI-Cockpit mirror runtime not found'

set -C
: > "$LOCK" 2>/dev/null || fail 'REFUSED another console-key transaction is active'
set +C
status=0
published=no
jar_next=$JAR.p1002-console-keys.new
helper_next=$HELPER.p1002-console-keys.new
jar_previous=$JAR.p1002-console-keys.original

cleanup() {
    rc=$?
    trap - 0 1 2 15
    if [ "$status" -ne 0 ] && [ "$published" = yes ]; then
        restore_original || rc=1
    fi
    rm -f "$jar_next" "$helper_next"
    sync
    if ! mount -ur "$APP"; then
        echo 'READ_ONLY_REMOUNT_FAILED' >&2
        rc=1
        if [ "$published" = yes ]; then
            restore_original || rc=1
            sync
            if mount -ur "$APP"; then echo 'TRANSACTION_RESTORED' >&2
            else echo 'ROLLBACK_INCOMPLETE_READ_ONLY' >&2; fi
        fi
    fi
    if { same "$JAR" "$HERE/payload/carplay_hook.original.jar" && [ ! -e "$HELPER" ]; } ||
       { same "$JAR" "$HERE/payload/carplay_hook.trial.jar" && same "$HELPER" "$HERE/payload/altscreen_config.sh"; }; then
        rm -f "$jar_previous"
    else
        echo "KEEP_RECOVERY_COPY=$jar_previous" >&2
        rc=1
    fi
    rm -f "$LOCK"
    exit "$rc"
}
restore_original() {
    if [ -f "$jar_previous" ]; then mv -f "$jar_previous" "$JAR" || return 1; fi
    rm -f "$HELPER" || return 1
    if ! same "$JAR" "$HERE/payload/carplay_hook.original.jar"; then
            echo 'ROLLBACK_INCOMPLETE' >&2
        return 1
    fi
    echo 'TRANSACTION_RESTORED' >&2
}
trap cleanup 0
trap 'status=1; exit 1' 1 2 15

mount -uw "$APP" || fail 'WRITABLE_REMOUNT_FAILED'
cp -p "$JAR" "$jar_previous" && same "$jar_previous" "$HERE/payload/carplay_hook.original.jar" || fail 'ORIGINAL_BACKUP_FAILED'
cp "$HERE/payload/carplay_hook.trial.jar" "$jar_next" && same "$jar_next" "$HERE/payload/carplay_hook.trial.jar" || fail 'JAR_STAGE_FAILED'
cp "$HERE/payload/altscreen_config.sh" "$helper_next" && same "$helper_next" "$HERE/payload/altscreen_config.sh" || fail 'HELPER_STAGE_FAILED'

published=yes
mv -f "$helper_next" "$HELPER" || fail 'HELPER_REPLACE_FAILED'
mv -f "$jar_next" "$JAR" || fail 'JAR_REPLACE_FAILED'
same "$JAR" "$HERE/payload/carplay_hook.trial.jar" && same "$HELPER" "$HERE/payload/altscreen_config.sh" || fail 'READBACK_FAILED'
echo 'INSTALL_FILES_VERIFIED'
