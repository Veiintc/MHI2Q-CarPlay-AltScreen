"""Replay the P1002 SI trampolines against the unmodified ARM image."""

import argparse
import json
import struct
from pathlib import Path

from build_p1002_qnx_receiver import symbol_range
from unicorn.arm_const import (UC_ARM_REG_LR, UC_ARM_REG_PC, UC_ARM_REG_R0, UC_ARM_REG_R1,
                               UC_ARM_REG_R2, UC_ARM_REG_R3, UC_ARM_REG_R12, UC_ARM_REG_SP)

from build_p1002_receiver_profile import ArmLibrary, pinned_bytes
from build_p1002_si_candidate import HOOKS, P1002, STAGE2_HOOKS, STOCK, build_image
from test_p1002_wireless_arm_fixtures import Guest, SCRATCH, STACK


def registers_at(image, manifest, name, mode):
    guest = Guest()
    guest.load(image, image.base)
    cpu = guest.cpu
    args = SCRATCH + 0x220
    callee = SCRATCH + 0x820
    root = manifest['adapter_root_va']
    ret = SCRATCH + 0x100
    cpu.mem_write(args + 8, (1).to_bytes(4, 'little'))
    cpu.mem_write(args + 0x28, (args + 0x400).to_bytes(4, 'little'))
    cpu.reg_write(UC_ARM_REG_SP, STACK)
    cpu.reg_write(UC_ARM_REG_LR, ret)
    cpu.reg_write(UC_ARM_REG_R0, args)
    cpu.reg_write(UC_ARM_REG_R1, 61)
    cpu.reg_write(UC_ARM_REG_R2, 62)
    cpu.reg_write(UC_ARM_REG_R3, 63)
    cpu.reg_write(UC_ARM_REG_R12, 64)
    stage2 = manifest['adapter_abi'] == 2
    entry, slot, event, displaced = (STAGE2_HOOKS if stage2 else HOOKS)[name]
    assert cpu.mem_read(root, 4) == bytearray(4)
    seen = []

    def handler(callback_cpu):
        seen.append(tuple(callback_cpu.reg_read(r) for r in (UC_ARM_REG_R0, UC_ARM_REG_R1, UC_ARM_REG_R2)))
        callback_cpu.reg_write(UC_ARM_REG_R1, 0xabcdef)
        callback_cpu.reg_write(UC_ARM_REG_R12, 0xfedcba)
        return int(mode == 'consume' or (not stage2 and name != 'job'))

    if mode in ('no_slot', 'callback', 'consume'):
        adapter = SCRATCH + 0x900
        cpu.mem_write(root, adapter.to_bytes(4, 'little'))
        if mode != 'no_slot':
            cpu.mem_write(adapter + slot, callee.to_bytes(4, 'little'))
            guest.mock(callee, handler)

    finish = ret if mode == 'consume' else entry + len(bytes.fromhex(displaced))
    cpu.emu_start(entry, finish, count=80)
    assert cpu.reg_read(UC_ARM_REG_PC) == finish, (name, mode)
    if mode in ('callback', 'consume'):
        if stage2 or name == 'job':
            assert seen == [(args, 61, 62)], (name, mode, seen)
        else:
            assert len(seen) == 1 and seen[0][0] == event, (name, mode, seen)
    if mode == 'consume':
        assert cpu.reg_read(UC_ARM_REG_SP) == STACK
        assert cpu.reg_read(UC_ARM_REG_R0) == int(name == 'carplay_device')
    registers = tuple(cpu.reg_read(UC_ARM_REG_R0 + index) for index in range(13))
    sp = cpu.reg_read(UC_ARM_REG_SP)
    return registers, sp, cpu.reg_read(UC_ARM_REG_LR), bytes(cpu.mem_read(sp, STACK - sp))


def run(output, stage2=False):
    original = pinned_bytes(STOCK, P1002)
    built, manifest = build_image(original, stage2=stage2)
    assert build_image(original, stage2=stage2) == (built, manifest)
    hooks = STAGE2_HOOKS if stage2 else HOOKS
    path = output / 'smartphone_integrator.host-candidate'
    assert path.read_bytes() == built
    stock = ArmLibrary(original, elf_type=2)
    candidate = ArmLibrary(built, elf_type=2)
    old_text, old_data = stock.loads
    new_text, new_data = candidate.loads
    assert new_text[4] <= old_data[1] and new_text[4] == new_text[5]
    assert new_data[4] == old_data[4] and new_data[5] == old_data[5] + 4
    expected_changes = [range(0x34 + 3*32 + 16, 0x34 + 3*32 + 24),
                        range(0x34 + 4*32 + 20, 0x34 + 4*32 + 24),
                        range(old_text[4], new_text[4])]
    expected_changes.extend(range(entry - stock.base, entry - stock.base + 4)
                            for entry, *_ in hooks.values())
    allowed = {index for item in expected_changes for index in item}
    assert len(original) == len(built)
    assert all(before == after or index in allowed
               for index, (before, after) in enumerate(zip(original, built)))
    results = {}
    for name in hooks:
        before = registers_at(stock, manifest, name, 'original')
        results[name] = []
        for mode in ('no_adapter', 'no_slot', 'callback'):
            assert registers_at(candidate, manifest, name, mode) == before, (name, mode)
            results[name].append(mode)
    for name in hooks if stage2 else ('job',):
        registers_at(candidate, manifest, name, 'consume')
        results[name].append('consume')
    (output / 'arm-replay.json').write_text(json.dumps(results, indent=2) + '\n', encoding='ascii')
    print(f'P1002 ABI {manifest["adapter_abi"]} ARM trampoline replay passed ({sum(map(len, results.values()))} paths)')


