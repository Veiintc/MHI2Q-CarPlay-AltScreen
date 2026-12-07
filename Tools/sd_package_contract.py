#!/usr/bin/env python3
"""Preserve installer metadata and exercise its actual read-only package gate."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import struct
import subprocess
import tempfile
import zipfile


def posix_cksum(data):
    """Compute POSIX cksum. Parameters: file bytes. Returns: unsigned CRC."""
    table = []
    for index in range(256):
        value = index << 24
        for _ in range(8):
            value = ((value << 1) ^ (0x04C11DB7 if value & 0x80000000 else 0)) & 0xFFFFFFFF
        table.append(value)
    crc = 0
    for byte in data:
        crc = ((crc << 8) & 0xFFFFFFFF) ^ table[((crc >> 24) ^ byte) & 255]
    size = len(data)
    while size:
        crc = ((crc << 8) & 0xFFFFFFFF) ^ table[((crc >> 24) ^ size) & 255]
        size >>= 8
    return (~crc) & 0xFFFFFFFF


def installer_metadata(text, component, binary):
    """Complete the existing installer contract without changing its guards.
    Parameters: text is local-build metadata, component is hmi/mirror, binary is
    its already built artifact. Returns: metadata with computed identity fields.
    """
    data = binary.read_bytes()
    digest = hashlib.sha256(data).hexdigest()
    values = dict(line.split('=', 1) for line in text.splitlines() if '=' in line)
    if (values.get('origin') != 'LOCAL_SOURCE_REBUILD'
            or values.get('binary_sha256') != digest
            or values.get('vehicle_validation') != 'PENDING'):
        raise ValueError('matching local build metadata required: ' + str(binary))
    if component == 'hmi':
        with zipfile.ZipFile(binary) as jar:
            for name in ('com/luka/carplay/cluster/ClusterLayerController.class',
                         'com/luka/carplay/cluster/WheelZoomBridge.class'):
                if name not in jar.namelist():
                    raise ValueError('required HMI class absent: ' + name)
            for name in jar.namelist():
                if name.endswith('.class'):
                    body = jar.read(name)
                    if body[:4] != b'\xca\xfe\xba\xbe' or struct.unpack('>H', body[6:8])[0] != 46:
                        raise ValueError('wrong HMI class target: ' + name)
        updates = {'mode': 'PRIVATE111_DIRECT_DISPLAY_V3_5_COLD_START',
                   'oem_geometry_build_status': 'COMPILED_OBSERVER_READY',
                   'wheel_zoom_build_status': 'COMPILED_READY_FOR_VEHICLE_TEST',
                   'jar_size': str(len(data)), 'jar_cksum': str(posix_cksum(data)),
                   'jar_sha256': digest}
    elif component == 'mirror':
        if data[:6] != b'\x7fELF\x01\x01' or struct.unpack_from('<H', data, 18)[0] != 40:
            raise ValueError('expected QNX ARM32 little-endian mirror')
        updates = {'release_binary_status': 'PRIVATE111_DIRECT_DISPLAY_V3_5',
                   'vehicle_zip_status': 'READY_FOR_VEHICLE_TEST'}
    else:
        raise ValueError('unsupported metadata component: ' + component)
    # Legacy names describe the retained installation/display ABI. They do not
    # change release=V4.1... or vehicle_validation=PENDING.
    lines = [line for line in text.splitlines() if line.split('=', 1)[0] not in updates]
    lines.extend(key + '=' + value for key, value in updates.items())
    return '\n'.join(lines) + '\n'


def linux_path(path):
    """Convert a local Windows path. Parameters: path. Returns: WSL absolute path."""
    value = path.resolve().as_posix()
    return '/mnt/' + value[0].lower() + value[2:] if os.name == 'nt' else value


def verify_preflight(card, output):
    """Exercise real installer preflight and two rejection cases on a copy.
    Parameters: card is staged package, output receives JSON/logs. Returns: report.
    No vehicle code executes and no installation or restoration is performed.
    """
    card, output = card.resolve(), output.resolve()
    if os.name == 'nt':
        subprocess.run(['wsl', '-d', 'Ubuntu', '--', 'python3', linux_path(Path(__file__)),
                        '--card', linux_path(card), '--output', linux_path(output)], check=True)
        return json.loads(output.read_text(encoding='utf-8'))
    cases = []
    with tempfile.TemporaryDirectory(prefix='p1002-package-preflight-') as directory:
        temp = Path(directory)
        sd = temp / 'sd'
        shutil.copytree(card, sd)
        vehicle = temp / 'vehicle'
        vehicle.mkdir()
        env = dict(os.environ, ALTSCREEN_CHAIN_TESTING='1', ALTSCREEN_CHAIN_ROOT=str(vehicle),
                   ALTSCREEN_CHAIN_VOLUME=str(sd), ALTS_PACKAGE_PREFLIGHT='1', ALTS_OPLOG_CAPTURED='1')
        command = ['sh', str(sd / 'Toolbox/scripts/install_mmi_cockpit_carplay_rx.sh')]
        jar = sd / 'Toolbox/carplay_alt_screen/hmi/carplay_hook-basevideo3.jar'
        info = sd / 'Toolbox/carplay_alt_screen/mirror_display/release/BUILD_INFO.txt'
        jar_bytes, info_bytes = jar.read_bytes(), info.read_bytes()
        for name, marker, passed in (
                ('complete_package', 'INSTALL_PACKAGE_PREFLIGHT=PASS', True),
                ('corrupt_jar', 'Java80 HMI JAR identity mismatch', False),
                ('missing_mirror_marker', 'not an approved rebuilt V2 vehicle release', False)):
            jar.write_bytes(jar_bytes)
            info.write_bytes(info_bytes)
            if name == 'corrupt_jar':
                jar.write_bytes(jar_bytes[:-1] + bytes([jar_bytes[-1] ^ 1]))
            if name == 'missing_mirror_marker':
                info.write_bytes(b'\n'.join(line for line in info_bytes.splitlines()
                                          if not line.startswith(b'release_binary_status=')) + b'\n')
            result = subprocess.run(command, env=env, text=True, capture_output=True, timeout=30)
            log = result.stdout + result.stderr
            if (result.returncode == 0) != passed or marker not in log:
                raise RuntimeError(name + ': ' + log)
            if any(vehicle.rglob('*')) or (sd / 'MMI-Cockpit-Carplay').exists():
                raise RuntimeError('read-only preflight mutated simulated vehicle/state')
            cases.append({'case': name, 'returncode': result.returncode, 'result': 'PASS', 'log': log})
    report = {'schema': 'p1002-installer-preflight-v1', 'result': 'PASS', 'cases': cases,
              'production_changed': False, 'vehicle_tested': False}
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
    return report


def main():
    """Run package gate from CLI. Parameters: --card/--output. Returns: zero."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--card', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    report = verify_preflight(args.card, args.output)
    print('INSTALLER_PREFLIGHT_REGRESSION=PASS cases=' + str(len(report['cases'])))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
