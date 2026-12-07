# Build the reversible P1002 SI SD trial for the verified v7 installation.
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import tempfile
import zipfile

from build_p1002_receiver_profile import pinned_bytes
from build_p1002_si_candidate import P1002, ROOT, STOCK
from link_p1002_qnx_runtime import audit_native_elf
from stage_p1002_wireless_launchers import RUNTIME, launchers, reroute


OUTPUTS = ROOT / 'outputs'
V7 = OUTPUTS / 'p1002-wireless-trial-20261205-v7'
SI = OUTPUTS / 'p1002-wireless-si-stage2'
DIO = OUTPUTS / 'p1002-wireless-si-dio-linked'
SI_EXE = '/mnt/app/eso/bin/apps/smartphone_integrator'
DEPS = {
    '/mnt/system/etc/eso/production/smartphone_integrator.json': '374b8d41fbd078e6e71e25823ca446eb3b337674265ba0a4666e8379fa9d41ef',
    f'{RUNTIME}/wireless_si_runtime.sh': 'f32331d97b91aadd73beddee69403a598e4baf23a81c9a7ed7192631acc03c7e',
}
BASE_INSTALLER = 'e1bd28a4beceea29fa8c1f0ec36d0b08b389a1dc88da736f82a4557df6d64a79'
SD_DIR = 'P1002-Wireless-SI-Trial-r2'


def sha(data):
    return hashlib.sha256(data).hexdigest()


def installer():
    text = pinned_bytes(V7 / 'integration/install_p1002_trial.sh', BASE_INSTALLER).decode('ascii')
    maps = [f'''payload/libdio_receiver_bridge.so {RUNTIME}/libdio_receiver_bridge.so reference/libdio_receiver_bridge.so 755
payload/p1002_wired_launcher.sh {RUNTIME}/p1002_wired_launcher.sh reference/p1002_wired_launcher.sh 755
payload/si_startup {SI_EXE} reference/smartphone_integrator 755''',
            f'''payload/smartphone_integrator {RUNTIME}/si/smartphone_integrator 755
payload/libsi_adapter.so {RUNTIME}/si/libsi_adapter.so 755''']
    replacements = iter(maps)
    text, count = re.subn(r"(?<=done <<'MAP'\n).*?(?=\nMAP)", lambda _: next(replacements), text, flags=re.S)
    if count != len(maps):
        raise ValueError('v7 installer map changed')
    start = text.index('check_config() {')
    end = text.index('check_pending() {', start)
    text = text[:start] + text[end:]
    text = text.replace('    check_config\n', '')
    preflight_site = '    if [ "$ACTION" = preflight ]; then'
    if text.count(preflight_site) != 1:
        raise ValueError('v7 installer preflight changed')
    text = text.replace(preflight_site, '''    if [ -z "$TARGET_ROOT" ]; then
        LD_LIBRARY_PATH="/mnt/app/eso/lib${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}" \\
        LD_BIND_NOW=1 LD_PRELOAD="$STAGE/payload/libsi_adapter.so" \\
            "$STAGE/payload/si_startup" --check-providers || {
                fail 'QNX provider check failed'; exit 1;
            }
    fi
''' + preflight_site)
    text = text.replace('mount -uw /mnt/app && mount -uw /mnt/system', 'mount -uw /mnt/app')
    text = text.replace('        mount -ur /mnt/system || { echo READ_ONLY_REMOUNT_FAILED >&2; code=1; }\n', '')
    text = text.replace('"$STAGE/bin/dio_owner_exec" --check-locks', '"$(dest ' + RUNTIME + '/dio_owner_exec)" --check-locks')
    text = text.replace('stock210 test:', 'P1002 SI trial:').replace('install_stock210_test.sh', 'install_si_trial.sh')
    return text.replace('activate manually after a clean Bluetooth restart', 'reboot MMI, then run START.sh').encode('ascii')


def native_binary(zig, sdk, working, name, extra_libraries=(), *, source=None, defines=()):
    source = source or ROOT / 'Tools' / f'{name}.c'
    obj, binary = working / f'{name}.o', working / name
    options = ['-target', 'arm-freestanding-eabi', '-mcpu=cortex_a9', '-mfloat-abi=softfp', '-marm',
               '-D__QNX__', '-D__QNXNTO__', '-D__ARM__', '-D__unix__', '-D__unix', '-D_QNX_SOURCE',
               '-D__LITTLEENDIAN__', '-isystem', sdk / 'usr/include', '-Os', '-Wall', '-Wextra', '-Werror',
               '-fno-stack-protector', '-fno-builtin']
    subprocess.run([zig, 'cc', *options, *defines, '-c', source, '-o', obj], check=True, timeout=45)
    lib = sdk / 'armle-v7/lib'
    subprocess.run([zig, 'ld.lld', '-m', 'armelf', '--hash-style=sysv', '--no-undefined', '-z', 'norelro',
                    '-z', 'max-page-size=4096', '--dynamic-linker', '/usr/lib/ldqnx.so.2', '--image-base=0x100000',
                    '-e', '_start', '--init', '_init', '--fini', '_fini', '-L', lib, lib / 'crt1.o',
                    lib / 'crti.o', lib / 'crtbegin.o', obj, *extra_libraries, '-l:libc.so.3', lib / 'crtend.o', lib / 'crtn.o',
                    '-o', binary], check=True, timeout=45)
    audit_native_elf(binary)
    return binary.read_bytes()


