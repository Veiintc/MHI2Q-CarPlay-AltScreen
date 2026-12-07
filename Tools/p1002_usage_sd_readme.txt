P1002 CarPlay usage recording

Extract the archive to the SD card as P1002-Usage-Probe.
Run the collector on the parked car through the existing QNX shell.
It runs from a temporary file and writes one TSV to the SD directory per run.

    /bin/sh /net/mmx/fs/sda0/P1002-Usage-Probe/COLLECT.sh idle
    /bin/sh /net/mmx/fs/sda0/P1002-Usage-Probe/COLLECT.sh wired
    /bin/sh /net/mmx/fs/sda0/P1002-Usage-Probe/COLLECT.sh wireless-pairing
    /bin/sh /net/mmx/fs/sda0/P1002-Usage-Probe/COLLECT.sh wireless-use

Idle means no CarPlay. Start wireless-pairing before attempting to connect.
Use wireless-use once wireless CarPlay is active. For the wired and wireless
comparison, run the same actions with the same apps and screen settings.
The defaults are 60 seconds and one sample every 2 seconds. Pass duration
and interval in seconds after the phase name to change them.

On the PC, pass the TSV file paths to read_p1002_usage.py and optionally
add --output usage-summary.json. A dash in the raw log means unavailable.
Interface rates and errors cover all traffic on that interface. Reported
link speed is a driver value. The private RAM estimate uses the kernel's
mapping flags, where available. Mapped memory includes virtual mappings.
