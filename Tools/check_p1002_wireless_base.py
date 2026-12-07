#!/usr/bin/env python3
"""Collect the native wireless-port inputs from P1002 without changing the head unit."""

import argparse
import hashlib
import json
from pathlib import Path
import subprocess


FILES = {
    'btstack': '/mnt/app/eso/bin/apps/btstack',
    'dio_manager': '/mnt/app/eso/bin/apps/dio_manager',
    'libairplay.so': '/mnt/app/eso/lib/libairplay.so',
}
P5092_BTSTACK_STOCK = 'bd0068b7323859637154d7d1badeadcd388bafd9e1011cfe640cd7b19cf43255'
P5092_BTSTACK_GRAFT = 'fc5f2d787e0062e1c145101689095b363b51b42f861b8a900863fe0593b8d606'
STOCK210_LAB_AIRPLAY = '01c116b1674215daa0602d556a6d9b2eb48c2113ca294ea1f5d58787e3f656f2'


def read_vehicle(path):
    ssh_dir = Path.home() / '.ssh'
    argv = [
        'ssh', '-nT', '-i', str(ssh_dir / 'p1002_mmx_rsa'),
        '-o', 'BatchMode=yes', '-o', 'IdentitiesOnly=yes', '-o', 'StrictHostKeyChecking=yes',
        '-o', f'UserKnownHostsFile={ssh_dir / "p1002_mmx_known_hosts"}',
        '-o', 'HostKeyAlgorithms=ssh-rsa', '-o', 'PubkeyAcceptedAlgorithms=ssh-rsa',
        '-o', 'MACs=hmac-sha1', '-o', 'BindAddress=172.16.250.200', '-o', 'ConnectTimeout=4',
        'root@172.16.250.248', f'exec cat {path}',
    ]
    result = subprocess.run(argv, capture_output=True, check=False, timeout=60)
    if result.returncode == 255:
        details = result.stderr.decode(errors='replace').strip().splitlines()
        raise ConnectionError(details[-1] if details else 'SSH connection ended before reading the file')
    if result.returncode != 0:
        raise OSError(f'could not read {path} (exit {result.returncode})')
    return result.stdout


def fingerprint(name, data):
    digest = hashlib.sha256(data).hexdigest()
    arm32 = (len(data) >= 52 and data[:6] == b'\x7fELF\x01\x01'
             and int.from_bytes(data[18:20], 'little') == 40)
    facts = {'bytes': len(data), 'sha256': digest, 'arm32_little_endian_elf': arm32}
    if name == 'btstack':
        facts['p5092_release_btstack'] = {
            P5092_BTSTACK_STOCK: 'stock_match',
            P5092_BTSTACK_GRAFT: 'graft_match',
        }.get(digest, 'different')
    elif name == 'libairplay.so':
        facts['matches_upstream_stock210_lab'] = digest == STOCK210_LAB_AIRPLAY
    return facts


def read_backup(directory, name, vehicle_path):
    firmware_path = vehicle_path.removeprefix('/mnt/app/')
    for relative in (name, firmware_path, vehicle_path.lstrip('/'), vehicle_path.replace('/', '_')):
        candidate = directory / relative
        if candidate.is_file():
            return candidate.read_bytes()
    raise FileNotFoundError(f'{name} not found in {directory}')


def collect(samples, save=None):
    report = {'target': 'MHI2Q_CN_AUG22_P1002', 'p5092_installer_applicable': False, 'files': {}}
    for name, path in FILES.items():
        try:
            data = read_backup(samples, name, path) if samples else read_vehicle(path)
        except (ConnectionError, subprocess.TimeoutExpired) as error:
            report['connection_error'] = str(error)
            break
        except OSError as error:
            report['files'][name] = {'path': path, 'error': str(error)}
            continue
        facts = {'path': path, **fingerprint(name, data)}
        report['files'][name] = facts
        if save and facts['arm32_little_endian_elf']:
            with (save / name).open('xb') as target:
                target.write(data)
    complete = len(report['files']) == len(FILES) and all(
        item.get('arm32_little_endian_elf') for item in report['files'].values()
    )
    report['status'] = 'samples_collected' if complete else 'incomplete'
    return report


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--samples', type=Path, help='Saved native files or a firmware appimg directory')
    mode.add_argument('--save', type=Path, help='Save vehicle samples to a new local directory')
    args = parser.parse_args()
    if args.save:
        args.save.mkdir(parents=True)
    result = collect(args.samples, args.save)
    print(json.dumps(result, indent=2))
    raise SystemExit(0 if result['status'] == 'samples_collected' else 2)
