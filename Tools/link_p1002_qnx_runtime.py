#!/usr/bin/env python3
"""Link the staged P1002 DIO bridge and owner tools with a QNX ARMv7 compiler."""

import argparse
import hashlib
import json
from pathlib import Path
import struct
import subprocess
import tempfile

from build_p1002_receiver_profile import ArmLibrary


BRIDGE = 'wireless/receiver_bridge/'
INTEGRATION = 'wireless/integration/'
SI = 'wireless/si/'
JOBS = {
    'libdio_receiver_bridge.so': tuple(BRIDGE + name for name in (
        'capture_probe.c', 'bridge.c', 'property_handoff.c', 'si_transport.c',
        'now_playing.c', 'si_state.c', 'si_location.c',
    )),
    'dio_owner_exec': (INTEGRATION + 'dio_owner_exec.c',),
    'wireless_dio_supervisor': (INTEGRATION + 'wireless_dio_supervisor.c',),
    'wireless_runtime': (INTEGRATION + 'wireless_runtime.c',),
    'mhi2q_mdns_probe': (INTEGRATION + 'mdns_probe.c',),
    'si_control_client': (SI + 'si_control_client.c', SI + 'si_wire.c'),
}
BRIDGE_EXPORTS = {
    'kill', 'bind', 'mhi2q_si_transport_install', 'mhi2q_si_transport_initialized',
    'mhi2q_now_playing_capture', 'mhi2q_now_playing_submit', 'mhi2q_si_state_install',
    'mhi2q_si_location_install', 'mhi2q_probe_manager',
    'mhi2q_probe_record_airplay_bonjour', 'mhi2q_probe_airplay_bonjour_successes',
    'mhi2q_probe_airplay_bonjour_port', 'mhi2q_probe_airplay_server',
    'mhi2q_probe_record_airplay_server', 'mhi2q_property_handoff_ready',
    'mhi2q_property_handoff_quiesce', 'mhi2q_property_handoff_is_quiesced',
}
EABI_MEMORY = '''#include <stddef.h>
extern void *memcpy(void *, const void *, size_t);
extern void *memset(void *, int, size_t);

void __aeabi_memcpy8(void *dest, const void *src, size_t len) { memcpy(dest, src, len); }
void __aeabi_memclr8(void *dest, size_t len) { memset(dest, 0, len); }
'''


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def compiler_flags(output):
    if output == 'libdio_receiver_bridge.so':
        return ['-std=c11', '-fPIC', '-shared', '-Os', '-Wall', '-Wextra', '-Werror',
                '-DMHI2Q_CAPTURE_BRIDGE', '-DMHI2Q_BRIDGE_PRESTART', '-DMHI2Q_BRIDGE_DISPLAY_MODE=0',
                '-DMHI2Q_CAPTURE_INTERFACE_NAME="uap0"', '-DMHI2Q_BRIDGE_STOCK210',
                '-DMHI2Q_BRIDGE_SI_TRANSPORT', '-DMHI2Q_BRIDGE_PROPERTY_HANDOFF', '-I' + BRIDGE]
    if output == 'si_control_client':
        return ['-O2', '-Wall', '-I' + SI]
    flags = ['-std=c11', '-Os', '-Wall', '-Wextra', '-Werror', '-I' + INTEGRATION]
    if output in ('dio_owner_exec', 'wireless_dio_supervisor'):
        flags.append('-DMHI2Q_REQUIRE_QUIESCE_ALWAYS')
    return flags


