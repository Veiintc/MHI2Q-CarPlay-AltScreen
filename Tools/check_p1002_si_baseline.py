"""Compare stock Smartphone Integrator entry points without running or changing either image."""

import argparse
import json
from pathlib import Path
import struct

from build_p1002_dio_profile import cstring_at, normalized
from build_p1002_qnx_receiver import require, symbol_range
from build_p1002_receiver_profile import ArmLibrary, arm_link_target, pinned_bytes


REFERENCE = '606236a81c7c4dafda6fdd08fe6eb27c43252796784da25d9760a7d552ee2af3'
P1002 = '548b336c93dc7773784cd3559a77ea056497a3b6ae6325b49b43ec5e9402d4e1'
ENTRY_POINTS = {'prepare': 0x1800B0, 'cleanup': 0x17FC48, 'connect': 0x165390, 'carplay_device': 0x169518}
REGISTRATION_POINTS = {'stored_upsert': 0x16eef4, 'present_update': 0x16ec90, 'remove': 0x169984,
                       'publish': 0x183678, 'record_constructor': 0x169850}
REGISTRATION_CALLS = {'reference': (0x17c0c4, 0x17c580, 0x16ede0, 0x186808),
                      'p1002': (0x17b014, 0x17b4d0, 0x16df68, 0x1856d8)}
QUEUE_POINTS = {'reference': (0x1293d8, 0x13f4f4), 'p1002': (0x13002c, 0x140c8c)}
FAKE_CONNECT = '_ZTVN10smartphone40CControllerInternalJob_FakeConnectDeviceE'
LISTENER_ARRAY = '_ZN10smartphone30CControllerInternalJobListener15s_listenerArrayE'
CONTROLLER = '_ZN10smartphone31CSmartphoneIntegratorController11s_pInstanceE'
CONTROLLER_VTABLE = '_ZTVN10smartphone31CSmartphoneIntegratorControllerE'
RUNNING_VTABLE = '_ZTVN10smartphone15CSIStateRunningE'
CONNECT_LISTENER = {'reference': 0x1653c0, 'p1002': 0x164598}
CONNECT_HANDLER = {'reference': 0x188070, 'p1002': 0x186e2c}
READY_CALLBACK = {'reference': 0x1806cc, 'p1002': 0x17f57c}


def words(image, address, count):
    return image.executable_words(address - image.base, count)


def entry_matches(reference, stock, points=ENTRY_POINTS, width=16):
    entries = {}
    for name, address in points.items():
        original = words(reference, address, width)
        pattern = tuple(map(normalized, original))
        candidates = stock.executable_matches(struct.pack('<3I', *original[:3]))
        matches = [stock.base + offset for offset in candidates
                   if tuple(map(normalized, stock.executable_words(offset, width))) == pattern]
        require(len(matches) == 1, f'{name} has {len(matches)} matching instruction windows')
        entries[name] = {'reference': hex(address), 'p1002': hex(matches[0]), 'instruction_bytes': 4 * width}
    return entries


def got_slot(image, symbol):
    table = image.section_names['.rel.dyn']
    sym = image.sections[table[6]]
    slots = []
    for offset in range(table[4], table[4] + table[5], table[9]):
        target, info = struct.unpack_from('<II', image.data, offset)
        if info & 0xff != 21:  # R_ARM_GLOB_DAT
            continue
        name, = struct.unpack_from('<I', image.data, sym[4] + (info >> 8) * sym[9])
        if name and image.symbol_name(sym, name) == symbol:
            slots.append(target)
    require(len(slots) == 1, f'Expected one GOT relocation for {symbol}')
    return slots[0]


