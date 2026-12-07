#!/bin/sh
ALTS_RESCUE_DISABLED=1; ALTS_RESCUE_RESTORE=0
export ALTS_RESCUE_DISABLED ALTS_RESCUE_RESTORE
PATH=${PATH:+$PATH:}/proc/boot:/armle/bin:/armle/scripts:/bin:/usr/bin:/usr/sbin:/sbin:/mnt/app/armle/bin:/mnt/app/armle/sbin:/mnt/app/armle/usr/bin:/mnt/app/armle/usr/sbin:/eso/bin:/eso/bin/apps
export PATH
# MMI-Cockpit-Carplay one-step INSTALL (GEM: INSTALL).  V4.0: one install for
# everything; config.ini on the SD card switches the phone card and RGI, and a
# custom RGI pack always switches RGI on (applied at every boot by
# stream_supervisor.sh).
#
#   1. check the package and firmware
#   2. remove any previous installation (transactional RESTORE ORIGINAL)
#   3. install (transactional INSTALL, rolls back on failure)
#   4. enable the boot autostart (START without launching anything live)
#   5. verify the final state
#
# One full head-unit reboot afterwards is enough. The GEM screen shows short
# progress lines and one RESULT block; the full detail is streamed to
# MMI-Cockpit-Carplay/logs/operations/install_*.log on the SD card.
set -u

MODE_TEXT="AltScreen (card and RGI per config.ini)"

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
    echo " Insert the SD card and run INSTALL again."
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
    altscreen_sd_ensure_writable "$VOLUME" INSTALL_JOURNAL >/dev/null 2>&1 && SD_OK=1
fi
alts_ui_open_log "$VOLUME" install "$ROOT/tmp" || true
alts_ui_log "INSTALL_MODE=CONFIG_INI volume=$VOLUME testing=$TESTING"

SD="$VOLUME/MMI-Cockpit-Carplay"
STEP_TOTAL=5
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
    if [ "$finish_status" = SUCCESS ]; then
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
    finish FAILED 130 \
        "The installer was interrupted." \
        "Run INSTALL again before rebooting; it repairs" \
        "or rolls back any partial state automatically."
}
trap on_signal 1 2 15

# Run the transactional RESTORE ORIGINAL; returns its exit status.
run_restore() {
    ALTS_UPGRADE_RETAIN_BACKUP=1 ALTS_OPLOG_CAPTURED=1 alts_ui_run /bin/sh "$SCRIPTS/stop_mmi_cockpit_carplay_test.sh"
}

# Called when a later step failed after something was installed: put the head
# unit back to stock and report what state it is in now.
fail_and_restore() {
    reason=$1
    alts_ui "      Removing the partial installation..."
    if run_restore; then
        finish FAILED 1 "$reason" \
            "The pre-install configuration was restored." \
            "Fully reboot the head unit before using CarPlay," \
            "then check the log and run INSTALL again."
    fi
    finish FAILED 1 "$reason" \
        "Automatic removal ALSO failed." \
        "Do NOT reboot. Run RESTORE ORIGINAL now and keep" \
        "this SD card (it holds the stock backup)."
}

alts_ui_header \
    "MMI-Cockpit-Carplay installer" \
    "Mode: $MODE_TEXT" \
    "Keep the SD card inserted and the power on." \
    "Do not reboot until RESULT is shown."

# ---------------------------------------------------------------- step 1
step "Checking package and firmware"
alts_ui_lock "$ROOT/tmp" || finish FAILED 1 \
    "$ALTS_UI_LOCK_MESSAGE" \
    "$ALTS_UI_LOCK_DETAIL" \
    "Nothing was changed. Check the log before retrying."
[ "$SD_OK" = 1 ] || finish FAILED 1 \
    "The SD card is not writable." \
    "Nothing was changed. Check the card (FAT32," \
    "not write-protected) and run INSTALL again."

for f in \
    scripts/install_mmi_cockpit_carplay_rx.sh \
    scripts/altscreen_install_transaction.sh \
    scripts/altscreen_restore_transaction.sh \
    scripts/altscreen_restore_apply.sh \
    scripts/altscreen_chain_test.sh \
    scripts/altscreen_chain_test_universal.sh \
    scripts/start_mmi_cockpit_carplay_rx_test.sh \
    scripts/stop_mmi_cockpit_carplay_test.sh \
    carplay_alt_screen/hmi/carplay_hook-basevideo3.jar \
    carplay_alt_screen/hmi/BUILD_INFO.txt \
    carplay_alt_screen/universal/libcarplay_altscreen.so \
    carplay_alt_screen/rgi_meta/libcarplay_rgi_meta.so \
    carplay_alt_screen/mirror_display/release/carplay-alt111-mirror-display \
    carplay_alt_screen/rgi_renderer/release/maneuver_render
