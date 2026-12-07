#!/usr/bin/env python3
"""Compile the isolated P1002 white-dot drawing component; never installs it."""
import argparse
import hashlib
import json
from pathlib import Path
import struct
import subprocess
import zipfile
import zlib


def digest(path):
    """Stream a file hash. Parameters: path. Returns: SHA-256 text."""
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def png(pixels, width, height):
    """Encode a small RGBA image. Parameters: row-major bytes/dimensions. Returns: PNG bytes."""
    def chunk(kind, data):
        """Encode one PNG chunk. Parameters: type/data. Returns: length/content/CRC bytes."""
        return struct.pack('>I', len(data)) + kind + data + struct.pack('>I', zlib.crc32(kind + data))
    raw = b''.join(b'\0' + pixels[y * width * 4:(y + 1) * width * 4] for y in range(height))
    return (b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', struct.pack('>IIBBBBB', width, height, 8, 6, 0, 0, 0))
            + chunk(b'IDAT', zlib.compress(raw)) + chunk(b'IEND', b''))


def preview(pixels):
    """Composite the actual disk at 4x on a checkerboard. Parameters: 12px RGBA. Returns: PNG bytes."""
    output = bytearray()
    for y in range(96):
        for x in range(96):
            gray = 44 if ((x // 12) + (y // 12)) % 2 else 62
            color = [gray, gray, gray]
            if 24 <= x < 72 and 24 <= y < 72:
                index = (((y - 24) // 4) * 12 + (x - 24) // 4) * 4
                alpha = pixels[index + 3]
                color = [(pixels[index + channel] * alpha + gray * (255 - alpha) + 127) // 255
                         for channel in range(3)]
            output.extend((*color, 255))
    return png(output, 96, 96)


def build(root, stock, output, image):
    """Compile and validate the component. Parameters: root/OEM classpath/new output/image. Returns: receipt."""
    root, stock, output = [p.resolve() for p in (root, stock, output)]
    if output.exists():
        raise ValueError('output must be new')
    sources = sorted((root / 'TouchCursor/src').rglob('*.java'))
    sources += [root / 'Tools/tests/WhiteDotTest.java',
                root / 'Tools/tests/P1002TouchCursorStateTest.java', Path(__file__).resolve()]
    before = {p.relative_to(root).as_posix(): digest(p) for p in sources}
    stock_sha = digest(stock)
    output.mkdir(parents=True)
    image_info = json.loads(subprocess.check_output(['docker', 'image', 'inspect', image], text=True))[0]
    script = '''set -eu
mkdir /tmp/dot-classes
javac -version
javac -source 1.3 -target 1.2 -encoding UTF-8 -cp /oem/stock.jar -d /tmp/dot-classes \
 /work/TouchCursor/src/com/veintc/carplay/touchcursor/WhiteDot.java \
 /work/TouchCursor/src/com/veintc/carplay/touchcursor/CursorDotView.java \
 /work/TouchCursor/src/com/veintc/carplay/touchcursor/P1002TouchCursorState.java \
 /work/Tools/tests/WhiteDotTest.java /work/Tools/tests/P1002TouchCursorStateTest.java
java -cp /tmp/dot-classes WhiteDotTest /out/white-dot.rgba
java -cp /tmp/dot-classes P1002TouchCursorStateTest
jar cf /out/P1002-WhiteDot-Drawing-Review.jar -C /tmp/dot-classes com/veintc/carplay/touchcursor
'''
    (output / 'build.sh').write_text(script)
    command = ['docker', 'run', '--rm', '--network', 'none', '-v', f'{root}:/work:ro',
               '-v', f'{stock}:/oem/stock.jar:ro', '-v', f'{output}:/out', image, 'sh', '/out/build.sh']
    with (output / 'build.log').open('w') as log:
        result = subprocess.run(command, stdout=log, stderr=subprocess.STDOUT, timeout=90)
    log = (output / 'build.log').read_text(errors='replace')
    if result.returncode or 'WHITE_DOT_GEOMETRY_PASS size=12 rgba=576' not in log \
            or 'P1002_CURSOR_STATE_PASS' not in log:
        raise RuntimeError('drawing build/tests failed:\n' + log[-5000:])
    jar = output / 'P1002-WhiteDot-Drawing-Review.jar'
    with zipfile.ZipFile(jar) as archive:
        classes = [n for n in archive.namelist() if n.endswith('.class')]
        expected = {'com/veintc/carplay/touchcursor/WhiteDot.class',
                    'com/veintc/carplay/touchcursor/CursorDotView.class',
                    'com/veintc/carplay/touchcursor/P1002TouchCursorState.class',
                    'com/veintc/carplay/touchcursor/P1002TouchCursorState$Sink.class'}
        if set(classes) != expected:
            raise ValueError('unexpected classes or OEM replacement in component')
        if any(struct.unpack('>H', archive.read(name)[6:8])[0] != 46 for name in classes):
            raise ValueError('not Java 1.2 class format')
    pixels = (output / 'white-dot.rgba').read_bytes()
    if len(pixels) != 576:
        raise ValueError('wrong cursor texture size')
    (output / 'white-dot.png').write_bytes(png(pixels, 12, 12))
    (output / 'white-dot-preview-4x.png').write_bytes(preview(pixels))
    if before != {p.relative_to(root).as_posix(): digest(p) for p in sources} or stock_sha != digest(stock):
        raise ValueError('inputs changed during build')
    report = {'schema': 'p1002-white-dot-component-v2-state-machine', 'source_files': before,
              'stock_classpath_sha256': stock_sha, 'image_id': image_info['Id'],
              'component_classes': classes, 'class_major': 46, 'geometry': 'PASS',
              'size_px': 12, 'format': 'RGBA8888', 'state_machine': 'PASS', 'network': 'NONE',
              'native_eal_rendering_tested': False, 'input_session_binding_present': False,
              'existing_altscreen_classes_replaced': False, 'vehicle_tested': False, 'installable': False,
              'files': {p.name: digest(p) for p in sorted(output.iterdir()) if p.is_file()}}
    (output / 'build-report.json').write_text(json.dumps(report, indent=2) + '\n')
    return report


def main():
    """Parse classpath and output paths. Parameters: CLI. Returns: none."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, default=Path(__file__).resolve().parents[1])
    parser.add_argument('--stock-jar', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--image', default='eclipse-temurin:8-jdk-jammy')
    args = parser.parse_args()
    print(json.dumps(build(args.root, args.stock_jar, args.output, args.image), indent=2))


if __name__ == '__main__':
    main()