def dispatch(image):
    vtable, offset, size = symbol_range(image, FAKE_CONNECT)
    require(size >= 20, 'FakeConnectDevice vtable lacks the dispatch slot')
    _, deleting_destructor, entry = struct.unpack_from('<3I', image.data, offset + 8)
    words(image, deleting_destructor, 1)
    code = words(image, entry, 14)
    lookup = arm_link_target(entry + 12, code[3])
    resolve = words(image, lookup, 12)
    require(resolve[:10] == (0xe2402001, 0xe59f301c, 0xe3520004, 0xe08f3003, 0x83a00000,
                             0x812fff1e, 0xe59f200c, 0xe7933002, 0xe7930100, 0xe12fff1e),
            'Unexpected controller listener lookup instructions')
    slot = (lookup + 12 + 8 + resolve[10] + resolve[11]) & 0xffffffff
    require(slot == got_slot(image, LISTENER_ARRAY), 'Controller listener lookup does not bind its named array')
    require(code[10] & 0xfffff000 == 0xe5933000 and code[11] == 0xe12fff33,
            'Unexpected dispatch through the listener vtable')
    return {'vtable': hex(vtable), 'deleting_destructor': hex(deleting_destructor),
            'dispatch': hex(entry), 'listener_lookup': hex(lookup), 'listener_array_got_slot': hex(slot),
            'listener_method_offset': hex(code[10] & 0xfff)}, code


def native_queue(image, role):
    allocator, enqueue = QUEUE_POINTS[role]
    alloc = words(image, allocator, 11)
    require(alloc[:6] == (0xe59f3024, 0xe92d4010, 0xe08f3003, 0xe59f201c, 0xe3a00028, 0xe7931002)
            and alloc[7] == 0xe1a04000 and alloc[9:] == (0xe1a00004, 0xe8bd8010),
            'Unexpected FakeConnectDevice allocation sequence')
    new = arm_link_target(allocator + 24, alloc[6])
    require(image.plt_import(new - image.base) == '_ZnwjRKSt9nothrow_t', 'Job allocator changed its C++ import')
    constructor = arm_link_target(allocator + 32, alloc[8])
    # Both constructors install the exported vtable. P1002 initializes job fields in a helper.
    ctor = words(image, constructor, 17)
    if role == 'reference':
        require(ctor[7:14] == (0xe1a00004, 0xe584201c, 0xe3e02000, 0xe7953003,
                              0xe5842020, 0xe2833008, 0xe5843000), 'Reference job fields changed')
        base_literal, offset_literal = ctor[15:17]
    else:
        require(ctor[6:10] == (0xe1a00005, 0xe7943003, 0xe2833008, 0xe5853000),
                'P1002 job vtable assignment changed')
        initialize = arm_link_target(constructor + 40, ctor[10])
        require(words(image, initialize + 12, 5) == (0xe3e03000, 0xe5843020, 0xe3a03000, 0xe584301c, 0xe8bd8010),
                'P1002 job field initialization changed')
        base_literal, offset_literal = ctor[13:15]
    relocation = (constructor + 0x1c + base_literal + offset_literal) & 0xffffffff
    require(relocation == got_slot(image, FAKE_CONNECT), 'Job constructor points to a different vtable')
    call = words(image, enqueue + 0x94, 7)
    require(call[:6] == (0xe1a00002, 0xe1a01003, 0xe1a02005, 0xe3a03000, 0xe28dd008, 0xe8bd4070)
            and call[6] >> 24 == 0xea, 'Unexpected native queue wrapper arguments')
    queue = arm_link_target(enqueue + 0xac, call[6] | 0x01000000)
    require(words(image, queue + 0x9c, 1) == (0xe3a08001,)
            and words(image, queue + 0x100, 1) == (0xe1a00008,), 'Job queue acceptance boolean changed')
    return {'allocate': hex(allocator), 'constructor': hex(constructor), 'allocation_bytes': 0x28,
            'constructor_vtable_relocation': hex(relocation), 'enqueue': hex(enqueue), 'queue': hex(queue),
            'accepted_value': 1, 'device_offset': 0x1c, 'request_offset': 0x20}


def literal(image, address, register):
    word, = words(image, address, 1)
    require(word & 0xff7ff000 == 0xe51f0000 | (register << 12), 'Expected ARM PC-relative literal load')
    distance = (word & 0xfff) * (1 if word & 0x800000 else -1)
    return words(image, address + 8 + distance, 1)[0]


