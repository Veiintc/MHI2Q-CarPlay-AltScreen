"""Exercise the wireless trial installer against disposable vehicle files."""
import argparse
from hashlib import sha256
import os
from pathlib import Path
import shutil
import subprocess
import tempfile


ROOT = Path(__file__).resolve().parents[2]
LIVE = ROOT / 'outputs/p1002-wireless-live-20261205'


def exercise(stage, bash):
    with tempfile.TemporaryDirectory(prefix='p1002-wireless-install-') as temporary:
        work = Path(temporary)
        package = work / 'package'
        shutil.copytree(stage, package)
        # The real ARM files are validated separately on QNX. Only hardware entry points are substituted here.
        for name in ('mhi2q-wireless-daemon', 'dio_owner_exec'):
            (package / 'bin' / name).write_text('#!/bin/sh\nexit 0\n', encoding='ascii', newline='\n')
        checks = package / 'checksums.txt'
        checks.write_text(''.join(sha256(file.read_bytes()).hexdigest() + ' ' + file.relative_to(package).as_posix() + '\n'
                                 for file in sorted(package.rglob('*')) if file.is_file() and file != checks), encoding='ascii', newline='\n')
        target = work / 'vehicle'
        originals = {'/mnt/app/eso/bin/apps/btstack': 'btstack',
                     '/mnt/system/etc/eso/production/smartphone_integrator.json': 'smartphone_integrator.json'}
        originals.update({'/mnt/system/etc/' + name: name for name in ('pf.conf', 'pf.ecm0.conf', 'pf.mlan0.conf', 'pf.ppp0.conf')})
        for path, source in originals.items():
            file = target / path.lstrip('/')
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_bytes((package / 'reference' / source).read_bytes())
        for line in (package / 'untouched.txt').read_text().splitlines():
            expected, path = line.split(' ', 1)
            source = LIVE / 'current-baseline' / path.lstrip('/')
            if not source.is_file():
                source = LIVE / Path(path).name
            data = source.read_bytes()
            assert sha256(data).hexdigest() == expected
            file = target / path.lstrip('/')
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_bytes(data)
        (target / 'mnt/persist').mkdir(parents=True)
        (target / 'tmp').mkdir()
        env = dict(os.environ, MHI2Q_STAGE=package.as_posix(), MHI2Q_TARGET_ROOT=target.as_posix())

        def run(action, extra=None):
            command = [bash, '--noprofile', '--norc', (package / 'integration/install_p1002_trial.sh').as_posix(), action]
            return subprocess.run(command, capture_output=True, text=True, env={**env, **(extra or {})}, timeout=60)

        def restored():
            for path, reference in originals.items():
                assert (target / path.lstrip('/')).read_bytes() == (package / 'reference' / reference).read_bytes(), path
            runtime = target / 'mnt/app/root/p1002-wireless'
            assert not runtime.exists() or not any(file.is_file() for file in runtime.rglob('*'))
            assert not list(target.rglob('*.stock210-prev'))

        preflight = run('preflight')
        assert preflight.returncode == 0, (preflight.returncode, preflight.stderr, preflight.stdout)
        restored()
        print('WIRELESS_PREFLIGHT_PASS current dependencies and original bytes validated')
        for fail_path in ('/mnt/app/root/p1002-wireless/libdio_receiver_bridge.so',
                          '/mnt/app/eso/bin/apps/btstack',
                          '/mnt/system/etc/pf.mlan0.conf',
                          '/mnt/system/etc/eso/production/smartphone_integrator.json'):
            failed = run('install', {'MHI2Q_TEST_FAIL_PATH': fail_path})
            assert failed.returncode != 0, fail_path
            restored()
        print('WIRELESS_FAULT_ROLLBACK_PASS owned library, Bluetooth, firewall and SI replacement failures')
        success = run('install')
        assert success.returncode == 0, success.stderr + success.stdout
        assert (target / 'mnt/app/root/p1002-wireless/carplay_startup.sh').read_bytes() == (package / 'integration/carplay_startup.sh').read_bytes()
        new_config = target / 'mnt/system/etc/eso/production/smartphone_integrator.json'
        assert new_config.read_bytes() == (package / 'integration/smartphone_integrator.json').read_bytes()
        print('WIRELESS_INSTALL_PASS exact replacement and owned files')
        new_config.write_bytes(new_config.read_bytes() + b'\n# external edit\n')
        refused = run('rollback')
        assert refused.returncode != 0
        assert b'external edit' in new_config.read_bytes()
        new_config.write_bytes((package / 'integration/smartphone_integrator.json').read_bytes())
        print('WIRELESS_CHANGED_FILE_PASS rollback preserves an unknown SI edit')
        rollback = run('rollback')
        assert rollback.returncode == 0, rollback.stderr + rollback.stdout
        restored()
        print('WIRELESS_ROLLBACK_PASS all reviewed original bytes restored')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--stage', type=Path, required=True)
    parser.add_argument('--bash', required=True)
    args = parser.parse_args()
    exercise(args.stage, args.bash)