do
    [ -s "$VOLUME/Toolbox/$f" ] || finish FAILED 1 \
        "Package incomplete: Toolbox/$f is missing." \
        "Nothing was changed. Copy the full Toolbox folder" \
        "to the SD card again."
done

if ! ALTS_OPLOG_CAPTURED=1 ALTS_PACKAGE_PREFLIGHT=1 \
     alts_ui_run /bin/sh "$SCRIPTS/install_mmi_cockpit_carplay_rx.sh"; then
    finish FAILED 1 \
        "The package is incomplete or its scripts are invalid." \
        "The head unit was not changed by package preflight." \
        "Copy the full Toolbox folder to the SD card again."
fi

TRAIN=""
for rel in /net/rcc/dev/shmem/version.txt /dev/shmem/version.txt /net/mmx/dev/shmem/version.txt; do
    [ -r "$ROOT$rel" ] || continue
    TRAIN=$(sed -n '/Current train/p' "$ROOT$rel" 2>/dev/null | head -n 1)
    [ -n "$TRAIN" ] && break
done
alts_ui_log "FIRMWARE_TRAIN=$TRAIN"
case "$TRAIN" in
    *AUG22*) ;;
    "") finish FAILED 1 \
            "Could not read the firmware version." \
            "Nothing was changed. Only AUG22 firmware" \
            "is supported." ;;
    *)  finish FAILED 1 \
            "Unsupported firmware: ${TRAIN##*[ =]}" \
            "Nothing was changed. Only AUG22 firmware" \
            "is supported." ;;
esac
ok "firmware ${TRAIN##*[ =]}"


