"""Exercise the vehicle trial transaction with a temporary filesystem and a fake mount."""
import argparse
import os
from pathlib import Path
import subprocess
import sys
import tempfile
from zipfile import ZipFile


TOOLS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TOOLS))
import p1002_vehicle_trial as trial


def check_helper():
    _, reference = trial.payload()
    prior_zip = TOOLS.parent / 'outputs/p1002-cursor-menu-20261203-v15-verified/P1002-WhiteDot-Settings-Review-v15.zip'
    with ZipFile(prior_zip) as archive:
        original = archive.read('altscreen_config.sh')
    expected = trial.prepare_helper(original, reference)
    for marker in (b'console_keys.enable:true|console_keys.enable:false|', b'printf() {'):
        if expected.count(marker) != 1:
            raise AssertionError(f'missing QNX menu support {marker!r}')
    locally_edited = original + b'\n# local comment\n'
    assert trial.prepare_helper(locally_edited, reference).endswith(b'\n# local comment\n')
    assert trial.prepare_helper(reference, reference) == reference
    assert trial.console_enabled(b'console_keys.enable=no\n', b'[console_keys]\nenable=on\n') is False
    assert trial.console_enabled(None, b'[console_keys]\nenable=on\n') is True
    try:
        trial.prepare_helper(b'#!/bin/sh\nexit 0\n', reference)
    except ValueError:
        print('HELPER_PASS exact v15 upgrade, local edits retained, mismatched helper rejected')
    else:
        raise AssertionError('unexpected helper was accepted')


def exercise(bash):
    shell = (TOOLS / 'p1002_vehicle_trial.sh').read_bytes().replace(b'\r\n', b'\n')
    stubs = br'''
mount() {
    printf '%s\n' "$1" >> "$TRIAL_MOUNT_LOG"
    [ "$1" != "$TRIAL_FAIL_MOUNT" ]
}
mv() {
    if [ "$TRIAL_FAIL" = yes ] && [ "$3" = "$TRIAL_JAR_PATH" ] && [ "${2%.new}" != "$2" ]; then
        return 1
    fi
    command mv "$@"
}
'''
    with tempfile.TemporaryDirectory(prefix='p1002-vehicle-transaction-') as temporary:
        root = Path(temporary)
        app, stage, lock = (root / name for name in ('app', 'stage', 'lock'))
        app.mkdir()
        active = {'jar': app / 'carplay_hook.jar', 'helper': app / 'altscreen_config.sh'}
        log = root / 'mount.log'
        original = {'jar': b'original JAR\x00\x1a', 'helper': b'original script\n'}
        candidate = {'jar': b'candidate JAR\x00\x1a', 'helper': b'candidate script\n'}
        cmd = [bash, '--noprofile', '--norc', '-s', '--',
               *(path.as_posix() for path in (stage, *active.values(), app, lock))]

        def read_active():
            return {name: (path.read_bytes() if path.exists() else None) for name, path in active.items()}

        def run(before, after, fail='', fail_mount=''):
            for label, files in (('before', before), ('after', after)):
                for name, data in files.items():
                    Path(f'{stage}.{name}.{label}.present').write_text(
                        '0\n' if data is None else '1\n', encoding='ascii')
                    if data is not None:
                        Path(f'{stage}.{name}.{label}').write_bytes(data)
            log.write_text('', encoding='ascii')
            env = dict(os.environ, TRIAL_MOUNT_LOG=log.as_posix(), TRIAL_FAIL=fail,
                       TRIAL_JAR_PATH=active['jar'].as_posix(), TRIAL_FAIL_MOUNT=fail_mount,
                       P1002_CMP='/usr/bin/cmp')
            return subprocess.run(cmd, input=stubs + shell, capture_output=True, env=env, timeout=30)

        for name, data in original.items():
            active[name].write_bytes(data)
        foreign = dict(original, jar=b'another installation')
        refused = run(foreign, candidate)
        assert refused.returncode and b'ACTIVE_FILES_CHANGED' in refused.stderr, refused
        assert log.read_text() == '' and read_active() == original
        print('PRECONDITION_PASS mismatched originals rejected before writable mount')

        failed = run(original, candidate, fail='yes')
        assert failed.returncode and b'JAR_REPLACE_FAILED' in failed.stderr and b'TRANSACTION_RESTORED' in failed.stderr, failed
        assert log.read_text().splitlines() == ['-uw', '-ur'] and read_active() == original
        assert sorted(app.iterdir()) == sorted(active.values()) and not lock.exists()
        print('SECOND_WRITE_FAILURE_PASS first replacement restored and re-mounted read-only')

        installed = run(original, candidate)
        assert installed.returncode == 0 and b'TRANSACTION_OK' in installed.stdout, installed
        assert log.read_text().splitlines() == ['-uw', '-ur'] and read_active() == candidate
        print('INSTALL_PASS both files verified')

        restored = run(candidate, original)
        assert restored.returncode == 0 and b'TRANSACTION_OK' in restored.stdout, restored
        assert read_active() == original
        retried = run(original, original)
        assert retried.returncode == 0 and log.read_text().splitlines() == ['-ur'] and read_active() == original, retried
        print('ROLLBACK_PASS original bytes restored, repeat needs no writable mount')

        unsafe = run(original, candidate, fail_mount='-ur')
        assert unsafe.returncode and b'READ_ONLY_REMOUNT_FAILED' in unsafe.stderr, unsafe
        assert b'TRANSACTION_OK' not in unsafe.stdout and b'ROLLBACK_INCOMPLETE_READ_ONLY' in unsafe.stderr, unsafe
        assert read_active() == original
        recovered_mount = run(original, original)
        assert recovered_mount.returncode == 0 and log.read_text().splitlines() == ['-ur'], recovered_mount
        print('REMOUNT_FAILURE_PASS failed remount fails the command, retry restores read-only')

        active['helper'].unlink()
        absent = {'jar': original['jar'], 'helper': None}
        fresh = run(absent, candidate)
        assert fresh.returncode == 0 and b'TRANSACTION_OK' in fresh.stdout and read_active() == candidate, fresh
        removed = run(candidate, absent)
        assert removed.returncode == 0 and b'TRANSACTION_OK' in removed.stdout and read_active() == absent, removed
        assert log.read_text().splitlines() == ['-uw', '-ur']
        print('OPTIONAL_HELPER_PASS first install creates helper, rollback restores its absence')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--bash', required=True)
    args = parser.parse_args()
    check_helper()
    exercise(args.bash)