def zero_branch(image, address):
    word, = words(image, address, 1)
    require(word >> 24 == 0x0a, 'Connection check does not branch on zero')
    return arm_link_target(address, word | 0xeb000000)


def admission(image, role, expected_device_check):
    handler = CONNECT_HANDLER[role]
    _, table, size = symbol_range(image, RUNNING_VTABLE)
    require(size >= 0x28 and struct.unpack_from('<I', image.data, table + 0x24)[0] == handler,
            'Running-state onConnect virtual slot changed')
    require(words(image, handler + 0x10, 1) == (0xe08f4004,), 'Unexpected controller GOT base instruction')
    got = (handler + 0x18 + literal(image, handler + 4, 4)) & 0xffffffff
    require(got == image.section_names['.got'][3], 'Unexpected native GOT base')
    slot = got + literal(image, handler + 0x30, 3)
    require(slot == got_slot(image, CONTROLLER) and words(image, handler + 0x3c, 3) ==
            (0xe7948003, 0xe5983000, 0xe593acc4), 'Controller lookup does not bind the named instance and implementation')

    checks = {'present_device': (0x48, 'no longer present within list'),
              'coding': (0x60, 'not granted by Coding'), 'fec': (0x74, 'not granted by FEC'),
              'connection_method': (0x8c, 'Connection method not supported'), 'carplay_device': (0xa4, None)}
    chain = {}
    for label, (offset, message) in checks.items():
        call = handler + offset
        require(words(image, call + 4, 1)[0] == (0xe3500000 if message else 0xe250c000),
                f'{label} no longer checks its native result')
        target = arm_link_target(call, words(image, call, 1)[0])
        denied = zero_branch(image, call + 8)
        if message:
            address = (got + literal(image, denied + 12, 1)) & 0xffffffff
            require(message in cstring_at(image, address), f'Native denial does not identify {label}')
        else:
            require(target == expected_device_check and words(image, denied + 12, 1) == (0xe3a0300b,),
                    'CarPlay device check or denial changed')
        chain[label] = {'check': hex(target), 'call_site': hex(call), 'denied_branch': hex(denied)}
    return {'running_state_on_connect': hex(handler), 'checks_in_order': chain}


def readiness(image, role, job, connect):
    controller_ptr, _, controller_size = symbol_range(image, CONTROLLER)
    listener_array, _, array_size = symbol_range(image, LISTENER_ARRAY)
    bss = image.section_names['.bss']
    require(controller_size == 4 and array_size >= 8
            and all(bss[3] <= address <= bss[3] + bss[5] - 8 for address in (controller_ptr, listener_array)),
            'Controller storage or listener array does not map into native BSS')
    thunk = CONNECT_LISTENER[role]
    adjust, tail, load, branch = words(image, thunk, 4)
    require(adjust == 0xe24000dc and tail == 0xeaffffff and load == 0xe5922000
            and branch >> 24 == 0xea and arm_link_target(thunk + 12, branch | 0x01000000) == connect,
            'Listener thunk does not recover the controller and call native connect')
    table, offset, length = symbol_range(image, CONTROLLER_VTABLE)
    matches = [pos for pos in range(8, length, 4) if struct.unpack_from('<I', image.data, offset + pos)[0] == thunk]
    require(len(matches) == 1, 'Expected a single controller vtable entry for its connect listener')
    offset_point = matches[0] - int(job['listener_method_offset'], 16)
    require(offset_point >= 8 and struct.unpack_from('<II', image.data, offset + offset_point - 8) ==
            (0xffffff24, 0), 'Controller listener vtable does not have its -0xdc adjustment')
    callback = READY_CALLBACK[role]
    require(words(image, callback + 0x2c, 8) == (0xe3540002, 0x0a000005, 0xe3540003, 0x0a000005,
                                              0xe3540001, 0x13e03000, 0x15853090, 0x0a000001)
            and words(image, callback + 0x54, 2) == (0xe3a03000, 0xe5853090),
            'Native SI readiness callback no longer writes zero on success')
    return {'controller_ptr': hex(controller_ptr), 'controller_vptr': hex(table + 8),
            'impl_offset': 0xcc4, 'impl_state_offset': 0x90, 'ready_state': 0,
            'listener_array': hex(listener_array), 'carplay_ao': 1, 'listener_offset': 0xd8,
            'listener_vptr_offset': 4, 'listener_vptr': hex(table + offset_point),
            'listener_slot_offset': int(job['listener_method_offset'], 16), 'listener_slot_target': hex(thunk)}


