#!/bin/sh
# Record only TCP metadata from the local receiver. The two output slots are bounded.
set -eu
PATH=/proc/boot:/bin:/usr/bin:/usr/sbin:/sbin:/mnt/app/armle/bin:/mnt/app/armle/usr/bin:/mnt/app/armle/sbin:/mnt/app/armle/usr/sbin:$PATH
export PATH
umask 077
[ "$#" -eq 1 ] || exit 64
out=$1
[ -d "$out" ] || exit 66
iface=${P1002_TCP_TRACE_INTERFACE:-uap0}
local_ip=$(ifconfig "$iface" | awk '$1=="inet" {print $2; exit}')
case "$local_ip" in ''|*[!0-9.]*) exit 69 ;; esac
fifo="$out/wlan-tcp-metadata.fifo"
mkfifo "$fifo"
reader=
capture=
cleanup() {
    trap '' 1 2 15
    if [ -n "$capture" ]; then kill -TERM "$capture" 2>/dev/null || :; fi
    if [ -n "$reader" ]; then kill -TERM "$reader" 2>/dev/null || :; fi
    rm -f "$fifo"
}
finish_capture() {
    trap '' 1 2 15
    if [ -n "$capture" ]; then kill -TERM "$capture" 2>/dev/null || :; fi
    if [ -n "$reader" ]; then wait "$reader" || :; fi
    exit 0
}
trap cleanup 0
trap finish_capture 1 2 15
awk -v local_ip="$local_ip" -v root="$out" '
function record(time, direction, port, event, packets, bytes, last) {
    if (rows % 256 == 0) {
        if (rows) close(slot)
        slot = root "/wlan-tcp-meta." (int(rows / 256) % 2) ".tsv"
        print "first_qnx_s\tdirection\tlocal_port\tevent\tpackets\tpayload_bytes\tlast_qnx_s" > slot
    }
    printf "%s\t%s\t%s\t%s\t%d\t%d\t%s\n", time, direction, port, event, packets, bytes, last > slot
    fflush(slot)
    rows++
}
function flush(    group) {
    for (group in count) {
        record(first[group], flow[group], ports[group], "data", count[group], bytes[group], last[group])
        delete first[group]; delete flow[group]; delete ports[group]
        delete count[group]; delete bytes[group]; delete last[group]
    }
    groups=0
}
$1 ~ /^[0-9]+\.[0-9]+$/ && $2=="IP" && $4==">" {
    if (int($1) != second) { flush(); second=int($1) }
    flags=$6
    if (flags ~ /[^FSRPWEC.]/ || flags=="") next
    src=$3; dst=$5
    sub(/:$/, "", dst)
    prefix=local_ip "."
    if (index(dst, prefix)==1) {
        direction="in"; port=substr(dst, length(prefix)+1)
    } else if (index(src, prefix)==1) {
        direction="out"; port=substr(src, length(prefix)+1)
    } else next
    if (port !~ /^[0-9]+$/ || port<1 || port>65535) next
    if (flags ~ /[SFR]/) record($1, direction, port, flags, 1, 0, $1)
    if ($7 !~ /^[0-9]+:[0-9]+\([0-9]+\)$/) next
    size=$7
    sub(/^.*\(/, "", size); sub(/\)$/, "", size)
    if (size<1 || size>65535) next
    group=direction SUBSEP port
    if (!(group in count) && groups>=32) {
        port="other"; group=direction SUBSEP port
    }
    if (!(group in count)) {
        groups++; first[group]=$1; flow[group]=direction; ports[group]=port
    }
    count[group]++; bytes[group]+=size; last[group]=$1
}
END { flush() }
' < "$fifo" &
reader=$!
tcpdump -p -l -tt -nn -s 96 -i "$iface" \
    "ip and tcp and host $local_ip and (tcp[13] & 7 != 0 or ip[2:2] > ((ip[0] & 15) << 2) + ((tcp[12] & 240) >> 2))" \
    > "$fifo" 2> "$out/wlan-tcp-meta.status" &
capture=$!
status=0
wait "$capture" || status=$?
capture=
wait "$reader" || status=$?
reader=
exit "$status"
