"""Writes a synthetic DNG (an uncompressed 16-bit RGGB mosaic of a smooth gradient) with the standard library.

    python -B packaging/make_dng.py OUTPUT.dng

No real photo or camera data is involved. It is a test input for the non-blocking RawTherapee job; whether a given
RawTherapee release accepts it is part of what that job records.
"""
import struct
import sys

WIDTH, HEIGHT = 480, 320


def rational(*pairs):
    return b"".join(struct.pack("<ii", n, d) for n, d in pairs)


def build():
    pixels = bytearray()
    for y in range(HEIGHT):
        for x in range(WIDTH):
            base = 4000 + 40000 * x // WIDTH + 4000 * y // HEIGHT
            gain = (1.0, 0.6, 0.6, 0.8)[(y % 2) * 2 + (x % 2)]  # R G / G B
            pixels += struct.pack("<H", int(base * gain))
    extra = bytearray()  # values too long for an entry, after the pixels

    def add(blob):
        offset = 8 + len(pixels) + len(extra)
        extra.extend(blob + (b"\0" if len(blob) % 2 else b""))
        return offset

    model = b"Keylapse Synthetic\0"
    matrix = rational(*[(n, 10000) for n in (9500, -1500, -500, -4000, 12000, 1500, -700, 1500, 5500)])
    neutral = rational((1, 2), (1, 1), (3, 4))
    entries = [  # tag, type (3 short, 4 long, 2 ascii, 1 byte, 5 rational, 10 srational), count, value or offset
        (254, 4, 1, 0), (256, 4, 1, WIDTH), (257, 4, 1, HEIGHT), (258, 3, 1, 16), (259, 3, 1, 1),
        (262, 3, 1, 32803), (271, 2, 10, add(b"Keylapse\0")), (272, 2, len(model), add(model)),
        (273, 4, 1, 8), (277, 3, 1, 1), (278, 4, 1, HEIGHT), (279, 4, 1, len(pixels)),
        (33421, 3, 2, 2 | 2 << 16), (33422, 1, 4, 0 | 1 << 8 | 1 << 16 | 2 << 24),
        (50706, 1, 4, 1 | 4 << 8), (50707, 1, 4, 1 | 1 << 8), (50708, 2, len(model), add(model)),
        (50717, 4, 1, 65535), (50721, 10, 9, add(matrix)), (50728, 5, 3, add(neutral)), (50778, 3, 1, 21),
    ]
    entries.sort()
    ifd = 8 + len(pixels) + len(extra)
    out = b"II" + struct.pack("<HI", 42, ifd) + bytes(pixels) + bytes(extra) + struct.pack("<H", len(entries))
    for tag, kind, count, value in entries:
        out += struct.pack("<HHI", tag, kind, count)
        out += struct.pack("<HH", value, 0) if kind == 3 and count == 1 else struct.pack("<I", value)
    return out + struct.pack("<I", 0)


if __name__ == "__main__":
    with open(sys.argv[1], "wb") as f:
        f.write(build())
