#!/bin/sh
set -eu

# GEM runs the copy installed by Update Toolbox. Host fixtures mirror the same filesystem layout.
root=
if [ "$(uname -s)" != QNX ]; then
    root=${ALTSCREEN_V42_TEST_ROOT:-}
    [ -n "$root" ] || exit 2
fi
case "${0%/*}" in
    "$root/eso/hmi/engdefs/scripts/mqb"|"$root/mnt/app/eso/hmi/engdefs/scripts/mqb") ;;
    *) echo 'Open MMI-Cockpit-Carplay from the Green Menu.' >&2; exit 2 ;;
esac

card=
for mountpoint in /net/mmx/fs/sda0 /net/mmx/fs/sda1 /net/mmx/fs/sdb0 /net/mmx/fs/sdb1 \
                  /fs/sda0 /fs/sda1 /fs/sdb0 /fs/sdb1; do
    volume=$root$mountpoint
    candidate=$volume/Toolbox/carplay_alt_screen/integration
    if [ -f "$candidate/TOOLBOX-SD" ]; then
        card=$candidate
        break
    fi
done
[ -n "$card" ] || { echo 'Insert the CarPlay AltScreen V4.2 Update Toolbox SD card.' >&2; exit 125; }

action=@ACTION@
ALTSCREEN_CAPTURE_RECORDS=$volume/MMI-Cockpit-Carplay/logs/usage
export ALTSCREEN_CAPTURE_RECORDS
case "$action" in
    preflight) . "$card/transaction.sh" ;;
    install|restore)
        . "${0%/*}/altscreen_console.sh"
        . "${0%/*}/altscreen_sd_writable.sh"
        altscreen_sd_ensure_writable "$volume" "$action" || exit 1
        alts_ui_open_log "$volume" "$action" "${root}/tmp" || true
        rc=0
        alts_ui_run /bin/sh -c 'action=$1; card=$2; . "$card/transaction.sh"' altscreen "$action" "$card" || rc=$?
        if [ "$rc" = 0 ]; then
            alts_ui_result SUCCESS 'Operation complete. Follow the restart message above.'
        else
            alts_ui_result FAILED 'See the operation log for details.'
        fi
        alts_ui_close_log "$rc"
        exit "$rc" ;;
    incident) ALTSCREEN_CAPTURE_LABEL=ALTSCREEN exec /bin/sh "$card/COLLECT.sh" incident ;;
    usage)
        ALTSCREEN_CAPTURE_BACKGROUND=1 ALTSCREEN_CAPTURE_LABEL=ALTSCREEN exec /bin/sh "$card/COLLECT.sh" wireless-use 60 2 ;;
esac