def replay_adapter_guard(out):
    profile = json.loads((out / 'manifest.json').read_text(encoding='utf-8'))
    candidate = ArmLibrary((out / 'smartphone_integrator.host-candidate').read_bytes(), elf_type=2)
    adapter = ArmLibrary((out / f'libsi_adapter.stage{profile["adapter_abi"]}.so').read_bytes())
    base = 0x300000
    reader = SCRATCH + 0x200
    snapshot = SCRATCH + 0x900

    def relocations(section):
        row = adapter.section_names[section]
        return struct.iter_unpack('<II', adapter.data[row[4]:row[4] + row[5]])

    def copy(cpu):
        data = cpu.mem_read(cpu.reg_read(UC_ARM_REG_R1), cpu.reg_read(UC_ARM_REG_R3))
        cpu.mem_write(cpu.reg_read(UC_ARM_REG_R2), bytes(data))
        return 1

    def compare(cpu):
        left, right, count = (cpu.reg_read(r) for r in (UC_ARM_REG_R0, UC_ARM_REG_R1, UC_ARM_REG_R2))
        return int(cpu.mem_read(left, count) != cpu.mem_read(right, count))

    def initialize(cpu):
        addr, value, count = (cpu.reg_read(r) for r in (UC_ARM_REG_R0, UC_ARM_REG_R1, UC_ARM_REG_R2))
        cpu.mem_write(addr, bytes([value & 255]) * count)
        return addr

    def replay(mode):
        guest = Guest()
        guest.load(candidate, candidate.base)
        guest.load(adapter, base)
        cpu = guest.cpu

        def put(addr, value):
            cpu.mem_write(addr, struct.pack('<I', value))

        def call(symbol):
            entry, _, _ = symbol_range(adapter, symbol)
            guest.run(base + entry, SCRATCH + 0x100,
                      {UC_ARM_REG_R0: reader, UC_ARM_REG_R1: 0, UC_ARM_REG_R2: snapshot})
            return cpu.reg_read(UC_ARM_REG_R0)

        for addr, info in relocations('.rel.dyn'):
            if info & 0xff == 23:  # R_ARM_RELATIVE
                value, = struct.unpack('<I', cpu.mem_read(base + addr, 4))
                put(base + addr, base + value)
        imports = {'memcmp': (SCRATCH + 0x400, compare), 'memset': (SCRATCH + 0x500, initialize)}
        symbols = adapter.sections[adapter.section_names['.rel.plt'][6]]
        for addr, info in relocations('.rel.plt'):
            offset, = struct.unpack_from('<I', adapter.data, symbols[4] + (info >> 8) * symbols[9])
            name = adapter.symbol_name(symbols, offset)
            if name in imports:
                target, callback = imports[name]
                guest.mock(target, callback)
                put(base + addr, target)
        guest.mock(reader, copy)
        if mode in ('pristine', 'hook_changed', 'root_claimed'):
            if mode == 'hook_changed':
                cpu.mem_write(profile['hooks']['job']['hook_va'], b'\x00')
            if mode == 'root_claimed':
                put(profile['adapter_root_va'], SCRATCH + 0x1000)
            return call('si_guard_candidate')
        if mode in ('native_job', 'adapter_noop'):
            job = SCRATCH + 0x1200
            table = SCRATCH + 0x1600
            dispatch = profile['hooks']['job']
            handler, _, _ = symbol_range(adapter, 'cb_job')
            put(profile['adapter_root_va'], table)
            put(table + dispatch['slot_offset'], base + handler)
            put(job + 8, 1)
            put(job + 32, 0x1000 if mode == 'adapter_noop' else 2)
            cpu.reg_write(UC_ARM_REG_SP, STACK)
            cpu.reg_write(UC_ARM_REG_LR, SCRATCH + 0x100)
            cpu.reg_write(UC_ARM_REG_R0, job)
            finish = SCRATCH + 0x100 if mode == 'adapter_noop' else dispatch['continuation_va']
            cpu.emu_start(dispatch['entry_va'], finish, count=300)
            assert cpu.reg_read(UC_ARM_REG_PC) == finish, mode
            if mode == 'adapter_noop':
                assert cpu.reg_read(UC_ARM_REG_SP) == STACK, mode
            return cpu.reg_read(UC_ARM_REG_R0)
        ready = profile['readiness']

        def address(name):
            return int(ready[name], 16)

        controller = SCRATCH + 0x2000
        implementation = SCRATCH + 0x4000
        listener = controller + ready['listener_offset']
        put(address('controller_ptr'), controller)
        put(controller, address('controller_vptr'))
        put(controller + ready['impl_offset'], implementation)
        put(implementation + ready['impl_state_offset'], 2 if mode == 'booting' else ready['ready_state'])
        put(address('listener_array') + 4 * ready['carplay_ao'], listener)
        put(listener + ready['listener_vptr_offset'], address('listener_vptr') +
            (4 if mode == 'other_listener_type' else 0))
        return call('si_guard_ready')

    expected = {'pristine': 1, 'hook_changed': 0, 'root_claimed': 0, 'ready': 1,
                'booting': 0, 'other_listener_type': 0, 'native_job': 1, 'adapter_noop': 0}
    result = {mode: replay(mode) for mode in expected}
    assert result == expected, result
    (out / 'adapter-guard-arm-replay.json').write_text(json.dumps(result, indent=2) + '\n', encoding='ascii')
    print('P1002 compiled SI adapter guard and job replay passed (8 paths)')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('directory', type=Path)
    parser.add_argument('--stage2', action='store_true')
    args = parser.parse_args()
    run(args.directory, stage2=args.stage2)
    if (args.directory / ('libsi_adapter.stage2.so' if args.stage2 else 'libsi_adapter.stage1.so')).is_file():
        replay_adapter_guard(args.directory)
