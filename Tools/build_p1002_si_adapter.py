"""Cross-build a P1002 SI adapter for offline and bench work."""

import argparse
import hashlib
import json
from pathlib import Path
import re
import struct
import subprocess

from build_p1002_qnx_receiver import require
from build_p1002_receiver_profile import ArmLibrary, REFERENCE_COMMIT, pinned_bytes
from build_p1002_si_candidate import REVIEW, ROOT, STOCK, P1002, build_image, runtime_guard
from check_p1002_si_baseline import compare
from link_p1002_qnx_runtime import EABI_MEMORY, digest
from stage_p1002_si_trace import stage_trace


FILES = ('si_adapter.c', 'si_adapter.map', 'si_protocol.h', 'si_envv.c', 'si_envv.h',
         'si_runtime_guard.c', 'si_runtime_guard.h')

STAGE2_FILES = ('si_wire.c', 'si_wire.h', 'si_controller.c', 'si_controller.h',
                'si_media_watch.c', 'si_media_watch.h', 'si_child_state.h', 'si_native.c', 'si_native.h')


def checkout_blob(checkout, name, source_cache):
    relative = f'wireless/si/{name}'
    cached = source_cache / relative if source_cache else None
    if not cached or not cached.is_file():
        return subprocess.run(['git', '-C', checkout, 'show', f'{REFERENCE_COMMIT}:{relative}'],
                              capture_output=True, check=True, timeout=30).stdout
    expected = subprocess.check_output(['git', '-C', checkout, 'ls-tree', REFERENCE_COMMIT, relative],
                                       timeout=15).split()[2]
    data = cached.read_bytes()
    actual = hashlib.sha1(f'blob {len(data)}\0'.encode() + data).hexdigest().encode('ascii')
    require(actual == expected, f'Cached upstream file {relative} differs from its Git blob')
    return data


def stage_native(source, stock_path):
    profile = compare(REVIEW / 'reference-smartphone-integrator', stock_path)
    entries = profile['entry_instruction_matches']
    callbacks = profile['asi_event_entries']['callbacks']
    registration = profile['registration_entries']
    checks = profile['admission']['p1002']['checks_in_order']
    mapping = {
        0x183678: registration['publish']['p1002'],
        0x169850: registration['record_constructor']['p1002'],
        0x16ec90: registration['present_update']['p1002'],
        0x169984: registration['remove']['p1002'],
        0x165390: entries['connect']['p1002'],
        0x165198: callbacks['controller_state']['p1002'],
        0x12584c: callbacks['handler_event']['p1002'],
        0x170cc4: callbacks['state_enum']['p1002'],
        0x17f2b8: callbacks['schedule']['p1002'],
        0x16925c: checks['coding']['check'],
        0x169498: checks['fec']['check'],
        0x168f8c: checks['connection_method']['check'],
    }
    for symbol, value in callbacks['string_imports']['reference'].items():
        mapping[int(value, 16)] = callbacks['string_imports']['p1002'][symbol]
    for event in profile['asi_event_entries']['events'].values():
        mapping[int(event['reference']['allocate'], 16)] = event['p1002']['allocate']
    text = source.read_text(encoding='utf-8')
    seen = set()

    def replace(match):
        value = int(match[0], 16)
        if value not in mapping:
            return match[0]
        seen.add(value)
        return mapping[value]

    text = re.sub(r'\b0x[0-9a-fA-F]+\b', replace, text)
    require(seen == mapping.keys(), 'A pinned native SI entry is missing from the adapter source')
    source.write_text(text, encoding='utf-8')
    return int(registration['stored_upsert']['p1002'], 16)


def replace_once(text, old, new):
    require(text.count(old) == 1, f'upstream source changed near {old!r}')
    return text.replace(old, new)


def replace_defines(text, values):
    for name, value in values.items():
        text, count = re.subn(rf'(^#define {name}\s+)0x[0-9A-Fa-f]+u', rf'\g<1>{value:#x}u', text, flags=re.M)
        require(count == 1, f'expected one {name} definition')
    return text


def stage_providers(work):
    source = work / 'si_adapter.c'
    text = source.read_text(encoding='utf-8')
    start = text.index('static void *dlsym_next(')
    end = text.index('\nstatic void cfg_load(', start)
    text = text[:start] + '#include "p1002_si_providers.h"\n' + text[end:]
    for name in ('spawn', 'system', 'open', 'open64'):
        text = text.replace(f'dlsym_next("{name}")', f'p1002_libc_symbol("{name}")')
    text = text.replace('dlsym_next("_ZN8servmngt', 'p1002_servmngt_symbol("_ZN8servmngt')
    require('dlsym_next(' not in text, 'Unexpected original SI symbol lookup')
    source.write_text(text, encoding='utf-8')
    header = 'p1002_si_providers.h'
    (work / header).write_bytes((ROOT / 'Tools' / header).read_bytes())


