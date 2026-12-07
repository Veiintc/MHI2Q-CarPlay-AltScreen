#!/bin/sh
# CarPlay AltScreen Green Menu transaction. All vehicle mutations use a snapshot on /mnt/persist.
set -eu
PATH=/proc/boot:/bin:/usr/bin:/usr/sbin:/sbin:/mnt/app/armle/bin:/mnt/app/armle/usr/bin:$PATH
OPENSSL_CONF=/dev/null
export PATH OPENSSL_CONF
umask 077

# The imported Green Menu action resolves the card and sets the operation.
case "${action:-}" in
    preflight|install|restore) ;;
    *) echo 'Select an action in the MMI-Cockpit-Carplay Green Menu.' >&2; exit 2 ;;
esac
here=$card
card=${here%/Toolbox/carplay_alt_screen/integration}
root=${ALTSCREEN_V42_TEST_ROOT:-}
if [ -n "$root" ]; then
    [ "$(uname -s)" != QNX ] && [ -d "$root/mnt/persist" ] || exit 2
else
    [ "$(uname -s)" = QNX ] && [ -x /mnt/app/armle/usr/bin/openssl ] || exit 2
    LD_LIBRARY_PATH=/mnt/app/armle/lib:/mnt/app/armle/usr/lib:/mnt/app/eso/lib:/eso/lib
    export LD_LIBRARY_PATH
fi
backup=$root/mnt/persist/.carplay-altscreen-v42-toolbox-rollback
menu_location=mnt/app/eso/hmi/engdefs/mqb-carplayAltScreen.esd
lock_name=.carplay-altscreen-install.lock
legacy_snapshot=
legacy_script_prefix=
if [ -f "$here/legacy-layout.txt" ]; then
    read -r lock_name legacy_snapshot legacy_script_prefix < "$here/legacy-layout.txt"
    for name in "$lock_name" "$legacy_snapshot" "$legacy_script_prefix"; do
        case "$name" in ''|.|*[!A-Za-z0-9_.-]*|*..*) echo 'Invalid legacy layout.' >&2; exit 1 ;; esac
    done
fi
lock=$root/mnt/persist/$lock_name
pending=$backup.pending
native_marker=$root/mnt/persist/.carplay-altscreen-v42-native
undo_native=0
app_rw=0
system_rw=0
changed=0
sd_pending=

