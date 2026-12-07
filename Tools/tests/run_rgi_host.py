#!/usr/bin/env python3
"""Generate bounded RGI fixtures, run ASan/UBSan host replay and render PNGs."""
import argparse
import json
import os
from pathlib import Path
import re
import struct
import subprocess
import sys
from PIL import Image, ImageChops, ImageDraw

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from build_rgi_font import write_font


def linux(path):
    """Convert local absolute paths for WSL. Args: path. Returns POSIX string."""
    path = Path(path).resolve().as_posix()
    return '/mnt/'+path[0].lower()+path[2:] if re.match(r'^[A-Za-z]:/', path) else path


def replay(output):
    """Render recorded sprites/triangles. Args: output directory. Returns PNG paths.

    This checks source layout only; it does not execute the QNX GL driver.
    """
    textures = {}
    for file in output.glob('texture-*.rgba'):
        ident, width, height = map(int, re.fullmatch(r'texture-(\d+)-(\d+)x(\d+)\.rgba', file.name).groups())
        textures[ident] = Image.frombytes('RGBA', (width, height), file.read_bytes())
    paths = []
    for file in output.glob('*.jsonl'):
        records = [json.loads(line) for line in file.read_text().splitlines()]
        width, height = records.pop(0)['canvas']
        image = Image.new('RGBA', (width, height), (0, 0, 0, 0))
        for record in records:
            layer = Image.new('RGBA', image.size)
            if 'quad' in record:
                tex, x, y, w, h, u0, v0, u1, v1, r, g, b, a = record['quad']
                if a <= 0 or w <= 0 or h <= 0:
                    continue
                source = textures[tex]
                region = source.crop((round(u0*source.width), round(v0*source.height), round(u1*source.width), round(v1*source.height)))
                region = region.resize((max(1, round(w)), max(1, round(h))), Image.Resampling.BILINEAR)
                channels = region.split()
                region = Image.merge('RGBA', tuple(ch.point(lambda v, f=f: round(v*max(0, min(1, f)))) for ch, f in zip(channels, (r,g,b,a))))
                layer.paste(region, (round(x), round(y)))
            elif 'mesh' in record:
                color = tuple(round(255*max(0, min(1, v))) for v in record['mesh'])
                points = list(zip(record['xy'][::2], record['xy'][1::2]))
                draw = ImageDraw.Draw(layer)
                for i in range(0, len(points), 3):
                    draw.polygon([(x*width/328, y*height/181) for x,y in points[i:i+3]], fill=color)
            image = Image.alpha_composite(image, layer)
        result = output/(file.stem+'.png')
        image.save(result)
        paths.append(result)
    day = Image.open(output/'motion-day.png')
    night = Image.open(output/'motion-night.png')
    assert ImageChops.difference(day, night).getbbox(), 'night look did not change'
    for name in ('cleared', 'hidden'):
        assert Image.open(output/(name+'.png')).getchannel('A').getbbox() is None
    return paths


