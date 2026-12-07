#!/bin/sh
# Restore the reviewed original P1002 HMI and remove the added settings helper.
set -u

APP=${P1002_APP_ROOT:-/mnt/app}
JAR=$APP/eso/hmi/lsd/jars/carplay_hook.jar
HELPER=$APP/root/carplay-altscreen/bin/mirror/altscreen_config.sh
LOCK=${P1002_LOCK_PATH:-/tmp/p1002-console-keys.install.lock}
CMP=${P1002_CMP:-/mnt/app/armle/usr/bin/cmp}

fail() { echo "$1" >&2; exit 1; }
same() { [ -f "$1" ] && "$CMP" "$1" "$2" >/dev/null 2>&1; }

case "$0" in */*) HERE=${0%/*} ;; *) HERE=. ;; esac
[ -x "$CMP" ] || fail 'REFUSED missing QNX cmp utility'
[ -f "$HERE/payload/carplay_hook.original.jar" ] || fail 'REFUSED original JAR missing from SD'
same "$JAR" "$HERE/payload/carplay_hook.trial.jar" || fail 'REFUSED active JAR differs from this trial'
same "$HELPER" "$HERE/payload/altscreen_config.sh" || fail 'REFUSED settings helper differs from this trial'

set -C
: > "$LOCK" 2>/dev/null || fail 'REFUSED another console-key transaction is active'
set +C
status=0
published=no
jar_next=$JAR.p1002-console-keys.restore
jar_previous=$JAR.p1002-console-keys.trial
helper_previous=$HELPER.p1002-console-keys.trial

cleanup() {
    rc=$?
    trap - 0 1 2 15
    if [ "$status" -ne 0 ] && [ "$published" = yes ]; then
        if [ -f "$jar_previous" ]; then mv -f "$jar_previous" "$JAR" || rc=1; fi
        if [ -f "$helper_previous" ]; then mv -f "$helper_previous" "$HELPER" || rc=1; fi
        if ! same "$JAR" "$HERE/payload/carplay_hook.trial.jar" || ! same "$HELPER" "$HERE/payload/altscreen_config.sh"; then
            echo 'ROLLBACK_INCOMPLETE' >&2
            rc=1
        else
            echo 'TRIAL_RESTORED' >&2
        fi
    fi
    rm -f "$jar_next"
    sync
    if ! mount -ur "$APP"; then
        echo 'READ_ONLY_REMOUNT_FAILED' >&2
        rc=1
        if [ "$published" = yes ]; then
            if [ -f "$jar_previous" ]; then mv -f "$jar_previous" "$JAR" || rc=1; fi
            if [ -f "$helper_previous" ]; then mv -f "$helper_previous" "$HELPER" || rc=1; fi
            if same "$JAR" "$HERE/payload/carplay_hook.trial.jar" && same "$HELPER" "$HERE/payload/altscreen_config.sh"; then
                sync
                if mount -ur "$APP"; then echo 'TRIAL_RESTORED' >&2
                else echo 'ROLLBACK_INCOMPLETE_READ_ONLY' >&2; fi
            else
                echo 'ROLLBACK_INCOMPLETE' >&2
            fi
        fi
    fi
    if { same "$JAR" "$HERE/payload/carplay_hook.original.jar" && [ ! -e "$HELPER" ]; } ||
       { same "$JAR" "$HERE/payload/carplay_hook.trial.jar" && same "$HELPER" "$HERE/payload/altscreen_config.sh"; }; then
        rm -f "$jar_previous" "$helper_previous"
    else
        echo "KEEP_RECOVERY_COPY=$jar_previous" >&2
        rc=1
    fi
    rm -f "$LOCK"
    exit "$rc"
}
trap cleanup 0
trap 'status=1; exit 1' 1 2 15

mount -uw "$APP" || fail 'WRITABLE_REMOUNT_FAILED'
cp -p "$JAR" "$jar_previous" && same "$jar_previous" "$HERE/payload/carplay_hook.trial.jar" || fail 'TRIAL_BACKUP_FAILED'
cp "$HERE/payload/carplay_hook.original.jar" "$jar_next" && same "$jar_next" "$HERE/payload/carplay_hook.original.jar" || fail 'RESTORE_STAGE_FAILED'
mv -f "$jar_next" "$JAR" || fail 'JAR_RESTORE_FAILED'
published=yes
rm -f "$HELPER" || fail 'HELPER_REMOVE_FAILED'
same "$JAR" "$HERE/payload/carplay_hook.original.jar" && [ ! -e "$HELPER" ] || fail 'RESTORE_READBACK_FAILED'
echo 'RESTORE_FILES_VERIFIED'
