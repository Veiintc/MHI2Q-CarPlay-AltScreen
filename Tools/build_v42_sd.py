#!/usr/bin/env python3
"""Build the CarPlay AltScreen V4.2 Update Toolbox SD release from verified builds."""

import argparse
import hashlib
import json
from pathlib import Path, PurePosixPath
import shutil
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

from build_v41_port import cksum, elf_check

ROOT = Path(__file__).resolve().parents[1]
ASSETS = ROOT / 'Tools/v42-sd'
BASE = 'Toolbox/carplay_alt_screen/'
INTEGRATION = BASE + 'integration/'
HMI_RUNTIME_INFO = INTEGRATION + 'hmi-build-info.txt'
PROJECT = 'mnt/app/root/carplay-altscreen/'
HMI = 'mnt/app/eso/hmi/lsd/jars/carplay_hook.jar'
STARTUP = 'mnt/system/etc/boot/startup.sh'
AIRPLAY = 'mnt/app/eso/lib/libairplay.so'
BTSTACK_BACKUP = 'mnt/app/eso/bin/apps/btstack.stock210-prev'
MENU = 'Toolbox/GEM/mqb-carplayAltScreen.esd'
DEVICE_MENU = 'mnt/app/eso/hmi/engdefs/mqb-carplayAltScreen.esd'
AUTOSTART = PROJECT + 'state/basevideo3.enabled'
LABEL = 'V4.2 Integrated'
CORE = {
    HMI: ('hmi/carplay_hook-basevideo3.jar', '644'),
    PROJECT + 'lib/libcarplay_altscreen.so': ('universal/libcarplay_altscreen.so', '755'),
    PROJECT + 'lib/libcarplay_rgi_meta.so': ('rgi_meta/libcarplay_rgi_meta.so', '755'),
    PROJECT + 'bin/mirror/carplay-alt111-mirror-display': ('mirror_display/release/carplay-alt111-mirror-display', '755'),
    PROJECT + 'bin/rgi/maneuver_render': ('rgi_renderer/release/maneuver_render', '755'),
}
MENU_ACTIONS = {
    'check': ('CHECK SD AND VEHICLE', 'preflight'),
    'install': ('INSTALL', 'install'),
    'restore': ('RESTORE ORIGINAL', 'restore'),
    'incident': ('COLLECT INCIDENT', 'incident'),
    'usage': ('COLLECT WIRELESS USAGE', 'usage'),
}


def hash_file(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def write(path, text):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding='utf-8', newline='\n')


def copy(source, destination):
    destination.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(source, destination)


def check_toolbox_reference(base_zip):
    with ZipFile(base_zip) as archive:
        menu = archive.read('Toolbox/GEM/mqb-main.esd')
        updater = archive.read('Toolbox/scripts/update_toolbox.sh')
    if (b'"Update Toolbox"' not in menu or b'/scripts/mqb/update_toolbox.sh' not in menu or
            any(pattern not in updater for pattern in (
                b'/Toolbox/scripts/* /eso/hmi/engdefs/scripts/mqb',
                b'/Toolbox/GEM/*.esd /eso/hmi/engdefs',
            ))):
        raise ValueError('Reference Update Toolbox layout differs from the expected layout')


def extract_reference(base_zip, card):
    with ZipFile(base_zip) as archive:
        for member in archive.infolist():
            name = PurePosixPath(member.filename)
            if name.is_absolute() or '..' in name.parts or any(':' in part or '\\' in part for part in name.parts):
                raise ValueError(f'Invalid reference path: {member.filename}')
            destination = card / name
            if member.is_dir():
                destination.mkdir(parents=True, exist_ok=True)
                continue
            destination.parent.mkdir(parents=True, exist_ok=True)
            data = archive.read(member)
            alt_script = name.parent.as_posix() == 'Toolbox/scripts' and (
                name.name.startswith('altscreen_') or '_mmi_cockpit_' in name.name)
            if name.suffix in ('.sh', '.awk') and (alt_script or member.filename.startswith(BASE)):
                data = data.replace(b'\r\n', b'\n')
            destination.write_bytes(data)
        return set(archive.namelist())


def add_support_files(card):
    mirror = 'mirror_display/release/'
    for source in sorted((ROOT / BASE / mirror).glob('altscreen_config*.sh')):
        copy(source, card / BASE / mirror / source.name)
    for relative in (mirror + 'BUILD_INFO.txt', mirror + 'LICENSE.MMI-MIRROR',
                     'rgi_renderer/release/BUILD_INFO.txt'):
        copy(ROOT / BASE / relative, card / BASE / relative)


