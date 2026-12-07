#!/usr/bin/env python3
"""Replay stock SI connection checks on synthetic records, entirely on the host."""

import argparse
import json
from pathlib import Path
import struct

from unicorn import UC_HOOK_CODE
from unicorn.arm_const import UC_ARM_REG_LR, UC_ARM_REG_R0, UC_ARM_REG_R1, UC_ARM_REG_R2, UC_ARM_REG_SP

from build_p1002_receiver_profile import ArmLibrary, pinned_bytes
from check_p1002_si_baseline import CONTROLLER, P1002, REFERENCE, admission, got_slot, literal
from test_p1002_wireless_arm_fixtures import Guest, SCRATCH, STACK


def input_memory(guest, *, device_present=True, coding=True, feature_enabled=True, method=True,
                 usb_slot=0, usb_slot_verified=True, transport=1):
    """Return the synthetic data proxy, with separate device and connector state."""
    proxy, array, record = (SCRATCH + offset for offset in (0x2000, 0x4000, 0x5000))
    for address, value in (
        (proxy + 0x1b8, int(device_present)),
        (proxy + 0x1c0, array),
        (proxy + 0x410, 3),
        (proxy + 0x404, 1),
        (proxy + 0x3fc, int(feature_enabled)),
        (proxy + 0x3d4, 1),
        (array, record),
        (record, 77),
        (record + 0x1c, transport),
        (record + 0x20, 2 if method else 0),
        (record + 8 + 0x0bc, usb_slot),
    ):
        guest.cpu.mem_write(address, struct.pack('<I', value))
    guest.cpu.mem_write(proxy + 0x3f1, bytes([int(coding)]))
    if 0 <= usb_slot < 3:
        guest.cpu.mem_write(proxy + 0x26a + usb_slot * 68, bytes([int(usb_slot_verified)]))
    return proxy


def replay(image, info, expected, **record):
    guest = Guest()
    guest.load(image, image.base)
    proxy = input_memory(guest, **record)
    state, instance, controller, trace = (SCRATCH + offset for offset in (0x1000, 0x6000, 0x6100, 0x7500))
    handler = int(info['running_state_on_connect'], 16)
    trace_slot = image.section_names['.got'][3] + literal(image, handler + 8, 9)
    for address, value in ((state + 0x60, proxy), (got_slot(image, CONTROLLER), instance),
                           (instance, controller), (controller + 0xcc4, SCRATCH + 0x7000),
                           (trace_slot, trace), (trace + 0x38, 4)):
        guest.cpu.mem_write(address, struct.pack('<I', value))

    visited = []
    ended = []

    def hook(address, label, stop=False):
        def observe(cpu, _address, _size, _data):
            if stop:
                ended.append(label)
                cpu.emu_stop()
            else:
                visited.append(label)
        guest.cpu.hook_add(UC_HOOK_CODE, observe, begin=address, end=address)

    for label, check in info['checks_in_order'].items():
        hook(int(check['check'], 16), label)
        hook(int(check['denied_branch'], 16), label, stop=True)
    hook(handler + 0xb0, 'checks_passed', stop=True)

    for register, value in ((UC_ARM_REG_SP, STACK), (UC_ARM_REG_LR, SCRATCH + 0x100),
                            (UC_ARM_REG_R0, state), (UC_ARM_REG_R1, 77), (UC_ARM_REG_R2, 0)):
        guest.cpu.reg_write(register, value)
    guest.cpu.emu_start(handler, SCRATCH + 0x100, count=10000)
    order = list(info['checks_in_order'])
    expected_order = order if expected == 'checks_passed' else order[:order.index(expected) + 1]
    assert ended == [expected] and visited == expected_order, (expected, ended, visited)
    return {'checks_executed': visited, 'outcome': ended[0]}


def main(reference, stock, output):
    cases = (
        ('missing_record', 'present_device', {'device_present': False}),
        ('coding_off', 'coding', {'coding': False}),
        ('fec_off', 'fec', {'feature_enabled': False}),
        ('carplay_method_missing', 'connection_method', {'method': False}),
        ('wired_slot_unverified', 'carplay_device', {'usb_slot_verified': False}),
        ('wired_slot_verified', 'checks_passed', {}),
        ('second_wired_slot_verified', 'checks_passed', {'usb_slot': 1}),
        ('third_wired_slot_verified', 'checks_passed', {'usb_slot': 2}),
        ('out_of_range_wired_slot', 'carplay_device', {'usb_slot': 3}),
        ('wireless_record_no_usb_slot', 'carplay_device', {'transport': 2, 'usb_slot': 0xffffffff}),
    )
    results = {}
    for role, path, digest, device_check in (('reference', reference, REFERENCE, 0x169518),
                                             ('p1002', stock, P1002, 0x1685e0)):
        image = ArmLibrary(pinned_bytes(path, digest), elf_type=2)
        info = admission(image, role, device_check)
        results[role] = {name: replay(image, info, outcome, **record) for name, outcome, record in cases}
    report = {'synthetic_records': True, 'stock_checks_executed': True,
              'stopped_before_native_admission_side_effects': True, 'results': results}
    output.write_text(json.dumps(report, indent=2) + '\n', encoding='ascii')
    print(f'PASS: both stock SI images executed all {len(cases)} connection-check scenarios')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--reference', type=Path, required=True)
    parser.add_argument('--p1002', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    main(args.reference, args.p1002, args.output)