fail() { printf '@@UI AltScreen V4.2: %s\n' "$*" >&2; return 1; }
sha() {
    output=$(openssl dgst -sha256 "$1") || return 1
    printf '%s\n' "${output##* }"
}
regular() { [ -f "$1" ] && [ ! -L "$1" ]; }
absent() { [ ! -e "$1" ] && [ ! -L "$1" ]; }
match() {
    case "$2" in
        absent) absent "$1" ;;
        present) regular "$1" ;;
        altscreen-autostart)
            regular "$1" &&
            [ "$(grep -c '^# BEGIN ALT111 BASEVIDEO3 AUTOSTART$' "$1")" = 1 ] &&
            [ "$(grep -c '^# BEGIN ALTSCREEN DIAGNOSTICS$' "$1")" = 1 ] ;;
        *) regular "$1" && [ "$(sha "$1")" = "$2" ] ;;
    esac
}
valid_path() {
    case "$1" in ''|/*|*..*|*//*|*'\'*) return 1 ;; esac
    case "$1" in
        mnt/app/root/hooks/*|mnt/app/root/si-wireless/*|mnt/app/root/rc.local|\
        mnt/app/eso/bin/apps/btstack|mnt/app/eso/bin/apps/smartphone_integrator|\
        mnt/app/eso/hmi/lsd/jars/carplay_hook.jar|\
        mnt/app/root/carplay-altscreen/state/hmi-build-info.txt|\
        mnt/app/root/carplay-altscreen/lib/libcarplay_altscreen.so|\
        mnt/app/root/carplay-altscreen/lib/libcarplay_rgi_meta.so|\
        mnt/app/root/carplay-altscreen/bin/mirror/carplay-alt111-mirror-display|\
        mnt/app/root/carplay-altscreen/bin/mirror/altscreen_config*.sh|\
        mnt/app/root/carplay-altscreen/bin/rgi/maneuver_render|\
        mnt/system/etc/eso/production/smartphone_integrator.json|\
        mnt/system/etc/eso/production/dio_manager.json|mnt/system/etc/boot/boot.sh|\
        mnt/system/etc/pf.conf|mnt/system/etc/pf.ecm0.conf|\
        mnt/system/etc/pf.mlan0.conf|mnt/system/etc/pf.ppp0.conf) return 0 ;;
        *) return 1 ;;
    esac
}
check_payload() {
    while read -r new mode location source; do
        valid_path "$location" || { fail "invalid target: $location"; return 1; }
        case "$new" in *[!0-9a-f]*) return 1 ;; esac
        [ "${#new}" -eq 64 ] || return 1
        case "$mode" in 644|755) ;; *) return 1 ;; esac
        case "$source" in ''|/*|*..*|*//*|*'\'*) return 1 ;; esac
        case "$source" in
            Toolbox/carplay_alt_screen/hmi/*|Toolbox/carplay_alt_screen/universal/*|\
            Toolbox/carplay_alt_screen/mirror_display/release/*|Toolbox/carplay_alt_screen/rgi_meta/*|\
            Toolbox/carplay_alt_screen/rgi_renderer/release/*|Toolbox/carplay_alt_screen/integration/payload/*|\
            Toolbox/carplay_alt_screen/integration/hmi-build-info.txt) ;;
            *) return 1 ;;
        esac
        match "$card/$source" "$new" || { fail "invalid payload: $source"; return 1; }
    done < "$here/files.txt"
}
check_profile() {
    while read -r old location; do
        match "$root/$location" "$old" || return 1
    done < "$here/profiles/$1.txt"
}
choose_profile() {
    current=
    while IFS= read -r candidate; do
        case "$candidate" in ''|*[!A-Za-z0-9_-]*) return 1 ;; esac
        if check_profile "$candidate"; then current=$candidate; return 0; fi
    done < "$here/profiles/order.txt"
    if regular "$native_marker"; then
        fail 'A native installation is incomplete. Run RESTORE ORIGINAL before retrying.'
    else
        fail 'Current files do not match a supported installation profile.'
    fi
}
atomic_write() (
    from=$1 dest=$2 mode=$3 digest=$4
    mkdir -p "${dest%/*}"
    temp=${dest%/*}/.carplay-altscreen-write.$$
    absent "$temp" || exit 1
    trap 'rm -f "$temp"' 0
    if [ "$mode" = preserve ]; then
        cp -p "$from" "$temp"
    else
        cp "$from" "$temp" && chmod "$mode" "$temp"
    fi || exit 1
    match "$temp" "$digest" && mv -f "$temp" "$dest"
)
copy_sd_backup() {
    receipt=$(sha "$pending/changes.txt") || return 1
    destination=$card/MMI-Cockpit-Carplay/backup/v42-before-install-$receipt
    if absent "$destination"; then
        mkdir -p "${destination%/*}" || return 1
        sd_pending=$destination.pending
        mkdir "$sd_pending" || return 1
        while read -r new old mode location source; do
            [ "$old" = absent ] || atomic_write "$pending/$location" "$sd_pending/$location" preserve "$old" || return 1
        done < "$pending/changes.txt"
        atomic_write "$pending/changes.txt" "$sd_pending/changes.txt" 644 "$receipt" || return 1
        mv "$sd_pending" "$destination" || return 1
        sd_pending=
    else
        match "$destination/changes.txt" "$receipt" || return 1
        while read -r new old mode location source; do
            [ "$old" = absent ] || match "$destination/$location" "$old" || return 1
        done < "$pending/changes.txt"
    fi
    sync || return 1
    printf '@@UI Backup verified on SD: %s\n' "${destination#"$card"/}"
}
snapshot() {
    mkdir "$pending"
    : > "$pending/changes.txt"
    while read -r new mode location source; do
        active=$root/$location
        if match "$active" "$new"; then continue; fi
        old=absent
        if regular "$active"; then
            old=$(sha "$active") || return 1
            atomic_write "$active" "$pending/$location" preserve "$old" || return 1
        elif ! absent "$active"; then
            fail "invalid current file: $location"; return 1
        fi
        printf '%s %s %s %s %s\n' "$new" "$old" "$mode" "$location" "$source" >> "$pending/changes.txt"
    done < "$here/files.txt"
    printf '%s\n' "$current" > "$pending/origin"
    copy_sd_backup || { fail 'Could not verify the SD backup. Installation stopped before changing files.'; return 1; }
    mv "$pending" "$backup" && sync
}
# Older V4.2 snapshots included the GEM screen and its original launchers.
# Update Toolbox owns the active screen, which must stay accessible after restore.
valid_snapshot_path() {
    [ "$1" != "$menu_location" ] || return 0
    if [ "${1%/*}" = mnt/app/eso/hmi/engdefs/scripts/mqb ]; then
        case "${1##*/}" in
            altscreen_v42_install.sh|altscreen_v42_restore.sh|altscreen_v42_backup.sh|\
            altscreen_v42_collect.sh|altscreen_v42_usage.sh) return 0 ;;
        esac
        if [ -n "$legacy_script_prefix" ]; then
            case "${1##*/}" in
                "${legacy_script_prefix}install.sh"|"${legacy_script_prefix}restore.sh"|\
                "${legacy_script_prefix}backup.sh"|"${legacy_script_prefix}collect.sh"|\
                "${legacy_script_prefix}usage.sh") return 0 ;;
            esac
        fi
    fi
    valid_path "$1"
}
find_snapshot() {
    for directory in "$backup" "$root/mnt/persist/.carplay-altscreen-v42-greenmenu-rollback" \
                     "$root/mnt/persist/.carplay-altscreen-v42-rollback"; do
        if ! absent "$directory"; then backup=$directory; return 0; fi
    done
    if [ -n "$legacy_snapshot" ] && ! absent "$root/mnt/persist/$legacy_snapshot"; then
        backup=$root/mnt/persist/$legacy_snapshot
        return 0
    fi
    return 1
}
restore_snapshot() {
    regular "$backup/changes.txt" || { fail 'The V4.2 rollback snapshot is incomplete.'; return 1; }
    while read -r new old mode location source; do
        valid_snapshot_path "$location" || return 1
        [ "$location" != "$menu_location" ] || continue
        if match "$root/$location" "$old"; then continue; fi
        if ! match "$root/$location" "$new"; then
            fail "Rollback stopped because a file changed since installation: $location"; return 1
        fi
        [ "$old" = absent ] || match "$backup/$location" "$old" || return 1
    done < "$backup/changes.txt"
    while read -r new old mode location source; do
        [ "$location" != "$menu_location" ] || continue
        if match "$root/$location" "$old"; then continue; fi
        if [ "$old" = absent ]; then
            rm -f "$root/$location" || return 1
        else
            atomic_write "$backup/$location" "$root/$location" preserve "$old" || return 1
        fi
    done < "$backup/changes.txt"
    sync || return 1
    while read -r new old mode location source; do
        rm -f "$backup/$location" || return 1
    done < "$backup/changes.txt"
    rm -f "$backup/changes.txt" "$backup/origin" || return 1
    find "$backup" -depth -type d -exec rmdir '{}' \; >/dev/null 2>&1 || true
    absent "$backup" || { fail "Rollback files remain in $backup"; return 1; }
}

