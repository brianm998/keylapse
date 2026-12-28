#!/usr/bin/env python3
"""Draws the Keylapse icon (our own artwork) and writes keylapse.icns. Needs macOS iconutil. Usage: make-icon.py"""
import math, os, struct, subprocess, tempfile, zlib
from pathlib import Path

def render(size):
    rows = []
    c = size / 2
    for y in range(size):
        row = bytearray([0])
        for x in range(size):
            u, v = (x + .5) / size, (y + .5) / size
            # rounded square mask
            qx, qy = abs(u - .5) - .39, abs(v - .5) - .39
            d = math.hypot(max(qx, 0), max(qy, 0)) + min(max(qx, qy), 0) - .11
            a = min(1, max(0, .5 - d * size))
            r, g, b = int(20 + 40 * v), int(30 + 60 * v), int(70 + 110 * v)
            rr = math.hypot(u - .5, v - .5)
            ang = math.atan2(v - .5, u - .5)
            if .25 < rr < .31:  # ring
                r, g, b = 245, 245, 250
            # twelve ticks around the ring, a lapse of time
            if .33 < rr < .37 and abs(((ang / (math.pi / 6)) + .5) % 1 - .5) < .06:
                r, g, b = 255, 190, 60
            # hands
            for hand_ang, length in ((-math.pi / 2, .2), (0.4, .14)):
                t = (u - .5) * math.cos(hand_ang) + (v - .5) * math.sin(hand_ang)
                s = abs(-(u - .5) * math.sin(hand_ang) + (v - .5) * math.cos(hand_ang))
                if 0 <= t <= length and s < .014:
                    r, g, b = 255, 190, 60
            row += bytes((r, g, b, int(a * 255)))
        rows.append(bytes(row))
    raw = b"".join(rows)
    def chunk(t, d):
        body = t + d
        return struct.pack(">I", len(d)) + body + struct.pack(">I", zlib.crc32(body))
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", size, size, 8, 6, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(raw, 9)) + chunk(b"IEND", b""))

with tempfile.TemporaryDirectory() as tmp:
    iconset = Path(tmp) / "keylapse.iconset"
    iconset.mkdir()
    for base in (16, 32, 128, 256, 512):
        (iconset / f"icon_{base}x{base}.png").write_bytes(render(base))
        (iconset / f"icon_{base}x{base}@2x.png").write_bytes(render(base * 2))
    subprocess.run(["iconutil", "-c", "icns", str(iconset), "-o", str(Path(__file__).with_name("keylapse.icns"))], check=True)
