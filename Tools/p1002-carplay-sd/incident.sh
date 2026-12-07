#!/bin/sh
# Export a restricted set of diagnostic records. Never copy entire system logs.
set -u
LC_ALL=C; export LC_ALL
printf 'P1002_INCIDENT_V1\ncaptured_utc\t%s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
source=${P1002_HMI_TRACE_LOG:-/tmp/carplay_hook.log}
for part in "$source.1" "$source"; do
    [ -r "$part" ] || continue
    tail -c 65536 "$part" | awk '
        /\[CP\/I\]\[BAPBridge\] DISPLAY_PREVIEW mode=(next|follow_road)$/ {
            events[(count++) % 128] = "display\tDISPLAY_PREVIEW " $NF
        }
        /\[CP\/[WE]\]\[P1002Cursor\] / {
            line = $0
            sub(/^.*\[P1002Cursor\] /, "", line)
            if (line ~ /^PAD_RAW pad=-?[0-9]+ gesture=-?[0-9]+ fingers=-?[0-9]+ palm=(true|false) x=-?[0-9]+ y=-?[0-9]+ p1=-?[0-9]+ p2=-?[0-9]+ panelTime=-?[0-9]+$/) {
                stamp = $1
                if (stamp !~ /^[0-9][0-9]:[0-9][0-9]:[0-9][0-9]\.[0-9][0-9][0-9]$/) stamp = "-"
                event = stamp " [P1002Cursor] " line
            } else if (line ~ /^SESSION_STARTED (dot=(true|false)|pending=(true|false) matched=false)$/ ||
                       line ~ /^MODE mode=(dot|swipe|off) features=-?[0-9]+ resolution=-?[0-9]+:-?[0-9]+x-?[0-9]+ offset=-?[0-9]+,-?[0-9]+ pad=-?[0-9]+x-?[0-9]+ geometry=(rejected|[0-9]+x[0-9]+)$/) {
                event = "cursor\t" line
            } else if (line ~ /^ERROR /) {
                event = "cursor\tERROR"
            } else next
            if (length(event) <= 256) events[(count++) % 128] = event
        }
        END { for (i = count > 128 ? count - 128 : 0; i < count; i++) print events[i % 128] }
    '
done
cluster=${P1002_CLUSTER_TRACE_LOG:-/tmp/mmi-mirror-controller.log}
if [ -r "$cluster" ]; then
    tail -c 65536 "$cluster" | awk '
        /^[0-9]+ DISPLAY_MAPS setting=(on|off) result=(configured|unsupported_context)$/ { line = $0 }
        END { if (line != "") { sub(/^[0-9]+ /, "", line); print "display\t" line } }
    '
fi
if command -v sloginfo >/dev/null 2>&1; then
    sloginfo -t 2>/dev/null | awk '
        {
            line = tolower($0)
            if (line ~ /smartphone_integrator/) component = "smartphone_integrator"
            else if (line ~ /dio_manager/) component = "dio_manager"
            else if (line ~ /btstack/) component = "btstack"
            else if (line ~ /carplay/) component = "carplay"
            else next
            if (line ~ /timeout|timed out/) reason = "timeout"
            else if (line ~ /disconnect/) reason = "disconnect"
            else if (line ~ /reject|refus/) reason = "rejected"
            else if (line ~ /error|fail/) reason = "error"
            else if (line ~ /stop|exit/) reason = "stopped"
            else next
            events[(count++) % 64] = component "\t" reason
        }
        END { for (i = count > 64 ? count - 64 : 0; i < count; i++) print "system-event\t" events[i % 64] }
    '
else
    printf 'source-unavailable\tsloginfo\n'
fi