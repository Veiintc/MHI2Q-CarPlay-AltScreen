#!/usr/bin/env python3
"""Render the P1002 address and instruction guards for the stock210 DIO bridge build."""

import argparse
import difflib
from pathlib import Path
import re
import struct

from build_p1002_dio_profile import DIO_SHA256, build as dio_profile, reference_sequences, si_transport_profile
from build_p1002_receiver_profile import ArmLibrary, pinned_bytes


CAPTURE = 'capture_probe.c'
PROPERTY = 'property_handoff.c'
BRIDGE = 'bridge.c'
SI_TRANSPORT = 'si_transport.c'
SI_LOCATION = 'si_location.c'
BASE = Path('wireless/receiver_bridge')
SOURCES = {
    CAPTURE: 'd687d01ad5640c65871fab852a7b2716b458e208bf25637adadbdb470eb6b0c6',
    PROPERTY: '4398074eb6b89e77577fa98539ebd9e1c6695d0b245c26536620e281aa5656a5',
    BRIDGE: '7d270c496a3764735393708a773249f38fafcd2c4e357e5a25ff35e435953d79',
}
SI_SOURCES = {
    SI_TRANSPORT: '2abe5302455b9a9c610f194904fb17130a62406aca4d3d8c7069f9e2416f6ae9',
    SI_LOCATION: '7ba4a8a3e402413bf46dc8bfa97cd1a5eacfb6bfeb681935d09570cd1c6a99e4',
}
GUARDS = {
    CAPTURE: {'stop_call': 0x1472e8, 'init_prefix': 0x171c10, 'manager_new': 0x171c38,
              'manager_call': 0x171c50, 'next_new': 0x171c60},
    PROPERTY: {'delegate_call': 0x15c6c0, 'provider_post_wait': 0x1586ec,
               'wait_wrapper': 0x157454, 'signal_entry': 0x17638c, 'wait_entry': 0x176488,
               'worker_result': 0x160a74, 'destructor_release': 0x15b498},
    BRIDGE: {},
}


def update_array(text, name, reference, target):
    pattern = re.compile(r'(static const uint8_t\s+' + re.escape(name) + r'\[[^\]]*\]\s*=\s*\{)([^}]*)(\};)')

    def rewrite(match):
        original = bytes(int(value, 16) for value in re.findall(r'0x([0-9a-f]+)', match[2], re.I))
        if original != reference:
            raise ValueError(f'Upstream DIO guard {name} differs from its pinned fingerprint')
        rows = [', '.join(f'{byte:#04x}' for byte in target[first:first + 8])
                for first in range(0, len(target), 8)]
        return match[1] + '\n        ' + ',\n        '.join(rows) + '\n    ' + match[3]

    text, count = pattern.subn(rewrite, text)
    if count != 1:
        raise ValueError(f'Expected one upstream definition of {name}')
    return text


def replace_addresses(text, addresses):
    seen = set()

    def rewrite(match):
        old = int(match[1], 16)
        if old not in addresses:
            return match[0]
        seen.add(old)
        return f'0x{addresses[old]:08x}u'

    text = re.sub(r'\b0x([0-9a-f]{8})u\b', rewrite, text, flags=re.I)
    if seen != addresses.keys():
        raise ValueError('One or more expected upstream address literals are missing')
    return text



