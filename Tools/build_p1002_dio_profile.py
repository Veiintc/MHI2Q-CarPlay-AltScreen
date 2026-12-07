#!/usr/bin/env python3
"""Verify the DIO capture and property-handoff anchors in the original P1002 executable."""

import argparse
import ast
from collections import defaultdict
import json
from pathlib import Path
import struct

from build_p1002_receiver_profile import ArmLibrary, arm_immediate, arm_link_target, pinned_bytes
from build_p1002_qnx_receiver import symbol_range


DIO_SHA256 = '59f8f16fa8471c38970ba6d98e071e7277aa0ded6d6c681cd567b0388da907ea'
REFERENCE_SHA256 = '8e3f3b44b2527cc5653eaf75dcf129d75b5f54416046028a07807c259c699474'
PROBES = {
    0x1472e8: 'process_stop', 0x171c10: 'manager_init', 0x171c38: 'manager_new',
    0x171c50: 'manager_ctor_call', 0x171c60: 'next_new', 0x1675a4: 'display_dimensions',
    0x19a190: 'display_dimensions_table', 0x15c6c0: 'server_delegate_call',
    0x1586ec: 'provider_post_wait', 0x157454: 'property_wait_wrapper',
    0x17638c: 'signal_entry', 0x176488: 'wait_entry', 0x160a74: 'worker_result',
    0x15b498: 'destructor_release',
}
COPY_PROPERTY = '_ZN3dio11CDIOManager28s_serverCopyPropertyCallbackEP28AirPlayReceiverServerPrivateP9CFLStringPKvPiPv'
SESSION_CREATED = '_ZN3dio11CDIOManager24s_sessionCreatedCallbackEP28AirPlayReceiverServerPrivateP29AirPlayReceiverSessionPrivatePv'
SESSION_FAILED = '_ZN3dio11CDIOManager31s_sessionCreationFailedCallbackEP28AirPlayReceiverServerPrivateiPv'


def require(condition, message):
    if not condition:
        raise ValueError(message)


def reference_sequences(reference):
    """Read the upstream fingerprints as data; never run its script."""
    tree = ast.parse(pinned_bytes(reference, REFERENCE_SHA256))
    tables = [node.value for node in ast.walk(tree) if isinstance(node, ast.Assign)
              and isinstance(node.targets[0], ast.Name) and node.targets[0].id == 'expected_bytes']
    require(len(tables) == 1 and isinstance(tables[0], ast.Dict), 'Expected one upstream DIO fingerprint table')
    table = tables[0]
    result = {ast.literal_eval(key): bytes.fromhex(ast.literal_eval(value.args[0]))
              for key, value in zip(table.keys, table.values)}
    require(result.keys() == PROBES.keys(), 'Upstream DIO fingerprint coverage changed')
    return result


def normalized(word):
    if word & 0x0e000000 == 0x0a000000:
        return word & 0xff000000
    if word & 0x0f7f0000 == 0x051f0000:
        return word & 0xfffff000
    return word


def normalized_hits(image, sequences):
    result = {}
    regions = []
    for _, offset, address, _, length, _, flags, _ in image.loads:
        if not flags & 1:
            continue
        size = length - length % 4
        words = [normalized(word) for word, in struct.iter_unpack('<I', image.data[offset:offset + size])]
        starts = defaultdict(list)
        for index, word in enumerate(words):
            starts[word].append(index)
        regions.append((address, words, starts))
    for previous, data in sequences.items():
        if previous == 0x19a190:  # Static display table, not ARM instructions.
            result[previous] = [image.base + address for address in image.executable_matches(data)]
            continue
        pattern = [normalized(w) for w, in struct.iter_unpack('<I', data)]
        result[previous] = [address + 4 * start for address, words, starts in regions
                            for start in starts[pattern[0]] if words[start:start + len(pattern)] == pattern]
    return result