def stage_sources(checkout, output, original, stage2=False, source_cache=None, trace=False):
    candidate, manifest = build_image(original, stage2=stage2)
    existing = output / 'smartphone_integrator.host-candidate'
    require(existing.read_bytes() == candidate, 'the staged SI candidate differs from this build')
    guard, job, queue, profile = runtime_guard(candidate, manifest, original)
    work = output / 'adapter-source'
    work.mkdir(exist_ok=True)
    for name in FILES + (STAGE2_FILES if stage2 else ()):
        (work / name).write_bytes(checkout_blob(checkout, name, source_cache))
    stage_providers(work)
    exports = work / 'si_adapter.map'
    exports.write_text(replace_once(exports.read_text(encoding='ascii'), '    slogf;\n', ''), encoding='ascii')
    def address(name):
        return int(profile[name], 16)

    protocol = work / 'si_protocol.h'
    values = {
        'SI_HOOK_DEFAULT_ROOT_VA': manifest['adapter_root_va'],
        'SI_VA_JOB_ALLOC': int(queue['allocate'], 16), 'SI_VA_JOB_ENQUEUE': int(queue['enqueue'], 16),
        'SI_VA_JOB_VTABLE': int(job['vtable'], 16) + 8,
        'SI_VA_JOB_DELETE': int(job['deleting_destructor'], 16),
    }
    if stage2:
        values['SI_VA_UPSERT'] = stage_native(work / 'si_native.c', STOCK)
    protocol.write_text(replace_defines(protocol.read_text(encoding='utf-8'), values), encoding='utf-8')
    runtime = work / 'si_runtime_guard.h'
    runtime.write_text(replace_defines(runtime.read_text(encoding='utf-8'), {
        'SI_CONTROLLER_PTR': address('controller_ptr'), 'SI_REGISTRATION_ARRAY': address('listener_array'),
        'SI_CONTROLLER_IMPL_OFF': profile['impl_offset'], 'SI_IMPL_STATE_OFF': profile['impl_state_offset'],
    }), encoding='utf-8')
    source = work / 'si_runtime_guard.c'
    text = source.read_text(encoding='utf-8')
    text = replace_once(text, '        !read_word(read_memory, ctx, c + SI_CONTROLLER_IMPL_OFF, &impl)',
                        f'        !read_word(read_memory, ctx, c, &again) || again != {address("controller_vptr"):#x}u ||\n'
                        '        !read_word(read_memory, ctx, c + SI_CONTROLLER_IMPL_OFF, &impl)')
    text = replace_once(text, 'listener != c + 0xd8u', f'listener != c + {profile["listener_offset"]:#x}u')
    text = replace_once(text, 'listener + 4, &vt) || !pointer_ok(vt)',
                        f'listener + {profile["listener_vptr_offset"]}, &vt) || vt != {address("listener_vptr"):#x}u')
    text = replace_once(text, 'vt + 24, &dispatch) || dispatch != 0x1653c0u',
                        f'vt + {profile["listener_slot_offset"]}, &dispatch) || dispatch != {address("listener_slot_target"):#x}u')
    source.write_text(text, encoding='utf-8')
    (work / 'si_candidate_guard.h').write_text(guard, encoding='ascii')
    (work / 'qnx_eabi_memory.c').write_text(EABI_MEMORY, encoding='ascii')
    if trace:
        stage_trace(work, ROOT / 'Tools', replace_once)
    return work, manifest['candidate_sha256']


