#!/usr/bin/env python3
"""Replay the compiled P1002 SI transport install against the stock DIO image."""

import argparse
import json
from pathlib import Path
import struct

from unicorn.arm_const import UC_ARM_REG_R0, UC_ARM_REG_R1, UC_ARM_REG_R2

from build_p1002_dio_profile import DIO_SHA256, si_transport_profile
from build_p1002_qnx_receiver import symbol_range
from build_p1002_receiver_profile import ArmLibrary, pinned_bytes
from test_p1002_wireless_arm_fixtures import Guest, SCRATCH


BRIDGE_BASE = 0x300000
FINISH = SCRATCH + 0x100
MANAGER = SCRATCH + 0x2000


def exercise(stock, bridge, profile, scenario):
    guest = Guest()
    cpu = guest.cpu
    guest.load(stock, stock.base)
    guest.load(bridge, BRIDGE_BASE)

    def get(address):
        return struct.unpack('<I', cpu.mem_read(address, 4))[0]

    def put(address, value):
        cpu.mem_write(address, struct.pack('<I', value))

    def symbol(name):
        return BRIDGE_BASE + symbol_range(bridge, name)[0]

    def invoke(address, *args):
        registers = dict(zip((UC_ARM_REG_R0, UC_ARM_REG_R1, UC_ARM_REG_R2), args))
        guest.run(address, FINISH, registers)
        return cpu.reg_read(UC_ARM_REG_R0)

    def string(address):
        return bytes(cpu.mem_read(address, 128)).partition(b'\0')[0]

    environment = {'MHI2Q_CP_SI_EPOCH': '9a', 'MHI2Q_CP_SI_SESSION': '12',
                   'MHI2Q_CP_SI_LINK': '7', 'MHI2Q_CP_SI_PARENT_PID': '33',
                   'MHI2Q_DIO_OWNER_MODE': 'wireless'}
    if scenario == 'stock_wired':
        environment = {'MHI2Q_DIO_OWNER_MODE': 'wired'}
    if scenario == 'wired_with_wireless_context':
        environment['MHI2Q_DIO_OWNER_MODE'] = 'wired'
    env_addresses = {}
    for index, (name, value) in enumerate(environment.items()):
        address = SCRATCH + 0x1000 + index * 32
        cpu.mem_write(address, value.encode('ascii') + b'\0')
        env_addresses[name.encode('ascii')] = address

    def strtoull(cpu):
        address = cpu.reg_read(UC_ARM_REG_R0)
        value = string(address)
        put(cpu.reg_read(UC_ARM_REG_R1), address + len(value))
        cpu.reg_write(UC_ARM_REG_R1, 0)
        return int(value, cpu.reg_read(UC_ARM_REG_R2))

    def memset(cpu):
        address = cpu.reg_read(UC_ARM_REG_R0)
        cpu.mem_write(address, bytes([cpu.reg_read(UC_ARM_REG_R1) & 255]) * cpu.reg_read(UC_ARM_REG_R2))
        return address

    imports = {
        'memset': memset,
        'getenv': lambda cpu: env_addresses.get(string(cpu.reg_read(UC_ARM_REG_R0)), 0),
        '__get_errno_ptr': lambda cpu: SCRATCH + 0x1f00,
        'strtoull': strtoull,
        'getppid': lambda cpu: 34 if scenario == 'parent_changed' else 33,
        'strcmp': lambda cpu: int(string(cpu.reg_read(UC_ARM_REG_R0)) != string(cpu.reg_read(UC_ARM_REG_R1))),
        'fputs': lambda cpu: 0,
    }
    calls = []
    for name in ('mhi2q_si_state_install', 'mhi2q_now_playing_capture'):
        imports[name] = lambda cpu, name=name: calls.append((name, cpu.reg_read(UC_ARM_REG_R0))) or 1

    stubs = {name: SCRATCH + 0x400 + index * 4 for index, name in enumerate(imports)}
    for section in ('.rel.dyn', '.rel.plt'):
        relocations = bridge.section_names[section]
        symbols = bridge.sections[relocations[6]]
        data = bridge.data[relocations[4]:relocations[4] + relocations[5]]
        for target, info in struct.iter_unpack('<II', data):
            slot = BRIDGE_BASE + target
            kind = info & 0xff
            if kind == 23:  # R_ARM_RELATIVE
                put(slot, BRIDGE_BASE + get(slot))
                continue
            assert kind in (21, 22), kind
            offset = symbols[4] + (info >> 8) * symbols[9]
            name_offset, value, _, _, _, owner = struct.unpack_from('<IIIBBH', bridge.data, offset)
            name = bridge.symbol_name(symbols, name_offset)
            if name in imports:
                stub = stubs[name]
                guest.mock(stub, imports[name])
                put(slot, stub)
            elif owner:
                put(slot, BRIDGE_BASE + value)
            elif name == '_Stderr':
                put(slot, SCRATCH + 0x1e00)

    service_slot = profile['service_table']
    notify_slot = profile['notify_secondary_slot']
    gps_slot = profile['gps_primary_slot']
    gps_secondary = profile['gps_secondary_slot']
    if scenario == 'unexpected_service_slot':
        put(service_slot + 8, 0)
    if scenario == 'unexpected_gps_slot':
        put(gps_secondary, 0)
    slots = [service_slot + 4 * n for n in range(15)] + [notify_slot, gps_slot, gps_secondary]
    pristine = {slot: get(slot) for slot in slots}
    install = symbol('mhi2q_si_transport_install')
    result = invoke(install, MANAGER)
    if scenario != 'wireless':
        assert result == (0 if scenario == 'stock_wired' else 0xffffffff), scenario
        assert {slot: get(slot) for slot in slots} == pristine, scenario
        return

    assert result == 1 and invoke(install, MANAGER) == 1
    assert invoke(install, MANAGER + 4) == 0xffffffff
    replaced = {service_slot: 'init', service_slot + 4: 'setup', service_slot + 56: 'notify',
                notify_slot: 'notify_base44', gps_slot: 'send_location', gps_secondary: 'send_location_base4'}
    assert {slot: get(slot) for slot in slots} == {**pristine, **{slot: symbol(name) for slot, name in replaced.items()}}

    ready = symbol('mhi2q_si_transport_initialized')
    service, device, client = SCRATCH + 0x3000, SCRATCH + 0x4000, SCRATCH + 0x5000
    put(service + 112, MANAGER)
    put(device, SCRATCH + 0x6000)
    put(device + 4, SCRATCH + 0x7000)

    def native(name, address):
        guest.mock(address, lambda cpu: calls.append((name, cpu.reg_read(UC_ARM_REG_R0),
                                                      cpu.reg_read(UC_ARM_REG_R1))) or 0)

    native('retain', profile['retain_device'])
    native('state', profile['state'])
    native('notify', profile['service_entries'][-1])
    assert invoke(ready, MANAGER) == 0
    assert invoke(get(service_slot), service, device, client) == 1
    assert get(service + 536) == client
    assert invoke(ready, MANAGER) == 1
    assert invoke(get(service_slot + 4), service) == 1
    invoke(get(notify_slot), service + 44, 4)
    assert calls == [('retain', service + 584, device), ('mhi2q_si_state_install', client),
                     ('state', service, 1), ('mhi2q_now_playing_capture', MANAGER),
                     ('mhi2q_now_playing_capture', MANAGER), ('notify', service, 4)], calls


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--stock', type=Path, required=True)
    parser.add_argument('--bridge', type=Path, required=True)
    parser.add_argument('--report', type=Path, required=True)
    args = parser.parse_args()
    stock = ArmLibrary(pinned_bytes(args.stock, DIO_SHA256), elf_type=2)
    bridge = ArmLibrary(args.bridge.read_bytes())
    profile = si_transport_profile(stock)
    runs = ('stock_wired', 'wired_with_wireless_context', 'parent_changed', 'unexpected_service_slot',
            'unexpected_gps_slot', 'wireless')
    for run in runs:
        exercise(stock, bridge, profile, run)
    args.report.write_text(json.dumps({'profile': profile, 'arm_replay': list(runs),
                                      'native_asi_and_metadata_mocked': True, 'vehicle_verified': False},
                                     indent=2) + '\n', encoding='utf-8')
    print(f'Compiled P1002 SI transport replay passed ({len(runs)} scenarios)')


if __name__ == '__main__':
    main()