def cstring_at(image, address):
    for _, offset, start, _, length, _, _, _ in image.loads:
        if start <= address < start + length:
            begin = offset + address - start
            end = image.data.index(b'\0', begin, offset + length)
            return image.data[begin:end].decode('ascii')
    raise ValueError(f'DIO string {address:#x} is outside the file-backed image')


def interface_route(image):
    def word(address):
        return image.executable_words(address - image.base, 1)[0]

    def literal(address):
        return word(address + 8 + (word(address) & 0xfff))

    loads = {0x15d4c0: 0xe59f4a44, 0x15d4d4: 0xe08f4004,
             0x15d7b0: 0xe59f677c, 0x15d7b8: 0xe084c006, 0x15d7c8: 0xe58dc000,
             0x15d7d0: 0xe59fc76c, 0x15d7dc: 0xe084c00c}
    require(all(word(address) == encoded for address, encoded in loads.items()),
            'P1002 network-interface argument setup changed')
    require(word(0x15d7c4) & 0xfffff000 == 0xe28cc000, 'P1002 interface property addend changed')
    base = (0x15d4d4 + 8 + literal(0x15d4c0)) & 0xffffffff
    property_address = (base + literal(0x15d7b0) + arm_immediate(word(0x15d7c4))) & 0xffffffff
    default_value = (base + literal(0x15d7d0)) & 0xffffffff
    require(cstring_at(image, property_address + 8) == 'interfaceName'
            and cstring_at(image, default_value) == 'carplay0', 'Unexpected stock network-interface property')
    callsite = 0x15d7ec
    require(image.plt_import(arm_link_target(callsite - image.base, word(callsite))) == 'CFObjectSetPropertyCString',
            'P1002 stock network-interface property no longer uses CFObjectSetPropertyCString')
    return {'setter_return': callsite + 4, 'property': property_address, 'stock_value': 'carplay0'}


def airplay_thread_entry(image, address):
    def word(relative):
        return image.executable_words(address + relative - image.base, 1)[0]

    instructions = {0x04: 0xe59f4080, 0x10: 0xe08f4004, 0x44: 0xe59f1050,
                    0x54: 0xe0841001, 0x6c: 0xe2870f52}
    require(all(word(relative) == expected for relative, expected in instructions.items()),
            'DIO start-thread message setup changed')
    base = address + 0x18 + word(0x8c)
    message = (base + word(0x9c)) & 0xffffffff
    require(cstring_at(image, message) == 'AirPlayThread', 'Unexpected DIO start-thread message')
    return {'start_entry': address, 'event_message': 'AirPlayThread'}



