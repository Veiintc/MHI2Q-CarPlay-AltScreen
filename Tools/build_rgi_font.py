#!/usr/bin/env python3
"""Bake user-supplied fonts into the V4.1 RGIFONT1 resource format (Pillow).

No font files are bundled. Keep the licenses of the chosen fonts with the pack.
"""
import argparse
import struct
from pathlib import Path
from PIL import Image, ImageDraw, ImageFont


def write_font(output, styles, characters):
    """Bake indexed four-bit glyphs.

    Args: output: destination Path; styles: (font Path, pixel size) pairs;
        characters: iterable of Unicode characters.
    Returns: the number of emitted glyphs across all styles.
    """
    codepoints = sorted({ord(c) for c in characters if ord(c) >= 32})
    if not 1 <= len(styles) <= 8:
        raise ValueError("RGIFONT1 requires 1..8 styles")
    records, bitmaps, headers = [], [], []
    for filename, size in styles:
        if not 1 <= size <= 255:
            raise ValueError("font size must be 1..255")
        font = ImageFont.truetype(str(filename), size)
        ascent, descent = font.getmetrics()
        entries = []
        for cp in codepoints:
            char = chr(cp)
            left, top, right, bottom = font.getbbox(char)
            width, height = max(0, right-left), max(0, bottom-top)
            advance = round(font.getlength(char))
            if not (width <= 255 and height <= 255 and -128 <= left <= 127
                    and -128 <= top <= 127 and 0 <= advance <= 255):
                raise ValueError(f"unrepresentable glyph U+{cp:04X} in {filename}")
            image = Image.new("L", (max(1, width), max(1, height)))
            ImageDraw.Draw(image).text((-left, -top), char, font=font, fill=255)
            alpha = bytes(image.getdata()) if width and height else b""
            data = bytearray((len(alpha)+1)//2)
            for i, value in enumerate(alpha):
                data[i//2] |= ((value+8)//17) << (4 if i % 2 == 0 else 0)
            entries.append((cp, width, height, left, top, advance, bytes(data)))
        records.append(entries)
        headers.append((size, ascent, ascent+descent, 0, len(entries)))
    index_offset = 12+16*len(styles)
    bitmap_offset = index_offset+sum(16*len(entries) for entries in records)
    result = bytearray(struct.pack("<8sHH", b"RGIFONT1", len(styles), 0))
    for header in headers:
        result += struct.pack("<HhHHII", *header, index_offset)
        index_offset += 16*header[-1]
    for entries in records:
        for cp, w, h, x, y, advance, data in entries:
            result += struct.pack("<IIBBbbB3x", cp, bitmap_offset, w, h, x, y, advance)
            bitmap_offset += len(data)
            bitmaps.append(data)
    result += b"".join(bitmaps)
    output = Path(output)
    output.parent.mkdir(parents=True, exist_ok=True)
    temporary = output.with_suffix(output.suffix+".tmp")
    temporary.write_bytes(result)
    temporary.replace(output)
    return sum(len(entries) for entries in records)


def main():
    """Parse font/charset CLI arguments and generate one resource. No return."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--style", action="append", required=True,
                        help="FONT_PATH:PIXEL_SIZE, repeat once per style")
    parser.add_argument("--characters", default="0123456789:. -/mkhmin米公里到达剩余分钟…?右转直行")
    parser.add_argument("--text-file", type=Path)
    parser.add_argument("--gb2312", action="store_true")
    args = parser.parse_args()
    characters = args.characters
    if args.text_file:
        characters += args.text_file.read_text(encoding="utf-8")
    if args.gb2312:
        characters += "".join(bytes((a, b)).decode("gb2312", errors="ignore")
                              for a in range(0xa1, 0xf8) for b in range(0xa1, 0xff))
    styles = [(Path(spec.rsplit(":", 1)[0]), int(spec.rsplit(":", 1)[1]))
              for spec in args.style]
    count = write_font(args.output, styles, characters)
    print(f"RGIFONT1_BUILD=PASS styles={len(styles)} glyphs={count} bytes={args.output.stat().st_size}")


if __name__ == "__main__":
    main()