run_native() (
    export ALTSCREEN_V42_NATIVE=1
    if [ -n "$root" ]; then
        ALTSCREEN_CHAIN_TESTING=1
        ALTSCREEN_CHAIN_ROOT=$root
        ALTSCREEN_CHAIN_VOLUME=$card
        export ALTSCREEN_CHAIN_TESTING ALTSCREEN_CHAIN_ROOT ALTSCREEN_CHAIN_VOLUME
    fi
    exec /bin/sh "$card/Toolbox/scripts/$1"
)
restore_native() {
    echo '@@UI Restoring the original AltScreen backup.'
    run_native altscreen_restore_transaction.sh && check_profile stock-clean && rm -f "$native_marker"
}
mount_readonly() {
    if [ "$system_rw" = 1 ]; then mount -ur /mnt/system || return 1; system_rw=0; fi
    if [ "$app_rw" = 1 ]; then mount -ur /mnt/app || return 1; app_rw=0; fi
}

cleanup() {
    rc=$?
    trap - 0
    trap '' 1 2 15
    if [ "$changed" = 1 ]; then
        if restore_snapshot; then echo "@@UI ALTSCREEN_V42_AUTOMATIC_ROLLBACK_OK" >&2
        else
            undo_native=0
            echo "@@UI ALTSCREEN_V42_ROLLBACK_REQUIRED" >&2
        fi
    fi
    if [ -n "$sd_pending" ] && [ -d "$sd_pending" ] && [ ! -L "$sd_pending" ]; then
        rm -f "$sd_pending/changes.txt"
        while read -r new mode location source; do rm -f "$sd_pending/$location"; done < "$here/files.txt"
        find "$sd_pending" -depth -type d -exec rmdir '{}' \; >/dev/null 2>&1 || true
    fi
    if [ -d "$pending" ] && [ ! -L "$pending" ]; then
        rm -f "$pending/changes.txt" "$pending/origin"
        while read -r new mode location source; do rm -f "$pending/$location"; done < "$here/files.txt"
        find "$pending" -depth -type d -exec rmdir '{}' \; >/dev/null 2>&1 || true
    fi
    sync
    if mount_readonly; then
        if [ "$undo_native" = 1 ] && ! restore_native; then
            echo '@@UI ALTSCREEN_V42_NATIVE_RESTORE_REQUIRED' >&2
            rc=1
        fi
    else
        rc=1
    fi
    rmdir "$lock" || rc=1
    exit "$rc"
}
mount_write() {
    if [ -z "$root" ]; then
        mount -uw /mnt/app && app_rw=1
        mount -uw /mnt/system && system_rw=1
        [ "$app_rw" = 1 ] && [ "$system_rw" = 1 ]
    fi
}

