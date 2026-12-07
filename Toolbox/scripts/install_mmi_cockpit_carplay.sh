#!/bin/sh
# The integrated release adds its own worker through Update Toolbox.
BUNDLE_WORKER="${0%/*}/altscreen_v42_toolbox_install.sh"
if [ -f "$BUNDLE_WORKER" ]; then
    /bin/sh "$BUNDLE_WORKER" "$@"
    bundle_result=$?
    [ "$bundle_result" = 125 ] || exit "$bundle_result"
fi

# Menu entry: INSTALL - one-step INSTALL.  The phone card and RGI are switched in
# config.ini on the SD card (a custom RGI pack always switches RGI on).
INSTALLER="${0%/*}/altscreen_install.sh"
if [ ! -f "$INSTALLER" ]; then
    for candidate in /net/mmx/fs/sda0 /net/mmx/fs/sda1 /net/mmx/fs/sdb0 /net/mmx/fs/sdb1 /fs/sda0 /fs/sda1 /fs/sdb0 /fs/sdb1; do
        if [ -f "$candidate/Toolbox/scripts/altscreen_install.sh" ]; then INSTALLER="$candidate/Toolbox/scripts/altscreen_install.sh"; break; fi
    done
fi
exec /bin/sh "$INSTALLER" "$@"
