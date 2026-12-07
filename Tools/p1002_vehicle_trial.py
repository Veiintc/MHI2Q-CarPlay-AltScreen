"""Check, install or restore the P1002 console-key trial over the existing wired SSH connection."""
import argparse
from hashlib import sha256
import json
from pathlib import Path
from shlex import quote
import subprocess
from uuid import uuid4


HERE = Path(__file__).resolve().parent
APP = '/mnt/app'
RUNTIME = APP + '/root/carplay-altscreen'
TARGETS = {
    'jar': APP + '/eso/hmi/lsd/jars/carplay_hook.jar',
    'helper': RUNTIME + '/bin/mirror/altscreen_config.sh',
}
LOCK = '/tmp/.p1002-console-trial.lock'
FIRMWARE = 'ce6f1a47d000bc5439124ca5d4439caccc3612ee7ca3ac3cca1632be9b8ea408'
ORIGINAL_JAR = 'cde6169896acd35fee906483bfdcd2f61fb2cd17ecd976d7d5d140832fc86a84'
TRIAL_JAR = 'd33851192484ff4fb816160be0796803a165bd5efac32372bb12ce2591423d0d'
REFERENCE_HELPER = '4cbd6e990c38aa6993f670e65e55235808ee689a6edc7ea19cc3f2e9b7b66ab4'
TRIAL_NAME = 'carplay_hook-console-keys-v15-keypanel-review.jar'


def digest(data):
    return sha256(data).hexdigest()


def ssh(command, data=None, timeout=30):
    keys = Path.home() / '.ssh'
    argv = [
        'ssh', '-T', '-F', 'NUL', '-i', str(keys / 'p1002_mmx_rsa'),
        '-o', 'BatchMode=yes', '-o', 'IdentitiesOnly=yes', '-o', 'StrictHostKeyChecking=yes',
        '-o', f'UserKnownHostsFile={keys / "p1002_mmx_known_hosts"}',
        '-o', 'HostKeyAlgorithms=ssh-rsa', '-o', 'PubkeyAcceptedAlgorithms=ssh-rsa',
        '-o', 'MACs=hmac-sha1', '-o', 'BindAddress=172.16.250.200', '-o', 'ConnectTimeout=5',
        '-o', 'ServerAliveInterval=5', '-o', 'ServerAliveCountMax=3',
        'root@172.16.250.248', command,
    ]
    result = subprocess.run(argv, input=b'' if data is None else data, capture_output=True, timeout=timeout)
    if result.returncode:
        message = (result.stderr + result.stdout).decode(errors='replace').strip()
        raise RuntimeError(message or f'SSH command failed with exit {result.returncode}')
    return result.stdout


def read_file(path, timeout=30):
    return ssh('exec cat ' + quote(path), timeout=timeout)


def upload_verified(path, data):
    chunks = []
    for index, start in enumerate(range(0, len(data), 65536)):
        chunk_path = f'{path}.part.{index}'
        chunk = data[start:start + 65536]
        ssh('cat > ' + quote(chunk_path), chunk)
        if read_file(chunk_path) != chunk:
            raise RuntimeError(f'Transfer verification failed for {path}, chunk {index}')
        chunks.append(chunk_path)
    if chunks:
        ssh('cat ' + ' '.join(map(quote, chunks)) + ' > ' + quote(path))
    elif data == b'':
        ssh(': > ' + quote(path))
    if read_file(path) != data:
        raise RuntimeError(f'Assembled transfer verification failed for {path}')
    if chunks:
        ssh('rm -f ' + ' '.join(map(quote, chunks)))


def read_active():
    return {'jar': read_file(TARGETS['jar']), 'helper': read_optional(TARGETS['helper'])}


def check_vehicle():
    commands = 'for tool in cat cp mv mkdir rm mount sync sh; do command -v "$tool" || exit 1; done; [ -x /mnt/app/armle/usr/bin/cmp ]'
    if ssh('uname -s').strip() != b'QNX':
        raise RuntimeError('Expected the QNX head unit')
    ssh(commands)
    if digest(read_file('/ifs/lsd.jxe', timeout=120)) != FIRMWARE:
        raise RuntimeError('The installed LSD firmware differs from the verified P1002 image')


