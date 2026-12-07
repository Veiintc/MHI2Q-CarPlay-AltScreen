#!/usr/bin/env python3
"""Convert MP4 or AL111LG1 RGBA into embedded display frames.

The car has no FFmpeg dependency.  Only the top 455 lines of the 1440x542
source are visible on its displayable 3 plane, so the clipped bottom is omitted.
The kept 1440x455 frame is shown 1:1 on the whole plane (no scaling).
An AL111LG1 logo is composited at native size over opaque black, centered on
the same plane, and held for two seconds before the runtime's existing fade.
"""

import argparse
import hashlib
import struct
import subprocess
import zlib
from pathlib import Path


WIDTH = 1440
HEIGHT = 455
FPS = 30
FRAME_BYTES = WIDTH * HEIGHT * 4
MAGIC = b"ALTLOGO1"


def build_rgba(source: Path, output: Path) -> None:
    """Embed a centered, opaque, two-second static logo.

    Args:
        source: AL111LG1 file with little-endian width/height and RGBA pixels.
        output: Destination ALTLOGO1 compressed frame asset.
    Returns:
        None. Writes the asset atomically; raises ValueError on invalid input.
    """
    data = source.read_bytes()
    if len(data) < 16 or data[:8] != b"AL111LG1":
        raise ValueError("expected an AL111LG1 RGBA logo")
    width, height = struct.unpack_from("<II", data, 8)
    if not (0 < width <= WIDTH and 0 < height <= HEIGHT):
        raise ValueError("logo dimensions must fit the 1440x455 display plane")
    if len(data) != 16 + width * height * 4:
        raise ValueError("RGBA payload length does not match the logo dimensions")

    frame = bytearray(b"\x00\x00\x00\xff" * (WIDTH * HEIGHT))
    left, top = (WIDTH - width) // 2, (HEIGHT - height) // 2
    for y in range(height):
        for x in range(width):
            pixel = 16 + (y * width + x) * 4
            destination = ((top + y) * WIDTH + left + x) * 4
            alpha = data[pixel + 3]
            for channel in range(3):
                frame[destination + channel] = (
                    data[pixel + channel] * alpha + 127) // 255

    compressed = zlib.compress(frame, 6)
    if len(compressed) > FRAME_BYTES:
        raise ValueError("compressed frame exceeds the runtime bound")
    count = FPS * 2
    clip = (MAGIC + struct.pack("<IIII", WIDTH, HEIGHT, FPS, count) +
            (struct.pack("<I", len(compressed)) + compressed) * count)
    output.parent.mkdir(parents=True, exist_ok=True)
    temporary = output.with_suffix(output.suffix + ".tmp")
    try:
        temporary.write_bytes(clip)
        temporary.replace(output)
    finally:
        temporary.unlink(missing_ok=True)
    print(f"frames={count} fps={FPS} size={len(clip)} "
          f"source_sha256={hashlib.sha256(data).hexdigest()} "
          f"asset_sha256={hashlib.sha256(clip).hexdigest()}")


def build(source: Path, output: Path) -> None:
    """Build a logo asset from an RGBA logo or an FFmpeg-readable video.

    Args:
        source: Input .rgba logo or video path.
        output: Destination ALTLOGO1 asset path.
    Returns:
        None. Writes the asset; raises on invalid input or conversion failure.
    """
    if source.suffix.lower() == ".rgba":
        build_rgba(source, output)
        return
    command = [
        "ffmpeg", "-v", "error", "-i", str(source),
        # Convert before cropping: on yuv420p input FFmpeg rounds an odd crop
        # height (455) down to the chroma grid (454).
        "-vf", f"fps={FPS},format=rgba,crop={WIDTH}:{HEIGHT}:0:0",
        "-pix_fmt", "rgba", "-f", "rawvideo", "pipe:1",
    ]
    process = subprocess.Popen(command, stdout=subprocess.PIPE)
    count = 0
    temporary = output.with_suffix(output.suffix + ".tmp")
    try:
        output.parent.mkdir(parents=True, exist_ok=True)
        with temporary.open("wb") as target:
            target.write(MAGIC + struct.pack("<IIII", WIDTH, HEIGHT, FPS, 0))
            while True:
                frame = process.stdout.read(FRAME_BYTES)
                if not frame:
                    break
                while len(frame) < FRAME_BYTES:
                    chunk = process.stdout.read(FRAME_BYTES - len(frame))
                    if not chunk:
                        raise ValueError("FFmpeg returned an incomplete frame")
                    frame += chunk
                compressed = zlib.compress(frame, 6)
                if len(compressed) > FRAME_BYTES:
                    raise ValueError("compressed frame exceeds the runtime bound")
                target.write(struct.pack("<I", len(compressed)))
                target.write(compressed)
                count += 1
                if count > 300:
                    raise ValueError("startup video exceeds the 10 second frame limit")
            target.seek(20)
            target.write(struct.pack("<I", count))
    except BaseException:
        process.kill()
        temporary.unlink(missing_ok=True)
        raise
    finally:
        process.stdout.close()
        return_code = process.wait()
    if return_code or not count:
        temporary.unlink(missing_ok=True)
        raise RuntimeError(f"FFmpeg failed or produced no frames (rc={return_code})")
    temporary.replace(output)
    print(f"frames={count} fps={FPS} size={output.stat().st_size} "
          f"source_sha256={hashlib.sha256(source.read_bytes()).hexdigest()} "
          f"asset_sha256={hashlib.sha256(output.read_bytes()).hexdigest()}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    build(args.source, args.output)
