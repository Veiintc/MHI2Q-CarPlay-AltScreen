#!/usr/bin/env python3
"""Apply the reviewed P1002 address profile to the pinned, QNX-linked stock210 receiver."""

import argparse
import hashlib
import io
import json
from pathlib import Path
import struct
import tempfile
import zipfile

from build_p1002_bluetooth_profile import P5092_RELEASE_SHA256
from build_p1002_receiver_profile import ArmLibrary, arm_immediate, build as receiver_profile, pinned_bytes


RECEIVER_MEMBER = 'install_wireless_MoreIncredibleBash/mod/wireless/hooks/libcarplay_wireless_stock210.so'
RECEIVER_SHA256 = '0bbd32780e98004d327bcdc8357ec975f7763732a2a9bdb930bb74b9f1d974fd'
FINGERPRINT_TABLE_SHA256 = '07762c4980347e9c14d340b6a20759b00d8ddcd44d6f47efc9fbb818dcb0797f'


def require(condition, message):
    if not condition:
        raise ValueError(message)


def released_receiver(package):
    payload = pinned_bytes(package, P5092_RELEASE_SHA256)
    with zipfile.ZipFile(io.BytesIO(payload)) as release:
        data = release.read(RECEIVER_MEMBER)
    require(hashlib.sha256(data).hexdigest() == RECEIVER_SHA256, 'Unexpected QNX receiver ELF in reference release')
    return data


def symbol_range(image, target):
    table = image.section_names.get('.symtab') or image.section_names.get('.dynsym')
    require(table is not None, 'ELF has no symbol table')
    matches = []
    for cursor in range(table[4], table[4] + table[5], table[9]):
        name, address, size, _, _, section = struct.unpack_from('<IIIBBH', image.data, cursor)
        if name and section and image.symbol_name(table, name) == target:
            owner = image.sections[section]
            require(owner[3] <= address <= address + size <= owner[3] + owner[5],
                    f'{target} is outside its file-backed section')
            matches.append((address, owner[4] + address - owner[3], size))
    require(len(matches) == 1, f'Expected one defined {target} symbol')
    return matches[0]


def mov_halfword(word, value):
    return (word & ~0xf0fff) | ((value & 0xf000) << 4) | (value & 0xfff)


def subtract_operands(offset):
    encodings = {arm_immediate(bits): bits for bits in range(4095, -1, -1)}
    high = offset & ~0xffff
    for left in (high, *sorted(encodings, reverse=True)):
        if left in encodings and offset - left in encodings:
            return encodings[left], encodings[offset - left]
    raise ValueError('P1002 request offset does not fit the two existing ARM comparisons')


def retarget(original, profile):
    image = ArmLibrary(original)
    _, check_offset, check_size = symbol_range(image, 'cp210_matches')
    _, table, table_size = symbol_range(image, 'cp210_fingerprints')
    require(check_size == 184 and table_size == 460, 'Unexpected compiled stock210 ABI guard')
    require(hashlib.sha256(original[table:table + table_size]).hexdigest() == FINGERPRINT_TABLE_SHA256,
            'Reference receiver fingerprint table changed')
    create = next(row['p1002_offset'] for row in profile['public_anchors'] if row['name'] == 'HTTPServerCreate')
    request = profile['verified_delegate_installation']['request_rva']
    a, b = subtract_operands(request)
    changed = bytearray(original)
    edits = []

    def replace_word(position, previous, replacement):
        require(struct.unpack_from('<I', original, position)[0] == previous,
                f'Unexpected guard encoding at file offset {position:#x}')
        struct.pack_into('<I', changed, position, replacement)
        edits.append((position, position + 4))

    replace_word(check_offset + 0x30, 0xe30c3324, mov_halfword(0xe30c3324, create & 0xffff))
    replace_word(check_offset + 0x34, 0xe3403006, mov_halfword(0xe3403006, create >> 16))
    replace_word(check_offset + 0x4c, 0xe2466803, 0xe2466000 | a)
    replace_word(check_offset + 0x50, 0xe2466e2e, 0xe2466000 | b)

    probes = {row['reference_offset']: row for row in profile['probes']}
    for position in range(table, table + table_size, 20):
        reference, = struct.unpack_from('<I', original, position)
        probe = probes.pop(reference, None)
        require(probe is not None and original[position + 4:position + 20] == bytes.fromhex(probe['bytes']),
                'Released probe does not match the reviewed reference profile')
        replace_word(position, reference, probe['p1002_offset'])
    require(not probes, 'Receiver profile contains unused probes')

    cursor = 0
    for start, end in sorted(edits):
        require(start >= cursor and original[cursor:start] == changed[cursor:start],
                'Receiver changed outside the reviewed address fields')
        cursor = end
    require(original[cursor:] == changed[cursor:], 'Receiver trailing bytes changed')
    return bytes(changed), {
        'reference_sha256': RECEIVER_SHA256,
        'p1002_stock_airplay_sha256': profile['library_sha256'],
        'candidate_sha256': hashlib.sha256(changed).hexdigest(),
        'patched_fields': len(edits), 'patched_fingerprint_addresses': table_size // 20,
        'changed_bytes': sum(before != after for before, after in zip(original, changed)),
        'candidate_scope': 'address-only changes to the published QNX receiver compatibility guard',
        'runtime_verified': False,
    }


def build(package, library, reference_header, output):
    profile = receiver_profile(library, reference_header)
    original = released_receiver(package)
    changed, report = retarget(original, profile)
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='p1002-qnx-receiver-', dir=output.parent) as temp:
        stage = Path(temp) / 'ready'
        stage.mkdir()
        elf = stage / 'libcarplay_wireless_stock210.p1002-review.so'
        elf.write_bytes(changed)
        require(elf.read_bytes() == changed, 'QNX receiver candidate read-back failed')
        (stage / 'receiver-binary-report.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
        stage.rename(output)
    print(json.dumps(report, indent=2))


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    for name in ('reference-package', 'library', 'reference-header', 'output'):
        cli.add_argument('--' + name, required=True, type=Path)
    args = cli.parse_args()
    try:
        build(args.reference_package, args.library, args.reference_header, args.output)
    except (OSError, ValueError) as error:
        raise SystemExit(str(error)) from error
