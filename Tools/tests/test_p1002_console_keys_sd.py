"""Exercise the self-contained SD install and restore scripts on a temporary filesystem."""
import argparse
from pathlib import Path
import subprocess
import tempfile
import zipfile
import os


ROOT = Path(__file__).resolve().parents[2]
SD = ROOT / "Tools/p1002-console-keys-sd"
ORIGINAL = ROOT / "outputs/p1002-vehicle-backup-20261204-v4/jar.before"
TRIAL = ROOT / "outputs/p1002-console-keys-boundary-20261204/carplay_hook-console-keys-v15-keypanel-review.jar"
HELPER = ROOT / "Toolbox/carplay_alt_screen/mirror_display/release/altscreen_config.sh"


def run_script(bash, script, package, app, lock):
    command = 'mount() { return 0; }; sync() { return 0; }; . "$1"'
    return subprocess.run([bash, "--noprofile", "--norc", "-c", command, "sd", str(package / script)], cwd=package, check=False,
                          capture_output=True, env={
                              "PATH": __import__("os").environ["PATH"],
                              "P1002_APP_ROOT": app.as_posix(),
                              "P1002_LOCK_PATH": lock.as_posix(),
                              "P1002_CMP": "/usr/bin/cmp",
                          }, timeout=30)


def exercise(bash):
    with tempfile.TemporaryDirectory(prefix="p1002-sd-trial-") as temporary:
        root = Path(temporary)
        package = root / "sd/P1002-Console-Keys"
        payload = package / "payload"
        payload.mkdir(parents=True)
        (package / "INSTALL.sh").write_bytes((SD / "INSTALL.sh").read_bytes())
        (package / "RESTORE.sh").write_bytes((SD / "RESTORE.sh").read_bytes())
        (payload / "carplay_hook.original.jar").write_bytes(ORIGINAL.read_bytes())
        (payload / "carplay_hook.trial.jar").write_bytes(TRIAL.read_bytes())
        (payload / "altscreen_config.sh").write_bytes(HELPER.read_bytes())
        app = root / "app"
        jar_dir = app / "eso/hmi/lsd/jars"
        mirror = app / "root/carplay-altscreen/bin/mirror"
        jar_dir.mkdir(parents=True)
        mirror.mkdir(parents=True)
        (jar_dir / "carplay_hook.jar").write_bytes(ORIGINAL.read_bytes())
        lock = root / "lock"
        fake_bin = root / "bin"
        fake_bin.mkdir()
        (fake_bin / "mount").write_text("#!/bin/sh\nexit 0\n", encoding="ascii")
        (fake_bin / "sync").write_text("#!/bin/sh\nexit 0\n", encoding="ascii")
        (fake_bin / "mount").chmod(0o755)
        (fake_bin / "sync").chmod(0o755)
        os.environ["PATH"] = fake_bin.as_posix() + os.pathsep + os.environ["PATH"]
        installed = run_script(bash, "INSTALL.sh", package, app, lock)
        assert installed.returncode == 0 and b"INSTALL_FILES_VERIFIED" in installed.stdout, installed.stderr
        assert (jar_dir / "carplay_hook.jar").read_bytes() == TRIAL.read_bytes()
        assert (mirror / "altscreen_config.sh").read_bytes() == HELPER.read_bytes()
        print("SD_INSTALL_PASS exact JAR/helper readback")
        restored = run_script(bash, "RESTORE.sh", package, app, lock)
        assert restored.returncode == 0 and b"RESTORE_FILES_VERIFIED" in restored.stdout, restored.stderr
        assert (jar_dir / "carplay_hook.jar").read_bytes() == ORIGINAL.read_bytes()
        assert not (mirror / "altscreen_config.sh").exists()
        print("SD_RESTORE_PASS original JAR restored and added helper removed")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bash", required=True)
    args = parser.parse_args()
    exercise(args.bash)
