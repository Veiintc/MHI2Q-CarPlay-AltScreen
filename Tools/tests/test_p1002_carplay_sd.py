"""Exercise the generated green-menu package and its capture limits without a vehicle."""

import argparse
import hashlib
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
from zipfile import ZipFile

TOOLS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TOOLS))
from build_p1002_carplay_sd import ACTIONS, CUSTOM, LOGGER, SD
from read_p1002_gesture_trace import decode
from read_p1002_usage import summarize


def exercise(package, bash, limiter):
    with tempfile.TemporaryDirectory(prefix='p1002-green-menu-') as directory:
        root = Path(directory)
        slot = root / 'mmx/sda0'
        volume = slot / SD
        with ZipFile(package) as archive:
            archive.extractall(slot)
        for record in (volume / 'SHA256SUMS.txt').read_text().splitlines():
            expected, path = record.split('  ')
            assert hashlib.sha256((slot / path).read_bytes()).hexdigest() == expected, path
        menu = (slot / CUSTOM / 'p1002-carplay.esd').read_text()
        assert menu.splitlines()[0] == 'screen "P1002 CarPlay" Customization'
        menu_scripts = slot / CUSTOM / 'scripts'
        assert len(list((slot / CUSTOM).glob('*.esd'))) == 1
        assert menu.count('\nscript\n') == len(ACTIONS)
        for action, label in ACTIONS.items():
            script = f'p1002-carplay-{action}.sh'
            assert script in menu and label in menu
            assert (menu_scripts / script).read_text().split()[-1] == action
        with ZipFile(volume / 'payload/gesture-trace.jar') as jar:
            assert jar.read(LOGGER)[6:8] == b'\x00\x2e'
            assert all(jar.read(name)[6:8] == b'\x00\x2e' for name in jar.namelist() if name.endswith('.class'))

        app, runtime, bin_path = (root / name for name in ('app', 'tmp', 'bin'))
        runtime.mkdir()
        bin_path.mkdir()
        target = app / 'eso/hmi/lsd/jars/carplay_hook.jar'
        settings = app / 'root/carplay-altscreen/bin/mirror/altscreen_config.sh'
        target.parent.mkdir(parents=True)
        settings.parent.mkdir(parents=True)
        original = (volume / 'payload/timerfix.jar').read_bytes()
        updated = (volume / 'payload/gesture-trace.jar').read_bytes()
        target.write_bytes(original)
        original_settings = (volume / 'payload/altscreen_config.sh').read_bytes()
        updated_settings = (volume / 'payload/altscreen_config_display.sh').read_bytes()
        settings.write_bytes(original_settings)

        def script(path, text):
            path.write_bytes(('#!/bin/sh\n' + text).encode('ascii'))
            path.chmod(0o755)

        script(bin_path / 'sync', 'exit 0\n')
        script(bin_path / 'mount', '''printf '%s %s\\n' "$1" "$2" >> "$MOUNTS"
if [ "${FAIL_APP_RO:-}" = yes ] && [ "$1" = -ur ] && [ "$2" = "$P1002_APP_ROOT" ] && [ ! -f "$MOUNTS.fail" ]; then
    : > "$MOUNTS.fail"; exit 1
fi
''')
        script(bin_path / 'sloginfo', '''printf '%s\\n' 'dio_manager timeout PRIVATE_TOKEN' 'noise PRIVATE_TOKEN'
''')
        # Test the same compiled output-limit function with a synthetic QNX input source.
        script(volume / 'p1002_usage_probe', '''
if [ "$1" = --limit-output ]; then exec "$LIMITER"; fi
printf 'P1002_USAGE_V1\\t%s\\t%s\\t%s\\n' "$1" "$2" "$3"
if [ "${BURST:-}" = yes ]; then dd if=/dev/zero bs=1024 count=512 2>/dev/null; exit 0; fi
if [ "${EARLY:-}" = yes ]; then exit 1; fi
if [ -n "${GATE:-}" ]; then while [ ! -e "$GATE" ]; do sleep 1; done; fi
elapsed=0
while [ "$elapsed" -le "$2" ]; do
    printf 'system\\t%s\\t2\\t0\\t1048576\\t524288\\n' "$((elapsed + 1))000000000"
    elapsed=$((elapsed + $3))
done
printf 'P1002_USAGE_END\\n'
''')
        hmi_log = root / 'hmi.log'
        hmi_log.write_text('11:12:13.000 [CP/W][P1002Cursor] ERROR PRIVATE_TOKEN\n'
                           '11:12:13.001 [CP/W][P1002Cursor] PAD_RAW pad=9 gesture=11 fingers=2 palm=false x=1 y=2 p1=3 p2=4 panelTime=123\n'
                           '11:12:13.002 [CP/I][BAPBridge] DISPLAY_PREVIEW mode=follow_road\n'
                           '11:12:13.003 [CP/I][BAPBridge] DISPLAY_PREVIEW mode=next PRIVATE_TOKEN\n',
                           encoding='ascii')
        hmi_log.with_suffix('.log.1').write_text('11:10:12.000 [CP/W][P1002Cursor] SESSION_STARTED dot=true\n', encoding='ascii')
        cluster_log = root / 'cluster.log'
        cluster_log.write_text('111 DISPLAY_MAPS setting=off result=configured\n'
                               '112 DISPLAY_MAPS setting=on result=configured PRIVATE_TOKEN\n', encoding='ascii')
        env = dict(os.environ, P1002_CLUSTER_TRACE_LOG=cluster_log.as_posix(), P1002_APP_ROOT=app.as_posix(), P1002_CMP='/usr/bin/cmp', P1002_LOCK_PATH=(runtime / 'install.lock').as_posix(),
                   P1002_BACKGROUND='0', P1002_USAGE_TMP=runtime.as_posix(), P1002_HMI_TRACE_LOG=hmi_log.as_posix(),
                   P1002_MMX_SD_ROOT=slot.parent.as_posix(), P1002_LOCAL_SD_ROOT=(root / 'local').as_posix(),
                   MOUNTS=(root / 'mounts').as_posix(), LIMITER=Path(limiter).resolve().as_posix())
        dispatcher = menu_scripts / 'p1002-carplay-action.sh'

        def run_script(path, *args, result=0, **extra):
            command = 'PATH="$(cd "$1" && pwd):$PATH"; export PATH; shift; exec /bin/sh "$@"'
            run = subprocess.run([bash, '--noprofile', '--norc', '-c', command, 'green-menu',
                                  bin_path.as_posix(), path.as_posix(), *args],
                                 env=dict(env, **extra), capture_output=True, timeout=15)
            if result == 0:
                assert run.returncode == 0, (run.stdout, run.stderr)
            else:
                assert run.returncode != 0, (run.stdout, run.stderr)
            return run.stdout + run.stderr

        def dispatch(action, result=0, **extra):
            return run_script(dispatcher, action, result=result, **extra)

        engdefs = root / 'engdefs'
        engdefs.mkdir()
        previous = TOOLS.parent / 'outputs/p1002-carplay-green-menu-20261206-v2/P1002-CarPlay-GreenMenu-SD-v2.zip'
        with ZipFile(previous) as archive:
            for path in archive.namelist():
                if path.endswith('.esd'):
                    (engdefs / Path(path).name).write_bytes(archive.read(path))
        original_v2 = (engdefs / 'p1002-carplay.esd').read_bytes()
        unrelated = engdefs / 'other.esd'
        unrelated.write_bytes(b'unchanged')
        child = engdefs / 'p1002-carplay-cursor.esd'
        expected = child.read_bytes()
        child.write_bytes(b'modified')
        restore_green = volume / 'RESTORE-GREEN-MENU.sh'
        assert b'P1002_UNKNOWN_GREEN_MENU' in run_script(restore_green, result=1, P1002_ENGDEFS_ROOT=engdefs.as_posix())
        assert (engdefs / 'p1002-carplay.esd').read_bytes() == original_v2
        assert child.read_bytes() == b'modified'
        child.write_bytes(expected)
        assert b'P1002_FLAT_GREEN_MENU_RESTORED' in run_script(restore_green, P1002_ENGDEFS_ROOT=engdefs.as_posix())
        assert (engdefs / 'p1002-carplay.esd').read_text() == menu
        assert sorted(path.name for path in engdefs.iterdir()) == ['other.esd', 'p1002-carplay.esd']
        assert unrelated.read_bytes() == b'unchanged'
        print('FLAT_GREEN_MENU_RESTORE_PASS')

        assert b'P1002_CURSOR_FILES_VERIFIED' in dispatch('install')
        assert target.read_bytes() == updated and settings.read_bytes() == updated_settings
        assert b'P1002_CURSOR_ALREADY_AT_REQUESTED_VERSION' in dispatch('install')
        assert b'P1002_CURSOR_FILES_VERIFIED' in dispatch('restore')
        assert target.read_bytes() == original and settings.read_bytes() == original_settings
        prior_trial = (volume / 'payload/previous-trial.jar').read_bytes()
        target.write_bytes(prior_trial)
        assert b'P1002_CURSOR_FILES_VERIFIED' in dispatch('install')
        assert target.read_bytes() == updated and settings.read_bytes() == updated_settings
        assert (target.parent / (target.name + '.p1002.previous')).read_bytes() == prior_trial
        assert b'P1002_CURSOR_FILES_VERIFIED' in dispatch('restore')
        assert target.read_bytes() == original and settings.read_bytes() == original_settings
        grouped_trial = (volume / 'payload/previous-settings.jar').read_bytes()
        target.write_bytes(grouped_trial)
        assert b'P1002_CURSOR_FILES_VERIFIED' in dispatch('install')
        assert target.read_bytes() == updated and settings.read_bytes() == updated_settings
        assert (target.parent / (target.name + '.p1002.previous')).read_bytes() == grouped_trial
        display_trial = (volume / 'payload/previous-display.jar').read_bytes()
        target.write_bytes(display_trial)
        assert b'P1002_CURSOR_FILES_VERIFIED' in dispatch('install')
        assert target.read_bytes() == updated and settings.read_bytes() == updated_settings
        assert (target.parent / (target.name + '.p1002.previous')).read_bytes() == display_trial
        # Simulate the helper having been published just before an interrupted JAR rename.
        target.write_bytes(grouped_trial)
        assert b'P1002_CURSOR_FILES_VERIFIED' in dispatch('install')
        assert b'P1002_CURSOR_FILES_VERIFIED' in dispatch('restore')
        assert b'TRANSACTION_RESTORED' in dispatch('install', 1, FAIL_APP_RO='yes')
        assert target.read_bytes() == original and settings.read_bytes() == original_settings
        target.write_bytes(b'unknown')
        assert b'P1002_UNEXPECTED_ACTIVE_HMI' in dispatch('install', 1)
        assert target.read_bytes() == b'unknown'
        (volume / 'payload/timerfix.jar').write_bytes(b'corrupt')
        assert b'P1002_CHECKSUM_MISMATCH' in dispatch('install', 1)
        (slot.parent / 'sdb0' / SD).mkdir(parents=True)
        marker = slot.parent / 'sdb0' / SD / 'P1002-SD-V1'
        marker.touch()
        assert b'P1002_MULTIPLE_PACKAGE_VOLUMES' in dispatch('idle', 1)
        marker.unlink()
        print('GREEN_MENU_INSTALL_RESTORE_PASS')

        records = volume / 'records'
        for _ in range(5):
            assert b'P1002_CAPTURE_SAVED' in dispatch('wireless-use')
        assert sorted(path.name for path in records.iterdir()) == [f'wireless-use.{index}.tsv' for index in range(3)]
        latest = records / 'wireless-use.0.tsv'
        assert summarize(latest.read_text().splitlines(keepends=True))['samples'] == 31
        (records / 'wireless-use.pending.tsv').write_bytes(b'interrupted capture\n')
        dispatch('wireless-use')
        assert (records / 'wireless-use.1.tsv').read_bytes() == b'interrupted capture\n'
        (runtime / '.p1002-collect.lock').touch()
        assert b'P1002_CAPTURE_BUSY' in dispatch('wired', 1)
        (runtime / '.p1002-collect.lock').unlink()
        assert b'P1002_CAPTURE_INCOMPLETE' in dispatch('wired', 1, EARLY='yes')
        assert b'P1002_CAPTURE_INCOMPLETE' in dispatch('idle', 1, BURST='yes')
        capped = (records / 'idle.0.tsv').stat().st_size
        assert 250 * 1024 <= capped <= 256 * 1024, capped
        assert not list(records.glob('*.pending.*'))
        print('ROTATION_RECOVERY_AND_256_KIB_LIMIT_PASS')

        dispatch('incident')
        incident = (records / 'incident.0.txt').read_text().splitlines(keepends=True)
        assert summarize(incident)['phase'] == 'incident'
        assert decode(incident)['zoom_observed']
        assert any('SESSION_STARTED' in line for line in incident)
        assert 'display\tDISPLAY_MAPS setting=off result=configured\n' in incident
        assert 'display\tDISPLAY_PREVIEW mode=follow_road\n' in incident
        assert 'system-event\tdio_manager\ttimeout\n' in incident
        assert all('PRIVATE_TOKEN' not in line for line in incident)
        assert sorted(path.name for path in runtime.iterdir()) == ['.p1002-collect.status']
        assert (root / 'mounts').read_text().splitlines()[-1] == '-ur ' + slot.as_posix()
        print('INCIDENT_FILTER_AND_USAGE_PARSER_PASS')

        gate = root / 'finish-sample'
        assert b'P1002_CAPTURE_STARTED' in dispatch('wired', P1002_BACKGROUND='1', GATE=gate.as_posix())
        assert b'P1002_CAPTURE_BUSY' in dispatch('incident', 1)
        status = dispatch('status')
        assert status.startswith((b'wired queued', b'wired recording')), status
        gate.touch()
        lock = runtime / '.p1002-collect.lock'
        deadline = time.monotonic() + 10
        while lock.exists() and time.monotonic() < deadline:
            time.sleep(.1)
        assert not lock.exists()
        assert b'wired saved' in dispatch('status')
        assert summarize((records / 'wired.0.tsv').read_text().splitlines(keepends=True))['complete']
        print('DETACHED_CAPTURE_AND_STATUS_PASS')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('package', type=Path)
    parser.add_argument('--bash', required=True)
    parser.add_argument('--limiter', required=True)
    args = parser.parse_args()
    exercise(args.package, args.bash, args.limiter)
