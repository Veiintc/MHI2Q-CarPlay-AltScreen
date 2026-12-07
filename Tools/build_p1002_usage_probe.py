"""Cross-build the standalone diagnostic for P1002 QNX 6.5 ARMv7."""

import argparse
from pathlib import Path
import subprocess
import tempfile

from link_p1002_qnx_runtime import EABI_MEMORY, audit_native_elf, digest


def build(zig, sdk, output):
    source = Path(__file__).with_name('p1002_usage_probe.c')
    libraries = sdk / 'armle-v7/lib'
    start = [libraries / name for name in ('crt1.o', 'crti.o', 'crtbegin.o')]
    end = [libraries / name for name in ('crtend.o', 'crtn.o')]
    flags = ['-target', 'arm-freestanding-eabi', '-mcpu=cortex_a9', '-mfloat-abi=softfp', '-marm',
             '-D__QNX__', '-D__QNXNTO__', '-D__ARM__', '-D__unix__', '-D__unix', '-D_QNX_SOURCE',
             '-D__LITTLEENDIAN__', '-isystem', sdk / 'usr/include', '-fPIC', '-fno-stack-protector',
             '-std=c11', '-Os', '-Wall', '-Wextra', '-Werror', '-fno-builtin']
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='p1002-qnx-usage-', dir=output.parent) as directory:
        work = Path(directory)
        shim = work / 'qnx_eabi_memory.c'
        shim.write_text(EABI_MEMORY, encoding='ascii')
        objects = []
        for unit in (source, shim):
            obj = work / (unit.stem + '.o')
            subprocess.run([zig, 'cc', *flags, '-c', unit, '-o', obj], check=True, timeout=60)
            objects.append(obj)
        program = work / output.name
        subprocess.run([zig, 'ld.lld', '-m', 'armelf', '--hash-style=sysv', '--no-undefined', '-z',
                        'norelro', '-z', 'max-page-size=4096', '-L', libraries, '--init', '_init',
                        '--fini', '_fini', '--dynamic-linker', '/usr/lib/ldqnx.so.2', '--image-base=0x100000',
                        '-e', '_start', *start, *objects, '-l:libsocket.so.3', '-l:libc.so.3', *end,
                        '-o', program], check=True, timeout=60)
        report = audit_native_elf(program)
        program.replace(output)
    print(f'Built {output} ({report["bytes"]} bytes, SHA-256 {digest(output)})')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--zig', required=True, type=Path)
    parser.add_argument('--qnx-sysroot', required=True, type=Path)
    parser.add_argument('--output', required=True, type=Path)
    args = parser.parse_args()
    build(args.zig.resolve(), args.qnx_sysroot.resolve(), args.output.resolve())
