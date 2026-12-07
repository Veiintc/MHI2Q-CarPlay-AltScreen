#!/usr/bin/env python3
"""Fault-inject the real INSTALL/RESTORE snapshot and rollback shell functions.

All files are below a temporary fake vehicle/SD. Identity and mount operations
are fixtures; this checks filesystem recovery, not QNX hardware/power durability.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile


def save(path, text):
    """Save executable fixture text. Parameters: path/text. Returns: none."""
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding='utf-8')
    path.chmod(0o755)


def tree(path):
    """Hash persistent fixture files. Parameters: root. Returns: path/hash map."""
    return {str(p.relative_to(path)): hashlib.sha256(p.read_bytes()).hexdigest()
            for p in path.rglob('*') if p.is_file()}


def fixture(temp, scripts, kind):
    """Build a fake head unit and load unchanged production functions.
    Parameters: temporary path, source scripts, install/restore kind.
    Returns: paths and environment for isolated execution.
    """
    vehicle, sd = temp / 'vehicle', temp / 'sd'
    source = scripts / ('altscreen_' + kind + '_transaction.sh')
    content = source.read_text()
    delimiter = 'ACTION=${1:-install}' if kind == 'install' else "trap 'fail \"restore interrupted by signal\"'"
    assert content.count(delimiter) == 1
    functions = temp / 'functions.sh'
    save(functions, content.split(delimiter)[0])
    script_dir = sd / 'Toolbox/scripts'
    script_dir.mkdir(parents=True)
    shutil.copyfile(scripts / 'altscreen_sd_writable.sh', script_dir / 'altscreen_sd_writable.sh')
    save(script_dir / 'altscreen_chain_test_universal.sh', '''#!/bin/sh
case "$1" in
 device-identity) echo "P1002 fixture immutable stock binaries" ;;
 vehicle-key) echo "fixture-unit" ;;
 snapshot-context) exit 0 ;;
 *) exit 1 ;;
esac
''')
    files = ['mnt/system/etc/boot/startup.sh', 'mnt/system/etc/eso/production/smartphone_integrator.json',
             'mnt/system/etc/eso/production/dio_manager.json', 'mnt/system/etc/pf.conf',
             'mnt/system/etc/pf.ecm0.conf', 'mnt/app/eso/hmi/lsd/jars/carplay_hook.jar',
             'mnt/app/root/hooks/libcarplay_altscreen.so',
             'mnt/app/root/carplay-altscreen/bin/worker.sh',
             'mnt/app/root/lib-target/libairplay.so']
    for rel in files:
        save(vehicle / rel, '#!/bin/sh\n# original ' + rel + '\n')
    for rel in ('state/INSTALLED', 'state/firmware_profile.txt', 'backup/stock.bin', 'staging/old.txt'):
        save(sd / 'MMI-Cockpit-Carplay' / rel, 'original ' + rel + '\n')
    env = dict(os.environ, ALTSCREEN_CHAIN_TESTING='1', ALTSCREEN_CHAIN_ROOT=str(vehicle),
               ALTSCREEN_CHAIN_VOLUME=str(sd))
    return functions, vehicle, sd, env


def run(functions, env, commands):
    """Invoke production functions with fault commands. Parameters: paths/env/script.
    Returns: subprocess result; never invokes real mount or a vehicle service.
    """
    script = '. "' + str(functions) + '"\n' + commands
    return subprocess.run(['sh', '-c', script], env=env, text=True,
                          stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=30)


def check_case(scripts, kind, name):
    """Exercise one failure and its recovery invariant. Parameters: scripts/kind/name.
    Returns: structured PASS result; assertions fail on recovery regression.
    """
    with tempfile.TemporaryDirectory(prefix='alts-recovery-') as directory:
        temp = Path(directory)
        functions, vehicle, sd, env = fixture(temp, scripts, kind)
        original = tree(vehicle)
        setup = 'snapshot || exit 81\n'
        change = '''printf 'modified\n' > "$SI"
printf 'modified\n' > "$RUNTIME/bin/worker.sh"
touch "$TXN/APPLYING"
'''
        if name in ('find_error', 'checksum_error'):
            fault = ('find(){ echo "./partial"; echo "read error" >&2; return 1; }\n'
                     if name == 'find_error' else 'cksum(){ return 1; }\n')
            result = run(functions, env, fault + 'if snapshot; then exit 82; fi\n[ ! -f "$TXN/PREPARED" ]')
        elif name == 'missing_prepared':
            result = run(functions, env, 'mkdir -p "$TXN"\ntouch "$TXN/APPLYING"\n'
                         'if recover_stale; then exit 83; fi\n[ -f "$TXN/APPLYING" ]')
        elif name == 'corrupt_snapshot':
            result = run(functions, env, setup + change +
                'printf corrupt > "$TXN/files/smartphone_integrator.json"\n'
                'if rollback; then exit 84; fi\n[ -f "$TXN/PREPARED" ] && [ -f "$TXN/ROLLBACK_INCOMPLETE" ]')
            assert (vehicle / 'mnt/system/etc/eso/production/smartphone_integrator.json').read_text() == 'modified\n'
            original = dict(original)
            for rel in ('mnt/system/etc/eso/production/smartphone_integrator.json',
                        'mnt/app/root/carplay-altscreen/bin/worker.sh'):
                original[rel] = hashlib.sha256(b'modified\n').hexdigest()
        elif name == 'interrupted_apply':
            killed = run(functions, env, setup + change + 'kill -KILL $$')
            assert killed.returncode != 0
            result = run(functions, env, 'recover_stale || exit 85\n[ ! -e "$TXN" ]')
        elif name == 'fat_parent_error':
            fault = '''cp(){
 if [ "$1" = -R ]; then echo "$2/..: Filename too long" >&2; return 1; fi
 command cp "$@"
}
find(){ command find "$@"; echo "./..: Filename too long" >&2; return 1; }
'''
            result = run(functions, env, setup + change + fault + 'rollback || exit 86')
        elif name in ('copy_failure_retry', 'publish_failure_retry', 'sync_failure_retry'):
            if name == 'copy_failure_retry':
                fault = '''cp(){
 if [ "$1" = -R ]; then echo 'I/O error' >&2; return 1; fi
 command cp "$@"
}
'''
                clear = 'unset -f cp'
            elif name == 'publish_failure_retry':
                fault = '''mv(){
 case "$1" in *.restore.new|*.install-rollback.new)
  if [ -d "$1" ]; then return 1; fi ;;
 esac
 command mv "$@"
}
'''
                clear = 'unset -f mv'
            else:
                fault = 'sync(){ return 1; }\n'
                clear = 'unset -f sync'
            result = run(functions, env, setup + change + fault +
                'if rollback; then exit 87; fi\n[ -f "$TXN/PREPARED" ] || exit 88\n'
                '[ -f "$TXN/ROLLBACK_INCOMPLETE" ] || exit 89\n' + clear + '\nrollback || exit 90')
        elif name == 'normal_failure':
            result = run(functions, env, setup + change + 'rollback || exit 91')
        else:
            raise ValueError(name)
        if result.returncode:
            raise AssertionError(f'{kind}/{name} rc={result.returncode}\n{result.stdout[-7000:]}')
        assert tree(vehicle) == original, (kind, name, 'persistent vehicle bytes differ')
        if name not in ('corrupt_snapshot', 'missing_prepared', 'find_error', 'checksum_error'):
            assert (sd / 'MMI-Cockpit-Carplay/backup/stock.bin').read_text() == 'original backup/stock.bin\n'
        return {'kind': kind, 'case': name, 'result': 'PASS', 'log': result.stdout}


def main():
    """Run real recovery function faults. Parameters: CLI scripts/output. Returns: zero."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--scripts', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--stock-backup', type=Path, help='Verified saved SD backup, read only')
    args = parser.parse_args()
    if not __debug__:
        raise RuntimeError('assertions required')
    if args.output.exists():
        raise ValueError('use a fresh output report')
    cases = []
    for kind in ('install', 'restore'):
        for name in ('normal_failure', 'find_error', 'checksum_error', 'fat_parent_error',
                     'copy_failure_retry', 'publish_failure_retry', 'sync_failure_retry',
                     'interrupted_apply', 'corrupt_snapshot', 'missing_prepared'):
            cases.append(check_case(args.scripts.resolve(), kind, name))
            print(kind + '/' + name + '=PASS', flush=True)
    if args.stock_backup:
        cases.extend(check_mirrors(args.scripts.resolve(), args.stock_backup.resolve()))
        cases.extend(check_upgrade_gate(args.scripts.resolve(), args.stock_backup.resolve()))
    report = {'result': 'PASS', 'cases': cases, 'vehicle_tested': False,
              'limits': ['synthetic files/identity and mounts', 'Linux shell/filesystem',
                         'SIGKILL simulates process interruption, not storage power loss'],
              'source_sha256': {p.name: hashlib.sha256(p.read_bytes()).hexdigest()
                  for p in [args.scripts / name for name in
                            ('altscreen_install_transaction.sh', 'altscreen_restore_transaction.sh',
                             'altscreen_incar_backup.sh', 'altscreen_install.sh')]}}
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
    return 0


