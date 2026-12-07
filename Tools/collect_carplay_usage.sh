#!/bin/sh
# Record to three fixed slots per phase, using one recoverable staging file.
set -u
PATH=${PATH:-/proc/boot:/bin:/usr/bin}:/mnt/app/armle/bin:/mnt/app/armle/usr/bin
export PATH
case "$0" in */*) here=${0%/*} ;; *) here=. ;; esac
phase=${1:-}
background=${ALTSCREEN_CAPTURE_BACKGROUND:-${P1002_BACKGROUND:-0}}
label=${ALTSCREEN_CAPTURE_LABEL:-P1002}
case "$phase" in idle|wired|wireless-pairing|wireless-use|incident) ;; *)
    echo 'usage: COLLECT.sh idle|wired|wireless-pairing|wireless-use|incident [seconds [interval]]' >&2
    exit 2 ;;
esac
[ "$#" -le 3 ] || exit 2
seconds=${2:-60}
interval=${3:-2}
ext=tsv
if [ "$phase" = incident ]; then seconds=4; interval=2; ext=txt; fi

# Reject invalid options before displacing any existing recording.
for value in "$seconds" "$interval"; do
    case "$value" in ''|*[!0-9]*|0*) exit 2 ;; esac
done
[ "${#seconds}" -le 3 ] && [ "${#interval}" -le 2 ] &&
    [ "$seconds" -ge 2 ] && [ "$seconds" -le 600 ] &&
    [ "$interval" -ge 1 ] && [ "$interval" -le 60 ] &&
    [ "$((seconds % interval))" -eq 0 ] || exit 2

umask 077
runtime=${P1002_USAGE_TMP:-/tmp}
lock=$runtime/.p1002-collect.lock
tmp=$runtime/carplay_usage_probe.$$
status_file=$runtime/.p1002-collect.status
volume=${P1002_SD_VOLUME:-}
if [ -z "$volume" ] && [ "$(uname -s)" = QNX ]; then
    capsule=$(cd "$here" && pwd) || exit 1
    case "$capsule" in
        /net/mmx/fs/sd[ab][01]/Toolbox/carplay_alt_screen/integration|/fs/sd[ab][01]/Toolbox/carplay_alt_screen/integration)
            volume=${capsule%/Toolbox/carplay_alt_screen/integration} ;;
        /net/mmx/fs/sd[ab][01]/CarPlay-AltScreen|/fs/sd[ab][01]/CarPlay-AltScreen) volume=${capsule%/*} ;;
    esac
fi
mounted=no
outcome=failed
(set -C; : > "$lock") 2>/dev/null || { echo "${label}_CAPTURE_BUSY" >&2; exit 1; }
status_line() {
    printf '%s %s %s\n' "$phase" "$1" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" > "$status_file"
}
cleanup() {
    result=$?
    trap - 0
    trap '' 1 2 15
    rm -f "$tmp"
    if [ "$mounted" = yes ]; then
        sync
        if ! mount -ur "$volume"; then
            echo "${label}_SD_READ_ONLY_REMOUNT_FAILED" >&2
            outcome=sd-remount-failed
            result=1
        fi
    fi
    status_line "$outcome" || result=1
    rm -f "$lock"
    exit "$result"
}
record() {
    trap cleanup 0
    if [ "$background" = 1 ]; then trap '' 1; else trap 'exit 1' 1; fi
    trap 'exit 1' 2 15
    status_line recording || exit 1
    if [ -n "$volume" ]; then mounted=yes; mount -uw "$volume" || exit 1; fi
    records=${ALTSCREEN_CAPTURE_RECORDS:-$here/records}
    [ -d "$records" ] || mkdir -p "$records" || exit 1
    log=$records/$phase
    staging=$log.pending.$ext
    publish() {
        [ -s "$staging" ] || { rm -f "$staging"; return; }
        if [ -f "$log.1.$ext" ]; then mv -f "$log.1.$ext" "$log.2.$ext" || return 1; fi
        if [ -f "$log.0.$ext" ]; then mv -f "$log.0.$ext" "$log.1.$ext" || return 1; fi
        mv -f "$staging" "$log.0.$ext"
    }
    [ ! -e "$staging" ] || publish || exit 1
    (set -C; : > "$tmp") || exit 1
    probe=$here/carplay_usage_probe
    [ -f "$probe" ] || probe=$here/p1002_usage_probe
    cat "$probe" > "$tmp" && chmod 700 "$tmp" || exit 1
    export LD_LIBRARY_PATH=/eso/lib:/mnt/app/eso/lib:/mnt/app/armle/lib:/mnt/app/armle/usr/lib${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}
    # MU1002 can leave _SC_PHYS_PAGES unset. pidin exposes the total once per capture.
    P1002_TOTAL_RAM_BYTES=$(pidin info 2>/dev/null | awk '
        match($0, /FreeMem:[^/]+\/[0-9]+[KMG]b/) {
            value = substr($0, RSTART, RLENGTH)
            sub(/.*\//, "", value)
            unit = substr(value, length(value) - 1, 1)
            scale = unit == "G" ? 1073741824 : (unit == "M" ? 1048576 : 1024)
            printf "%.0f\n", (value + 0) * scale
            exit
        }
    ')
    export P1002_TOTAL_RAM_BYTES
    printf 'Recording %s for %s seconds\n' "$phase" "$seconds"
    (
        if [ "$phase" = incident ]; then
            /bin/sh "$here/incident.sh" || exit 1
        else
            printf 'P1002_CAPTURE_V1\t%s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" || exit 1
        fi
        "$tmp" "$phase" "$seconds" "$interval"
    ) | "$tmp" --limit-output > "$staging"
    result=$?
    if [ "$result" -eq 0 ] && [ "$(tail -n 1 "$staging")" != P1002_USAGE_END ]; then result=1; fi
    publish || exit 1
    sync
    if [ "$result" -eq 0 ]; then
        outcome=saved
        echo "${label}_CAPTURE_SAVED $log.0.$ext"
    else
        outcome=incomplete
        echo "${label}_CAPTURE_INCOMPLETE status=$result; see $log.0.$ext if data was written" >&2
    fi
    exit "$result"
}
if [ "$background" = 1 ]; then
    trap '' 1
    status_line queued || { rm -f "$lock"; exit 1; }
    (record) </dev/null >/dev/null 2>&1 &
    echo "${label}_CAPTURE_STARTED $phase $seconds seconds."
else
    record
fi
