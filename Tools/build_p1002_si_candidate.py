"""Build the offline P1002 Smartphone Integrator hook image from its stock ELF."""

import argparse
import hashlib
import importlib.util
import json
from pathlib import Path
import struct

from build_p1002_qnx_receiver import require
from build_p1002_receiver_profile import ArmLibrary, pinned_bytes
from check_p1002_si_baseline import P1002, dispatch, native_queue, readiness


ROOT = Path(__file__).resolve().parents[1]
BASELINE = ROOT / 'outputs/p1002-wireless-native-baseline'
REVIEW = ROOT / 'outputs/p1002-wireless-live-20261205/review-source'
REFERENCE_BUILDER = REVIEW / 'wireless__si__build_candidate.py'
REFERENCE_BUILDER_SHA = 'a25efb4efffb5f30f03942e866fd4cd099cd69aedcfd40df01e7678cd1ffd22b'
STOCK = BASELINE / 'stock-support/mnt/app/eso/bin/apps/smartphone_integrator'
HOOKS = {
    'prepare': (0x17ef60, 12, 1, 'f04f2de9286090e50050a0e1'),
    'cleanup': (0x17eaf8, 16, 2, 'f04f2de9286090e50040a0e1'),
    'job': (0x12f928, 20, 3, '10402de90040a0e1080090e5'),
}
STAGE2_HOOKS = {
    **HOOKS,
    'connect': (0x164568, 24, 4, '030052e370402de90240a0e1'),
    'carplay_device': (0x1685e0, 28, 5, '000051e304402de50100a013'),
}


def reference_encoder(path, root_va):
    pinned_bytes(path, REFERENCE_BUILDER_SHA)
    spec = importlib.util.spec_from_file_location('p1002_si_reference_encoder', path)
    encoder = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(encoder)
    encoder.ROOT_VA = root_va
    return encoder


def build_image(original, reference_path=REFERENCE_BUILDER, *, stage2=False):
    require(hashlib.sha256(original).hexdigest() == P1002, 'stock SI image hash differs')
    stock = ArmLibrary(original, elf_type=2)
    table, = struct.unpack_from('<I', original, 0x1c)
    size, count = struct.unpack_from('<HH', original, 0x2a)
    require((table, size, count) == (0x34, 0x20, 6), 'unexpected program header layout')
    text_header = table + 3 * size
    data_header = table + 4 * size
    text, data = stock.loads
    require(text == (1, 0, 0x100000, 0x100000, 0xbb9c0, 0xbb9c0, 5, 0x1000), 'unexpected RX segment')
    require(data == (1, 0xbc000, 0x1bc000, 0x1bc000, 0x5920, 0x7d9c, 6, 0x1000), 'unexpected RW segment')
    require(original[text[4]:data[1]] == bytes(data[1] - text[4]), 'RX padding contains data')
    root_va = data[2] + data[5]
    require(root_va % 4 == 0 and root_va // data[7] == (root_va - 1) // data[7],
            'root word needs a new RW page')
    encoder = reference_encoder(reference_path, root_va)
    candidate = bytearray(original)
    marker_offset = text[4]
    abi = 2 if stage2 else 1
    struct.pack_into('<4sI', candidate, marker_offset, b'SIHX', abi)
    hook_offset = marker_offset + 0x40
    report = {}

    for name, (entry, slot, event, expected) in (STAGE2_HOOKS if stage2 else HOOKS).items():
        offset = entry - text[2]
        displaced = original[offset:offset + 12]
        require(displaced == bytes.fromhex(expected), f'{name} entry changed')
        hook_va = text[2] + hook_offset
        if name == 'job' or stage2:
            code = encoder.build_hook_job(slot, entry, hook_va, displaced, consumed_result=int(name == 'carplay_device'))
        else:
            code = encoder.build_hook_notify(slot, event, entry, hook_va, displaced)
        require(hook_offset + len(code) <= data[1], f'{name} exceeds RX padding')
        candidate[hook_offset:hook_offset + len(code)] = code
        struct.pack_into('<I', candidate, offset, encoder.enc_b(entry, hook_va))
        report[name] = {'entry_va': entry, 'hook_va': hook_va, 'slot_offset': slot,
                        'continuation_va': entry + len(displaced), 'size': len(code)}
        hook_offset += (len(code) + 15) & -16

    struct.pack_into('<II', candidate, text_header + 16, hook_offset, hook_offset)
    struct.pack_into('<I', candidate, data_header + 20, data[5] + 4)
    return bytes(candidate), {
        'stock_sha256': P1002, 'trampoline_encoder_sha256': REFERENCE_BUILDER_SHA,
        'candidate_sha256': hashlib.sha256(candidate).hexdigest(), 'adapter_root_va': root_va,
        'adapter_marker_va': text[2] + marker_offset, 'adapter_root_initial_value': 0,
        'adapter_abi': abi, 'hooks': report, 'installable': False,
    }


def runtime_guard(candidate, manifest, original):
    image = ArmLibrary(candidate, elf_type=2)
    # The stock dispatch prologue is relocated in the candidate. Resolve the
    # native job/listener addresses from the same unmodified input.
    stock = ArmLibrary(original, elf_type=2)
    job, _ = dispatch(stock)
    queue = native_queue(stock, 'p1002')
    profile = readiness(stock, 'p1002', job, 0x164568)
    _, _, _, _, rx_size, _, _, _ = image.loads[0]
    marker = manifest['adapter_marker_va'] - image.base
    ranges = [(image.base, candidate[:0xf4]),
              (manifest['adapter_marker_va'], candidate[marker:rx_size])]
    for hook in manifest['hooks'].values():
        entry = hook['entry_va']
        ranges.append((entry, candidate[entry - image.base:hook['continuation_va'] - image.base]))
    for value in (job['deleting_destructor'], job['listener_lookup'],
                  queue['allocate'], queue['enqueue'], queue['queue'], profile['listener_slot_target']):
        addr = int(value, 16)
        ranges.append((addr, struct.pack('<8I', *image.executable_words(addr - image.base, 8))))
    lines = ['/* Generated from the P1002 SI candidate. */',
             f'#define SI_GUARD_CANDIDATE_SHA256 "{manifest["candidate_sha256"]}"']
    for i, (_, data) in enumerate(ranges):
        for start in range(0, len(data), 16):
            if start == 0:
                lines.append(f'static const unsigned char si_guard_bytes_{i}[] = {{')
            lines.append('    ' + ', '.join(f'0x{value:02x}' for value in data[start:start + 16]) + ',')
        lines.append('};')
    lines.append('static const struct si_guard_range si_guard_ranges[] = {')
    lines.extend(f'    {{0x{addr:x}u, si_guard_bytes_{i}, sizeof(si_guard_bytes_{i})}},'
                 for i, (addr, _) in enumerate(ranges))
    lines.append('};')
    return '\n'.join(lines) + '\n', job, queue, profile


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--stock', type=Path, default=STOCK)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--stage2', action='store_true')
    args = parser.parse_args()
    original = pinned_bytes(args.stock, P1002)
    candidate, manifest = build_image(original, stage2=args.stage2)
    guard, job, queue, profile = runtime_guard(candidate, manifest, original)
    manifest.update(native_job=job, native_queue=queue, readiness=profile)
    args.output.mkdir(parents=True, exist_ok=True)
    (args.output / 'smartphone_integrator.host-candidate').write_bytes(candidate)
    (args.output / 'si_candidate_guard.h').write_text(guard, encoding='ascii')
    (args.output / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n', encoding='ascii')
    print(f"Offline SI hook image {manifest['candidate_sha256']}")


if __name__ == '__main__':
    main()