def registration(image, role, entries):
    upsert, present, allocate, remove = REGISTRATION_CALLS[role]
    calls = {'stored_upsert': upsert, 'present_update': present, 'record_constructor': allocate,
             'remove': remove, 'publish': remove + 20}
    for name, site in calls.items():
        expected = int(entries[name][role], 16)
        require(arm_link_target(site, words(image, site, 1)[0]) == expected,
                f'Stock registration call no longer targets {name}')
    require(words(image, present + 8, 1) == (0xe59c11b8,) and
            words(image, present + 20, 1) == (0xe59c01c0,), 'Native present-device list offsets changed')
    allocator = arm_link_target(allocate - 8, words(image, allocate - 8, 1)[0])
    require(words(image, allocate - 16, 1) == (0xe3a000d0,) and
            image.plt_import(allocator - image.base) == '_ZnwjRKSt9nothrow_t',
            'Native device record allocation changed')
    ctor = int(entries['record_constructor'][role], 16)
    constructor_calls = (ctor + 0x44, ctor + 0x4c, ctor + 0x54, ctor + 0x5c)
    string_constructors = [arm_link_target(site, words(image, site, 1)[0]) for site in constructor_calls]
    require(len(set(string_constructors)) == 1 and
            (words(image, ctor + 0x14, 1)[0], *[words(image, site - 4, 1)[0] for site in constructor_calls[1:]]) ==
            (0xe2800024, 0xe284004c, 0xe2840074, 0xe284009c), 'Native device record string subobjects changed')
    return {'native_call_sites': {name: hex(site) for name, site in calls.items()}, 'record_bytes': 208,
            'record_string_offsets': [36, 76, 116, 156], 'present_count_offset': 440, 'present_array_offset': 448}



