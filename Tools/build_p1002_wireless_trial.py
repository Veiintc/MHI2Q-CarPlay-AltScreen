"""Build a per-vehicle P1002 wireless trial from verified payload and live backups."""
import argparse
from hashlib import sha256
import importlib.util
import json
from pathlib import Path
import plistlib
import shlex

from stage_p1002_wireless_launchers import reroute, launchers
from link_p1002_qnx_runtime import audit_native_elf


ROOT = Path(__file__).resolve().parents[1]
BASE = ROOT / 'outputs/p1002-wireless-native-baseline'
LIVE = ROOT / 'outputs/p1002-wireless-live-20261205'
RUNTIME = '/mnt/app/root/p1002-wireless'
INSTALLER_HASH = '2415e904cdbfbd963e193ed4884aa35756dca8dcfba317fde3c53b5730479d81'
BT_LOOPBACK_GUARD_IMAGE = '62f9dde094704301331169cda82b0b9d310dd69d08a9130ef14df71da8a7356e'


def digest(data):
    return sha256(data).hexdigest()


def load_source(name):
    path = LIVE / 'review-source' / name
    spec = importlib.util.spec_from_file_location(path.stem, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def installer(source):
    if digest(source) != INSTALLER_HASH:
        raise ValueError('Installer source differs from the reviewed upstream input')
    text = source.decode().replace('/mnt/app/root/hooks', RUNTIME)
    text = text.replace('export PATH\n', 'export PATH\nOPENSSL_CONF=/dev/null\nexport OPENSSL_CONF\n', 1)
    text = text.replace(
        'integration/carplay_startup.sh ' + RUNTIME + '/carplay_startup.sh reference/carplay_startup.sh 755',
        'integration/smartphone_integrator.json /mnt/system/etc/eso/production/smartphone_integrator.json reference/smartphone_integrator.json 644')
    anchor = 'integration/wireless_dio_supervisor.sh ' + RUNTIME + '/wireless_dio_supervisor.sh 755'
    additions = '\n'.join('integration/' + name + ' ' + RUNTIME + '/' + name + ' 755' for name in
                          ('carplay_startup.sh', 'p1002_wired_launcher.sh', 'start_p1002_wireless.sh', 'wireless_wifi_sync.sh', 'wireless_si_runtime.sh'))
    additions += '\nbin/si_control_client ' + RUNTIME + '/si_control_client 755'
    assert text.count(anchor) == 1
    text = text.replace(anchor, anchor + '\n' + additions)
    text = text.replace('[ -d "${path%/*}" ] && [ -f "$STAGE/$1" ] || return 1',
                        '[ -f "$STAGE/$1" ] || return 1\n    case "$2" in ' + RUNTIME + '/*) ;; *) return 1;; esac')
    text = text.replace('    temporary=${path%/*}/.mhi2q-stock210-new.$$','    mkdir -p "${path%/*}" || return 1\n    temporary=${path%/*}/.mhi2q-stock210-new.$$')
    text = text.replace('    [ "$LOCK_HELD" = 0 ] || rmdir',
                        '    if [ -z "$TARGET_ROOT" ] && [ "$WRITABLE" = 1 ]; then\n'
                        '        sync\n'
                        '        mount -ur /mnt/app || { echo READ_ONLY_REMOUNT_FAILED >&2; code=1; }\n'
                        '        mount -ur /mnt/system || { echo READ_ONLY_REMOUNT_FAILED >&2; code=1; }\n'
                        '    fi\n    [ "$LOCK_HELD" = 0 ] || rmdir')
    text = text.replace('LOCK_HELD=0\nINSTALLING=0', 'LOCK_HELD=0\nINSTALLING=0\nWRITABLE=0')
    text = text.replace('prepare_writable() {\n', 'prepare_writable() {\n    WRITABLE=1\n')
    assert '/mnt/app/root/hooks' not in text
    assert 'reference/carplay_startup.sh' not in text
    return text.encode()


def build(output, upstream_installer, linked_runtime=None, bluetooth_image=None):
    if output.exists():
        raise FileExistsError(output)
    manifest = json.loads((BASE / 'wireless-payload/payload-manifest.json').read_text())
    files = {}
    for relative, expected in manifest['files'].items():
        data = (BASE / 'wireless-payload' / relative).read_bytes()
        if digest(data) != expected:
            raise ValueError('Payload fingerprint differs: ' + relative)
        folder, name = relative.split('/', 1)
        destination = 'bin/btstack' if folder == 'bin' else ('integration/' if folder == 'integration' else 'lib/' if name.endswith('.so') else 'bin/') + name
        files[destination] = data
    if bluetooth_image is not None:
        data = bluetooth_image.read_bytes()
        if digest(data) != BT_LOOPBACK_GUARD_IMAGE:
            raise ValueError('Bluetooth image differs from the reviewed P1002 loopback guard build')
        files['bin/btstack'] = data
    original = (LIVE / 'smartphone_integrator.json').read_bytes()
    updated, preload, _ = reroute(original)
    files['reference/smartphone_integrator.json'] = original
    files['integration/smartphone_integrator.json'] = updated
    files['reference/btstack'] = (LIVE / 'btstack').read_bytes()
    for name, script in launchers(preload).items():
        files['integration/' + name] = script.encode('ascii')
    firewall = load_source('wireless__firewall__build_offline.py')
    for name in ('pf.conf', 'pf.ecm0.conf', 'pf.mlan0.conf', 'pf.ppp0.conf'):
        data = (LIVE / 'current-baseline/mnt/system/etc' / name).read_bytes()
        text = data.decode()
        if text.count(firewall.ANCHOR) != 1 or text.count('wlan_if    = "uap0"') != 1:
            raise ValueError('Unrecognized live firewall layout: ' + name)
        changed = text.replace(firewall.ANCHOR, firewall.RULES + firewall.ANCHOR).encode()
        if changed.replace(firewall.RULES.encode(), b'', 1) != data:
            raise ValueError('Firewall changed outside the added WLAN rules')
        files['reference/' + name] = data
        files['pf/' + name] = changed
    ap = load_source('wireless__integration__hu_ap_config.py').read_ap(LIVE / 'private')
    identity = plistlib.loads((LIVE / 'private/wired-info-response.bin').read_bytes())
    if identity['sourceVersion'] != '210.81' or len(identity['bluetoothIDs']) != 1:
        raise ValueError('Unexpected live wired receiver identity')
    bt = identity['bluetoothIDs'][0]
    ap.update({'MHI2Q_CP_BT_MAC': bt, 'MHI2Q_CP_DEVICE_ID': identity['deviceID'],
               'MHI2Q_CP_MODEL': identity['model'], 'MHI2Q_CP_SERIAL': 'P1002-' + bt.replace(':', ''),
               'MHI2Q_CP_HARDWARE': 'MHI2Q', 'MHI2Q_CP_RECEIVER': 'stock210',
               'MHI2Q_CP_SOURCE_VERSION': '210.81', 'MHI2Q_CP_AIRPLAY_PORT': '5000',
               'MHI2Q_CP_WIRELESS_PAIRING': '1', 'MHI2Q_CP_WIRELESS_MEDIA': '1',
               'MHI2Q_CP_WIRELESS_HOOK': RUNTIME + '/libcarplay_wireless_stock210.so',
               'MHI2Q_CP_WIRELESS_APAC': RUNTIME + '/libcarplay_wireless_apac.so',
               'MHI2Q_CP_PAIRING_DIR': '/mnt/persist/mhi2q-carplay/pairing',
               'MHI2Q_CP_IE_INDEX': '0', 'MHI2Q_CP_IE_MONITOR_SECONDS': '0',
               'MHI2Q_CP_MFI_PATH': '/dev/i2c8', 'MHI2Q_CP_MFI_ADDR': '17',
               'MHI2Q_REQUIRE_BRIDGE_QUIESCE': '1', 'OWNER_FILE': '/mnt/persist/.mhi2q_dio_generation'})
    files['integration/wireless_carplay.env'] = ''.join('export ' + key + '=' + shlex.quote(value) + '\n' for key, value in ap.items()).encode()
    dependencies = json.loads((LIVE / 'current-dependencies.json').read_text())
    for name in ('dio_manager', 'libairplay.so'):
        path = '/mnt/app/eso/' + ('bin/apps/' if name == 'dio_manager' else 'lib/') + name
        dependencies[path] = {'sha256': digest((LIVE / name).read_bytes())}
    files['untouched.txt'] = ''.join(f'{value["sha256"]} {path}\n' for path, value in dependencies.items() if '/pf' not in path).encode()
    files['baseline-status.txt'] = b'verified\n'
    files['integration/install_p1002_trial.sh'] = installer(upstream_installer.read_bytes())
    runtime_receipt = None
    if linked_runtime:
        report_path = linked_runtime / 'link-report.json'
        report = json.loads(report_path.read_text())
        for name, expected in report['artifacts'].items():
            if audit_native_elf(linked_runtime / name, name.endswith('.so')) != expected:
                raise ValueError('Runtime ELF differs from its link receipt: ' + name)
            installed_name = 'wireless_dio_supervisor_bin' if name == 'wireless_dio_supervisor' else name
            folder = 'lib/' if name.endswith('.so') else 'bin/'
            files[folder + installed_name] = (linked_runtime / name).read_bytes()
        runtime_receipt = digest(report_path.read_bytes())
    for name, action in (('PREFLIGHT.sh', 'preflight'), ('INSTALL.sh', 'install'), ('RESTORE.sh', 'rollback')):
        files[name] = ('#!/bin/sh\nset -eu\ncase "$0" in */*) HERE=${0%/*} ;; *) HERE=. ;; esac\n'
                       'export MHI2Q_STAGE="$HERE" MHI2Q_ENABLE_HU_INSTALL=1\n'
                       'exec /bin/sh "$HERE/integration/install_p1002_trial.sh" ' + action + '\n').encode()
    files['START.sh'] = ('#!/bin/sh\nset -eu\nexec /bin/sh ' + RUNTIME + '/start_p1002_wireless.sh\n').encode()
    files['README.txt'] = ('''P1002 native wireless CarPlay vehicle trial

This kit contains this vehicle's hotspot configuration. Keep it with the vehicle.
Extract to P1002-Wireless-Trial on the SD card.

Run /bin/sh /net/mmx/fs/sda0/P1002-Wireless-Trial/PREFLIGHT.sh first.
After a successful preflight, run INSTALL.sh from the same directory.
The installer stages the P1002 Bluetooth graft, wireless runtime, WLAN firewall
rules and the verified Smartphone Integrator launcher update. It retains backups.
After the verified install, manually restart MMI while parked.

For the first wireless test, disconnect the iPhone USB cable, then run START.sh
through the SSH session and retain its output. Pair the iPhone over Bluetooth
and accept its CarPlay prompt. Keep the trial output for the first failing stage.
START.sh runs in the foreground, with graceful shutdown handled by the runtime.

Stop the trial runtime before running RESTORE.sh. RESTORE restores the exact
pre-install Bluetooth, PF and SI files. Restart MMI after a completed restore.
Retain this kit and the backups until wireless and wired fallback have been tested.

The native receiver and Bluetooth addresses were read from this vehicle.
The iAP2 serial is a stable local identifier derived from the Bluetooth address.
Hardware is labelled MHI2Q. MFi uses /dev/i2c8 at address 17.
Physical wireless pairing, media, audio and reconnect remain to be verified.
''').encode('ascii')
    files['LICENSE'] = (BASE / 'qnx-runtime-source/LICENSE').read_bytes()
    files['NOTICE.md'] = (BASE / 'qnx-runtime-source/NOTICE.md').read_bytes()
    summary = {'target': 'MHI2Q_CN_AUG22_P1002', 'physical_pairing_verified': False,
               'runtime_override_link_report_sha256': runtime_receipt,
               'serial_policy': 'stable locally derived identifier using the verified Bluetooth address',
               'hardware_label': 'MHI2Q platform label',
               'files': {name: {'bytes': len(data), 'sha256': digest(data)} for name, data in files.items()}}
    files['manifest.json'] = (json.dumps(summary, indent=2) + '\n').encode()
    files['checksums.txt'] = ''.join(digest(data) + ' ' + name + '\n' for name, data in sorted(files.items())).encode()
    output.mkdir(parents=True)
    for name, data in files.items():
        destination = output / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        destination.write_bytes(data)
    (output / 'integration/wireless_carplay.env').chmod(0o600)
    print('P1002 trial assembled:', len(files), 'files')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--upstream-installer', type=Path, required=True)
    parser.add_argument('--linked-runtime', type=Path)
    parser.add_argument('--bluetooth-image', type=Path)
    args = parser.parse_args()
    build(args.output, args.upstream_installer, args.linked_runtime, args.bluetooth_image)