def audit_adapter(path):
    image = ArmLibrary(path.read_bytes())
    require('.interp' not in image.section_names, 'adapter has a program interpreter')
    require('.init_array' not in image.section_names, 'adapter must start from SI lifecycle calls')
    flags, = struct.unpack_from('<I', image.data, 36)
    require(flags >> 24 == 5 and not flags & 0x400, 'expected ARM EABI 5 softfp')
    dynamic = image.section_names['.dynamic']
    names = image.sections[dynamic[6]][4]
    tags = list(struct.iter_unpack('<II', image.data[dynamic[4]:dynamic[4] + dynamic[5]]))
    needed = {image.cstring(names + value) for tag, value in tags if tag == 1}
    kinds = dict(tags)
    require(4 in kinds and not {7, 36, 0x6fffe000}.intersection(kinds), 'expected SysV hash and ARM REL relocations')
    require(needed == {'libsocket.so.3', 'libc.so.3'}, f'unexpected QNX dependencies {needed}')
    table = image.section_names['.dynsym']
    visible = set()
    for i in range(table[4], table[4] + table[5], table[9]):
        name, _, _, info, visibility, section = struct.unpack_from('<IIIBBH', image.data, i)
        if name and section and info >> 4 in (1, 2) and visibility & 3 in (0, 3):
            visible.add(image.symbol_name(table, name))
    expected = {'spawn', 'system', 'open', 'open64', '_ZN8servmngt11Application16reportAppRunModeEj',
                '_ZN8servmngt11Application19reportSystemRunModeENS_13SystemRunModeEb',
                '_ZN8servmngt11Application17setWatchdogPeriodEj'}
    require(visible == expected, f'unexpected adapter exports {visible ^ expected}')
    return sorted(needed)


def build(checkout, zig, sdk, output, *, stage2=False, source_cache=None, trace=False):
    require(stage2 or not trace, 'SI trace requires ABI 2')
    original = pinned_bytes(STOCK, P1002)
    work, candidate_digest = stage_sources(checkout, output, original, stage2, source_cache, trace)
    libraries = sdk / 'armle-v7/lib'
    flags = ['-target', 'arm-freestanding-eabi', '-mcpu=cortex_a9', '-mfloat-abi=softfp', '-marm',
             '-D__QNX__', '-D__QNXNTO__', '-D__ARM__', '-D__unix__', '-D__unix', '-D_QNX_SOURCE',
             '-D__LITTLEENDIAN__', '-isystem', sdk / 'usr/include', '-fPIC', '-fno-stack-protector',
             '-std=gnu99', '-O2', '-g0', '-Wall', '-Wextra', '-Werror', '-fvisibility=hidden', '-fno-builtin']
    objects = []
    sources = ('si_adapter.c', 'si_envv.c', 'si_runtime_guard.c', 'qnx_eabi_memory.c')
    if stage2:
        sources += tuple(name for name in STAGE2_FILES if name.endswith('.c'))
        flags.append('-DSI_STAGE2')
    if trace:
        sources += ('p1002_si_trace.c',)
    for source in sources:
        obj = work / Path(source).with_suffix('.o')
        subprocess.run([zig, 'cc', *flags, '-c', work / source, '-o', obj], check=True, timeout=60)
        objects.append(obj)
    out = work / ('libsi_adapter.stage2.so' if stage2 else 'libsi_adapter.stage1.so')
    subprocess.run([zig, 'ld.lld', '-shared', '-m', 'armelf', '--hash-style=sysv', '--no-undefined',
                    '-z', 'norelro', '-z', 'max-page-size=4096', '-L', libraries, '--init', '_init',
                    '--fini', '_fini', f'--version-script={work / "si_adapter.map"}',
                    '--soname', 'libsi_adapter.so', libraries / 'crti.o', *objects,
                    '-l:libsocket.so.3', '-l:libc.so.3', libraries / 'crtn.o', '-o', out],
                   check=True, timeout=60)
    needed = audit_adapter(out)
    library = output / out.name
    out.replace(library)
    zig_version = subprocess.run([zig, 'version'], capture_output=True, check=True,
                                 text=True, timeout=10).stdout.strip()
    report = {'adapter_sha256': digest(library), 'candidate_sha256': candidate_digest,
              'toolchain': f'Zig {zig_version} and QNX 6.5 ARMv7 SDK (softfp)',
              'upstream_commit': REFERENCE_COMMIT, 'adapter_abi': 2 if stage2 else 1, 'needed': needed,
              'provider_lookup': 'direct-qnx-library-handles',
              'trace_capacity': 64 if trace else 0,
              'vehicle_activated': False, 'wireless_admission': False}
    (output / 'adapter-build.json').write_text(json.dumps(report, indent=2) + '\n', encoding='ascii')
    print(f'Built {library} (SHA-256 {report["adapter_sha256"]})')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('checkout', 'zig', 'qnx-sysroot'):
        parser.add_argument('--' + name, required=True, type=Path)
    parser.add_argument('--output', type=Path, default=ROOT / 'outputs/p1002-wireless-si-candidate')
    parser.add_argument('--stage2', action='store_true')
    parser.add_argument('--trace', action='store_true')
    parser.add_argument('--source-cache', type=Path)
    args = parser.parse_args()
    build(args.checkout.resolve(), args.zig.resolve(), args.qnx_sysroot.resolve(), args.output.resolve(),
          stage2=args.stage2, source_cache=args.source_cache, trace=args.trace)
