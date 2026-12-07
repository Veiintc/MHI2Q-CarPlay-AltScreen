"""Build the standalone P1002 SD package with optional green-menu files and bounded diagnostics."""

import argparse
import hashlib
from io import BytesIO
from pathlib import Path
import tempfile
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

from build_hmi import ecj_command, run
from build_p1002_usage_probe import build as build_probe

TOOLS = Path(__file__).resolve().parent
SOURCES = TOOLS / 'p1002-carplay-sd'
MENU = '/eso/hmi/engdefs/scripts/mqb'
SD = 'P1002-CarPlay'
CUSTOM = 'Custom/GreenMenu'
LOGGER = 'com/luka/carplay/framework/Log.class'
REVIEWED = {
    'timerfix.jar': '8384f710aba7092dec7e0c177103e373701a69208fcc4cb6e4dc6df28294eaca',
    'gesture-trace.jar': 'a99e65155f9ea6280b196335ef92a227c3f5cda56abd0b8d913de54dfdc6a085',
    'altscreen_config.sh': '4cbd6e990c38aa6993f670e65e55235808ee689a6edc7ea19cc3f2e9b7b66ab4',
}
ACTIONS = {
    'install': 'INSTALL CURSOR UPDATE',
    'restore': 'RESTORE TIMER FIX',
    'incident': 'COLLECT INCIDENT',
    'idle': 'RECORD IDLE (60 SEC)',
    'wired': 'RECORD WIRED (60 SEC)',
    'wireless-pairing': 'RECORD WIRELESS PAIRING (60 SEC)',
    'wireless-use': 'RECORD WIRELESS USE (60 SEC)',
    'status': 'CAPTURE STATUS',
}
SETTINGS = 'com/luka/carplay/settings/'
UPDATED_CLASSES = (
    SETTINGS + 'CarPlayMenuConfig', SETTINGS + 'CarPlaySettingsUi', SETTINGS + 'CarPlaySettingsSmm',
    'com/luka/carplay/cluster/ClusterStateController',
    'com/luka/carplay/routeguidance/BAPBridge', 'com/luka/carplay/routeguidance/ManeuverDistancePolicy',
)
GROUPED_SETTINGS = '2de56c0e4d87670fab4158792e1454aae045665253694aa1f2765eae65df4c70'
DISPLAY_SETTINGS = '52b4f978f96748e3f82bcfb0afa31cba6787ac02fe3bf8b691bf57b25460c4ee'



def menu_files():
    files = {}
    screen = ['screen "P1002 CarPlay" Customization']
    for action, title in ACTIONS.items():
        script = f'p1002-carplay-{action}.sh'
        screen.extend(('', 'script', f'    value sys 1 0x0100 "{MENU}/{script}"', f'    label "{title}"'))
        files[f'{CUSTOM}/scripts/{script}'] = (
            f'#!/bin/sh\nexec /bin/sh "{MENU}/p1002-carplay-action.sh" {action}\n'.encode('ascii'))
    files[f'{CUSTOM}/p1002-carplay.esd'] = ('\n'.join(screen) + '\n').encode('ascii')
    return files


def sha(data):
    return hashlib.sha256(data).hexdigest()


def crc_step(crc):
    for _ in range(8):
        high = crc & 0x80000000
        crc = (crc << 1) & 0xffffffff
        if high:
            crc ^= 0x04c11db7
    return crc


CRC_TABLE = tuple(crc_step(value << 24) for value in range(256))


