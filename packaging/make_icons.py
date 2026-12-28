"""Draws the Keylapse icon (our own artwork: a clock ring with a keyframe diamond) with the standard library only.

Run: python3 -B packaging/make_icons.py   Writes packaging/icons/keylapse.png (512 px) and keylapse.ico.
"""
import math
from pathlib import Path
import struct
import zlib

SIZE = 512
SAMPLES = 3  # 3x3 supersampling per pixel


def box(x, y, cx, cy, hx, hy):
    return abs(x - cx) <= hx and abs(y - cy) <= hy


def shade(x, y):
    """Colour at a point of the unit square, or None outside the rounded square."""
    r = 0.22
    qx, qy = abs(x - 0.5) - (0.5 - r), abs(y - 0.5) - (0.5 - r)
    if max(qx, 0) ** 2 + max(qy, 0) ** 2 > r * r:
        return None
    colour = (20 + int(11 * y), 33 + int(78 * y), 61 + int(78 * y))  # navy to teal, top to bottom
    d = math.hypot(x - 0.5, y - 0.5)
    if 0.30 <= d <= 0.355:
        colour = (245, 247, 250)
    for k in range(12):  # hour ticks just inside the ring
        a = k * math.pi / 6
        px, py = 0.5 + 0.255 * math.sin(a), 0.5 - 0.255 * math.cos(a)
        if math.hypot(x - px, y - py) < (0.018 if k % 3 == 0 else 0.011):
            colour = (245, 247, 250)
    if abs(x - 0.5) + abs(y - 0.5) <= 0.15:  # the keyframe diamond
        colour = (252, 163, 17)
    return colour


def render(size):
    pixels = bytearray()
    for py in range(size):
        for px in range(size):
            total = [0, 0, 0]
            covered = 0
            for sy in range(SAMPLES):
                for sx in range(SAMPLES):
                    c = shade((px + (sx + 0.5) / SAMPLES) / size, (py + (sy + 0.5) / SAMPLES) / size)
                    if c:
                        covered += 1
                        for i in range(3):
                            total[i] += c[i]
            if covered:
                pixels += bytes(v // covered for v in total) + bytes([255 * covered // SAMPLES ** 2])
            else:
                pixels += bytes(4)
    return bytes(pixels)


def png(size, rgba):
    def chunk(kind, data):
        body = kind + data
        return struct.pack(">I", len(data)) + body + struct.pack(">I", zlib.crc32(body))

    rows = b"".join(b"\0" + rgba[y * size * 4:(y + 1) * size * 4] for y in range(size))
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", size, size, 8, 6, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(rows, 9)) + chunk(b"IEND", b""))


def ico(images):
    head = struct.pack("<HHH", 0, 1, len(images))
    offset = 6 + 16 * len(images)
    entries, data = b"", b""
    for size, blob in images:
        entries += struct.pack("<BBBBHHII", size % 256, size % 256, 0, 0, 1, 32, len(blob), offset + len(data))
        data += blob
    return head + entries + data


if __name__ == "__main__":
    out = Path(__file__).resolve().parent / "icons"
    out.mkdir(exist_ok=True)
    (out / "keylapse.png").write_bytes(png(SIZE, render(SIZE)))
    (out / "keylapse.ico").write_bytes(ico([(s, png(s, render(s))) for s in (256, 48, 32, 16)]))
