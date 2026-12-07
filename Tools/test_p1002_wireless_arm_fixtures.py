#!/usr/bin/env python3
"""Exercise the assembled P1002 ARM code with synthetic SDK and loader calls."""

import argparse
import hashlib
import json
from pathlib import Path
import struct

from unicorn import Uc, UC_ARCH_ARM, UC_HOOK_CODE, UC_MODE_ARM, UC_MODE_LITTLE_ENDIAN
from unicorn.arm_const import (UC_ARM_REG_CPSR, UC_ARM_REG_LR, UC_ARM_REG_PC, UC_ARM_REG_R0,
                               UC_ARM_REG_R1, UC_ARM_REG_R2, UC_ARM_REG_R3, UC_ARM_REG_R5,
                               UC_ARM_REG_R6, UC_ARM_REG_R7, UC_ARM_REG_SP, UC_CPU_ARM_CORTEX_A9)

from build_p1002_qnx_receiver import released_receiver, symbol_range
from build_p1002_receiver_profile import ArmLibrary


SCRATCH = 0x70000000
STACK = SCRATCH + 0xff00


def read_verified(path, sha256):
    data = path.read_bytes()
    assert hashlib.sha256(data).hexdigest() == sha256, path
    return data


class Guest:
    def __init__(self):
        self.cpu = Uc(UC_ARCH_ARM, UC_MODE_ARM | UC_MODE_LITTLE_ENDIAN)
        self.cpu.ctl_set_cpu_model(UC_CPU_ARM_CORTEX_A9)
        self.cpu.mem_map(SCRATCH, 0x10000)
        self.cpu.reg_write(UC_ARM_REG_CPSR, 0x10)

    def load(self, image, base):
        extent = max(row[2] - image.base + row[5] for row in image.loads)
        self.cpu.mem_map(base, (extent + 4095) & -4096)
        for _, offset, address, _, size, _, _, _ in image.loads:
            if size:
                self.cpu.mem_write(base + address - image.base, image.data[offset:offset + size])

    def mock(self, address, callback):
        def intercept(cpu, pc, size, _):
            cpu.reg_write(UC_ARM_REG_R0, callback(cpu))
            cpu.reg_write(UC_ARM_REG_PC, cpu.reg_read(UC_ARM_REG_LR))
        self.cpu.hook_add(UC_HOOK_CODE, intercept, begin=address, end=address)

    def run(self, start, end, registers=None):
        self.cpu.reg_write(UC_ARM_REG_SP, STACK)
        self.cpu.reg_write(UC_ARM_REG_LR, SCRATCH + 0x100)
        for reg, value in (registers or {}).items():
            self.cpu.reg_write(reg, value)
        self.cpu.emu_start(start, end, count=100000)
        assert self.cpu.reg_read(UC_ARM_REG_PC) == end, 'ARM path did not reach the expected return'
        assert self.cpu.reg_read(UC_ARM_REG_SP) == STACK, 'ARM path did not restore SP'