def si_transport_profile(image):
    """Locate the stock DIO interfaces used by an SI-owned wireless child."""
    def words(address, count=1):
        return image.executable_words(address - image.base, count)

    def vtable(symbol, minimum_slots):
        address, offset, size = symbol_range(image, symbol)
        require(size >= minimum_slots * 4 and size % 4 == 0, f'Unexpected {symbol} size')
        return address, struct.unpack_from(f'<{size // 4}I', image.data, offset)

    def thunk(target, entry, adjustment):
        adjust, branch = words(entry, 2)
        require(adjust == 0xe2400000 | adjustment and branch >> 24 == 0xea
                and arm_link_target(entry + 4, branch | 0x01000000) == target,
                f'Unexpected this-adjusting thunk at {entry:#x}')

    service_table, service = vtable('_ZTVN3dio10CSIServiceE', 27)
    require(service[:2] == (0, 0) and service[24:26] == (0xffffffd4, 0),
            'Unexpected CSIService vtable prefix or 44-byte secondary base')
    init, notify, notify_secondary = service[2], service[16], service[26]
    for entry in service[2:17]:
        words(entry)
    thunk(notify, notify_secondary, 44)

    retain = words(init + 0xa0, 8)
    require(retain[:2] == (0xe1a01006, 0xe2850f92)
            and retain[3:7] == (0xe5953218, 0xe5950070, 0xe3530000, 0x05858218),
            'The stock init no longer retains the device or assigns its ASI client at the expected offsets')
    retain_entry = arm_link_target(init + 0xa8, retain[2])
    require(image.plt_import(retain_entry - image.base) == '_ZN4util20SharedPtrDefaultBaseaSERKS0_',
            'CSIService init no longer calls the stock SharedPtr assignment')

    # State 1 (transport setup complete) is the first case in the native notify jump table.
    require(words(notify + 0x38, 2) == (0xe2453001, 0xe5845254)
            and words(notify + 0x44)[0] == 0x908ff103,
            'Unexpected native transport event dispatch')
    setup_branch = notify + 0x4c
    branch, = words(setup_branch)
    require(branch >> 24 == 0xea, 'CSIService no longer dispatches transport setup through a branch')
    setup = arm_link_target(setup_branch, branch | 0x01000000)
    complete = words(setup, 5)
    require(complete[:4] == (0xe1a00004, 0xe3a01001, 0xe28dd008, 0xe8bd41f0)
            and complete[4] >> 24 == 0xea, 'Unexpected CSIService transport setup state')
    state = arm_link_target(setup + 16, complete[4] | 0x01000000)
    require(words(state + 0xd4, 10) == (0xe5973218, 0xe1a01006, 0xe5933004, 0xe5932004,
                                       0xe2822012, 0xe7933102, 0xe1a00003, 0xe5933000,
                                       0xe5933000, 0xe12fff33),
            'Unexpected stock ASI registration or state callback slot')

    location_table, location = vtable('_ZTVN3dio18CIAP2ServiceCinemoE', 28)
    require(location[:2] == (0, 0) and location[23:25] == (0xfffffffc, 0),
            'Unexpected CIAP2ServiceCinemo primary or 4-byte secondary base')
    send, send_secondary = location[7], location[27]
    thunk(send, send_secondary, 4)
    _, gps_job = vtable('_ZTVN3dio27CIAP2ServiceJob_SendGPSDataE', 5)
    require(words(gps_job[4] + 0x18, 5) == (0xe5903004, 0xe284101c, 0xe2800004, 0xe5933008, 0xe12fff33),
            'GPS job no longer calls slot 2 of the 4-byte secondary base')
    # The stock target also references its own onJob_sendGPSData log label.
    require(words(send + 0xc, 4) == (0xe59f41ac, 0xe24dd0c0, 0xe1a05001, 0xe08f4004)
            and words(send + 0xe0)[0] == 0xe59f30e4, 'Unexpected GPS method literal loads')
    label = (send + 0x20 + words(send + 0x1c0)[0] + words(send + 0x1cc)[0]) & 0xffffffff
    require(cstring_at(image, label) == 'onJob_sendGPSData', 'Unexpected stock GPS callback label')

    return {
        'service_table': service_table + 8, 'service_entries': service[2:17],
        'notify_secondary_slot': service_table + 26 * 4, 'notify_secondary': notify_secondary,
        'state': state, 'retain_device': retain_entry,
        'gps_primary_slot': location_table + 7 * 4, 'gps_primary': send,
        'gps_secondary_slot': location_table + 27 * 4, 'gps_secondary': send_secondary,
    }


