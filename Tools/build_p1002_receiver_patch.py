#!/usr/bin/env python3
"""Render the P1002 stock210 receiver address-profile patch against the pinned upstream source."""

import argparse
import difflib
from pathlib import Path

from build_p1002_receiver_profile import build as receiver_profile, pinned_bytes


UPSTREAM_RECEIVER_SHA256 = '6410c8d111aa03b283159e063267bcd0858a6e9020aaf6bf008f9d6dc289890f'
RECEIVER_PATH = 'hook/wireless/stock210_abi.c'
FINGERPRINT_PATH = 'hook/wireless/stock210_fingerprint.h'
REFERENCE_GATE = ('if ((uintptr_t)create - base != 0x6c324u ||\n'
                  '        (uintptr_t)request - base != 0x302e0u) return 0;')


def render_patch(library, upstream):
    header = upstream / FINGERPRINT_PATH
    profile = receiver_profile(library, header)
    stock = pinned_bytes(upstream / RECEIVER_PATH, UPSTREAM_RECEIVER_SHA256).decode('utf-8')
    create = next(item['p1002_offset'] for item in profile['public_anchors']
                  if item['name'] == 'HTTPServerCreate')
    request = profile['verified_delegate_installation']['request_rva']
    if stock.count(REFERENCE_GATE) != 1:
        raise ValueError('Pinned upstream receiver gate is not unique')
    gate = (f'if ((uintptr_t)create - base != {create:#x}u ||\n'
            f'        (uintptr_t)request - base != {request:#x}u) return 0;')
    target = stock.replace(REFERENCE_GATE, gate, 1)

    rows = ['/* P1002 ARM probes, generated from the verified stock libairplay.so. */',
            'static const struct { uintptr_t address; uint8_t bytes[16]; } cp210_fingerprints[] = {']
    for probe in profile['probes']:
        values = ', '.join(f'{byte:#x}' for byte in bytes.fromhex(probe['bytes']))
        rows.append(f'    {{ {probe["p1002_offset"]:#x}, {{ {values} }} }},')
    target_header = '\n'.join(rows + ['};', ''])
    return ''.join(line for path, before, after in (
        (RECEIVER_PATH, stock, target),
        (FINGERPRINT_PATH, header.read_text(encoding='utf-8'), target_header),
    ) for line in difflib.unified_diff(before.splitlines(keepends=True), after.splitlines(keepends=True),
                                       fromfile='a/' + path, tofile='b/' + path))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--library', type=Path, required=True)
    parser.add_argument('--upstream', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    patch = render_patch(args.library, args.upstream)
    with args.output.open('x', encoding='utf-8', newline='\n') as stream:
        stream.write(patch)
    print(f'Wrote the P1002 receiver profile patch to {args.output}')