def main():
    """Run fixtures and instrumented native tests. No args. Returns exit status 0."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--font', type=Path, default=Path('C:/Windows/Fonts/msyh.ttc'))
    parser.add_argument('--output', type=Path, default=Path('outputs/v41-analysis/rgi-host'))
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[2]
    output = (root/args.output).resolve()
    pack = output/'fixture'
    pack.mkdir(parents=True, exist_ok=True)
    chars = ''.join(chr(i) for i in range(32,127))+'米公里分钟到达剩余右转进入天府大道环岛…'
    write_font(pack/'fixture.font', [(args.font,44),(args.font,28)], chars)
    (pack/'manifest.ini').write_text('''[pack]
id=host-test
format=2
[layout]
size=340,250
inset=8
card_width=324
classic_big=20,30
classic_small=20,30,0.8
sport_big=20,30
sport_small=hidden
[font]
file=fixture.font
[motion]
enable=true
ambient=false
[hero]
color=#2677FFFF
color_night=#83BEFFFF
[panel]
color=#E8EEF4EF
color_night=#102536E8
[distance]
color=#172834FF
color_night=#FFFFFFFF
[action]
color=#172834FF
color_night=#FFFFFFFF
[next]
color=#172834FF
color_night=#FFFFFFFF
[eta]
color=#172834FF
color_night=#FFFFFFFF
''', encoding='utf-8')
    # A tiny format-1 sequence and atlas exercise the separate bitmap path.
    classic = output/'format1'
    classic.mkdir(exist_ok=True)
    Image.new('RGBA', (16, 16), (45, 110, 235, 255)).save(classic/'preview.png')
    (classic/'frames.rgba').write_bytes(bytes([45,110,235,255])*16*16 + bytes([80,180,235,255])*16*16)
    atlas_chars = '0123456789:.-/ mkinh?…'
    atlas = Image.new('RGBA', (len(atlas_chars)*8, 12))
    draw = ImageDraw.Draw(atlas)
    metrics = ['[atlas]', f'width={atlas.width}', 'height=12', 'cell_h=12', '[glyphs]']
    for i, ch in enumerate(atlas_chars):
        draw.rectangle((i*8+1, 1, i*8+5, 10), fill=(255,255,255,255))
        metrics.append(f'{"space" if ch == " " else ch}={i*8},0,8,12,8')
    (classic/'atlas.rgba').write_bytes(atlas.tobytes())
    (classic/'metrics.ini').write_text('\n'.join(metrics)+'\n', encoding='utf-8')
    (classic/'manifest.ini').write_text('''[pack]
id=host-format1
format=1
[card]
position=custom
custom=0,0,328,180
[style]
glyph_atlas=atlas.rgba
glyph_metrics=metrics.ini
[icons]
default=demo
[anim:demo]
frames=frames.rgba
frame_w=16
frame_h=16
frame_count=2
fps=2
loop=0
fade_in_ms=100
fade_out_ms=200
w=64
h=64
[field:distance]
draw=pack
x=300
y=80
w=200
align=right
overflow=ellipsis
[field:eta]
draw=pack
x=100
y=110
[field:lane]
draw=pack
x=20
y=135
w=180
h=24
''', encoding='utf-8')
    font_data = bytearray((pack/'fixture.font').read_bytes())
    for name, data in [('bad-magic', b'BADFONT!'+font_data[8:]),
                       ('truncated', font_data[:20])]:
        (output/(name+'.font')).write_bytes(data)
    index, = struct.unpack_from('<I', font_data, 24)
    header_index = bytearray(font_data)
    struct.pack_into('<I', header_index, 24, 0)
    (output/'header-index.font').write_bytes(header_index)
    header_glyph = bytearray(font_data)
    struct.pack_into('<I', header_glyph, index+4, 0)
    (output/'header-glyph.font').write_bytes(header_glyph)
    struct.pack_into('<I', font_data, index+4, 0xffffffff)
    (output/'bad-offset.font').write_bytes(font_data)
    src = root/'Toolbox/carplay_alt_screen/rgi_renderer/src'
    command = ['clang', '-std=gnu99', '-g', '-O1', '-fsanitize=address,undefined',
               '-fno-omit-frame-pointer', '-I'+linux(src), linux(root/'Tools/tests/rgi_host_test.c'),
               linux(src/'rgi_pack.c'),linux(src/'rgi_font.c'), '-lm','-o',linux(output/'rgi_host_test')]
    prefix = ['wsl','-d','Ubuntu','--'] if os.name == 'nt' else []
    subprocess.run(prefix+command, check=True)
    subprocess.run(prefix+[linux(output/'rgi_host_test'),linux(pack),linux(output)], check=True)
    for path in replay(output):
        print(path)
    print('RGI_HOST_PNG_REPLAY=PASS')


if __name__ == '__main__':
    main()