def bluetooth_trial(image, profile, failure=None, *, loopback=None):
    guest = Guest()
    guest.load(image, image.base)
    imports = {key: data['virtual_address'] for key, data in profile['bridge_imports'].items()}
    imports.update({key: data['virtual_address'] for key, data in profile['private_bindings'].items()})
    calls, added_records, removed_records, registration, worker = [], [], [], [], []

    def sdk(name, cpu):
        calls.append(name)
        arg = cpu.reg_read(UC_ARM_REG_R0)
        if name == 'rfcomm_register':
            granted = cpu.reg_read(UC_ARM_REG_R1)
            assert int.from_bytes(cpu.mem_read(arg + 12, 2), 'little') == 5035
            registration[:] = [arg, granted]
            cpu.mem_write(granted, b'\x03')
        elif name == 'sdp_add':
            assert bytes(cpu.mem_read(arg + 8, 1)) == bytes([2 if not added_records else 1])
            if failure == 'second_sdp' and added_records:
                return 18
            added_records.append(arg)
        elif name == 'pthread_create':
            if failure == 'worker':
                return 1
            worker.append(cpu.reg_read(UC_ARM_REG_R2))
        elif name == 'sdp_remove':
            removed_records.append(arg)
        elif name == 'rfcomm_deregister':
            assert [arg, cpu.reg_read(UC_ARM_REG_R1)] == registration
        return 0

    for name in ('rfcomm_register', 'rfcomm_deregister', 'sdp_add', 'sdp_remove', 'pthread_create', 'eir_request'):
        guest.mock(imports[name], lambda cpu, name=name: sdk(name, cpu))

    hooks = profile['verified_startup_hooks']
    owner = SCRATCH + 0x1000
    guest.cpu.mem_write(owner + 0x764, b'\x3d')
    startup = hooks['startup']
    guest.run(startup['virtual_address'], startup['resume_virtual_address'], {UC_ARM_REG_R5: owner})
    assert guest.cpu.reg_read(UC_ARM_REG_R3) == 0x3d, 'Original startup load was not replayed'
    expected = ['rfcomm_register', 'sdp_add', 'sdp_add']
    if failure == 'second_sdp':
        expected += ['sdp_remove', 'rfcomm_deregister']
    elif failure == 'worker':
        expected += ['pthread_create', 'sdp_remove', 'sdp_remove', 'rfcomm_deregister']
    else:
        expected += ['pthread_create', 'eir_request']
    assert calls == expected and removed_records == (list(reversed(added_records)) if failure else [])
    guest.run(startup['virtual_address'], startup['resume_virtual_address'], {UC_ARM_REG_R5: owner})
    assert calls == expected, 'Second startup attempted another SDK registration'

    eir = SCRATCH + 0x2000
    advertisement = b'\x02\x01\x06'
    guest.cpu.mem_write(eir, advertisement)
    publication = hooks['eir_publish']

    def publish(length):
        guest.run(publication['virtual_address'], publication['resume_virtual_address'],
                  {UC_ARM_REG_R0: length, UC_ARM_REG_R2: length, UC_ARM_REG_R6: owner, UC_ARM_REG_R7: eir})
        a = guest.cpu.reg_read(UC_ARM_REG_R0)
        assert guest.cpu.reg_read(UC_ARM_REG_R2) == a
        assert bytes(guest.cpu.mem_read(owner + 0x40c, 1)) == bytes([a])
        return a

    size = publish(len(advertisement))
    assert size == len(advertisement) + (0 if failure else 18)
    assert bytes(guest.cpu.mem_read(eir, len(advertisement))) == advertisement
    if not failure:
        assert bytes(guest.cpu.mem_read(eir + len(advertisement), 2)) == b'\x11\x07'
        assert publish(size) == size, 'EIR hook appended a second advertisement'
    assert calls == expected
    if loopback:
        bluetooth_loopback_trial(guest, image, imports, worker[0], loopback)


def bluetooth_loopback_trial(guest, image, imports, worker, scenario):
    destination = 57342
    calls = []
    imports['getsockname'] = image.base + dict(image.arm_plt_imports())['getsockname']

    def socket_call(name, cpu):
        calls.append(name)
        r0, r1, r2 = (cpu.reg_read(reg) for reg in (UC_ARM_REG_R0, UC_ARM_REG_R1, UC_ARM_REG_R2))
        if name == 'socket':
            assert (r0, r1, r2) == (2, 1, 0)
            return 7
        if name == 'connect':
            assert r0 == 7 and r2 == 16
            assert bytes(cpu.mem_read(r1, r2))[:8] == b'\x10\x02\xdf\xfe\x7f\x00\x00\x01'
        if name == 'getsockname':
            assert r0 == 7 and bytes(cpu.mem_read(r2, 4)) == struct.pack('<I', 16)
            if scenario == 'lookup_failure':
                return -1
            size = 8 if scenario == 'short_address' else 16
            port = destination - (scenario == 'different_port')
            cpu.mem_write(r1, struct.pack('!BBH4s8x', 16, 2, port, b'\x7f\x00\x00\x01'))
            cpu.mem_write(r2, struct.pack('<I', size))
        if name == 'close':
            assert r0 == 7
        if name in ('poll', 'usleep'):
            cpu.emu_stop()
        return 0

    for name in ('socket', 'connect', 'getsockname', 'poll', 'close', 'usleep'):
        guest.mock(imports[name], lambda cpu, name=name: socket_call(name, cpu))
    guest.cpu.reg_write(UC_ARM_REG_SP, STACK)
    guest.cpu.emu_start(worker, SCRATCH + 0x100, count=100000)
    expected = ['socket', 'connect']
    if scenario == 'old_self_connect':
        expected += ['poll']
    elif scenario == 'different_port':
        expected += ['getsockname', 'poll']
    else:
        expected += ['getsockname', 'close', 'usleep']
    assert calls == expected, (scenario, calls)


