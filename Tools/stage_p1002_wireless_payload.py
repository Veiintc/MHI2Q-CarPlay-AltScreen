#!/usr/bin/env python3
"""Assemble the verified P1002 wireless binaries without changing a vehicle."""

import argparse
import hashlib
import io
import json
from pathlib import Path
import tempfile
import zipfile

from build_p1002_bluetooth_image import assemble, read_checked_module, verify_image, verify_module
from build_p1002_bluetooth_profile import P1002_BTSTACK_SHA256, P5092_RELEASE_SHA256, build as bluetooth_profile
from build_p1002_qnx_receiver import released_receiver, retarget
from build_p1002_receiver_profile import ArmLibrary, build as receiver_profile, pinned_bytes
from link_p1002_qnx_runtime import JOBS, audit_native_elf, digest, verify_stage


RELEASE_HOOKS = 'install_wireless_MoreIncredibleBash/mod/wireless/hooks/'
RELEASE_COMPONENTS = {
    'mhi2q-wireless-daemon': '96b6da9c28ba12a4dcfc56b838d58d11038c9da1d3a9be8e977cf9187bbdb0c6',
    'libcarplay_wireless_apac.so': '6a3adc78a9ae2374d5419465117b083e2cafcb450288d3f6f20fbf5f98e2f7be',
}
SCRIPT_SHA256 = {
    'wireless_dio_supervisor.sh': '1756ea67bd3c3618f01bd88b30e244a46c963b43b08d1e327de4c687c741893b',
    'wireless_si_runtime.sh': 'f32331d97b91aadd73beddee69403a598e4baf23a81c9a7ed7192631acc03c7e',
    'wireless_wifi_sync.sh': '9d1ddc9df0c5cb7df8e4e1f8fdbe5fe07b2076ee5fb12e4de41c446d62a63c2f',
}


def verify_linked_runtime(baseline):
    source = baseline / 'qnx-runtime-source'
    linked = baseline / 'qnx-runtime-linked'
    verify_stage(source)
    report_path = linked / 'link-report.json'
    report = json.loads(report_path.read_text(encoding='utf-8'))
    if report['input_manifest_sha256'] != digest(source / 'build-inputs.json') or report['artifacts'].keys() != JOBS.keys():
        raise ValueError('Linked files do not match the complete P1002 runtime build')
    for name, expected in report['artifacts'].items():
        if audit_native_elf(linked / name, name.endswith('.so')) != expected:
            raise ValueError(f'Linked P1002 runtime file differs: {name}')
    return report_path


def stage_payload(baseline, reference_package, upstream, directory):
    linked_report = verify_linked_runtime(baseline)
    btstack = baseline / 'btstack'
    bt_module = baseline / 'bluetooth-module/p1002-bluetooth-module.elf'
    bt_image = baseline / 'bluetooth-image/btstack-p1002-offline.elf'
    profile = bluetooth_profile(btstack, reference_package)
    original, module = pinned_bytes(btstack, P1002_BTSTACK_SHA256), read_checked_module(bt_module)
    facts = verify_module(bt_module, profile)
    image, edits = assemble(original, module, facts, profile)
    verify_image(original, image, edits, module, facts, profile)
    if bt_image.read_bytes() != image:
        raise ValueError('Offline P1002 Bluetooth image differs from the checked rebuild')

    header = upstream / 'hook/wireless/stock210_fingerprint.h'
    receiver = baseline / 'receiver-qnx/libcarplay_wireless_stock210.p1002-review.so'
    updated, _ = retarget(released_receiver(reference_package), receiver_profile(baseline / 'libairplay.so', header))
    if receiver.read_bytes() != updated:
        raise ValueError('QNX receiver bytes differ from the checked P1002 profile')

    directory.parent.mkdir(parents=True, exist_ok=True)
    if directory.exists():
        raise FileExistsError(f'Payload directory already exists: {directory}')
    with tempfile.TemporaryDirectory(prefix='p1002-payload-', dir=directory.parent) as work:
        stage = Path(work) / 'ready'
        (stage / 'bin').mkdir(parents=True)
        (stage / 'hooks').mkdir()
        (stage / 'integration').mkdir()
        (stage / 'bin/btstack-p1002-offline.elf').write_bytes(image)
        (stage / 'hooks/libcarplay_wireless_stock210.so').write_bytes(updated)
        for name in JOBS:
            payload = 'wireless_dio_supervisor_bin' if name == 'wireless_dio_supervisor' else name
            (stage / 'hooks' / payload).write_bytes((linked_report.parent / name).read_bytes())
        package = pinned_bytes(reference_package, P5092_RELEASE_SHA256)
        with zipfile.ZipFile(io.BytesIO(package)) as archive:
            for name, expected in RELEASE_COMPONENTS.items():
                data = archive.read(RELEASE_HOOKS + name)
                if hashlib.sha256(data).hexdigest() != expected:
                    raise ValueError(f'Wireless companion differs from the pinned release: {name}')
                path = stage / 'hooks' / name
                path.write_bytes(data)
                if name == 'mhi2q-wireless-daemon':
                    audit_native_elf(path)
                else:
                    image = ArmLibrary(data)
                    if '.interp' in image.section_names:
                        raise ValueError('APAC must be a QNX shared object')
        for name, expected in SCRIPT_SHA256.items():
            data = pinned_bytes(upstream / 'wireless/integration' / name, expected)
            (stage / 'integration' / name).write_bytes(data)
        files = {file.relative_to(stage).as_posix(): digest(file) for file in sorted(stage.glob('*/*'))}
        report = {'target': 'MHI2Q_CN_AUG22_P1002', 'files': files,
                  'runtime_link_report_sha256': digest(linked_report),
                  'p5092_companion_release_sha256': P5092_RELEASE_SHA256,
                  'pending': ['exact active P1002 wired owner and rollback capture',
                              'vehicle-specific wireless configuration', 'QNX load and device-state tests'],
                  'installable': False, 'runtime_verified': False}
        (stage / 'payload-manifest.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
        stage.rename(directory)
    print(f'Verified and assembled {len(files)} P1002 wireless payload files for integration')


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    for name in ('baseline', 'reference-package', 'upstream', 'output'):
        cli.add_argument('--' + name, required=True, type=Path)
    args = cli.parse_args()
    try:
        stage_payload(args.baseline, args.reference_package, args.upstream, args.output)
    except (OSError, ValueError) as error:
        raise SystemExit(str(error)) from error
