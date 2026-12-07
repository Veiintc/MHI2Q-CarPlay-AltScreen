import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

script = Path('/mnt/d/p1002-luka-qnx-build/trial-install.sh')

def digest(data):
    return hashlib.sha256(data).hexdigest()

with tempfile.TemporaryDirectory(prefix='p1002-trial-test-') as temporary:
    base = Path(temporary)
    package, root, tools = [base / child for child in ('package', 'unit', 'tools')]
    package.mkdir()
    tools.mkdir()
    (root / 'mnt/persist').mkdir(parents=True)
    shutil.copyfile(script, package / 'TRIAL.sh')
    # Alpine fixture uses BusyBox's sha256sum. QNX uses its own OpenSSL binary.
    openssl = tools / 'openssl'
    openssl.write_text('#!/bin/sh\nsha256sum "$3" | awk "{print \\$1}"\n')
    openssl.chmod(0o700)
    (package / 'vehicle-checks.txt').write_text('')
    live = 'mnt/app/eso/bin/apps/btstack'
    new = 'mnt/app/root/hooks/libcarplay_hook.so'
    files = [(new, 'absent', b'example hook'), (live, digest(b'v7'), b'example btstack')]
    (root / live).parent.mkdir(parents=True)
    (root / live).write_bytes(b'v7')
    menu = root / 'mnt/app/eso/hmi/lsd/jars/carplay_hook.jar'
    menu.parent.mkdir(parents=True)
    menu.write_bytes(b'unchanged menu')
    for key, old, data in files:
        payload = package / 'payload' / key
        payload.parent.mkdir(parents=True, exist_ok=True)
        payload.write_bytes(data)
    (package / 'file-map.txt').write_text(''.join(f'{digest(data)} {old} 755 {key}\n' for key, old, data in files))

    def run(action, pass_expected=True, **options):
        env = os.environ.copy()
        env.update(PATH=f'{tools}:{env["PATH"]}', P1002_TRIAL_TEST_ROOT=str(root), **options)
        result = subprocess.run(['sh', str(package / 'TRIAL.sh'), action], capture_output=True, text=True, env=env)
        assert (result.returncode == 0) == pass_expected, (action, result.stdout, result.stderr)
        assert menu.read_bytes() == b'unchanged menu'
        print(f'{action} expected_success={pass_expected} verified')

    run('preflight')
    run('install', False, P1002_TEST_FAIL_FILE=live)
    assert not (root / new).exists() and (root / live).read_bytes() == b'v7'
    run('install')
    assert (root / live).read_bytes() == b'example btstack'
    run('rollback')
    assert not (root / new).exists() and (root / live).read_bytes() == b'v7'
    (root / live).write_bytes(b'externally modified')
    run('preflight', False)