def receiver_trial(receiver, stock, profile, expected):
    guest = Guest()
    receiver_base, stock_base = 0x01000000, 0x03000000
    guest.load(receiver, receiver_base)
    guest.load(stock, stock_base)
    symbols = {name: rva for name, rva in receiver.arm_plt_imports() if name in ('dladdr', 'memcmp')}

    def dladdr(cpu):
        pointer = cpu.reg_read(UC_ARM_REG_R1)
        cpu.mem_write(pointer + 4, struct.pack('<I', stock_base))
        return 1

    def memcmp(cpu):
        left, right, size = (cpu.reg_read(reg) for reg in (UC_ARM_REG_R0, UC_ARM_REG_R1, UC_ARM_REG_R2))
        assert size == 16
        return int(cpu.mem_read(left, size) != cpu.mem_read(right, size))

    guest.mock(receiver_base + symbols['dladdr'], dladdr)
    guest.mock(receiver_base + symbols['memcmp'], memcmp)
    guard = symbol_range(receiver, 'cp210_matches')[0] - receiver.base
    create = next(row['p1002_offset'] for row in profile['public_anchors'] if row['name'] == 'HTTPServerCreate')
    request = profile['verified_delegate_installation']['request_rva']

    def matches(callback):
        guest.run(receiver_base + guard, SCRATCH + 0x100,
                  {UC_ARM_REG_R0: stock_base + create, UC_ARM_REG_R1: stock_base + callback})
        return guest.cpu.reg_read(UC_ARM_REG_R0)

    assert matches(request) == expected
    assert matches(request + 4) == 0
    if expected:
        change = stock_base + profile['probes'][0]['p1002_offset']
        guest.cpu.mem_write(change, bytes([guest.cpu.mem_read(change, 1)[0] ^ 1]))
        assert matches(request) == 0, 'Modified P1002 receiver instruction was accepted'


def main(root, package, loopback_guard_image=None):
    image_dir = root / 'bluetooth-image'
    image_report = json.loads((image_dir / 'image-report.json').read_text(encoding='utf-8'))
    image = ArmLibrary(read_verified(image_dir / 'btstack-p1002-offline.elf', image_report['image_sha256']), elf_type=2)
    bp = json.loads((root / 'bluetooth-profile.json').read_text(encoding='utf-8'))
    for failure in (None, 'second_sdp', 'worker'):
        bluetooth_trial(image, bp, failure)
    print('PASS: actual P1002 ARM startup/EIR hooks; SDK registration order, rollback, and no duplicate advertising')
    if loopback_guard_image:
        bluetooth_trial(image, bp, loopback='old_self_connect')
        guarded = ArmLibrary(loopback_guard_image.read_bytes(), elf_type=2)
        for scenario in ('same_port', 'different_port', 'lookup_failure', 'short_address'):
            bluetooth_trial(guarded, bp, loopback=scenario)
        print('PASS: P1002 ARM worker rejects self-connect and invalid socket addresses; normal loopback reaches poll')

    receiver_dir = root / 'receiver-qnx'
    report = json.loads((receiver_dir / 'receiver-binary-report.json').read_text(encoding='utf-8'))
    profile = json.loads((root / 'receiver-profile.json').read_text(encoding='utf-8'))
    stock = ArmLibrary(read_verified(root / 'libairplay.so', report['p1002_stock_airplay_sha256']))
    receiver = ArmLibrary(read_verified(receiver_dir / 'libcarplay_wireless_stock210.p1002-review.so',
                                        report['candidate_sha256']))
    receiver_trial(ArmLibrary(released_receiver(package)), stock, profile, 0)
    receiver_trial(receiver, stock, profile, 1)
    print('PASS: actual QNX-linked ARM receiver guard accepts the pinned P1002 image and rejects changed input')


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('--root', type=Path, required=True)
    cli.add_argument('--reference-package', type=Path, required=True)
    cli.add_argument('--loopback-guard-image', type=Path)
    args = cli.parse_args()
    main(args.root, args.reference_package, args.loopback_guard_image)