def prepare_helper(original, reference):
    expected = {
        b'touchpad.mode': b'touchpad.mode:off|touchpad.mode:swipe|touchpad.mode:dot|',
        b'console_keys.enable': b'console_keys.enable:true|console_keys.enable:false|',
    }
    anchor = b'touchpad.touchpoint:true|touchpad.touchpoint:false|'
    if original is None:
        return reference
    case_header = b'case "$cfg_menu_key:$cfg_menu_val" in'
    if any(original.count(marker) != 1 for marker in
           (b'cfg_menu_write() {', case_header, anchor, b'menu-set) cfg_menu_write set')):
        raise ValueError('The installed configuration helper uses a different menu writer')
    lines = original.splitlines(keepends=True)
    if not any(line.strip() == b'printf() {' for line in lines):
        path_export = next(i for i, line in enumerate(lines) if line.strip() == b'export PATH')
        ending = b'\r\n' if lines[path_export].endswith(b'\r\n') else b'\n'
        shim = [b'printf() {' + ending,
                b'  cfg_printf_format=$1; shift' + ending,
                b'  /usr/bin/awk -v cfg_format="$cfg_printf_format" -v cfg_value1="${1:-}" -v cfg_value2="${2:-}" \\' + ending,
                b"    'BEGIN { printf cfg_format, cfg_value1, cfg_value2 }'" + ending,
                b'}' + ending]
        lines[path_export + 1:path_export + 1] = shim
    start = next(i for i, line in enumerate(lines) if line.strip() == case_header)
    index = next(i for i, line in enumerate(lines) if line.strip() == anchor + b'\\')
    end = next(i for i in range(start + 1, len(lines)) if lines[i].strip() == b'*) return 2 ;;')
    if not start < index < end:
        raise ValueError('The existing touchpad rule is outside the menu allowlist')
    case = lines[start + 1:end]
    ending = b'\r\n' if lines[index].endswith(b'\r\n') else b'\n'
    for key, allowed in expected.items():
        hits = [line for line in case if key + b':' in line]
        if hits:
            if len(hits) != 1 or hits[0].strip() != allowed + b'\\':
                raise ValueError(f'Unrecognized menu rule for {key.decode()}')
            index = lines.index(hits[0])
        else:
            addition = next(line for line in reference.splitlines() if line.strip() == allowed + b'\\')
            index += 1
            lines.insert(index, addition + ending)
    return b''.join(lines)


def read_optional(path):
    name = quote(path)
    marker = b'__P1002_MISSING__'
    result = ssh(f'if [ -f {name} ]; then cat {name}; else echo {marker.decode()}; fi')
    if result.rstrip(b'\r\n') == marker:
        return None
    return result


def console_enabled(menu, config):
    effective = b'false'
    for data, is_menu in ((config, False), (menu, True)):
        if data is None or len(data) > 65536 or b'\0' in data:
            continue
        section = b''
        for line in data.splitlines():
            line = line.split(b';', 1)[0].split(b'#', 1)[0].strip()
            if line.startswith(b'[') and b']' in line:
                section = line[1:].split(b']', 1)[0].strip().lower()
            key, separator, value = line.partition(b'=')
            key = key.strip().lower()
            if separator and ((is_menu and key == b'console_keys.enable')
                              or (not is_menu and section == b'console_keys' and key == b'enable')):
                effective = value.strip().lower()
    return effective in (b'true', b'on', b'1', b'yes')


def payload():
    if (HERE / TRIAL_NAME).is_file():
        return (HERE / TRIAL_NAME).read_bytes(), (HERE / 'altscreen_config.sh').read_bytes()
    root = HERE.parent
    jar = root / 'outputs/p1002-console-keys-boundary-20261204' / TRIAL_NAME
    helper = root / 'Toolbox/carplay_alt_screen/mirror_display/release/altscreen_config.sh'
    return jar.read_bytes(), helper.read_bytes()


def snapshot(directory, active, desired, menu):
    directory.mkdir(parents=True)
    hashes = {}
    for label, files in (('before', active), ('after', desired)):
        for name, data in files.items():
            present = f'{name}.{label}.present'
            (directory / present).write_text('0\n' if data is None else '1\n', encoding='ascii')
            if data is not None:
                key = f'{name}.{label}'
                (directory / key).write_bytes(data)
                hashes[key] = digest(data)
    if menu is not None:
        (directory / 'menu.ini.before').write_bytes(menu)
    (directory / 'sha256.json').write_text(json.dumps(hashes, indent=2) + '\n', encoding='utf-8')


