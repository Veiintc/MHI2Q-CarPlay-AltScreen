#!/usr/bin/env python3
"""Bind the Bluetooth worker's public QNX imports from the original P1002 executable."""

import argparse
import io
import json
from pathlib import Path
import struct
import zipfile

from build_p1002_receiver_profile import ArmLibrary, arm_link_target, pinned_bytes


P1002_BTSTACK_SHA256 = '9b808bd0c1ee30369de70317847e048287b679190afa2ff8bbe3d1bf80974c61'
BRIDGE_IMPORTS = ('pthread_create', 'socket', 'connect', 'poll', 'send', 'recv', 'close', 'usleep')
P5092_RELEASE_SHA256 = '4261b5606f317f773dadabbfddbf209b8954cc99e9bb4bb142ea057b6340622d'
P5092_GRAFT_MEMBER = 'install_wireless_MoreIncredibleBash/mod/wireless/bin/btstack'
STOCK210_PRIVATE_ENTRIES = {
    'rfcomm_register': 0x277b98, 'rfcomm_deregister': 0x277b34, 'rfcomm_accept': 0x2774bc,
    'rfcomm_disconnect': 0x277578, 'rfcomm_send': 0x277378, 'rfcomm_max_payload': 0x2771f4,
    'rfcomm_credit': 0x2772dc, 'sdp_add': 0x2073c4, 'sdp_remove': 0x207344, 'eir_request': 0x1db648,
}
STOCK210_HOOKS = {
    'startup': (0x11ecd0, 0xe5d53764),
    'eir_publish': (0x12a710, 0xe5c6040c),
}


def reference_executable(path):
    package = pinned_bytes(path, P5092_RELEASE_SHA256)
    with zipfile.ZipFile(io.BytesIO(package)) as archive:
        return ArmLibrary(archive.read(P5092_GRAFT_MEMBER), elf_type=2)


def normalized_instruction(word):
    if word & 0x0e000000 == 0x0a000000:  # ARM branch: ignore the displacement.
        return word & 0xff000000
    if word & 0x0f7f0000 == 0x051f0000:  # PC-relative literal load.
        return word & 0xfffff000
    return word


def verified_startup_hooks(image, donor):
    graft_segment = max((row for row in donor.loads if row[6] & 1), key=lambda row: row[2])
    hooks = {}
    for name, (address, displaced) in STOCK210_HOOKS.items():
        reference = address - donor.base
        branch, = donor.executable_words(reference, 1)
        delta = branch & 0xffffff
        if delta & 0x800000:
            delta -= 0x1000000
        destination = address + 8 + delta * 4
        if branch >> 24 != 0xea or not graft_segment[2] <= destination < graft_segment[2] + graft_segment[4]:
            raise ValueError(f'Published {name} hook does not enter the reference graft segment')

        neighbor_words = donor.executable_words(reference - 48, 12) + donor.executable_words(reference + 4, 12)
        signature = tuple(map(normalized_instruction, neighbor_words))
        matches = []
        for relative in image.executable_matches(struct.pack('<I', displaced)):
            try:
                window = image.executable_words(relative - 48, 25)
            except ValueError:
                continue
            surrounding = window[:12] + window[13:]
            if tuple(map(normalized_instruction, surrounding)) == signature:
                matches.append((relative, sum(a == b for a, b in zip(surrounding, neighbor_words))))
        if len(matches) != 1:
            raise ValueError(f'Expected one P1002 {name} hook with matching surrounding instructions')
        relative, exact = matches[0]
        hooks[name] = {
            'virtual_address': image.base + relative,
            'resume_virtual_address': image.base + relative + 4,
            'stock_instruction': f'{displaced:08x}',
            'neighbor_words_verified': len(signature),
            'exact_neighbor_words': exact,
        }
    return hooks


def private_bindings(image, donor):
    bindings = {}
    shifts = set()
    for name, original in STOCK210_PRIVATE_ENTRIES.items():
        prefix = donor.executable_words(original - donor.base, 16)
        hits = image.executable_matches(struct.pack('<16I', *prefix))
        if len(hits) != 1:
            raise ValueError(f'Expected one identical 64-byte P1002 prefix for {name}, found {len(hits)}')
        relative = hits[0]
        target = image.base + relative
        shifts.add(target - original)
        bindings[name] = {'code_rva': relative, 'virtual_address': target,
                          'reference_virtual_address': original, 'matching_prefix_bytes': 64}
    if len(shifts) != 1:
        raise ValueError('P1002 private Bluetooth routines do not share the observed layout shift')

    # Verify separately that both SDP operations reach the discovered EIR
    # refresh routine from their existing P1002 code.
    expected = bindings['eir_request']['code_rva']
    for name, words in (('sdp_add', 66), ('sdp_remove', 32)):
        start = bindings[name]['code_rva']
        targets = [arm_link_target(start + index * 4, word)
                   for index, word in enumerate(image.executable_words(start, words))
                   if word >> 24 == 0xeb]
        if expected not in targets:
            raise ValueError(f'P1002 {name} did not call the expected EIR refresh routine')
    return bindings


def build(path, package=None, *, bridge_imports=BRIDGE_IMPORTS):
    image = ArmLibrary(pinned_bytes(path, P1002_BTSTACK_SHA256), elf_type=2)
    candidates = {symbol: [] for symbol in bridge_imports}
    for symbol, address in image.arm_plt_imports():
        if symbol in candidates:
            candidates[symbol].append(address)
    unmatched = [symbol for symbol, addresses in candidates.items() if len(addresses) != 1]
    if unmatched:
        raise ValueError('Expected one executable entry for each bridge import: ' + ', '.join(unmatched))
    profile = {
        'target': 'MHI2Q_CN_AUG22_P1002',
        'btstack_sha256': P1002_BTSTACK_SHA256,
        'elf_load_base': image.base,
        'bridge_imports': {
            symbol: {'plt_rva': values[0], 'virtual_address': image.base + values[0]}
            for symbol, values in candidates.items()
        },
        'private_bindings_pending': list(STOCK210_PRIVATE_ENTRIES),
        'runtime_binding_verified': False,
    }
    if package is not None:
        donor = reference_executable(package)
        profile['private_bindings'] = private_bindings(image, donor)
        profile['private_bindings_pending'] = []
        profile['verified_startup_hooks'] = verified_startup_hooks(image, donor)
        profile['reference_release_sha256'] = P5092_RELEASE_SHA256
    return profile


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--btstack', required=True, type=Path)
    parser.add_argument('--reference-package', type=Path, help='Use the pinned P5092 release to bind private entry points')
    parser.add_argument('--verify', type=Path, help='Verify a stored P1002 Bluetooth profile')
    args = parser.parse_args()
    try:
        profile = build(args.btstack, args.reference_package)
        if args.verify:
            if json.loads(args.verify.read_text(encoding='utf-8')) != profile:
                raise ValueError('Stored Bluetooth import profile differs from the pinned executable')
            public, private = len(profile['bridge_imports']), len(profile.get('private_bindings', {}))
            print(f'Verified {public} Bluetooth bridge imports and {private} private entry points')
        else:
            print(json.dumps(profile, indent=2))
    except (OSError, ValueError) as error:
        raise SystemExit(str(error)) from error