def check_hmi(path):
    digest = hash_file(path)
    receipt = json.loads(path.with_suffix('.merge.json').read_text(encoding='utf-8'))
    with ZipFile(path) as jar:
        classes = [name for name in jar.namelist() if name.endswith('.class')]
        if (receipt['merged_sha256'] != digest or not classes or
                len(classes) != receipt['merged_class_count'] or
                len(set(classes)) != len(classes) or
                any(not jar.read(name).startswith(b'\xca\xfe\xba\xbe\x00\x00\x00\x2e') for name in classes)):
            raise ValueError(f'Unexpected HMI merge or class format: {path}')
    return {'sha256': digest, 'bytes': path.stat().st_size, 'class_major': 46}


def add_core(build, card):
    export_maps = {
        'libcarplay_altscreen.so': ROOT / BASE / 'src/libcarplay_altscreen.map',
        'libcarplay_rgi_meta.so': ROOT / BASE / 'rgi_native/src/carplay_hook.exports.map',
    }
    payload = {}
    report = {}
    for device, (relative, mode) in CORE.items():
        source = build / Path(relative).name
        target = BASE + relative
        result = check_hmi(source) if device == HMI else elf_check(source, export_maps.get(source.name))
        result['posix_cksum'] = cksum(source.read_bytes())
        result['file'] = target
        report[device] = result
        copy(source, card / target)
        payload[device] = (result['sha256'], mode, target)
    for helper in sorted((ROOT / BASE / 'mirror_display/release').glob('altscreen_config*.sh')):
        relative = helper.relative_to(ROOT).as_posix()
        payload[PROJECT + 'bin/mirror/' + helper.name] = (hash_file(card / relative), '755', relative)
    kinds = {'hmi': HMI, 'universal': next(p for p in CORE if p.endswith('libcarplay_altscreen.so')),
             'rgi_meta': next(p for p in CORE if p.endswith('libcarplay_rgi_meta.so')),
             'mirror_display/release': next(p for p in CORE if p.endswith('carplay-alt111-mirror-display')),
             'rgi_renderer/release': next(p for p in CORE if p.endswith('maneuver_render'))}
    for folder, device in kinds.items():
        detail = report[device]
        artifact = Path(detail['file']).name
        metadata = (card / BASE / folder / 'BUILD_INFO.txt')
        original = metadata.read_text(encoding='utf-8') if metadata.exists() else ''
        keys = {'release': LABEL, 'component': Path(folder).parts[0], 'origin': 'LOCAL_SOURCE_REBUILD',
                'vehicle_validation': 'PENDING', 'binary_sha256': detail['sha256'],
                'binary_cksum': detail['posix_cksum'], 'binary_size': detail['bytes']}
        if device == HMI:
            keys.update(jar_size=detail['bytes'], jar_cksum=detail['posix_cksum'],
                        jar_sha256=detail['sha256'], class_major=46)
        filtered = ''.join(line + '\n' for line in original.splitlines() if line.split('=', 1)[0] not in keys)
        updates = ''.join(f'{key}={value}\n' for key, value in keys.items())
        if device == HMI:
            # The existing runtime receipt stays compatible with earlier integrated builds.
            write(card / HMI_RUNTIME_INFO, updates)
        write(metadata, updates + filtered)
        if folder != 'hmi':
            checksum_dir = card / BASE / folder
            write(checksum_dir / 'SHA256SUMS', ''.join(f'{hash_file(path)}  {path.name}\n' for path in
                  sorted(checksum_dir.iterdir()) if path.is_file() and path.name != 'SHA256SUMS'))
        assert hash_file(metadata.parent / artifact) == detail['sha256']
    return payload, report


def merge_wireless(releases, card):
    before = {}
    state = {}
    payload = {}
    states = {}
    for label, directory in zip(('r1', 'r2', 'r3'), releases, strict=True):
        for row in (directory / 'vehicle-checks.txt').read_text().splitlines():
            expected, location = row.split()
            if state.setdefault(location, expected) != expected:
                raise ValueError(f'{label} guard differs from its predecessor at {location}')
            before.setdefault(location, expected)
        for row in (directory / 'file-map.txt').read_text().splitlines():
            new, old, mode, location = row.split()
            if state.get(location, old) != old:
                raise ValueError(f'{label} update differs from its predecessor at {location}')
            before.setdefault(location, old)
            source = directory / 'payload' / location
            if hash_file(source) != new:
                raise ValueError(f'{label} payload mismatch at {location}')
            state[location] = new
            destination = INTEGRATION + 'payload/' + location
            payload[location] = (new, mode, destination, source)
        states[label] = state.copy()
    profiles = {label: before | state for label, state in states.items()}
    profiles['wired'] = before
    for _, _, destination, source in payload.values():
        copy(source, card / destination)
    return profiles, {location: entry[:3] for location, entry in payload.items()}


