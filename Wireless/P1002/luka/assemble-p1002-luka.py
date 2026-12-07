import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import zipfile

workspace, review, build = map(Path, sys.argv[1:])
source_dir = Path(__file__).resolve().parent
output = workspace / 'outputs/p1002-luka-wireless-20261207'
compatibility = output / 'compatibility'
release = workspace / 'outputs/p1002-wireless-upstream-review-20261207/install_MHI2Q-2026-12-06.zip'
candidate = review / 'p1002-native-candidate'
config = build / 'p1002-config-candidate'
receiver = build / 'hook-af192489'
package_name = 'P1002-LuKa-Wireless-Trial'
root_hooks = 'mnt/app/root/hooks/'
report = json.loads((compatibility / 'report.json').read_text())
vehicle = report['vehicle_sha256']
assert report['menu_back_jar_matches_current_vehicle']

def digest(data):
    return hashlib.sha256(data).hexdigest()

def verify_arm_shared(name):
    data = (receiver / name).read_bytes()
    if len(data) < 64 or data[:6] != b'\x7fELF\x01\x01' or data[16:20] != b'\x03\x00\x28\x00':
        raise ValueError(f'{name} is not a 32-bit ARM shared object')
    if b'libstdc++.so' in data:
        raise ValueError(f'{name} names an incompatible C++ runtime')
    return data

hook = verify_arm_shared('libcarplay_hook.so')
assert b'airplay210.profile' in hook and b'stock receiver verified by installer profile' in hook
assert b'SI-bound wireless transport installed' in hook
apac = verify_arm_shared('libcarplay_apac.so')
archive_digest = digest(release.read_bytes())
assert archive_digest == report['release_sha256']
configs = json.loads((candidate / 'vehicle-config/report.json').read_text())
files = {}
with zipfile.ZipFile(release) as original:
    prefix = 'install_MoreIncredibleBash/mod/carplay/root/' + root_hooks
    for item in original.infolist():
        if not item.is_dir() and item.filename.startswith(prefix):
            name = Path(item.filename).name
            if name in {'libcarplay_hook.so', 'libcarplay_apac.so', 'carplay_startup.sh'}:
                continue
            files[root_hooks + name] = (original.read(item), 'absent', 0o644 if name.endswith(('.rgba', '.bin')) else 0o755)

for item in (candidate / 'release-wireless/hooks').iterdir():
    if item.is_file():
        files[root_hooks + item.name] = (item.read_bytes(), 'absent', 0o755)
files[root_hooks + 'libcarplay_hook.so'] = (hook, 'absent', 0o755)
files[root_hooks + 'libcarplay_apac.so'] = (apac, 'absent', 0o755)
files[root_hooks + 'airplay210.profile'] = ((source_dir / 'airplay210.profile').read_bytes(), 'absent', 0o644)
files['mnt/app/root/si-wireless/libsi_adapter.so'] = ((candidate / 'release-wireless/si/libsi_adapter.so').read_bytes(), 'absent', 0o755)
si = (candidate / 'smartphone_integrator').read_bytes()
bt = (candidate / 'btstack').read_bytes()
assert digest(si) == report['si']['candidate_sha256']
assert digest(bt) == report['btstack']['candidate_sha256']
files['mnt/app/root/si-wireless/smartphone_integrator'] = (si, 'absent', 0o755)
files['mnt/app/root/rc.local'] = ((config / 'rc.local').read_bytes(), 'absent', 0o755)
for name, entry in configs.items():
    if name == 'boot.sh':
        continue
    files[entry['path'].lstrip('/')] = ((config / name).read_bytes(), entry['sha256'], 0o644)
files['mnt/app/eso/bin/apps/btstack'] = (bt, vehicle['installed_v7_btstack'], 0o755)
files['mnt/app/eso/bin/apps/smartphone_integrator'] = ((candidate / 'release-wireless/si_startup').read_bytes(), vehicle['stock_si'], 0o755)
files['mnt/system/etc/boot/boot.sh'] = ((config / 'boot.sh').read_bytes(), configs['boot.sh']['sha256'], 0o755)
assert all('/hmi/' not in path for path in files)
assert root_hooks + 'carplay_monitor.sh' in files and root_hooks + 'carplay_ncm_cleanup.sh' in files

