#!/bin/sh
# Menu entry: STORE ALL BACKUP - copy the stock backup and firmware files to the
# SD card (MMI-Cockpit-Carplay/backup and MMI-Cockpit-Carplay/firmware).
WORKER="${0%/*}/altscreen_store_backup.sh"
if [ ! -f "$WORKER" ]; then
    for candidate in /net/mmx/fs/sda0 /net/mmx/fs/sda1 /net/mmx/fs/sdb0 /net/mmx/fs/sdb1 /fs/sda0 /fs/sda1 /fs/sdb0 /fs/sdb1; do
        if [ -f "$candidate/Toolbox/scripts/altscreen_store_backup.sh" ]; then WORKER="$candidate/Toolbox/scripts/altscreen_store_backup.sh"; break; fi
    done
fi
exec /bin/sh "$WORKER" "$@"
