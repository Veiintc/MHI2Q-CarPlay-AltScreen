"""Build the incremental P1002 wireless V4.1 private111 SD trial over r1."""
import argparse
import hashlib
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile


R1 = "P1002-V41-Wireless-Main-r1"
R2 = "P1002-V41-Wireless-Alt111-r2"
R3 = "P1002-V41-Wireless-Alt111-r3"
HOOKS = "mnt/app/root/hooks/"
STARTUP = HOOKS + "carplay_startup.sh"
WIRELESS = HOOKS + "libcarplay_hook_v41_alt111.so"
CLUSTER = HOOKS + "libcarplay_altscreen_wireless.so"


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def replace_once(text, before, after):
    if text.count(before) != 1:
        raise ValueError(f"Unexpected r1 script near {before!r}")
    return text.replace(before, after, 1)


def arm_library(path, markers):
    data = path.read_bytes()
    if data[:6] != b"\x7fELF\x01\x01" or data[16:20] != b"\x03\x00\x28\x00":
        raise ValueError(f"{path} must be an ARM32 ELF shared object")
    for marker in markers:
        if marker + b"\0" not in data:
            raise ValueError(f"{path} lacks {marker!r}")
    return data


def build(args):
    files = {}
    with ZipFile(args.r1) as archive:
        def read(name):
            return archive.read(f"{R1}/{name}")

        installed = {name: new for new, _, _, name in
                     (line.split() for line in read("file-map.txt").decode().splitlines())}
        startup = read("payload/" + STARTUP)
        if sha256(startup) != installed[STARTUP]:
            raise ValueError("r1 wrapper checksum differs from its manifest")
        with_wlan = replace_once(
            startup,
            b'    export LD_PRELOAD="$WIRELESS_HOOK"',
            b'    COMBINED_HOOK=$H/libcarplay_hook_v41_alt111.so\n'
            b'    CLUSTER_HOOK=$H/libcarplay_altscreen_wireless.so\n'
            b'    if [ -r "$COMBINED_HOOK" ] && [ -r "$CLUSTER_HOOK" ]; then\n'
            b'        export P1002_V41_ALT111=1\n'
            b'        export LD_PRELOAD="$COMBINED_HOOK:$CLUSTER_HOOK"\n'
            b'    else\n'
            b'        export P1002_V41_ALT111=0 LD_PRELOAD="$WIRELESS_HOOK"\n'
            b'        echo "[startup] V4.1 wireless AltScreen libraries unavailable" >> "$WLOG"\n'
            b'    fi',
        )
        with_wlan = replace_once(
            with_wlan,
            b'echo "[startup] wireless main display, AltScreen hooks reserved for wired mode" >> "$WLOG"',
            b'echo "[startup] wireless V4.1 private111=${P1002_V41_ALT111:-0}" >> "$WLOG"',
        )
        payload = {
            WIRELESS: arm_library(args.wireless, (
                b"p1002_wireless_alt111_process_frames", b"p1002_wireless_session_setup",
                b"p1002_wireless_session_teardown", b"p1002_wireless_server_copy_property",
            )),
            CLUSTER: arm_library(args.cluster, (
                b"p1002_wireless_alt111_process_frames", b"p1002_wireless_session_setup",
                b"p1002_wireless_session_teardown", b"p1002_wireless_server_copy_property",
            )),
            STARTUP: with_wlan,
        }
        files["file-map.txt"] = "".join(
            f"{sha256(data)} {installed[STARTUP] if name == STARTUP else 'absent'} 755 {name}\n"
            for name, data in payload.items()
        ).encode()
        files.update(("payload/" + name, data) for name, data in payload.items())
        checks = ["mnt/system/etc/pf.conf", "mnt/system/etc/pf.ecm0.conf",
                  "mnt/system/etc/pf.mlan0.conf", "mnt/system/etc/pf.ppp0.conf",
                  HOOKS + "libcarplay_hook.so"]
        for name in checks[:4]:
            pf = read("payload/" + name)
            if sha256(pf) != installed[name] or not any(
                b"pass in quick on $wlan_if proto tcp" in line and b"6030:6031" in line
                for line in pf.splitlines()
            ):
                raise ValueError(f"r1 WLAN rules do not pass TCP 6031 in {name}")
        files["vehicle-checks.txt"] = read("vehicle-checks.txt") + "".join(
            f"{installed[name]} {name}\n" for name in checks
        ).encode()
        trial = replace_once(read("TRIAL.sh"), b"/.p1002-luka-rollback\n",
                             b"/.p1002-v41-private111-rollback\n")
        trial = replace_once(trial, b"    mount -uw /mnt/system && system_rw=1\n"
                             b'    [ "$app_rw" -eq 1 ] && [ "$system_rw" -eq 1 ]\n', b"")
        files["TRIAL.sh"] = trial
        for name in ("LICENSE.LuKa", "LICENSE.Opus", "DIAGNOSTICS/COLLECT.sh",
                     "DIAGNOSTICS/incident.sh", "DIAGNOSTICS/p1002_usage_probe"):
            files[name] = read(name)
    files["README.txt"] = f"""{R2}

For MHI2Q_CN_AUG22_P1002 with V4.1 Fix2 Source Port SportFix1 and {R1} already installed.
Park the vehicle. Copy this folder to the SD card.
Run /bin/sh TRIAL.sh preflight and /bin/sh TRIAL.sh install from the SD folder in the QNX shell.
Reboot MMI and connect wireless CarPlay with the phone cable disconnected.
Check the main image, instrument cluster map, and steering-wheel map zoom.
Use DIAGNOSTICS/COLLECT.sh wireless-use 30 2 to record CPU, memory and wireless traffic.
If necessary run /bin/sh TRIAL.sh rollback and reboot MMI to return to {R1}.
""".encode()
    write_package(args.output, R2, files)