[ -f "$here/TOOLBOX-SD" ] || { fail 'Extract the full ZIP to the SD root.'; exit 1; }
check_payload
if [ "$action" != restore ]; then
    choose_profile
    printf 'ALTSCREEN_V42_PROFILE=%s\n' "$current"
    if [ "$action" = preflight ]; then echo ALTSCREEN_V42_PREFLIGHT_OK; exit 0; fi
    case "$current" in
        installed|installed-from-stock) echo "@@UI ALTSCREEN_V42_ALREADY_INSTALLED"; exit 0 ;;
    esac
fi
mkdir "$lock" || { fail 'Another CarPlay installation is active.'; exit 1; }
trap cleanup 0
trap 'exit 1' 1 2 15
if [ "$action" = restore ]; then
    if find_snapshot; then
        mount_write
        restore_snapshot
        mount_readonly
    elif ! regular "$native_marker"; then
        fail 'No V4.2 rollback snapshot was found.'
    fi
    if regular "$native_marker"; then
        restore_native || { fail 'Original AltScreen restore could not be verified. See the operation log.'; exit 1; }
    fi
    echo "@@UI ALTSCREEN_V42_RESTORED_REBOOT_REQUIRED"
    exit 0
fi
absent "$backup" && absent "$pending" || { fail 'Restore the existing V4.2 snapshot before retrying.'; exit 1; }
choose_profile
if [ "$current" = stock-clean ]; then
    echo '@@UI Backing up stock files and installing the original AltScreen base.'
    : > "$native_marker"
    sync
    undo_native=1
    run_native altscreen_install.sh
fi
mount_write
snapshot
changed=1
while read -r new old mode location source; do
    if [ -n "$root" ] && [ "${ALTSCREEN_V42_TEST_FAIL_FILE:-}" = "$location" ]; then exit 1; fi
    atomic_write "$card/$source" "$root/$location" "$mode" "$new"
done < "$backup/changes.txt"
if [ "$current" = stock-clean ]; then check_profile installed-from-stock; else check_profile installed; fi
sync
changed=0
undo_native=0
echo "@@UI ALTSCREEN_V42_INSTALLED_REBOOT_REQUIRED"
