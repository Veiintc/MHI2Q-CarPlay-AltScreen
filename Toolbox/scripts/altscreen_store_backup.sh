#!/bin/sh
PATH=${PATH:+$PATH:}/proc/boot:/armle/bin:/armle/scripts:/bin:/usr/bin:/usr/sbin:/sbin:/mnt/app/armle/bin:/mnt/app/armle/sbin:/mnt/app/armle/usr/bin:/mnt/app/armle/usr/sbin:/eso/bin:/eso/bin/apps
export PATH
# MMI-Cockpit-Carplay STORE ALL BACKUP (GEM: STORE ALL BACKUP).
#
#   1. stock backup: keep MMI-Cockpit-Carplay/backup on the SD card complete;
#      when it is missing or incomplete, copy it back from the in-car copy
#   2. firmware files: save a copy of the stock firmware files to
#      MMI-Cockpit-Carplay/firmware
#
# Reads only; nothing on the head unit is changed. The GEM screen shows short
# progress lines and one RESULT block; the full detail is streamed to
# MMI-Cockpit-Carplay/logs/operations/backup_*.log on the SD card.
set -u

TESTING=${ALTSCREEN_CHAIN_TESTING:-0}
ROOT=""
VOLUME=""
if [ "$TESTING" = 1 ]; then
    ROOT=${ALTSCREEN_CHAIN_ROOT:-}
    VOLUME=${ALTSCREEN_CHAIN_VOLUME:-}
    case "$ROOT" in /tmp/*|/var/tmp/*) ;; *) echo "RESULT: FAILED - invalid ALTSCREEN_CHAIN_ROOT"; exit 2 ;; esac
    case "$VOLUME" in /tmp/*|/var/tmp/*) ;; *) echo "RESULT: FAILED - invalid ALTSCREEN_CHAIN_VOLUME"; exit 2 ;; esac
else
    for candidate in /net/mmx/fs/sda0 /net/mmx/fs/sda1 /net/mmx/fs/sdb0 /net/mmx/fs/sdb1 /fs/sda0 /fs/sda1 /fs/sdb0 /fs/sdb1; do
        if [ -d "$candidate/Toolbox" ]; then VOLUME=$candidate; break; fi
    done
fi

if [ -z "$VOLUME" ] || [ ! -d "$VOLUME/Toolbox" ]; then
    echo "=============================================="
    echo " RESULT: FAILED"
    echo " No SD card with a Toolbox folder was found."
    echo " Nothing was changed."
    echo " Insert the SD card and run STORE ALL BACKUP again."
    echo "=============================================="
    exit 1
fi

SCRIPTS="$VOLUME/Toolbox/scripts"
CONSOLE="$SCRIPTS/altscreen_console.sh"
if [ ! -f "$CONSOLE" ]; then
    echo "=============================================="
    echo " RESULT: FAILED"
    echo " Package incomplete: altscreen_console.sh missing."
    echo " Nothing was changed. Copy the full Toolbox folder"
    echo " to the SD card again."
    echo "=============================================="
    exit 1
fi
. "$CONSOLE"

SD_RW_HELPER="$SCRIPTS/altscreen_sd_writable.sh"
SD_OK=0
if [ -f "$SD_RW_HELPER" ]; then
    . "$SD_RW_HELPER"
    altscreen_sd_ensure_writable "$VOLUME" BACKUP_JOURNAL >/dev/null 2>&1 && SD_OK=1
fi
alts_ui_open_log "$VOLUME" backup "$ROOT/tmp" || true
alts_ui_log "BACKUP_MODE=STORE_ALL volume=$VOLUME testing=$TESTING"

SD="$VOLUME/MMI-Cockpit-Carplay"
BACKUP="$SD/backup"
INCAR_ROOT="$ROOT/mnt/boardbook/altscreenbackup"
FIRMWARE="$SD/firmware"
FIRMWARE_DIRS="/ifs/jre"
FIRMWARE_FILES="/ifs/version_info.txt"
VERSION_CANDIDATES="/net/rcc/dev/shmem/version.txt /dev/shmem/version.txt /net/mmx/dev/shmem/version.txt"

STEP_TOTAL=2
STEP_NO=0
STEP_NAME=""
step() {
    STEP_NO=$((STEP_NO + 1))
    STEP_NAME=$1
    alts_ui ""
    alts_ui "[$STEP_NO/$STEP_TOTAL] $STEP_NAME..."
    alts_ui_log "STEP_BEGIN n=$STEP_NO name=$STEP_NAME"
}
ok() {
    alts_ui "      OK${1:+ - $1}"
}

# finish STATUS RC LINE...
finish() {
    finish_status=$1; finish_rc=$2; shift 2
    if [ "$finish_status" = SUCCESS ] || [ "$STEP_NO" = 0 ]; then
        alts_ui_result "$finish_status" "$@"
    else
        alts_ui_result "$finish_status (step $STEP_NO/$STEP_TOTAL: $STEP_NAME)" "$@"
    fi
    alts_ui_close_log "$finish_rc"
    alts_ui_unlock
    exit "$finish_rc"
}

on_signal() {
    trap - 1 2 15
    rm -rf "$FIRMWARE.new" 2>/dev/null || true
    finish FAILED 130 \
        "The backup was interrupted." \
        "Nothing on the head unit was changed." \
        "Run STORE ALL BACKUP again."
}
trap on_signal 1 2 15

# The in-car helper reports through log().
log() { alts_ui_log "$*"; }

alts_ui_header \
    "MMI-Cockpit-Carplay - STORE ALL BACKUP" \
    "Copies the stock backup and firmware files" \
    "to the SD card. Nothing on the head unit changes." \
    "Keep the SD card inserted and the power on."

if [ "$SD_OK" != 1 ]; then
    finish FAILED 1 \
        "The SD card is not writable." \
        "Nothing was changed. Check the card (FAT32," \
        "not write-protected) and try again."
fi
alts_ui_lock "$ROOT/tmp" || finish FAILED 1 \
    "$ALTS_UI_LOCK_MESSAGE" \
    "$ALTS_UI_LOCK_DETAIL" \
    "Nothing was changed. Check the log before retrying."

# ---------------------------------------------------------------- step 1
step "Storing the stock backup"
INCAR_HELPER="$SCRIPTS/altscreen_incar_backup.sh"
if [ ! -f "$INCAR_HELPER" ]; then
    alts_ui_log "BACKUP_SYNC=FAIL reason=helper_missing path=$INCAR_HELPER"
    finish FAILED 1 \
        "Package incomplete: altscreen_incar_backup.sh missing." \
        "Nothing was changed. Copy the full Toolbox folder" \
        "to the SD card again."
fi
. "$INCAR_HELPER"

incar_state=ABSENT
incar_valid "$INCAR_ROOT" && incar_state=PRESENT
if incar_valid "$BACKUP"; then
    alts_ui_log "BACKUP_SYNC=SD_PRESENT incar=$incar_state path=$BACKUP"
    BACKUP_TEXT="Stock backup: on the SD card."
    ok "already on the SD card"
elif [ "$incar_state" = PRESENT ]; then
    if incar_rehydrate "$INCAR_ROOT" "$BACKUP"; then
        alts_ui_log "BACKUP_SYNC=COPIED_FROM_INCAR path=$BACKUP source=$INCAR_ROOT"
        BACKUP_TEXT="Stock backup: copied from the head unit."
        ok "copied from the head unit"
    else
        alts_ui_log "BACKUP_SYNC=FAIL reason=copy_or_verify_failed path=$BACKUP source=$INCAR_ROOT"
        finish FAILED 1 \
            "The stock backup could not be copied to the SD card." \
            "Nothing on the head unit was changed." \
            "Check the free space on the card and try again."
    fi
else
    alts_ui_log "BACKUP_SYNC=NONE incar=ABSENT path=$BACKUP"
    BACKUP_TEXT="Stock backup: none found (not installed)."
    ok "no stock backup found (not installed)"
fi

# ---------------------------------------------------------------- step 2
step "Storing firmware files"
FW_TMP="$FIRMWARE.new"
FW_LIST="$SD/.firmware_list.$$"
fw_copied=0
fw_failed=0
fw_missing=""

rm -rf "$FW_TMP" 2>/dev/null || true
if ! alts_ui_ensure_dirs "$FW_TMP" 2>/dev/null; then
    alts_ui_log "FIRMWARE_BACKUP=FAIL reason=mkdir path=$FW_TMP"
    finish FAILED 1 \
        "Cannot create MMI-Cockpit-Carplay/firmware on the SD card." \
        "Check the free space on the card and try again."
fi

fw_copy_file() {
    fw_src=$1; fw_dst=$2
    alts_ui_ensure_dirs "${fw_dst%/*}" 2>/dev/null || { fw_failed=$((fw_failed + 1)); alts_ui_log "FIRMWARE_FILE=FAIL reason=mkdir path=$fw_dst"; return 1; }
    if cp "$fw_src" "$fw_dst" 2>/dev/null && cmp -s "$fw_src" "$fw_dst"; then
        fw_copied=$((fw_copied + 1))
        return 0
    fi
    fw_failed=$((fw_failed + 1))
    alts_ui_log "FIRMWARE_FILE=FAIL path=$fw_src"
    return 1
}

for fw_dir in $FIRMWARE_DIRS; do
    fw_src_dir="$ROOT$fw_dir"
    if [ ! -d "$fw_src_dir" ]; then
        fw_missing="$fw_missing $fw_dir"
        alts_ui_log "FIRMWARE_SOURCE=ABSENT path=$fw_dir"
        continue
    fi
    ( cd "$fw_src_dir" && find . ! -type d -print ) > "$FW_LIST" 2>/dev/null
    while IFS= read -r fw_rel || [ -n "$fw_rel" ]; do
        fw_rel=${fw_rel#./}
        [ -n "$fw_rel" ] || continue
        fw_copy_file "$fw_src_dir/$fw_rel" "$FW_TMP$fw_dir/$fw_rel" || true
    done < "$FW_LIST"
done
rm -f "$FW_LIST" 2>/dev/null || true

for fw_file in $FIRMWARE_FILES; do
    if [ -f "$ROOT$fw_file" ]; then
        fw_copy_file "$ROOT$fw_file" "$FW_TMP$fw_file" || true
    else
        fw_missing="$fw_missing $fw_file"
        alts_ui_log "FIRMWARE_SOURCE=ABSENT path=$fw_file"
    fi
done

for fw_ver in $VERSION_CANDIDATES; do
    [ -r "$ROOT$fw_ver" ] || continue
    cp "$ROOT$fw_ver" "$FW_TMP/version.txt" 2>/dev/null && break
done
[ -d "$ROOT/ifs" ] && ls -lR "$ROOT/ifs" > "$FW_TMP/ifs-list.txt" 2>&1

# Per-file cksum list next to the copy.
(
    cd "$FW_TMP" || exit 0
    find . -type f -print 2>/dev/null | sort | while IFS= read -r fw_m; do
        case "$fw_m" in ./manifest.txt) continue ;; esac
        printf '%s|%s\n' "$fw_m" "$(cksum < "$fw_m")"
    done
) > "$FW_TMP/manifest.txt" 2>/dev/null

alts_ui_log "FIRMWARE_BACKUP_COPY copied=$fw_copied failed=$fw_failed missing=${fw_missing:-none}"
if [ "$fw_copied" = 0 ]; then
    rm -rf "$FW_TMP" 2>/dev/null || true
    alts_ui_log "FIRMWARE_BACKUP=FAIL reason=nothing_copied"
    finish FAILED 1 \
        "$BACKUP_TEXT" \
        "No firmware files could be read." \
        "Nothing on the head unit was changed."
fi

rm -rf "$FIRMWARE" 2>/dev/null || true
if ! mv "$FW_TMP" "$FIRMWARE" 2>/dev/null; then
    alts_ui_log "FIRMWARE_BACKUP=FAIL reason=publish path=$FIRMWARE"
    finish FAILED 1 \
        "$BACKUP_TEXT" \
        "The firmware copy could not be saved." \
        "Check the free space on the card and try again."
fi
sync >/dev/null 2>&1 || true
alts_ui_log "FIRMWARE_BACKUP=PASS path=$FIRMWARE files=$fw_copied failed=$fw_failed"

if [ "$fw_failed" != 0 ]; then
    finish FAILED 1 \
        "$BACKUP_TEXT" \
        "Firmware files: $fw_failed could not be copied" \
        "($fw_copied saved in MMI-Cockpit-Carplay/firmware)." \
        "Nothing on the head unit was changed."
fi
ok "$fw_copied files"

trap - 1 2 15
finish SUCCESS 0 \
    "$BACKUP_TEXT" \
    "Firmware files: MMI-Cockpit-Carplay/firmware" \
    "Nothing on the head unit was changed."