def build_bus_update(args):
    payload = arm_library(args.wireless, (b"altscreen_oem_map_ready",
                                         b"p1002_wireless_alt111_process_frames"))
    with ZipFile(args.r2) as archive:
        def read(name):
            return archive.read(f"{R2}/{name}")

        r2_files = {name: digest for digest, _, _, name in
                    (line.split() for line in read("file-map.txt").decode().splitlines())}
        old = read("payload/" + WIRELESS)
        if sha256(old) != r2_files.pop(WIRELESS) or old == payload:
            raise ValueError("Expected a verified r2 wireless library and a distinct OEM-map update")
        checks = read("vehicle-checks.txt") + "".join(
            f"{digest} {name}\n" for name, digest in r2_files.items()
        ).encode()
        trial = replace_once(read("TRIAL.sh"), b"/.p1002-v41-private111-rollback\n",
                             b"/.p1002-v41-private111-bus-rollback\n")
        files = {
            "TRIAL.sh": trial,
            "vehicle-checks.txt": checks,
            "file-map.txt": f"{sha256(payload)} {sha256(old)} 755 {WIRELESS}\n".encode(),
            "payload/" + WIRELESS: payload,
        }
        for name in ("LICENSE.LuKa", "LICENSE.Opus"):
            files[name] = read(name)
    files["README.txt"] = f"""{R3}

Install over {R2}. Run TRIAL.sh preflight, then TRIAL.sh install on the parked MMI.
This update delivers the OEM-map ready message from V4.1 HMI to the V4.1 AltScreen library.
The rollback action returns the wireless library to r2. Reboot after either action.
""".encode()
    write_package(args.output, R3, files)


def write_package(output, name, files):
    output.mkdir(parents=True, exist_ok=True)
    sd = output / "SD" / name
    for relative, data in files.items():
        path = sd / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)
    bundle = output / (name + ".zip")
    with ZipFile(bundle, "w", ZIP_DEFLATED) as archive:
        for relative, data in files.items():
            archive.writestr(f"{name}/{relative}", data)
    print(f"{bundle} ({bundle.stat().st_size} bytes)")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("wireless", "output"):
        parser.add_argument("--" + name, type=Path, required=True)
    baseline = parser.add_mutually_exclusive_group(required=True)
    baseline.add_argument("--r1", type=Path)
    baseline.add_argument("--r2", type=Path)
    parser.add_argument("--cluster", type=Path)
    args = parser.parse_args()
    if args.r1:
        if not args.cluster:
            parser.error("--r1 requires --cluster")
        build(args)
    else:
        build_bus_update(args)