def audit_native_elf(path, bridge=False):
    data = path.read_bytes()
    if len(data) < 52 or data[:6] != b'\x7fELF\x01\x01':
        raise ValueError(f'{path.name}: expected a little-endian ELF32 binary')
    elf_type = struct.unpack_from('<H', data, 16)[0]
    if (bridge and elf_type != 3) or (not bridge and elf_type not in (2, 3)):
        raise ValueError(f'{path.name}: unexpected native ELF type')
    image = ArmLibrary(data, elf_type=elf_type)
    eabi = struct.unpack_from('<I', data, 36)[0]
    if eabi >> 24 != 5 or eabi & 0x400:
        raise ValueError(f'{path.name}: expected an ARM EABI5 binary with the stock calling convention')
    dynamic = image.section_names['.dynamic']
    strings = image.sections[dynamic[6]][4]
    entries = list(struct.iter_unpack('<II', data[dynamic[4]:dynamic[4] + dynamic[5]]))
    tags = dict(entries)
    needed = [image.cstring(strings + value) for tag, value in entries if tag == 1]
    if 4 not in tags or 7 in tags or 36 in tags or 0x6fffe000 in tags:
        raise ValueError(f'{path.name}: expected SysV hash and native ARM REL relocations')
    if bridge:
        if '.interp' in image.section_names:
            raise ValueError('The DIO bridge must be a loadable shared object')
        if not tags.get(27):
            raise ValueError('The DIO bridge lost its initialization callbacks')
        if 'libsocket.so.3' not in needed:
            raise ValueError('The DIO bridge must link the QNX libsocket.so.3 dependency')
        table = image.section_names['.dynsym']
        defined, unresolved = set(), set()
        for cursor in range(table[4], table[4] + table[5], table[9]):
            name, _, _, info, visibility, section = struct.unpack_from('<IIIBBH', data, cursor)
            if not name or info >> 4 not in (1, 2):
                continue
            symbol = image.symbol_name(table, name)
            if section and visibility & 3 in (0, 3):
                defined.add(symbol)
            elif not section and symbol.startswith('mhi2q_'):
                unresolved.add(symbol)
        if unresolved:
            raise ValueError('Unresolved bridge symbols: ' + ', '.join(sorted(unresolved)))
        missing = BRIDGE_EXPORTS - defined
        if missing:
            raise ValueError('Missing bridge exports: ' + ', '.join(sorted(missing)))
    else:
        interp = image.section_names.get('.interp')
        if not interp or image.cstring(interp[4]).split('/')[-1] != 'ldqnx.so.2' or 'libc.so.3' not in needed:
            raise ValueError(f'{path.name}: expected the native QNX loader and libc.so.3')
    return {'sha256': digest(path), 'bytes': len(data), 'needed': needed,
            'arm_flags': f'{eabi:#010x}', 'init_array_bytes': tags.get(27, 0)}


def verify_stage(stage):
    manifest = json.loads((stage / 'build-inputs.json').read_text(encoding='utf-8'))
    if manifest.get('target') != 'MHI2Q_CN_AUG22_P1002' or manifest.get('jobs') != list(JOBS):
        raise ValueError('Build input manifest does not describe the P1002 runtime jobs')
    sources = manifest['files']
    if not {path for files in JOBS.values() for path in files} <= sources.keys():
        raise ValueError('Build input manifest is missing a source file')
    for relative, expected in sources.items():
        path = Path(relative)
        if path.is_absolute() or '..' in path.parts or digest(stage / path) != expected:
            raise ValueError(f'Build input changed: {relative}')
    return manifest


