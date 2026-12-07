P1002 CarPlay SD package for MHI2Q_CN_AUG22_P1002

This package is standalone. The vehicle does not need a "P1002 CarPlay"
menu and does not need an "Update Toolbox" entry. Keep the P1002-CarPlay
folder at the SD root and run the scripts directly from a QNX shell.

Direct install

1. Extract P1002-CarPlay to the SD root.
2. Insert the SD card in the MMI.
3. In an SSH shell, use the actual SD mount path. For the usual first slot:

   /bin/sh /net/mmx/fs/sda0/P1002-CarPlay/INSTALL.sh

If the card is mounted at another path, replace /net/mmx/fs/sda0 with that
path. The script verifies every payload file, backs up the active HMI and
settings helper, publishes both files as one transaction, and remounts
/mnt/app read-only. Wait for P1002_CURSOR_FILES_VERIFIED, then manually
restart the MMI while parked.

Restore

   /bin/sh /net/mmx/fs/sda0/P1002-CarPlay/RESTORE.sh

Wait for P1002_CURSOR_FILES_VERIFIED and manually restart the MMI. RESTORE.sh
returns the timer-fix HMI and the previous settings helper.

Native CarPlay settings

After the restart, use the vehicle's normal Settings > CarPlay Settings
page. The updated HMI adds grouped controls for buttons and touchpad, turn
guidance, and second-screen display. Each row shows when its value takes
effect. The cluster map switch applies after an MMI restart. Maneuver
preview applies with the next navigation update. Automatic map-card hiding
is shown as unavailable because this receiver has no verified runtime card
switch API.

Diagnostics and resource recording

The scripts do not append to one unlimited log. They keep three fixed slots
per phase and one temporary file, with bounded record size. Run the phase
that matches the current test.

   /bin/sh /net/mmx/fs/sda0/P1002-CarPlay/COLLECT.sh incident
   /bin/sh /net/mmx/fs/sda0/P1002-CarPlay/COLLECT.sh idle 60 2
   /bin/sh /net/mmx/fs/sda0/P1002-CarPlay/COLLECT.sh wired 60 2
   /bin/sh /net/mmx/fs/sda0/P1002-CarPlay/COLLECT.sh wireless-pairing 60 2
   /bin/sh /net/mmx/fs/sda0/P1002-CarPlay/COLLECT.sh wireless-use 60 2

COLLECT.sh records CPU, process memory estimates, and uap0/carplay0 link and
traffic counters. A platform that does not expose a RAM counter records a
dash for that field and keeps the rest of the sample. Records are stored in
P1002-CarPlay/records with .0 as the newest slot.

The optional Custom/GreenMenu files are retained for vehicles where an
existing Toolbox can import custom pages. They are not required for direct
installation or diagnostics. Do not import them when the vehicle has no
P1002 CarPlay entry. RESTORE-GREEN-MENU.sh is only for a vehicle where the
old experimental P1002 pages were already imported.
