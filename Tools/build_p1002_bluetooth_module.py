#!/usr/bin/env python3
"""Compile the Bluetooth module for the verified P1002 firmware, outside the stock executable."""

import argparse
import hashlib
import json
from pathlib import Path
import re
import struct
import subprocess
import tempfile

from build_p1002_bluetooth_profile import BRIDGE_IMPORTS, P1002_BTSTACK_SHA256, build as bluetooth_profile
from build_p1002_receiver_profile import ArmLibrary, REFERENCE_COMMIT, pinned_bytes


SOURCE_SHA = {
    'graft.c': 'fd5e200029a142069623c3d5ff0af712dd09f57a5f048428b9767a0bca070bd4',
    'eir.c': 'b2a9c1baca73bf940a9f05e9d7629563070bac2c0c713f8c28dba2ea47e26695',
    'graft.ld': '380b3bf7a446fef6f8131a9be1b9ff67ec0b1db6ac5df52d9bab188315222e18',
}
PRIVATE_MACROS = {
    'rfcomm_register': 'RF_REGISTER', 'rfcomm_deregister': 'RF_DEREGISTER',
    'rfcomm_accept': 'RF_ACCEPT', 'rfcomm_disconnect': 'RF_DISCONNECT',
    'rfcomm_send': 'RF_SEND', 'rfcomm_max_payload': 'RF_MAX_PAYLOAD', 'rfcomm_credit': 'RF_CREDIT',
    'sdp_add': 'SDP_ADD', 'sdp_remove': 'SDP_REMOVE', 'eir_request': 'EIR_REQUEST',
}
CODE_ADDRESS = 0x508000
STATE_ADDRESS = 0x510000
STATE_SIZE = 0x20000
ENTRY_SYMBOLS = {'startup': 'graft_hook', 'eir_publish': 'graft_eir_hook'}
LOOPBACK_GUARD = Path(__file__).with_name('p1002_bluetooth_loopback.h')


def render_graft(source, profile):
    addresses = {name.upper(): entry['virtual_address'] for name, entry in profile['bridge_imports'].items()}
    addresses.update({PRIVATE_MACROS[name]: entry['virtual_address']
                      for name, entry in profile['private_bindings'].items()})
    getsockname = addresses.pop('GETSOCKNAME')
    if len(addresses) != 18 or profile['private_bindings_pending']:
        raise ValueError('P1002 profile has unresolved Bluetooth calls')
    for macro, address in addresses.items():
        before = rf'(?m)^(#define {macro} .+\))0x[0-9a-f]+u\)$'
        source, count = re.subn(before, lambda m: f'{m[1]}{address:#x}u)', source, flags=re.I)
        if count != 1:
            raise ValueError(f'Pinned graft has an unexpected declaration for {macro}')
    old_returns = {int(value, 16) for value in re.findall(r'ldr pc, =0x([0-9a-f]+)', source, re.I)}
    expected_returns = {entry['resume_virtual_address'] for entry in profile['verified_startup_hooks'].values()}
    if old_returns != expected_returns:
        raise ValueError('Existing trampoline return addresses do not match P1002')
    condition = 'if (fd < 0 || CONNECT(fd, &endpoint, 16) != 0) {'
    worker = 'static void *graft_worker(void *ignored) {'
    if source.count(condition) != 1 or source.count(worker) != 1:
        raise ValueError('Pinned graft has an unexpected Bluetooth worker connection path')
    source = source.replace(condition, 'if (fd < 0 || CONNECT(fd, &endpoint, 16) != 0 ||\n'
                            '                !bridge_has_distinct_local_port(fd, &endpoint)) {')
    source = source.replace(worker, f'#define GETSOCKNAME ((int (*)(int, void *, u32 *)){getsockname:#x}u)\n'
                            f'#include "{LOOPBACK_GUARD.name}"\n\n{worker}')
    return source


def layout(original):
    image = ArmLibrary(original, elf_type=2)
    rx, rw = image.loads
    table_offset = rx[1] + rx[4]
    table_end = table_offset + (struct.unpack_from('<H', original, 44)[0] + 2) * 32
    if table_end > rw[1] or any(original[table_offset:table_end]):
        raise ValueError('New QNX program table does not fit the checked zero gap')
    if any(row[2] < STATE_ADDRESS + STATE_SIZE and row[2] + row[5] > CODE_ADDRESS for row in image.loads):
        raise ValueError('Existing P1002 mappings overlap the Bluetooth module or state range')
    return {'program_table_offset': table_offset, 'program_table_end': table_end,
            'module_address': CODE_ADDRESS, 'state_address': STATE_ADDRESS, 'state_size': STATE_SIZE}