def publish_runtime(stage, output, target, toolchain, link_job):
    manifest = verify_stage(stage)
    output.parent.mkdir(parents=True, exist_ok=True)
    if output.exists():
        raise FileExistsError(f'Build output already exists: {output}')
    with tempfile.TemporaryDirectory(prefix='p1002-qnx-link-', dir=output.parent) as working:
        ready = Path(working).resolve() / 'ready'
        ready.mkdir()
        artifacts = {}
        for name, sources in JOBS.items():
            path = ready / name
            link_job(name, sources, path, ready.parent)
            artifacts[name] = audit_native_elf(path, bridge=name.endswith('.so'))
        report = {'target': manifest['target'], 'compiler_target': target,
                  'input_manifest_sha256': digest(stage / 'build-inputs.json'),
                  'toolchain': toolchain, 'artifacts': artifacts, 'runtime_verified': False}
        (ready / 'link-report.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
        ready.rename(output)
    print(json.dumps(report, indent=2))


def link_runtime(stage, output, cc):
    verify_stage(stage)
    target = subprocess.run([*cc, '-dumpmachine'], capture_output=True, text=True, check=True, timeout=15).stdout.strip()
    if not target.startswith('arm') or 'nto-qnx' not in target:
        raise ValueError(f'Expected an ARM QNX cross compiler, received {target!r}')

    def link(name, sources, path, _working):
        command = [*cc, *compiler_flags(name), *sources, '-lsocket', '-o', str(path)]
        subprocess.run(command, cwd=stage, check=True, timeout=150)

    publish_runtime(stage, output, target, 'QNX GCC driver', link)


def link_runtime_with_sdk(stage, output, zig, sdk):
    manifest = verify_stage(stage)
    compatibility = manifest.get('qnx_symbol_compat')
    if compatibility and (compatibility.get('header') not in manifest['files']
                          or compatibility.get('source') not in manifest['files']):
        raise ValueError('Symbol compatibility source or header missing from build manifest')
    arch_lib = sdk / 'armle-v7/lib'
    includes = sdk / 'usr/include'
    sdk_files = ('armle-v7/lib/libsocket.so.3', 'armle-v7/lib/libc.so.3',
                 'armle-v7/lib/crt1.o', 'armle-v7/lib/crti.o', 'armle-v7/lib/crtbegin.o',
                 'armle-v7/lib/crtend.o', 'armle-v7/lib/crtn.o', 'armle-v7/usr/lib/ldqnx.so.2',
                 'usr/include/sys/platform.h')
    provenance = {name: digest(sdk / name) for name in sdk_files}
    version = subprocess.run([str(zig), 'version'], capture_output=True, text=True, check=True, timeout=15).stdout.strip()
    cflags = ['-target', 'arm-freestanding-eabi', '-mcpu=cortex_a9', '-mfloat-abi=softfp', '-marm',
              '-D__QNX__', '-D__QNXNTO__', '-D__ARM__', '-D__unix__', '-D__unix',
              '-D_QNX_SOURCE', '-D__LITTLEENDIAN__', '-isystem', str(includes), '-fPIC', '-fno-stack-protector',
              '-g0']
    ldflags = ['-m', 'armelf', '--hash-style=sysv', '--no-undefined', '-z', 'norelro',
               '-z', 'max-page-size=4096', '-L', str(arch_lib), '--init', '_init', '--fini', '_fini']

    def compile_object(source, flags, target):
        subprocess.run([str(zig), 'cc', *cflags, *flags, '-c', str(source), '-o', str(target)],
                       cwd=stage, check=True, timeout=60)

    def link(name, sources, path, working):
        flags = [flag for flag in compiler_flags(name) if flag != '-shared']
        if compatibility and name == 'libdio_receiver_bridge.so':
            flags.extend(['-include', compatibility['header']])
        objects = []
        for source in sources:
            obj = working / (Path(source).stem + '.o')
            compile_object(source, flags, obj)
            objects.append(str(obj))
        if compatibility and name == 'libdio_receiver_bridge.so':
            obj = working / 'p1002_dlsym_compat.o'
            compile_object(compatibility['source'], ['-Os', '-Wall', '-Wextra', '-Werror', '-fvisibility=hidden'], obj)
            objects.append(str(obj))
        shim = working / 'qnx_eabi_memory.o'
        if not shim.exists():
            source = working / 'qnx_eabi_memory.c'
            source.write_text(EABI_MEMORY, encoding='ascii')
            compile_object(source, ['-O2', '-ffreestanding', '-fno-builtin', '-fvisibility=hidden'], shim)
        objects.append(str(shim))
        start = [str(arch_lib / 'crti.o')]
        end = [str(arch_lib / 'crtn.o')]
        if name.endswith('.so'):
            mode = ['-shared', '--soname', name]
        else:
            mode = ['--dynamic-linker', '/usr/lib/ldqnx.so.2', '--image-base=0x100000', '-e', '_start']
            start.insert(0, str(arch_lib / 'crt1.o'))
            start.append(str(arch_lib / 'crtbegin.o'))
            end.insert(0, str(arch_lib / 'crtend.o'))
        subprocess.run([str(zig), 'ld.lld', *ldflags, *mode, *start, *objects, '-l:libsocket.so.3',
                        '-l:libc.so.3', *end, '-o', str(path)], cwd=stage, check=True, timeout=45)

    publish_runtime(stage, output, 'armv7-nto-qnx6.5-softfp',
                    {'compiler': f'Zig {version} with QNX SDK headers, CRT and libraries',
                     'sdk_files': provenance}, link)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--stage', type=Path, default=Path(__file__).resolve().parent)
    parser.add_argument('--output', type=Path, required=True)
    driver = parser.add_mutually_exclusive_group(required=True)
    driver.add_argument('--cc', help='Configured QNX ARMv7 compiler executable')
    driver.add_argument('--zig', type=Path, help='Zig executable when using an existing QNX SDK sysroot')
    parser.add_argument('--qnx-sysroot', type=Path, help='QNX SDK target/qnx6 directory for --zig')
    parser.add_argument('--cc-arg', action='append', default=[], help='Additional compiler driver argument')
    args = parser.parse_args()
    try:
        if args.zig:
            if not args.qnx_sysroot or args.cc_arg:
                parser.error('--zig requires --qnx-sysroot and does not accept --cc-arg')
            link_runtime_with_sdk(args.stage, args.output, args.zig.resolve(), args.qnx_sysroot.resolve())
        else:
            if args.qnx_sysroot:
                parser.error('--qnx-sysroot is used with --zig')
            link_runtime(args.stage, args.output, [args.cc, *args.cc_arg])
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        raise SystemExit(str(error)) from error