def payload(startup, si_stage):
    build = json.loads((si_stage / 'adapter-build.json').read_text())
    tramp = json.loads((si_stage / 'arm-replay.json').read_text())
    guard = json.loads((si_stage / 'adapter-guard-arm-replay.json').read_text())
    runtime = json.loads((DIO / 'link-report.json').read_text())
    dio_replay = json.loads((DIO / 'arm-transport-replay.json').read_text())
    if build.get('provider_lookup') != 'direct-qnx-library-handles':
        raise ValueError('Expected QNX provider lookup fix in the adapter')
    if build['adapter_abi'] != 2 or len(tramp) != 5 or not guard['ready'] or 'wireless' not in dio_replay['arm_replay']:
        raise ValueError('Missing P1002 ABI 2 replay results')
    bridge = 'libdio_receiver_bridge.so'
    launcher = 'p1002_wired_launcher.sh'
    _, wired_preload, _ = reroute((V7 / 'reference/smartphone_integrator.json').read_bytes())
    files = {
        'payload/si_startup': startup,
        'payload/smartphone_integrator': pinned_bytes(si_stage / 'smartphone_integrator.host-candidate', build['candidate_sha256']),
        'payload/libsi_adapter.so': pinned_bytes(si_stage / 'libsi_adapter.stage2.so', build['adapter_sha256']),
        f'payload/{bridge}': pinned_bytes(DIO / bridge, runtime['artifacts'][bridge]['sha256']),
        f'payload/{launcher}': launchers(wired_preload, with_si_transport=True)[launcher].encode('ascii'),
        'reference/smartphone_integrator': pinned_bytes(STOCK, P1002),
        f'reference/{bridge}': pinned_bytes(V7 / 'lib' / bridge, 'fccbbebe59f16220095eb110fe970c71210bea1153c29919eccef87c31a21c3b'),
        f'reference/{launcher}': pinned_bytes(V7 / 'integration' / launcher, 'c82352910e71bcffb85a5717270ec2a47af0b190aeb038c976116f597e7db598'),
        'integration/install_si_trial.sh': installer(),
        'baseline-status.txt': b'verified\n',
        'untouched.txt': ''.join(f'{digest} {path}\n' for path, digest in DEPS.items()).encode('ascii'),
        'LICENSE': (V7 / 'LICENSE').read_bytes(),
        'NOTICE.md': (V7 / 'NOTICE.md').read_bytes(),
    }
    for name, action in (('PREFLIGHT.sh', 'preflight'), ('INSTALL.sh', 'install'), ('RESTORE.sh', 'rollback')):
        files[name] = ('#!/bin/sh\nset -eu\ncase "$0" in */*) HERE=${0%/*} ;; *) HERE=. ;; esac\n'
                       'export MHI2Q_STAGE="$HERE" MHI2Q_ENABLE_HU_INSTALL=1\n'
                       'exec /bin/sh "$HERE/integration/install_si_trial.sh" ' + action + '\n').encode('ascii')
    files['START.sh'] = f'''#!/bin/sh
set -eu
H={RUNTIME}
export H
[ -e /tmp/mhi2q_si_control.sock ] || {{ echo 'P1002 SI control not ready' >&2; exit 78; }}
exec /bin/sh "$H/wireless_si_runtime.sh"
'''.encode('ascii')
    files['README.txt'] = f'''P1002 / MU1002 无线 CarPlay SI 实车试装

此包用于当前已安装无线 v7 的车机。请解压整个 {SD_DIR} 目录至 SD 卡根目录。
停车后，用车机已有的 SSH 执行 SD 目录内的 PREFLIGHT.sh 和 INSTALL.sh。预检通过后才安装。
安装后手动重启 MMI，拔下 iPhone USB，再运行 START.sh。手机蓝牙和 Wi-Fi 保持开启。
如需回退，运行本包 RESTORE.sh 后重启 MMI。请保留 SD 卡上的完整目录。
无线 CarPlay、拔插回切和性能占用需实车确认。此包不包含车机热点密码。
'''.encode('utf-8')
    records = {'target': 'MHI2Q_CN_AUG22_P1002', 'requires': 'installed wireless v7', 'adapter_abi': 2,
               'provider_lookup': build['provider_lookup'],
               'vehicle_validated': False, 'files': {name: sha(data) for name, data in files.items()}}
    files['manifest.json'] = (json.dumps(records, indent=2) + '\n').encode('ascii')
    files['checksums.txt'] = ''.join(f'{sha(data)} {name}\n' for name, data in sorted(files.items())).encode('ascii')
    return files


def publish_bundle(output, directory_name, build_files):
    output.mkdir(parents=True, exist_ok=True)
    directory, archive = output / directory_name, output / f'{directory_name}.zip'
    if directory.exists() or archive.exists():
        raise FileExistsError(output)
    with tempfile.TemporaryDirectory(prefix='p1002-si-sd-', dir=output) as temporary:
        work = Path(temporary)
        files = build_files(work)
        stage = work / directory_name
        for name, data in files.items():
            path = stage / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
        zipped = work / archive.name
        with zipfile.ZipFile(zipped, 'w', zipfile.ZIP_DEFLATED) as writer:
            for name in sorted(files):
                writer.write(stage / name, f'{directory_name}/{name}')
        with zipfile.ZipFile(zipped) as reader:
            if any(sha(reader.read(f'{directory_name}/{name}')) != sha(data) for name, data in files.items()):
                raise ValueError('SD archive readback differs')
        stage.rename(directory)
        zipped.rename(archive)
    print(archive)


def build(zig, sdk, output, si_stage=SI):
    def build_files(work):
        return payload(native_binary(zig, sdk, work, 'p1002_si_startup'), si_stage)

    publish_bundle(output, SD_DIR, build_files)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('zig', 'qnx-sysroot', 'output'):
        parser.add_argument('--' + name, type=Path, required=True)
    parser.add_argument('--si-stage', type=Path, default=SI)
    args = parser.parse_args()
    build(args.zig.resolve(), args.qnx_sysroot.resolve(), args.output.resolve(), args.si_stage.resolve())