def add_wireless_policy(source, card, wireless):
    device = 'mnt/app/root/hooks/libcarplay_hook_v41_alt111.so'
    marker = 'mnt/app/root/hooks/bluetooth-handoff-policy'
    data = source.read_bytes()
    destination = wireless[device][2]
    result = elf_check(source, shared=True, extra_needed=('libbacktrace.so.1',))
    baseline = elf_check(card / destination, shared=True, extra_needed=('libbacktrace.so.1',))
    if any(result[name] != baseline[name] for name in ('exports', 'needed')):
        raise ValueError('Wireless hook public ABI differs from the r3 baseline')
    if any(token not in data for token in (b'connection.disconnect_bluetooth=', b'cursor-pinch',
                                          b'wireless_session_setup', b'wireless_alt111_process_frames')):
        raise ValueError('Wireless hook is missing Bluetooth handoff, cursor or Private111 support')
    copy(source, card / destination)
    wireless[device] = (result['sha256'], '755', destination)
    destination = INTEGRATION + 'payload/' + marker
    write(card / destination, '1\n')
    wireless[marker] = (hash_file(card / destination), '644', destination)
    return result


def add_installer(card, profiles, payload, legacy_layout, previous_profile):
    home = card / INTEGRATION
    write(home / 'TOOLBOX-SD', 'CarPlay AltScreen V4.2 Update Toolbox\n')
    copy(ASSETS / 'transaction.sh', home / 'transaction.sh')
    # The installed mount helper requires this file on the SD before syncing the menu.
    for script in ('update_toolbox.sh', 'util_mountsd.sh'):
        copy(ASSETS / script, card / 'Toolbox/scripts' / script)
    launcher = (ASSETS / 'green-menu-launcher.sh').read_text(encoding='utf-8')
    original_menu = (card / MENU).read_text(encoding='utf-8').rstrip()
    menu = original_menu.replace('label   "Version: V4.2"', f'label   "Version: {LABEL}"', 1)
    if menu == original_menu:
        raise ValueError('The reference AltScreen menu has no matching V4.2 version label')
    for script in ('install_mmi_cockpit_carplay.sh', 'stop_mmi_cockpit_carplay_test.sh',
                   'altscreen_console.sh', 'altscreen_sd_writable.sh'):
        copy(ROOT / 'Toolbox/scripts' / script, card / 'Toolbox/scripts' / script)
    entries = [menu, '']
    for key, (label, action) in MENU_ACTIONS.items():
        name = f'altscreen_v42_toolbox_{key}.sh'
        write(card / 'Toolbox/scripts' / name, launcher.replace('@ACTION@', action))
        if key not in ('install', 'restore'):
            entries.extend(('script', f'   value   sys 1 0x0100 "/eso/hmi/engdefs/scripts/mqb/{name}"',
                            f'   label   "{label}"', ''))
    write(card / MENU, '\n'.join(entries))
    payload[PROJECT + 'state/hmi-build-info.txt'] = (hash_file(card / HMI_RUNTIME_INFO), '644', HMI_RUNTIME_INFO)

    if legacy_layout:
        names = legacy_layout.read_text(encoding='utf-8').split()
        if len(names) != 3 or any(not name.replace('.', '').replace('-', '').replace('_', '').isalnum()
                                  or '/' in name or '..' in name for name in names):
            raise ValueError('Invalid legacy lock, snapshot or launcher prefix')
        write(home / 'legacy-layout.txt', ' '.join(names) + '\n')
    if previous_profile:
        previous = previous_profile.read_text(encoding='utf-8').splitlines()
        # Update Toolbox has already replaced this screen before INSTALL runs.
        profiles['previous-integrated'] = {location: digest for digest, location in
                                           map(str.split, previous) if location != DEVICE_MENU}
    stock = profiles['wired']
    profiles['installed'] = {path: stock[path] for path in (AIRPLAY, STARTUP, BTSTACK_BACKUP)} | {
        location: entry[0] for location, entry in payload.items()}
    profiles['installed-from-stock'] = {path: digest for path, digest in profiles['installed'].items()
                                        if path not in (STARTUP, BTSTACK_BACKUP)} | {STARTUP: 'altscreen-autostart'}
    for label, checks in profiles.items():
        checks[AUTOSTART] = 'present'
        write(home / 'profiles' / f'{label}.txt', ''.join(f'{sha} {location}\n' for location, sha in sorted(checks.items())))
    stock_profile = ASSETS / 'stock-clean.txt'
    copy(stock_profile, home / 'profiles/stock-clean.txt')
    priority = ['installed', 'installed-from-stock'] + list(reversed([
        name for name in profiles if name not in ('installed', 'installed-from-stock', 'wired')])) + ['wired', 'stock-clean']
    write(home / 'profiles' / 'order.txt', ''.join(f'{name}\n' for name in priority))
    # Retain the existing write order for runtime files and boot entry points.
    write(home / 'files.txt', ''.join(f'{new} {mode} {location} {source}\n'
          for location, (new, mode, source) in payload.items()))