checks = {
    'mnt/app/eso/lib/libairplay.so': vehicle['stock_airplay'],
    'mnt/app/eso/bin/apps/btstack.stock210-prev': vehicle['stock_btstack_backup'],
    'mnt/app/eso/hmi/lsd/jars/carplay_hook.jar': vehicle['installed_menu_jar'],
}

with tempfile.TemporaryDirectory(prefix='luka-p1002-', dir=output) as temporary:
    temp = Path(temporary)
    stage = temp / package_name
    stage.mkdir()
    manifest = []
    for path, (data, old, mode) in files.items():
        payload = stage / 'payload' / path
        payload.parent.mkdir(parents=True, exist_ok=True)
        payload.write_bytes(data)
        manifest.append(f'{digest(data)} {old} {mode:o} {path}\n')
    (stage / 'file-map.txt').write_text(''.join(manifest), encoding='ascii', newline='\n')
    (stage / 'vehicle-checks.txt').write_text(''.join(f'{sha} {path}\n' for path, sha in checks.items()), encoding='ascii', newline='\n')
    shutil.copyfile(source_dir / 'trial-install.sh', stage / 'TRIAL.sh')
    path = stage / 'DIAGNOSTICS'
    path.mkdir()
    for original, name in [(workspace / 'Tools/collect_carplay_usage.sh', 'COLLECT.sh'),
                           (workspace / 'Tools/p1002-carplay-sd/incident.sh', 'incident.sh'),
                           (output / 'diagnostics/p1002_usage_probe', 'p1002_usage_probe')]:
        data = original.read_bytes()
        (path / name).write_bytes(data.replace(b'\r\n', b'\n') if name.endswith('.sh') else data)
    shutil.copyfile(source_dir / 'LICENSE.LuKa', stage / 'LICENSE.LuKa')
    shutil.copyfile(receiver / 'opus-LICENSE.txt', stage / 'LICENSE.Opus')
    (stage / 'README.txt').write_text('''P1002 LuKa Wireless CarPlay vehicle trial
Firmware: MHI2Q_CN_AUG22_P1002 / MU1002
LuKa receiver source: af192489df6009d98c67c0799f0ac64384d2f446
Bluetooth graft, SI adapter and wireless daemon: LuKa build 10b873f3a6376edc57ddcb06da6e89f1f94eb98a

Unpack the folder onto SD. From the parked MMI QNX SSH shell, invoke
/bin/sh /fs/sda0/P1002-LuKa-Wireless-Trial/TRIAL.sh preflight
Then invoke the same script with install. Reboot the MMI manually.
Verify wired CarPlay before trying wireless with USB unplugged.
To restore the live pre-trial files, invoke the script with rollback and reboot.
The installer does not delete pairing records or modify HMI files.

DIAGNOSTICS/COLLECT.sh can record idle, wired, wireless-pairing,
wireless-use and incident. It keeps three bounded files for each phase.
Run it with the SD writable or set P1002_SD_VOLUME=/fs/sda0.

Physical wireless picture, audio and reconnect are still pending verification.
''', encoding='ascii', newline='\n')
    zip_tmp = output / f'.{package_name}.zip.pending'
    with zipfile.ZipFile(zip_tmp, 'w', compression=zipfile.ZIP_DEFLATED, compresslevel=6) as archive:
        for src in sorted(stage.rglob('*')):
            if src.is_file():
                archive.write(src, src.relative_to(temp).as_posix())
    with zipfile.ZipFile(zip_tmp) as archive:
        assert archive.testzip() is None
        for path, (data, _, _) in files.items():
            assert digest(archive.read(f'{package_name}/payload/{path}')) == digest(data)
    final = output / f'{package_name}.zip'
    zip_tmp.replace(final)
    print(f'{final}  SHA-256 {digest(final.read_bytes())}')