def symbol_addresses(image):
    table = image.section_names['.symtab']
    wanted = {}
    for position in range(table[4], table[4] + table[5], table[9]):
        name, address, _, _, _, defined = struct.unpack_from('<IIIBBH', image.data, position)
        if name and defined:
            name = image.symbol_name(table, name)
            if name in ENTRY_SYMBOLS.values():
                if name in wanted:
                    raise ValueError(f'Duplicate Bluetooth module entry {name}')
                wanted[name] = address
    if wanted.keys() != set(ENTRY_SYMBOLS.values()):
        raise ValueError('Missing compiled Bluetooth module entry points')
    return wanted


def verify_module(path, profile):
    image = ArmLibrary(path.read_bytes(), elf_type=2)
    section = image.section_names['.graft']
    if section[3] != CODE_ADDRESS or section[3] + section[5] > STATE_ADDRESS:
        raise ValueError('Compiled Bluetooth module exceeds its checked executable range')
    if any(row[1] in (4, 9) and row[5] for row in image.sections):
        raise ValueError('Unexpected relocations in freestanding Bluetooth module')
    symbols = symbol_addresses(image)
    if struct.unpack_from('<I', image.data, 24)[0] != symbols['graft_hook']:
        raise ValueError('Unexpected Bluetooth module entry point')
    for name, symbol in ENTRY_SYMBOLS.items():
        site = symbols[symbol] - image.base
        # An ARM literal load into PC is the return to the factory routine.
        loads = [(i, word) for i, word in enumerate(image.executable_words(site, 8))
                 if word & 0x0f7ff000 == 0x051ff000]
        if len(loads) != 1:
            raise ValueError(f'Expected one trampoline return literal for {name}')
        index, word = loads[0]
        delta = (word & 0xfff) * (1 if word & (1 << 23) else -1)
        literal, = image.executable_words(site + index * 4 + 8 + delta, 1)
        if literal != profile['verified_startup_hooks'][name]['resume_virtual_address']:
            raise ValueError(f'Wrong P1002 resume address for {name}')
    return {'code_bytes': section[5], 'entry_points': symbols}


def build(btstack, package, source_dir, zig, output):
    original = pinned_bytes(btstack, P1002_BTSTACK_SHA256)
    ranges = layout(original)
    profile = bluetooth_profile(btstack, package, bridge_imports=(*BRIDGE_IMPORTS, 'getsockname'))
    sources = {name: pinned_bytes(source_dir / name, digest) for name, digest in SOURCE_SHA.items()}
    sources[LOOPBACK_GUARD.name] = LOOPBACK_GUARD.read_bytes()
    graft = render_graft(sources['graft.c'].decode(), profile)
    compiler = subprocess.check_output([str(zig), 'version'], text=True, timeout=10).strip()
    with tempfile.TemporaryDirectory(prefix='p1002-bt-arm-') as scratch:
        work = Path(scratch)
        (work / 'graft.c').write_text(graft, encoding='utf-8')
        for name in ('eir.c', 'graft.ld', LOOPBACK_GUARD.name):
            (work / name).write_bytes(sources[name])
        flags = ['-target', 'arm-freestanding-eabi', '-mcpu=cortex_a9', '-marm', '-O2',
                 '-ffreestanding', '-fno-builtin', '-fno-unwind-tables',
                 '-fno-asynchronous-unwind-tables', '-fno-stack-protector', '-fno-pic']
        for name in ('graft', 'eir'):
            subprocess.run([str(zig), 'cc', *flags, '-c', name + '.c', '-o', name + '.o'],
                           cwd=work, check=True, timeout=90)
        subprocess.run([str(zig), 'ld.lld', '-m', 'armelf', '-T', 'graft.ld', '--no-undefined',
                        'graft.o', 'eir.o', '-o', 'p1002-bluetooth-module.elf'],
                       cwd=work, check=True, timeout=45)
        module = work / 'p1002-bluetooth-module.elf'
        facts = verify_module(module, profile)
        report = {'compiler': 'zig ' + compiler, 'source_commit': REFERENCE_COMMIT,
                  'original_sha256': P1002_BTSTACK_SHA256,
                  'input_sources': {name: hashlib.sha256(data).hexdigest() for name, data in sources.items()},
                  'getsockname_va': profile['bridge_imports']['getsockname']['virtual_address'],
                  'module_sha256': hashlib.sha256(module.read_bytes()).hexdigest(),
                  'stock_layout': ranges, **facts, 'qnx_runtime_tested': False}
        output.mkdir(parents=True)
        for name in ('graft.c', 'eir.c', 'graft.ld', LOOPBACK_GUARD.name, module.name):
            (output / name).write_bytes((work / name).read_bytes())
        (output / 'build-report.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
        print(json.dumps(report, indent=2))


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    for name in ('btstack', 'reference-package', 'source-dir', 'zig', 'output'):
        cli.add_argument('--' + name, required=True, type=Path)
    args = cli.parse_args()
    build(args.btstack, args.reference_package, args.source_dir, args.zig.resolve(), args.output)