def render_si_sources(upstream, profile):
    replacements = {
        SI_TRANSPORT: {
            0x1a4e18: profile['service_table'], 0x1a4e80: profile['notify_secondary_slot'],
            0x164934: profile['state'], 0x113178: profile['retain_device'],
            0x1650dc: profile['service_entries'][-1], 0x1650d4: profile['notify_secondary'],
        },
        SI_LOCATION: {0x1a5734: profile['gps_primary_slot'], 0x17b01c: profile['gps_primary'],
                      0x1a578c: profile['gps_secondary_slot'], 0x17b014: profile['gps_secondary']},
    }
    for name, digest in SI_SOURCES.items():
        path = BASE / name
        original = pinned_bytes(upstream / path, digest).decode('utf-8')
        text = original
        addresses = replacements[name]
        for old in addresses:
            if f'{old:#x}' not in text:
                raise ValueError(f'Missing stock SI address {old:#x} in {name}')
        if name == SI_TRANSPORT:
            rows = [','.join(f'{entry:#x}' for entry in profile['service_entries'][i:i + 5])
                    for i in range(0, len(profile['service_entries']), 5)]
            array = 'const uint32_t expected[]={' + ',\n        '.join(rows) + '};'
            text, count = re.subn(r'const uint32_t expected\[\]=\{[^}]+\};', array, text)
            if count != 1:
                raise ValueError('Missing CSIService vtable guard')
            # Complete all of the transport checks before changing either vtable.
            location = ('#ifdef MHI2Q_BRIDGE_SI_TRANSPORT\n    extern int mhi2q_si_location_install(void);\n'
                        '    if(!mhi2q_si_location_install())return -1;\n#endif\n')
            if text.count(location) != 1 or text.count('    manager=native_manager;\n') != 1:
                raise ValueError('Unexpected DIO SI install sequence')
            text = text.replace(location, '').replace('    manager=native_manager;\n',
                                                      location + '    manager=native_manager;\n')
        text = re.sub(r'\b0x[0-9a-f]+\b', lambda m: f'{addresses.get(int(m[0], 16), int(m[0], 16)):#x}', text)
        text = text.replace('MU1316', 'P1002')
        yield path, original, text


def render_patch(dio, upstream, *, with_si_transport=False):
    reference = upstream / BASE / 'verify_capture_point.py'
    profile = dio_profile(dio, reference)
    image = ArmLibrary(pinned_bytes(dio, DIO_SHA256), elf_type=2)
    fingerprints = reference_sequences(reference)
    locations = {row['reference_va']: row['p1002_va'] for row in profile['map'].values()}
    prop = profile['property_delegate']
    manager = profile['manager']
    route = profile['network_interface_route']
    addresses = {
        CAPTURE: {ref: locations[ref] for ref in GUARDS[CAPTURE].values()},
        PROPERTY: {ref: locations[ref] for ref in GUARDS[PROPERTY].values()},
        BRIDGE: {0x1675a4: locations[0x1675a4], 0x157460: profile['airplay_thread']['start_entry']},
    }
    addresses[CAPTURE].update({
        0x1472fc: profile['mdns_process_stop_return'], 0x15c580: route['setter_return'],
        0x195ef8: route['property'], 0x171c48: manager['new_return'], 0x171c6c: manager['next_new_return'],
        0x1a4848: manager['vptr'], 0x15b314: manager['destructor'],
    })
    addresses[PROPERTY].update({
        0x15c6c8: prop['set_delegate_return'], 0x158690: prop['copy_property_export'],
        0x157a04: prop['session_created_export'], 0x1549f0: prop['session_failed_export'],
    })

    chunks = []
    for name, digest in SOURCES.items():
        path = BASE / name
        original = pinned_bytes(upstream / path, digest).decode('utf-8')
        text = replace_addresses(original, addresses[name])
        for array, ref in GUARDS[name].items():
            signature = fingerprints[ref]
            words = image.executable_words(locations[ref] - image.base, len(signature) // 4)
            text = update_array(text, array, signature, struct.pack(f'<{len(words)}I', *words))
        chunks.extend(difflib.unified_diff(original.splitlines(keepends=True), text.splitlines(keepends=True),
                                           fromfile='a/' + path.as_posix(), tofile='b/' + path.as_posix()))
    if with_si_transport:
        for path, original, text in render_si_sources(upstream, si_transport_profile(image)):
            chunks.extend(difflib.unified_diff(original.splitlines(keepends=True), text.splitlines(keepends=True),
                                               fromfile='a/' + path.as_posix(), tofile='b/' + path.as_posix()))
    return ''.join(chunks)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('dio-manager', 'upstream', 'output'):
        parser.add_argument('--' + name, required=True, type=Path)
    parser.add_argument('--with-si-transport', action='store_true')
    args = parser.parse_args()
    patch = render_patch(args.dio_manager, args.upstream, with_si_transport=args.with_si_transport)
    with args.output.open('x', encoding='utf-8', newline='\n') as stream:
        stream.write(patch)
    print(f'Wrote the P1002 DIO bridge source patch to {args.output}')
