import hashlib
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import zipfile

workspace, review, build = map(Path, sys.argv[1:])
output = workspace / 'outputs/p1002-luka-wireless-20261207'
bundle = output / 'P1002-LuKa-Wireless-Trial.zip'
candidate = review / 'p1002-native-candidate'
stock = workspace / 'outputs/p1002-wireless-native-baseline'
paths = {
    'mnt/app/eso/lib/libairplay.so': stock / 'libairplay.so',
    'mnt/app/eso/bin/apps/btstack': workspace / 'outputs/p1002-wireless-trial-20261205-v7/bin/btstack',
    'mnt/app/eso/bin/apps/btstack.stock210-prev': stock / 'btstack',
    'mnt/app/eso/bin/apps/smartphone_integrator': stock / 'stock-support/mnt/app/eso/bin/apps/smartphone_integrator',
    'mnt/app/eso/hmi/lsd/jars/carplay_hook.jar': workspace / 'outputs/p1002-carplay-menu-back-20261207/carplay_hook-menu-back.jar',
    'mnt/system/etc/eso/production/smartphone_integrator.json': candidate / 'vehicle-config/smartphone_integrator.json',
    'mnt/system/etc/eso/production/dio_manager.json': candidate / 'vehicle-config/dio_manager.json',
    'mnt/system/etc/boot/boot.sh': candidate / 'vehicle-config/boot.sh',
}
for name in ('pf.conf', 'pf.ecm0.conf', 'pf.mlan0.conf', 'pf.ppp0.conf'):
    paths['mnt/system/etc/' + name] = candidate / 'vehicle-config' / name

def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()

with tempfile.TemporaryDirectory(prefix='package-test-', dir=build) as directory:
    outer = Path(directory)
    with zipfile.ZipFile(bundle) as archive:
        assert archive.testzip() is None
        archive.extractall(outer)
    package = outer / bundle.stem
    root = outer / 'fake-unit'
    (root / 'mnt/persist').mkdir(parents=True)
    for path, origin in paths.items():
        target = root / path
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(origin, target)
    mapfile = [line.split() for line in (package / 'file-map.txt').read_text().splitlines()]
    log = []

    def linux(path):
        return '/mnt/d/' + path.as_posix()[3:]

    def run(action, expected=True, fail_path=None):
        args = ['wsl.exe', '-d', 'P1002-LuKa-Build', '-u', 'root', '--', 'docker', 'run', '--rm', '--network=none',
                '-v', linux(package) + ':/package:ro', '-v', linux(root) + ':/unit', '-e', 'P1002_TRIAL_TEST_ROOT=/unit']
        if fail_path:
            args.extend(['-e', 'P1002_TEST_FAIL_FILE=' + fail_path])
        args.extend(['qnx65-armv7-toolchain:8.5', '/bin/sh', '/package/TRIAL.sh', action])
        result = subprocess.run(args, capture_output=True, timeout=50)
        output = result.stdout.decode('utf-8', errors='replace')
        assert (result.returncode == 0) == expected, (action, output, result.stderr.decode(errors='replace'))
        print(action, expected, output.strip())
        log.append({'action': action, 'expected_success': expected, 'exit_code': result.returncode})
        assert digest(root / 'mnt/app/eso/hmi/lsd/jars/carplay_hook.jar') == digest(paths['mnt/app/eso/hmi/lsd/jars/carplay_hook.jar'])

    def assert_before():
        for _, old, _, path in mapfile:
            item = root / path
            if old == 'absent':
                assert not item.exists(), path
            else:
                assert digest(item) == old, path

    run('preflight')
    run('install', False, 'mnt/app/eso/bin/apps/smartphone_integrator')
    assert_before()
    run('install')
    for new, _, _, path in mapfile:
        assert digest(root / path) == new, path
    run('rollback')
    assert_before()
    import json
    result = {'package': bundle.name, 'file_count': len(mapfile), 'package_sha256': digest(bundle), 'operations': log,
              'vehicle_install_tested': False}
    (output / 'compatibility/package-rehearsal.json').write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')
