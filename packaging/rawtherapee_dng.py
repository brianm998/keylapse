"""Render one synthetic DNG with the installed RawTherapee and record what happened.

    python -B packaging/rawtherapee_dng.py WORK_DIR REPORT.md

Used by the non-blocking RawTherapee job. It writes the report whether or not the render worked, and exits 1 when
it did not, so the job shows red without blocking the package jobs.
"""
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
import make_dng


def tiff_facts(path):
    data = path.read_bytes()
    order = "<" if data[:2] == b"II" else ">"
    (ifd,) = struct.unpack(order + "I", data[4:8])
    (count,) = struct.unpack(order + "H", data[ifd:ifd + 2])
    facts = {}
    for i in range(count):
        tag, kind, n, raw = struct.unpack(order + "HHI4s", data[ifd + 2 + 12 * i: ifd + 14 + 12 * i])
        if tag in (256, 257) and kind in (3, 4):
            facts[tag] = struct.unpack(order + ("H" if kind == 3 else "I"), raw[:2 if kind == 3 else 4])[0]
        if tag == 258:
            offset = struct.unpack(order + "I", raw)[0] if n > 2 else None
            facts[258] = struct.unpack(order + "H", data[offset:offset + 2] if offset else raw[:2])[0]
    return facts.get(256), facts.get(257), facts.get(258)


def main(work, report):
    work.mkdir(parents=True, exist_ok=True)
    program = shutil.which("rawtherapee-cli")
    if not program:
        report.write_text("# RawTherapee render of a synthetic DNG\n\nrawtherapee-cli is not installed on this runner. Not tried.\n")
        return 1
    dng = work / "synthetic.dng"
    dng.write_bytes(make_dng.build())
    out = work / "out"
    out.mkdir(exist_ok=True)
    for name in ("settings", "cache"):
        (work / name).mkdir(exist_ok=True)
    env = dict(os.environ, RT_SETTINGS=str(work / "settings"), RT_CACHE=str(work / "cache"))
    banner = subprocess.run([program], capture_output=True, text=True, env=env, timeout=60)
    version = (banner.stdout + banner.stderr).strip().splitlines()[:1]
    done = subprocess.run([program, "-q", "-Y", "-t", "-b16", "-s", "-o", str(out), "-c", str(dng)],
                          capture_output=True, text=True, env=env, timeout=600)
    tifs = sorted(out.glob("*.tif"))
    problem = None
    if not tifs:
        problem = f"No TIFF was written (exit code {done.returncode})."
    else:
        width, height, bits = tiff_facts(tifs[0])
        if bits != 16 or not width or not height:
            problem = f"The TIFF is {width}x{height} at {bits} bits per sample, not 16."
    lines = ["# RawTherapee render of a synthetic DNG", "", f"RawTherapee: {version[0] if version else 'unknown'}",
             f"Exit code: {done.returncode}",
             f"Result: {'FAILED: ' + problem if problem else f'16-bit TIFF, {width}x{height}'}", "",
             "Output:", "```", (done.stdout + done.stderr).strip()[-2000:], "```", ""]
    report.write_text("\n".join(lines))
    return 1 if problem else 0


if __name__ == "__main__":
    sys.exit(main(Path(sys.argv[1]), Path(sys.argv[2])))