def check_mirrors(scripts, backup):
    """Fault-test backup mirrors using real captured recovery files.
    Parameters: scripts source, read-only stock backup. Returns: case reports.
    """
    cases = []
    for name in ('mirror_rehydrate', 'damaged_payload', 'enumeration_failure',
                 'mirror_publish_failure', 'mirror_sync_failure', 'retain_during_upgrade'):
        with tempfile.TemporaryDirectory(prefix='alts-mirror-') as directory:
            temp = Path(directory)
            sd, mirror = temp / 'sd-backup', temp / 'car/backup'
            shutil.copytree(backup, sd)
            helper = scripts / 'altscreen_incar_backup.sh'
            prefix = f'. "{helper}"\nincar_valid "{sd}" || exit 91\n'
            prefix += f'incar_mirror "{sd}" "{mirror}" || exit 92\n'
            if name == 'damaged_payload':
                command = f'printf corrupt > "{sd}/ORIGINAL/files/_eso_lib_libairplay.so"\nif incar_valid "{sd}"; then exit 93; fi'
            elif name == 'enumeration_failure':
                command = 'find(){ echo "I/O error" >&2; return 1; }\n' + f'if incar_mirror "{sd}" "{mirror}"; then exit 94; fi'
            elif name == 'mirror_publish_failure':
                command = 'mv(){ case "$1" in *.new.*) return 1 ;; esac; command mv "$@"; }\n' + f'if incar_mirror "{sd}" "{mirror}"; then exit 95; fi'
            elif name == 'mirror_sync_failure':
                command = 'sync(){ return 1; }\n' + f'if incar_mirror "{sd}" "{mirror}"; then exit 96; fi'
            elif name == 'retain_during_upgrade':
                command = f'ALTS_UPGRADE_RETAIN_BACKUP=1 incar_remove "{mirror}"\nincar_valid "{mirror}"'
            else:
                command = f'printf corrupt > "{sd}/ORIGINAL/files/_eso_lib_libairplay.so"\nincar_rehydrate "{mirror}" "{sd}" || exit 97\nincar_valid "{sd}"'
            result = subprocess.run(['sh', '-c', prefix + command],
                env=dict(os.environ, ALTSCREEN_CHAIN_TESTING='1'), text=True, capture_output=True, timeout=30)
            assert result.returncode == 0, (name, result.stdout, result.stderr)
            assert tree(mirror) == tree(backup), name
            if name == 'mirror_rehydrate':
                assert tree(sd) == tree(backup)
            cases.append({'kind': 'incar_backup', 'case': name, 'result': 'PASS', 'log': result.stdout})
            print('incar_backup/' + name + '=PASS', flush=True)
    return cases