def load_snapshot(directory, trial, reference):
    hashes = json.loads((directory / 'sha256.json').read_text(encoding='utf-8'))
    def read_state(label):
        state = {}
        for name in TARGETS:
            present = (directory / f'{name}.{label}.present').read_text(encoding='ascii').strip()
            if present not in ('0', '1') or (name == 'jar' and present != '1'):
                raise ValueError(f'Invalid presence marker for {name}.{label}')
            data = (directory / f'{name}.{label}').read_bytes() if present == '1' else None
            if data is not None and digest(data) != hashes[f'{name}.{label}']:
                raise ValueError(f'SHA-256 mismatch in {directory / (name + "." + label)}')
            state[name] = data
        return state
    original, desired = read_state('before'), read_state('after')
    if digest(original['jar']) != ORIGINAL_JAR or desired != {
            'jar': trial, 'helper': prepare_helper(original['helper'], reference)}:
        raise ValueError('Backup does not match this P1002 trial')
    return original, desired


def transact(active, desired):
    stage = '/tmp/.p1002-console-' + uuid4().hex
    committed = False
    try:
        for label, files in (('before', active), ('after', desired)):
            for name, data in files.items():
                marker = '1' if data is not None else '0'
                marker_path = f'{stage}.{name}.{label}.present'
                upload_verified(marker_path, marker.encode('ascii'))
                if data is not None:
                    path = f'{stage}.{name}.{label}'
                    upload_verified(path, data)
        script = (HERE / 'p1002_vehicle_trial.sh').read_bytes().replace(b'\r\n', b'\n')
        command = 'sh -s -- ' + ' '.join(quote(value) for value in (stage, *TARGETS.values(), APP, LOCK))
        if b'TRANSACTION_OK' not in ssh(command, script, timeout=90).splitlines():
            raise RuntimeError('Head unit did not confirm the file transaction')
        if read_active() != desired:
            raise RuntimeError('Active files failed SSH readback')
        committed = True
    finally:
        if committed:
            paths = [f'{stage}.{name}.{label}{suffix}' for name in TARGETS
                     for label in ('before', 'after') for suffix in ('.present', '')]
            try:
                ssh('rm -f ' + ' '.join(map(quote, paths)))
            except (RuntimeError, subprocess.TimeoutExpired):
                print(f'Active files verified. Temporary staging remains at {stage}.')
        else:
            print(f'Vehicle staging directory for recovery: {stage}')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('check', 'install', 'rollback'))
    parser.add_argument('--backup', type=Path, default=Path('vehicle-backup'))
    args = parser.parse_args()
    try:
        trial, reference = payload()
        if digest(trial) != TRIAL_JAR or digest(reference) != REFERENCE_HELPER:
            raise ValueError('Trial JAR or reference helper failed SHA-256 verification')
        check_vehicle()
        active = read_active()
        if args.action == 'check':
            if digest(active['jar']) != ORIGINAL_JAR:
                raise ValueError(f'Installed JAR differs from the verified original: {digest(active["jar"])}')
            desired = {'jar': trial, 'helper': prepare_helper(active['helper'], reference)}
            menu = read_optional(RUNTIME + '/menu.ini')
            config = read_optional(RUNTIME + '/config.ini')
            snapshot(args.backup, active, desired, menu)
            print(f'CHECK_OK backup={args.backup.resolve()}')
            helper_hash = 'absent' if active['helper'] is None else digest(active['helper'])
            print(f'helper current={helper_hash} trial={digest(desired["helper"])}')
            print(f'console_keys currently {"enabled" if console_enabled(menu, config) else "disabled"}')
            return
        original, desired = load_snapshot(args.backup, trial, reference)
        if any(active[name] not in (original[name], desired[name]) for name in TARGETS):
            raise ValueError('An active file differs from both the backup and the trial')
        if args.action == 'install':
            menu = read_optional(RUNTIME + '/menu.ini')
            config = read_optional(RUNTIME + '/config.ini')
            if console_enabled(menu, config):
                print('Note: existing configuration enables the console shortcuts at first startup.')
        transact(active, desired if args.action == 'install' else original)
        print(f'{args.action.upper()}_OK active files verified; restart MMI manually when parked')
    except (OSError, ValueError, KeyError, StopIteration, RuntimeError, subprocess.TimeoutExpired) as error:
        parser.exit(1, f'{args.action.upper()}_FAILED {error or "unrecognized configuration helper layout"}\n')


if __name__ == '__main__':
    main()