def asi_event_entries(reference, stock):
    names = ('AppState', 'WatchdogState', 'ClientFlushed', 'TeardownIndication', 'RestartRequest')
    reference_alloc = (0x1274b0, 0x127440, 0x1273cc, 0x12735c, 0x1272f4)
    p1002_alloc = (0x12e5fc, 0x12e58c, 0x12e51c, 0x12e4ac, 0x12e43c)
    events = {}
    for index, name in enumerate(names):
        kind = 'CControllerInternalEvent_' + name
        symbol = f'_ZTVN10smartphone{len(kind)}{kind}E'
        sides, dispatch_prefixes = {}, []
        for role, image, alloc in (('reference', reference, reference_alloc[index]),
                                   ('p1002', stock, p1002_alloc[index])):
            code = words(image, alloc, 11)
            require(code[:6] == (0xe59f3024, 0xe92d4010, 0xe08f3003, 0xe59f201c, 0xe3a00020, 0xe7931002)
                    and code[7] == 0xe1a04000 and code[9:] == (0xe1a00004, 0xe8bd8010),
                    f'Unexpected 32-byte ASI allocation for {role} {name}')
            constructor = arm_link_target(alloc + 32, code[8])
            ctor = words(image, constructor, 17)
            require(ctor[1] & 0xffff0f00 == 0xe59f0000 and ctor[4] & 0xffffff00 == 0xe59f3000
                    and ctor[5] in (0xe08f4004, 0xe08f5005), f'Unexpected vtable lookup for {role} {name}')
            slot = (constructor + 28 + ctor[3 + (ctor[1] & 0xff) // 4]
                    + ctor[6 + (ctor[4] & 0xff) // 4]) & 0xffffffff
            require(slot == got_slot(image, symbol), f'{role} ASI constructor differs for {name}')
            table, file_offset, size = symbol_range(image, symbol)
            require(size >= 20, f'ASI vtable lacks native slots for {name}')
            prefix, rtti, _, destroy, dispatch = struct.unpack_from('<5I', image.data, file_offset)
            require(prefix == rtti == 0, f'Unexpected ASI vtable prefix for {name}')
            delete_call = arm_link_target(destroy + 40, words(image, destroy + 40, 1)[0])
            require(image.plt_import(delete_call - image.base) == '_ZdlPv', f'Wrong ASI deleting destructor for {name}')
            dispatch_prefixes.append(tuple(map(normalized, words(image, dispatch, 12))))
            sides[role] = {'allocate': hex(alloc), 'constructor': hex(constructor), 'vptr': hex(table + 8),
                           'dispatch': hex(dispatch), 'delete': hex(destroy)}
        require(dispatch_prefixes[0] == dispatch_prefixes[1], f'ASI event dispatch differs for {name}')
        events[name] = sides

    native = entry_matches(reference, stock, {'state_enum': 0x170cc4, 'controller_state': 0x165198}, width=8)
    for name, sites, expected in (
        ('handler_event', ((0x17fcdc, 0x180234), (0x17eb8c, 0x17f0e4)), (0x12584c, 0x12c87c)),
        ('schedule', ((0x17fde8, 0x1801ec), (0x17ec98, 0x17f09c)), (0x17f2b8, 0x17e1e8)),
    ):
        native[name] = {}
        for role, image, callsites, address in zip(('reference', 'p1002'), (reference, stock), sites, expected):
            require(all(arm_link_target(site, words(image, site, 1)[0]) == address for site in callsites),
                    f'{role} prepare and cleanup no longer call the expected {name} routine')
            native[name][role] = hex(address)
    imports = ('_ZN4util14UnicodeString89setStringEPKcNS_20UnicodeString_common8EncodingEjb',
               '_ZN4util14UnicodeString8D1Ev')
    for role, image in (('reference', reference), ('p1002', stock)):
        matches = {name: hex(image.base + offset) for name, offset in image.arm_plt_imports() if name in imports}
        require(set(matches) == set(imports), f'{role} is missing a UnicodeString import')
        native.setdefault('string_imports', {})[role] = matches
    return {'events': events, 'callbacks': native}


def compare(reference_path, p1002_path):
    reference = ArmLibrary(pinned_bytes(reference_path, REFERENCE), elf_type=2)
    stock = ArmLibrary(pinned_bytes(p1002_path, P1002), elf_type=2)
    reference_job, a = dispatch(reference)
    stock_job, b = dispatch(stock)
    require(int(reference_job['dispatch'], 16) == 0x128dbc, 'Reference job slot changed')
    require(all(normalized(a[i]) == normalized(b[i]) for i in range(14) if i != 10),
            'FakeConnectDevice job or argument layout differs beyond the listener method slot')
    entries = entry_matches(reference, stock)
    registration_entries = entry_matches(reference, stock, REGISTRATION_POINTS, width=32)
    readiness_profiles, admission_paths, registration_paths = {}, {}, {}
    for role, image, job in (('reference', reference, reference_job), ('p1002', stock, stock_job)):
        readiness_profiles[role] = readiness(image, role, job, int(entries['connect'][role], 16))
        admission_paths[role] = admission(image, role, int(entries['carplay_device'][role], 16))
        registration_paths[role] = registration(image, role, registration_entries)
    return {'reference_sha256': REFERENCE, 'p1002_sha256': P1002,
            'entry_instruction_matches': entries, 'readiness': readiness_profiles, 'admission': admission_paths,
            'registration_entries': registration_entries, 'registration': registration_paths,
            'fake_connect_job': {'reference': reference_job, 'p1002': stock_job},
            'native_queue': {'reference': native_queue(reference, 'reference'), 'p1002': native_queue(stock, 'p1002')},
            'asi_event_entries': asi_event_entries(reference, stock),
            'runtime_admission_verified': False, 'installable': False}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--reference', type=Path, required=True)
    parser.add_argument('--p1002', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    result = compare(args.reference, args.p1002)
    args.output.write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')
    print('PASS: matched SI entries, queue, readiness, connection checks, device registration and ASI event entries')
