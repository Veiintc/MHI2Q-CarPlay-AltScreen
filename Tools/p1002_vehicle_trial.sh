#!/bin/sh
# Atomically install or restore the JAR and the optional menu helper.
stage=$1
jar=$2
helper=$3
app=$4
lock=$5
CMP=${P1002_CMP:-/mnt/app/armle/usr/bin/cmp}
fail() { echo "$1" >&2; exit 1; }
same() { target=$1; expected=$2; present=$3; if [ "$present" = 0 ]; then [ ! -e "$target" ]; return; fi; [ -f "$target" ] && "$CMP" "$target" "$expected" >/dev/null 2>&1; }
stage_present() { cat "$stage.$1.present"; }
stage_file() { echo "$stage.$1.$2"; }
target_for() { [ "$1" = jar ] && echo "$jar" || echo "$helper"; }

cleanup() {
    status=$?; trap - 0; trap '' 1 2 15; recovered=yes
    if [ "$writable" = yes ]; then
        if [ "$status" -ne 0 ] && [ "$publishing" = yes ]; then
            for name in jar helper; do
                target=$(target_for "$name"); before=$(stage_present "$name.before"); previous=$target.previous
                if [ "$before" = 0 ]; then rm -f "$target" || recovered=no
                elif [ -f "$previous" ]; then mv -f "$previous" "$target" || recovered=no
                else recovered=no; fi
                same "$target" "$(stage_file "$name" before)" "$before" || recovered=no
            done
            if [ "$recovered" = yes ]; then echo TRANSACTION_RESTORED >&2
            else echo ROLLBACK_INCOMPLETE >&2; fi
        fi
        for name in jar helper; do rm -f "$(target_for "$name").new"; done
        sync
        if ! mount -ur "$app"; then
            echo READ_ONLY_REMOUNT_FAILED >&2; status=1
            if [ "$publishing" = yes ] && [ "$recovered" = yes ]; then
                for name in jar helper; do
                    target=$(target_for "$name"); before=$(stage_present "$name.before"); previous=$target.previous
                    if [ "$before" = 0 ]; then rm -f "$target" || recovered=no
                    elif [ -f "$previous" ]; then mv -f "$previous" "$target" || recovered=no
                    else recovered=no; fi
                    same "$target" "$(stage_file "$name" before)" "$before" || recovered=no
                done
                if [ "$recovered" = yes ]; then
                    sync
                    if mount -ur "$app"; then echo TRANSACTION_RESTORED >&2
                    else echo ROLLBACK_INCOMPLETE_READ_ONLY >&2; fi
                else echo ROLLBACK_INCOMPLETE >&2; fi
            fi
        fi
        if [ "$recovered" = yes ]; then rm -f "$(target_for jar).previous" "$(target_for helper).previous"; fi
    fi
    rm -f "$lock"
    for name in jar.before jar.before.present jar.after jar.after.present helper.before helper.before.present helper.after helper.after.present; do
        rm -f "$stage.$name"
    done
    if [ "$status" -eq 0 ]; then echo TRANSACTION_OK; fi
    exit "$status"
}

writable=no; publishing=no
set -C
: > "$lock" 2>/dev/null || fail TRANSACTION_ALREADY_RUNNING
set +C
trap cleanup 0; trap 'exit 1' 1 2 15
for name in jar helper; do
    target=$(target_for "$name"); before=$(stage_present "$name.before")
    [ "$name" = jar ] && [ "$before" = 1 ] || [ "$name" = helper ] || fail INVALID_STAGE
    same "$target" "$(stage_file "$name" before)" "$before" || fail ACTIVE_FILES_CHANGED
done
jar_after=$(stage_present jar.after); helper_after=$(stage_present helper.after); changed=no
same "$jar" "$(stage_file jar after)" "$jar_after" || changed=yes
same "$helper" "$(stage_file helper after)" "$helper_after" || changed=yes
if [ "$changed" != yes ]; then mount -ur "$app" || fail READ_ONLY_REMOUNT_FAILED; exit 0; fi

writable=yes; mount -uw "$app" || fail WRITABLE_REMOUNT_FAILED
for name in jar helper; do
    target=$(target_for "$name"); before=$(stage_present "$name.before")
    if [ "$before" = 1 ]; then
        cp -p "$target" "$target.previous" || fail ORIGINAL_COPY_FAILED
        same "$target.previous" "$(stage_file "$name" before)" 1 || fail ORIGINAL_COPY_FAILED
    fi
done
for name in jar helper; do
    target=$(target_for "$name"); after=$(stage_present "$name.after"); next=$target.new
    if [ "$after" = 1 ]; then
        if [ -f "$target" ]; then
            cp -p "$target" "$next" && cat "$(stage_file "$name" after)" > "$next" || fail STAGING_FAILED
        else
            cp -p "$(stage_file "$name" after)" "$next" || fail STAGING_FAILED
        fi
        same "$next" "$(stage_file "$name" after)" 1 || fail STAGING_FAILED
    else rm -f "$next" || fail STAGING_FAILED; fi
done
publishing=yes
for name in helper jar; do
    target=$(target_for "$name"); after=$(stage_present "$name.after"); next=$target.new
    if [ "$after" = 1 ]; then
        if [ "$name" = jar ]; then failure=JAR_REPLACE_FAILED; else failure=HELPER_REPLACE_FAILED; fi
        mv -f "$next" "$target" || fail "$failure"
    else
        rm -f "$target" || fail FILE_REPLACE_FAILED
    fi
done
same "$jar" "$(stage_file jar after)" "$jar_after" && same "$helper" "$(stage_file helper after)" "$helper_after" || fail READBACK_FAILED