def build(args):
    check_toolbox_reference(args.distribution)
    card = args.output / 'SD'
    card.mkdir(parents=True, exist_ok=False)
    reference_entries = extract_reference(args.distribution, card)
    add_support_files(card)
    core, report = add_core(args.build, card)
    profiles, wireless = merge_wireless((args.r1, args.r2, args.r3), card)
    report['mnt/app/root/hooks/libcarplay_hook_v41_alt111.so'] = add_wireless_policy(args.wireless_hook, card, wireless)
    add_installer(card, profiles, wireless | core, args.legacy_layout, args.previous_profile)
    home = card / INTEGRATION
    for name in ('LICENSE.LuKa', 'LICENSE.Opus'):
        copy(args.r1 / name, home / name)
    copy(args.usage_probe, home / 'carplay_usage_probe')
    copy(ROOT / 'Tools/collect_carplay_usage.sh', home / 'COLLECT.sh')
    copy(args.incident_script, home / 'incident.sh')
    copy(ASSETS / 'README.md', card / 'README.md')
    write(home / 'RELEASE.json', json.dumps({'name': LABEL, 'compatibility': 'SHA-256 profiles of vehicle files',
          'vehicle_validation': 'PENDING',
          'installation_entry': 'MQBCoding > Update Toolbox', 'reference_toolbox_archive_sha256': hash_file(args.distribution), 'components': report}, indent=2) + '\n')
    manifest = card / 'SHA256SUMS-SD.txt'
    sums = sorted(path for path in card.rglob('*') if path.is_file() and path != manifest)
    write(manifest, ''.join(f'{hash_file(path)}  {path.relative_to(card).as_posix()}\n' for path in sums))
    archive = args.output / 'CarPlay-AltScreen-V4.2-UpdateToolbox-SD.zip'
    executable = {BASE + name for name, mode in CORE.values() if mode == '755'}
    executable.update(source for _, mode, source in wireless.values() if mode == '755')
    executable.add(INTEGRATION + 'carplay_usage_probe')
    with ZipFile(archive, 'w', ZIP_DEFLATED, compresslevel=9) as output:
        for name in sorted(entry for entry in reference_entries if entry.endswith('/')):
            output.mkdir(name)
        for path in sorted([*sums, manifest]):
            name = path.relative_to(card).as_posix()
            info = ZipInfo(name)
            info.compress_type = ZIP_DEFLATED
            info.external_attr = (0o100755 if path.suffix == '.sh' or name in executable else 0o100644) << 16
            output.writestr(info, path.read_bytes(), compresslevel=9)
    with ZipFile(archive) as zipped:
        entries = zipped.namelist()
        packed = set(entries)
        if len(entries) != len(packed):
            raise ValueError('The release ZIP has duplicate paths')
        if not reference_entries <= packed or {name.split('/')[0] for name in packed} != {
                name.split('/')[0] for name in reference_entries}:
            raise ValueError('The release layout no longer matches the reference SD layout')
        if zipped.testzip() is not None:
            raise ValueError('The release ZIP failed CRC verification')
        for line in zipped.read('SHA256SUMS-SD.txt').decode().splitlines():
            expected, name = line.split('  ', 1)
            if hashlib.sha256(zipped.read(name)).hexdigest() != expected:
                raise ValueError(f'ZIP file failed readback: {name}')
    print(f'{archive}\nSHA-256 {hash_file(archive)}')


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    for name in ('distribution', 'build', 'r1', 'r2', 'r3', 'wireless-hook', 'usage-probe', 'incident-script', 'output'):
        cli.add_argument('--' + name, type=Path, required=True)
    cli.add_argument('--legacy-layout', type=Path)
    cli.add_argument('--previous-profile', type=Path)
    build(cli.parse_args())