def cksum(data):
    size = len(data)
    encoded_size = size.to_bytes((size.bit_length() + 7) // 8, 'little')
    crc = 0
    for part in (data, encoded_size):
        for byte in part:
            crc = ((crc << 8) & 0xffffffff) ^ CRC_TABLE[(crc >> 24) ^ byte]
    return f'{crc ^ 0xffffffff} {size}\n'.encode('ascii')


def write_zip(path, files):
    with ZipFile(path, 'w', ZIP_DEFLATED, compresslevel=9) as archive:
        for name, data in sorted(files.items()):
            entry = ZipInfo(name)
            entry.compress_type = ZIP_DEFLATED
            entry.external_attr = (0o100755 if name.endswith('.sh') else 0o100644) << 16
            archive.writestr(entry, data)


def build(args):
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='p1002-carplay-sd-', dir=args.output.parent) as temporary:
        work = Path(temporary)
        with ZipFile(args.cursor_sd) as archive:
            payload = {name: archive.read(f'payload/{name}') for name in REVIEWED}
        for name, data in payload.items():
            if sha(data) != REVIEWED[name]:
                raise ValueError(f'{name} differs from the reviewed cursor package')
        previous_sd = args.previous_sd or (TOOLS.parent / 'outputs/p1002-carplay-green-menu-20261206'
                                            / 'P1002-CarPlay-GreenMenu-SD.zip')
        with ZipFile(previous_sd) as archive:
            prior_trial = archive.read(f'{SD}/payload/gesture-trace.jar')
        if sha(prior_trial) != '8a7d65a30b7d2911688d0e739636c80eefad5509893e500bf191ce24070c8ef1':
            raise ValueError('The earlier flat-settings HMI differs from the reviewed trial')
        payload['previous-trial.jar'] = prior_trial
        grouped_sd = (TOOLS.parent / 'outputs/p1002-carplay-settings-20261206'
                      / 'P1002-CarPlay-Settings-SD.zip')
        with ZipFile(grouped_sd) as archive:
            grouped_trial = archive.read(f'{SD}/payload/gesture-trace.jar')
        if sha(grouped_trial) != GROUPED_SETTINGS:
            raise ValueError('The earlier grouped-settings HMI differs from the reviewed trial')
        payload['previous-settings.jar'] = grouped_trial
        display_sd = (TOOLS.parent / 'outputs/p1002-carplay-display-20261206'
                      / 'P1002-CarPlay-Display-SD.zip')
        with ZipFile(display_sd) as archive:
            display_trial = archive.read(f'{SD}/payload/gesture-trace.jar')
        if sha(display_trial) != DISPLAY_SETTINGS:
            raise ValueError('The earlier display HMI differs from the reviewed trial')
        payload['previous-display.jar'] = display_trial
        toolbox = TOOLS.parent / 'Toolbox/carplay_alt_screen'
        selected_helper = toolbox / 'mirror_display/release/altscreen_config.sh'
        payload['altscreen_config_display.sh'] = selected_helper.read_bytes()
        original = work / 'review.jar'
        original.write_bytes(payload['gesture-trace.jar'])
        source_root = toolbox / 'hmi/src'
        sources = [source_root / f'{name}.java' for name in UPDATED_CLASSES]
        classes = work / 'classes'
        classes.mkdir()
        stock = args.stock_jar or TOOLS.parent / 'outputs/p1002-lsd-backup-20261122/lsd.jar'
        stubs = [toolbox / 'hmi/stubs/de/audi/tghu/navi/app/cluster/BAPDistanceFormatter.java']
        run(ecj_command(args, sources + stubs, work / 'sources.txt', [original, stock], classes))
        with ZipFile(original) as archive:
            jar = {info.filename: archive.read(info) for info in archive.infolist() if not info.is_dir()}
        with ZipFile(BytesIO(prior_trial)) as archive:
            for name in (LOGGER, LOGGER[:-6] + '$1.class'):
                jar[name] = archive.read(name)
        for prefix in UPDATED_CLASSES:
            if f'{prefix}.class' not in jar:
                raise ValueError(f'The reviewed HMI is missing {prefix}')
            for name in tuple(jar):
                if name == f'{prefix}.class' or name.startswith(f'{prefix}$'):
                    del jar[name]
        for path in classes.rglob('*.class'):
            name = path.relative_to(classes).as_posix()
            if not any(name == f'{prefix}.class' or name.startswith(f'{prefix}$') for prefix in UPDATED_CLASSES):
                continue
            data = path.read_bytes()
            if data[:4] != b'\xca\xfe\xba\xbe' or data[6:8] != b'\x00\x2e':
                raise ValueError(f'{name} must target Java 1.2')
            jar[name] = data
        updated = work / 'updated.jar'
        write_zip(updated, jar)
        payload['gesture-trace.jar'] = updated.read_bytes()
        probe = work / 'p1002_usage_probe'
        build_probe(args.zig.resolve(), args.qnx_sysroot.resolve(), probe.resolve())
        files = {
            f'{SD}/P1002-SD-V1': b'MHI2Q_CN_AUG22_P1002\n',
            f'{SD}/COLLECT.sh': (TOOLS / 'collect_carplay_usage.sh').read_bytes(),
            f'{SD}/incident.sh': (SOURCES / 'incident.sh').read_bytes(),
            f'{SD}/CURSOR.sh': (SOURCES / 'CURSOR.sh').read_bytes(),
            f'{SD}/INSTALL.sh': b'#!/bin/sh\nset -u\nhere=${0%/*}\n[ "$here" != "$0" ] || here=.\nexec /bin/sh "$here/CURSOR.sh" install\n',
            f'{SD}/RESTORE.sh': b'#!/bin/sh\nset -u\nhere=${0%/*}\n[ "$here" != "$0" ] || here=.\nexec /bin/sh "$here/CURSOR.sh" restore\n',
            f'{SD}/RESTORE-GREEN-MENU.sh': (SOURCES / 'RESTORE-GREEN-MENU.sh').read_bytes(),
            f'{SD}/README.txt': (SOURCES / 'README.txt').read_bytes(),
            f'{SD}/p1002_usage_probe': probe.read_bytes(),
            f'{CUSTOM}/scripts/p1002-carplay-action.sh': (SOURCES / 'menu-action.sh').read_bytes(),
        }
        for name, data in payload.items():
            files[f'{SD}/payload/{name}'] = data
            files[f'{SD}/payload/{name}.cksum'] = cksum(data)
        files.update(menu_files())
        files[f'{SD}/SHA256SUMS.txt'] = ''.join(f'{sha(data)}  {name}\n' for name, data in sorted(files.items())).encode('ascii')
        staged = work / args.output.name
        write_zip(staged, files)
        with ZipFile(staged) as archive:
            if archive.testzip() is not None or any(archive.read(name) != data for name, data in files.items()):
                raise ValueError('SD archive readback failed')
        staged.replace(args.output)
    print(f'{args.output} ({len(files)} files, SHA-256 {sha(args.output.read_bytes())})')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('cursor-sd', 'output', 'ecj', 'jdk8', 'zig', 'qnx-sysroot'):
        parser.add_argument(f'--{name}', required=True, type=Path)
    parser.add_argument('--ecj-java', type=Path)
    parser.add_argument('--stock-jar', type=Path)
    parser.add_argument('--previous-sd', type=Path)
    parser.add_argument('--distro', default='Ubuntu')
    build(parser.parse_args())
