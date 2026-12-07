#!/usr/bin/env python3
"""Assemble the pinned P1002 Bluetooth module into an offline loader-validation image."""

import argparse
import hashlib
import json
from pathlib import Path
import struct
import tempfile

from build_p1002_bluetooth_module import (CODE_ADDRESS, STATE_ADDRESS, STATE_SIZE,
                                         ENTRY_SYMBOLS, layout, verify_module)
from build_p1002_bluetooth_profile import P1002_BTSTACK_SHA256, build as bluetooth_profile
from build_p1002_receiver_profile import ArmLibrary, pinned_bytes


MODULE_SHA256 = '3f6bb1527ec3d985deba143abdfb75ff98b51c37bba05481b738b0686daa0a5f'
LOOPBACK_GUARD_MODULE_SHA256 = 'f6ef13ed607e9b6a0e108c229918892313854bf37f08315b33714ca058c415af'
PAGE = 4096


def checked(condition, failure):
    if not condition:
        raise ValueError(failure)


def read_checked_module(path):
    data = path.read_bytes()
    digest = hashlib.sha256(data).hexdigest()
    checked(digest in (MODULE_SHA256, LOOPBACK_GUARD_MODULE_SHA256),
            f'Unreviewed P1002 Bluetooth module SHA-256: {digest}')
    return data


def aligned(size):
    return (size + PAGE - 1) & -PAGE


def program_table(data):
    offset, = struct.unpack_from('<I', data, 28)
    size, count = struct.unpack_from('<HH', data, 42)
    checked(size == 32 and offset + size * count <= len(data), 'Invalid ARM ELF program table')
    return offset, [list(struct.unpack_from('<8I', data, offset + size * i)) for i in range(count)]


def arm_branch(source, destination):
    displacement = destination - source - 8
    checked(displacement % 4 == 0 and -(1 << 25) <= displacement < 1 << 25,
            'P1002 ARM branch is outside its aligned range')
    return 0xea000000 | (displacement >> 2 & 0xffffff)


def module_code(module, facts):
    section = ArmLibrary(module, elf_type=2).section_names['.graft']
    code = module[section[4]:section[4] + section[5]]
    checked(len(code) == facts['code_bytes'] and section[3] == CODE_ADDRESS, 'Bluetooth module section changed')
    return code


def assemble(original, module, facts, profile):
    bounds = layout(original)
    _, table = program_table(original)
    checked([row[0] for row in table] == [6, 3, 1, 1, 2], 'P1002 program table shape changed')
    phdr, _, rx, rw, _ = table
    offset, end = bounds['program_table_offset'], bounds['program_table_end']
    checked(rx[1] == 0 and rx[4] == rx[5] and rx[4] == offset, 'Unexpected original executable span')
    checked(offset < end <= rw[1] and not any(original[offset:end]), 'P1002 program-table gap changed')
    code = module_code(module, facts)

    code_offset = aligned(len(original))
    state_offset = aligned(code_offset + len(code))
    phdr[1], phdr[2] = offset, rx[2] + offset
    phdr[4] = phdr[5] = end - offset
    rx[4] = rx[5] = end
    table += [[1, code_offset, CODE_ADDRESS, CODE_ADDRESS, len(code), len(code), 5, PAGE],
              [1, state_offset, STATE_ADDRESS, STATE_ADDRESS, 0, STATE_SIZE, 6, PAGE]]
    image = bytearray(original)
    struct.pack_into('<I', image, 28, offset)
    struct.pack_into('<H', image, 44, len(table))
    image[offset:end] = b''.join(struct.pack('<8I', *row) for row in table)
    edits = [(28, 32), (44, 46), (offset, end)]
    for role, symbol in ENTRY_SYMBOLS.items():
        hook = profile['verified_startup_hooks'][role]
        address = hook['virtual_address']
        destination = facts['entry_points'][symbol]
        checked(rx[2] <= address < rx[2] + offset and CODE_ADDRESS <= destination < CODE_ADDRESS + len(code),
                f'{role} is outside the reviewed executable regions')
        file_offset = address - rx[2]
        word, = struct.unpack_from('<I', image, file_offset)
        checked(f'{word:08x}' == hook['stock_instruction'], f'P1002 {role} hook instruction changed')
        struct.pack_into('<I', image, file_offset, arm_branch(address, destination))
        edits.append((file_offset, file_offset + 4))
    image.extend(bytes(code_offset - len(image)))
    image.extend(code)
    image.extend(bytes(state_offset - len(image)))
    return bytes(image), sorted(edits)