def check_upgrade_gate(scripts, backup):
    """Run the real menu entry up to old-version removal with native work stubbed.
    Parameters: source scripts, verified saved backup. Returns: gate evidence.
    """
    cases = []
    for name in ('backup_failure_refuses_removal', 'verified_backup_allows_removal'):
        with tempfile.TemporaryDirectory(prefix='alts-upgrade-') as directory:
            temp = Path(directory)
            _, vehicle, sd, env = fixture(temp, scripts, 'install')
            script_dir = sd / 'Toolbox/scripts'
            for leaf in ('altscreen_install.sh', 'altscreen_console.sh',
                         'altscreen_install_transaction.sh', 'altscreen_restore_transaction.sh',
                         'altscreen_restore_apply.sh', 'start_mmi_cockpit_carplay_rx_test.sh'):
                shutil.copyfile(scripts / leaf, script_dir / leaf)
            for leaf in ('install_mmi_cockpit_carplay_rx.sh', 'altscreen_chain_test.sh',
                         'altscreen_chain_test_universal.sh'):
                save(script_dir / leaf, '#!/bin/sh\nexit 0\n')
            save(script_dir / 'stop_mmi_cockpit_carplay_test.sh', '''#!/bin/sh
[ "$ALTS_UPGRADE_RETAIN_BACKUP" = 1 ] || exit 99
touch "$ALTSCREEN_CHAIN_ROOT/removal-called"
exit 1
''')
            helper = '. "' + str(scripts / 'altscreen_incar_backup.sh') + '"\n'
            if name == 'backup_failure_refuses_removal':
                helper += 'incar_write_prepare(){ return 1; }\n'
            save(script_dir / 'altscreen_incar_backup.sh', helper)
            shutil.copytree(backup, sd / 'MMI-Cockpit-Carplay/backup', dirs_exist_ok=True)
            save(vehicle / 'dev/shmem/version.txt', "Current train = 'MHI2Q_CN_AUG22_P1002'\n")
            (vehicle / 'tmp').mkdir()
            for leaf in ('hmi/carplay_hook-basevideo3.jar', 'hmi/BUILD_INFO.txt',
                         'universal/libcarplay_altscreen.so', 'rgi_meta/libcarplay_rgi_meta.so',
                         'mirror_display/release/carplay-alt111-mirror-display',
                         'rgi_renderer/release/maneuver_render'):
                save(sd / 'Toolbox/carplay_alt_screen' / leaf, 'fixture\n')
            result = subprocess.run(['sh', str(script_dir / 'altscreen_install.sh')],
                                    env=env, text=True, capture_output=True, timeout=30)
            reached = (vehicle / 'removal-called').exists()
            operation_log = '\n'.join(p.read_text() for p in
                (sd / 'MMI-Cockpit-Carplay/logs/operations').glob('*.log'))
            if name == 'backup_failure_refuses_removal':
                assert not reached and 'Could not verify the in-car recovery backup' in result.stdout, result.stdout
            else:
                assert reached and 'UPGRADE_RECOVERY_BACKUP=VERIFIED' in operation_log, result.stdout
            assert result.returncode != 0  # Stop fixture prevents any installation.
            cases.append({'kind': 'upgrade_entry', 'case': name, 'result': 'PASS', 'log': result.stdout})
            print('upgrade_entry/' + name + '=PASS', flush=True)
    return cases


if __name__ == '__main__':
    raise SystemExit(main())