def prove_profile(image, matches):
    selected = {ref: hits[0] for ref, hits in matches.items() if len(hits) == 1}

    def admit(ref, address):
        require(address in matches[ref], f'{PROBES[ref]} did not match its independent ABI anchor')
        selected[ref] = address

    def words(address, count):
        return image.executable_words(address - image.base, count)

    def imported(address, expected):
        link, = words(address, 1)
        require(image.plt_import(arm_link_target(address - image.base, link)) == expected,
                f'DIO {address:#x} does not call {expected}')

    def jump(address):
        word, = words(address, 1)
        require(word >> 24 == 0xea, f'Expected an ARM tail branch at {address:#x}')
        return arm_link_target(address, word | 0x01000000)

    copy_callback = image.base + image.exported_symbol(COPY_PROPERTY)
    vtable, vtable_file, vtable_size = symbol_range(image, '_ZTVN3dio11CDIOManagerE')
    require(vtable_size >= 12, 'DIO manager vtable is too small for its destructor slot')
    destructor, = struct.unpack_from('<I', image.data, vtable_file + 8)
    admit(0x1586ec, copy_callback + 0x5c)
    admit(0x15b498, destructor + 0x184)
    admit(0x171c10, selected[0x171c38] - 0x28)

    wait = selected[0x157454]
    admit(0x176488, jump(wait + 8))
    require(arm_link_target(selected[0x1586ec] + 12, words(selected[0x1586ec] + 12, 1)[0]) == wait,
            'DIO copy-property callback no longer waits through the expected wrapper')
    worker = [address for address in matches[0x160a74] if selected[0x15c6c0] < address < selected[0x1675a4]]
    require(len(worker) == 1, 'DIO worker result is ambiguous between its surrounding verified guards')
    admit(0x160a74, worker[0])
    admit(0x17638c, jump(worker[0] + 0x28))
    require(selected.keys() == PROBES.keys(), 'Some DIO fingerprints remain unresolved')

    imported(selected[0x15c6c0] + 4, 'AirPlayReceiverServerSetDelegate')
    imported(selected[0x15b498] + 12, 'CFRelease')
    imported(selected[0x17638c] + 0x18, 'pthread_mutex_lock')
    imported(selected[0x1472e8] + 16, 'kill')
    imported(selected[0x171c38] + 12, '_ZnwjRKSt9nothrow_t')
    imported(selected[0x171c60] + 8, '_ZnwjRKSt9nothrow_t')
    require(words(selected[0x171c38], 1)[0] == 0xe3a00e2f and words(selected[0x171c60], 1)[0] == 0xe3a00070,
            'DIO manager or companion allocation size changed')

    return {
        'map': {PROBES[ref]: {'reference_va': ref, 'p1002_va': selected[ref],
                             'initial_matches': len(matches[ref])} for ref in PROBES},
        'manager': {'vptr': vtable + 8, 'destructor': destructor, 'allocation_bytes': 0x2f0,
                    'new_return': selected[0x171c38] + 16, 'next_new_return': selected[0x171c60] + 12},
        'property_delegate': {
            'set_delegate_return': selected[0x15c6c0] + 8,
            'copy_property_export': copy_callback,
            'session_created_export': image.base + image.exported_symbol(SESSION_CREATED),
            'session_failed_export': image.base + image.exported_symbol(SESSION_FAILED),
        },
        'network_interface_route': interface_route(image),
        'mdns_process_stop_return': selected[0x1472e8] + 20,
        'airplay_thread': airplay_thread_entry(image, wait + 12),
    }


def build(dio_path, reference):
    image = ArmLibrary(pinned_bytes(dio_path, DIO_SHA256), elf_type=2)
    matches = normalized_hits(image, reference_sequences(reference))
    return {'target': 'MHI2Q_CN_AUG22_P1002', 'dio_manager_sha256': DIO_SHA256,
            'upstream_reference_sha256': REFERENCE_SHA256, **prove_profile(image, matches),
            'runtime_verified': False}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--dio-manager', required=True, type=Path)
    parser.add_argument('--reference', required=True, type=Path)
    parser.add_argument('--verify', type=Path)
    args = parser.parse_args()
    try:
        result = build(args.dio_manager, args.reference)
        if args.verify:
            require(json.loads(args.verify.read_text(encoding='utf-8')) == result, 'Stored DIO profile differs')
            print(f'Verified {len(result["map"])} DIO capture and property-handoff anchors')
        else:
            print(json.dumps(result, indent=2))
    except (OSError, ValueError) as error:
        raise SystemExit(str(error)) from error