def verify_image(original, image, edits, module, facts, profile):
    cursor = 0
    for start, end in edits:
        checked(cursor <= start < end <= len(original), 'Overlapping or out-of-range write windows')
        checked(image[cursor:start] == original[cursor:start], 'Stock bytes changed outside write windows')
        cursor = end
    checked(image[cursor:len(original)] == original[cursor:], 'Stock bytes changed beyond the last write window')
    _, before = program_table(original)
    offset, after = program_table(image)
    checked(len(after) == 7 and after[1] == before[1] and after[3:5] == before[3:5],
            'Interpreter, writable load, or dynamic table changed')
    end = offset + 7 * 32
    expected_rx = list(before[2])
    expected_rx[4] = expected_rx[5] = end
    expected_phdr = list(before[0])
    expected_phdr[1:3] = [offset, expected_rx[2] + offset]
    expected_phdr[4:6] = [7 * 32, 7 * 32]
    checked(after[0] == expected_phdr and after[2] == expected_rx,
            'Relocated program table is outside the reviewed native executable mapping')
    rx, rw = after[-2:]
    checked(rx[2] == CODE_ADDRESS and rx[4] == rx[5] == facts['code_bytes'] and rx[6] == 5
            and rw[2] == STATE_ADDRESS and rw[4] == 0 and rw[5] == STATE_SIZE and rw[6] == 6,
            'Expected separate executable code and zero-filled writable state')
    for row in (rx, rw):
        checked(row[1] % PAGE == row[2] % PAGE and row[1] + row[4] <= len(image), 'Invalid graft load alignment')
    checked(rx[2] + rx[5] <= rw[2] and rw[1] == len(image), 'Bluetooth code and state overlap')
    code_end = rx[1] + rx[4]
    checked(rx[1] >= len(original) and not any(image[len(original):rx[1]])
            and not any(image[code_end:rw[1]]) and image[rx[1]:code_end] == module_code(module, facts),
            'Bluetooth executable segment or alignment bytes changed')
    for role, symbol in ENTRY_SYMBOLS.items():
        source = profile['verified_startup_hooks'][role]['virtual_address']
        word, = struct.unpack_from('<I', image, source - after[2][2])
        checked(word == arm_branch(source, facts['entry_points'][symbol]), f'Incorrect {role} branch')
    return {'module_sha256': hashlib.sha256(module).hexdigest(), 'image_sha256': hashlib.sha256(image).hexdigest(),
            'image_bytes': len(image), 'unchanged_stock_bytes': len(original) - sum(
                sum(x != y for x, y in zip(original[start:end], image[start:end])) for start, end in edits
            ), 'stock_write_windows': edits, 'runtime_verified': False}


def build(btstack, package, module_file, output):
    original = pinned_bytes(btstack, P1002_BTSTACK_SHA256)
    module = read_checked_module(module_file)
    profile = bluetooth_profile(btstack, package)
    facts = verify_module(module_file, profile)
    image, edits = assemble(original, module, facts, profile)
    report = verify_image(original, image, edits, module, facts, profile)
    report['original_sha256'] = P1002_BTSTACK_SHA256
    report['assembly_status'] = 'offline_loader_validation'
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='p1002-bt-image-', dir=output.parent) as temporary:
        stage = Path(temporary) / 'ready'
        stage.mkdir()
        target = stage / 'btstack-p1002-offline.elf'
        target.write_bytes(image)
        checked(target.read_bytes() == image, 'Bluetooth image read-back failed')
        (stage / 'image-report.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
        stage.rename(output)
    print(json.dumps(report, indent=2))


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    for name in ('btstack', 'reference-package', 'module', 'output'):
        cli.add_argument('--' + name, required=True, type=Path)
    args = cli.parse_args()
    try:
        build(args.btstack, args.reference_package, args.module, args.output)
    except (OSError, ValueError) as error:
        raise SystemExit(str(error)) from error