# Independent Mirror and AltScreen own the same physical cluster display.
# Check live process arguments, never a lone stale marker. Do not kill or
# uninstall another package; refuse before changing our production state.
altscreen_display_precheck() {
    if ! command -v pidin >/dev/null 2>&1; then
        echo "DISPLAY_PRECHECK=UNAVAILABLE reason=pidin_missing" >&2
        return 0
    fi
    alts_display_processes=$(pidin ar 2>/dev/null) || {
        echo "DISPLAY_PRECHECK=FAILED reason=process_inventory_unavailable" >&2
        return 1
    }
    alts_display_conflicts=$(printf '%s\n' "$alts_display_processes" | awk '
      /(^|[\/[:space:]])mmi_mirror_supervisor\.sh([[:space:]]|$)/ ||
      /(^|[\/[:space:]])stop_mmi_mirror_toolbox\.sh([[:space:]]|$)/ {
        print
      }')
    if [ -n "$alts_display_conflicts" ]; then
        echo "DISPLAY_PRECHECK=REFUSED reason=EXTERNAL_MIRROR_RUNNING production_changed=NO" >&2
        printf '%s\n' "$alts_display_conflicts" >&2
        echo "Stop the separate Mirror package before starting or installing AltScreen." >&2
        return 1
    fi
    return 0
}

DISPLAY_PRECHECK_OUTPUT=$(altscreen_display_precheck 2>&1)
DISPLAY_PRECHECK_RC=$?
[ -z "$DISPLAY_PRECHECK_OUTPUT" ] || alts_ui_log "$DISPLAY_PRECHECK_OUTPUT"
if [ "$DISPLAY_PRECHECK_RC" != 0 ]; then
    finish FAILED 1 "Separate Mirror is still running." \
        "Stop that Mirror package before installing AltScreen." \
        "The previous installation and its backup were not changed."
fi

# Recover a pending INSTALL before deciding whether a previous version exists.
if [ -d "$SD/install-transaction/active" ]; then
    if ! ALTS_OPLOG_CAPTURED=1 alts_ui_run /bin/sh "$SCRIPTS/altscreen_install_transaction.sh" recover; then
        if alts_ui_identity_refused; then
            finish REFUSED 1 "Backup/transaction identity verification failed." \
                "No recovery from the rejected snapshot was applied." \
                "Use the backup for this head unit and firmware." \
                "Keep both backups and the log."
        fi
        finish FAILED 1 "Previous install recovery failed." "Do NOT reboot. Keep this SD card and the log."
    fi
fi
if ! alts_ui_run /bin/sh "$SCRIPTS/altscreen_chain_test_universal.sh" backup-precheck; then
    if alts_ui_log_has 'CONTROLLER_LOCK=REFUSED'; then
        finish REFUSED 1 "The operation lock could not be acquired." \
            "No previous installation was removed." \
            "Wait for the other operation to finish, then retry." \
            "If still refused, check the lock details in the log."
    fi
    if alts_ui_file_mismatch; then
        finish REFUSED 1 "Normal file checks refused differing vehicle files." \
            "Nothing new was installed. If this is the correct clean" \
            "backup for the same model and exact firmware, save the" \
            "current files and logs. Create MMI-Cockpit-Carplay/RESCUE_RESTORE" \
            "on the SD card and run RESTORE ORIGINAL manually." \
            "After RESCUE SUCCESS, remove the marker and fully reboot." \
            "INSTALL never enables rescue automatically."
    fi
    finish FAILED 1 "Stock backup does not match this head unit, or is damaged."         "No previous installation was removed."         "Use this head unit's matching stock backup; keep both backups."
fi

# ---------------------------------------------------------------- step 2
step "Checking for a previous installation"
alts_detect_previous "$ROOT" "$VOLUME"
OLD=$ALTS_PREVIOUS

if [ -n "$OLD" ]; then
    # Save an independently verified recovery copy before withdrawing the old
    # installation. Parameters: SD backup and fake/real in-car path. A failed
    # mirror returns before run_restore, so the prior installation stays put.
    if ! ( . "$SCRIPTS/altscreen_incar_backup.sh" &&
           incar_mirror "$SD/backup" "$ROOT/mnt/boardbook/altscreenbackup" ); then
        finish REFUSED 1 "Could not verify the in-car recovery backup." \
            "The previous installation was not removed." \
            "Keep this SD card and the operation log."
    fi
    alts_ui_log "UPGRADE_RECOVERY_BACKUP=VERIFIED before_old_version_removal=YES"
    alts_ui "      Previous version found - removing it first"
    if ! run_restore; then
        if alts_ui_log_has 'recovery_required=YES'; then
            finish FAILED 1 \
                "Could not remove the previous version and" \
                "its rollback was incomplete." \
                "Do NOT reboot. Run RESTORE ORIGINAL again and" \
                "keep this SD card (it holds the stock backup)."
        fi
        finish FAILED 1 \
            "Could not remove the previous version." \
            "Nothing new was installed. Use the SD card from" \
            "the previous install (it holds the stock backup" \
            "in MMI-Cockpit-Carplay/backup), then run INSTALL."
    fi
    ok "previous version removed"
else
    ok "none found"
fi

# ---------------------------------------------------------------- step 3
step "Installing $MODE_TEXT"
if ! ALTS_OPLOG_CAPTURED=1 alts_ui_run /bin/sh "$SCRIPTS/install_mmi_cockpit_carplay_rx.sh"; then
    if alts_ui_log_has 'recovery_required=YES' || alts_ui_log_has 'rollback=INCOMPLETE'; then
        finish FAILED 1 \
            "Installation failed and the rollback was" \
            "incomplete." \
            "Do NOT reboot. Run RESTORE ORIGINAL now and keep" \
            "this SD card (it holds the stock backup)."
    fi
    if [ -n "$OLD" ]; then
        finish FAILED 1 \
            "Installation failed; all changes were rolled back." \
            "The previous version was already removed, so the" \
            "head unit is stock now. Fully reboot the head" \
            "unit before using CarPlay, then run INSTALL again."
    fi
    finish FAILED 1 \
        "Installation failed; all changes were rolled back." \
        "The head unit is unchanged. Check the log, then" \
        "run INSTALL again."
fi
ok

# ---------------------------------------------------------------- step 4
step "Enabling autostart"
if ! ALTS_START_CAPTURED=1 ALTS_START_DEFER_SUPERVISOR=1 \
     alts_ui_run /bin/sh "$SCRIPTS/start_mmi_cockpit_carplay_rx_test.sh"; then
    fail_and_restore "Could not enable the boot autostart."
fi
ok

# ---------------------------------------------------------------- step 5
step "Verifying installation"
RUNTIME="$ROOT/mnt/app/root/carplay-altscreen"
SI="$ROOT/mnt/system/etc/eso/production/smartphone_integrator.json"
STARTUP=""
for startup in "$ROOT/mnt/system/etc/boot/startup.sh" "$ROOT/etc/boot/startup.sh"; do
    [ -f "$startup" ] && { STARTUP=$startup; break; }
done
problem=""
[ -f "$SD/state/INSTALLED" ] || problem="install marker missing"
[ -n "$problem" ] || [ -f "$RUNTIME/state/basevideo3.enabled" ] || problem="autostart flag missing"
[ -n "$problem" ] || [ -s "$ROOT/mnt/app/eso/hmi/lsd/jars/carplay_hook.jar" ] || problem="HMI JAR missing"
[ -n "$problem" ] || [ -x "$RUNTIME/bin/mirror/carplay-alt111-mirror-display" ] || problem="display program missing"
[ -n "$problem" ] || grep -q 'libcarplay_altscreen.so' "$SI" 2>/dev/null || problem="CarPlay preload not set"
if [ -z "$problem" ]; then
    [ -n "$STARTUP" ] || problem="startup.sh not found"
fi
if [ -z "$problem" ]; then
    n=$(grep -c '^# BEGIN ALT111 BASEVIDEO3 AUTOSTART$' "$STARTUP" 2>/dev/null || true)
    [ "${n:-0}" = 1 ] || problem="boot autostart block missing"
fi
if [ -z "$problem" ]; then
    n=$(grep -c '^# BEGIN ALTSCREEN DIAGNOSTICS$' "$STARTUP" 2>/dev/null || true)
    [ "${n:-0}" = 1 ] || problem="boot diagnostics block missing"
fi
if [ -z "$problem" ]; then
    # The native library carries route text, cover art and RGI in every setup;
    # whether RGI draws is decided at boot from config.ini / a custom RGI pack.
    grep -q 'libcarplay_rgi_meta.so' "$SI" 2>/dev/null || problem="RGI preload not set"
fi
if [ -n "$problem" ]; then
    alts_ui_log "FINAL_VERIFY=FAIL reason=$problem"
    fail_and_restore "Final check failed: $problem."
fi
alts_ui_log "FINAL_VERIFY=PASS mode=CONFIG_INI"
ok

# V4.0: remove the scripts earlier releases shipped and this one retired (the
# four per-mode INSTALL wrappers, the CARD LEFT/TOP/RIGHT scripts).  Copying a
# new package onto the SD card and Update Toolbox only ever add files, so they
# linger on the SD card and in the car's GEM script folder.  Exact names of
# AltScreen-owned files only.  Best-effort: the GEM folder is not writable on
# every AUG22 car, and nothing here can fail an INSTALL that already passed.
RETIRED_SCRIPTS="install_mmi_cockpit_carplay_no_rgi.sh install_mmi_cockpit_carplay_with_rgi.sh install_mmi_cockpit_carplay_with_card.sh install_mmi_cockpit_carplay_with_rgi_card.sh cluster_card_layout.sh cluster_card_left.sh cluster_card_right.sh cluster_card_top.sh"
retire_old_scripts() {
    retired_sd=0; retired_gem=0; retired_left=""
    for name in $RETIRED_SCRIPTS; do
        [ -e "$SCRIPTS/$name" ] || continue
        if rm -f "$SCRIPTS/$name" 2>/dev/null && [ ! -e "$SCRIPTS/$name" ]; then
            retired_sd=$((retired_sd+1))
        else
            retired_left="$retired_left sd:$name"
        fi
    done
    gem="$ROOT/eso/hmi/engdefs/scripts/mqb"
    gem_found=""
    for name in $RETIRED_SCRIPTS; do
        [ -e "$gem/$name" ] && gem_found="$gem_found $name"
    done
    if [ -n "$gem_found" ]; then
        gem_rw=0
        # Same mount Update Toolbox opens to write the GEM folder.
        if [ "$TESTING" = 1 ] || mount -uw /mnt/app 2>/dev/null; then gem_rw=1; fi
        for name in $gem_found; do
            if [ "$gem_rw" = 1 ] && rm -f "$gem/$name" 2>/dev/null && [ ! -e "$gem/$name" ]; then
                retired_gem=$((retired_gem+1))
            else
                retired_left="$retired_left gem:$name"
            fi
        done
        if [ "$TESTING" != 1 ] && [ "$gem_rw" = 1 ]; then
            mount -ur /mnt/app 2>/dev/null || alts_ui_log "RETIRED_SCRIPTS=WARN stage=mount_ro_restore"
        fi
    fi
    alts_ui_log "RETIRED_SCRIPTS=DONE sd_removed=$retired_sd gem_removed=$retired_gem left=${retired_left:-none}"
    return 0
}
retire_old_scripts || true

trap - 1 2 15
finish SUCCESS 0 \
    "$MODE_TEXT is installed and enabled." \
    "Next: fully reboot the head unit, then connect" \
    "CarPlay and start navigation." \
    "Keep this SD card: it holds the stock backup."
