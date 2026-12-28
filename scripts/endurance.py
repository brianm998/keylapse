"""Measure two real CLI exports on macOS. Keep paths and engine logs private."""
import csv
import ctypes
import hashlib
import json
import os
from pathlib import Path
import re
import signal
import subprocess
import sys
import tempfile
import time


def snapshot(source):
    entries = {}
    for path in [source, *source.rglob("*")]:
        info = path.lstat()
        digest = None
        if path.is_symlink():
            digest = os.readlink(path)
        elif path.is_file():
            sha = hashlib.sha256()
            with path.open("rb") as stream:
                for block in iter(lambda: stream.read(1024 * 1024), b""):
                    sha.update(block)
            digest = sha.digest()
        entries[path.relative_to(source)] = info.st_mode, info.st_size, info.st_mtime_ns, digest
    return entries


# Darwin PROC_PIDTASKINFO starts with virtual and resident sizes in bytes.
lib = ctypes.CDLL(None)


def memory(pid):
    info = (ctypes.c_uint64 * 12)()
    if lib.proc_pidinfo(pid, 4, 0, info, ctypes.sizeof(info)) != ctypes.sizeof(info):
        return 0
    return info[1]


def engine_memory(pid):
    children = (ctypes.c_int * 128)()
    count = lib.proc_listchildpids(pid, children, ctypes.sizeof(children))
    total = 0
    for child in children[:max(0, count)]:
        name = ctypes.create_string_buffer(1024)
        if lib.proc_pidpath(child, name, len(name)):
            if b"rawtherapee" in os.path.basename(name.value).lower():
                total += memory(child)
            total += engine_memory(child)
    return total


def usage(root):
    # A TIFF may move from engine to segment while the walk is in progress.
    seen = set()
    size = tiffs = 0
    for folder, _, files in os.walk(root):
        for name in files:
            try:
                stat = (Path(folder) / name).stat()
            except FileNotFoundError:
                continue
            if stat.st_ino not in seen:
                seen.add(stat.st_ino)
                size += stat.st_size
                tiffs += name.lower().endswith((".tif", ".tiff"))
    return size, tiffs


def summarize(samples, budget, chunk):
    with samples.open() as stream:
        rows = list(csv.DictReader(stream))
    peaks = {key: max(int(row[key]) for row in rows) for key in ("jvm", "engine", "disk", "tiffs")}
    if not peaks["jvm"] or not peaks["engine"]:
        raise RuntimeError("Missing process memory samples")
    if not chunk or peaks["tiffs"] > chunk:
        raise RuntimeError("Invalid chunk size or too many TIFFs")
    durations = {}
    previous = 0
    for row in rows:
        stage = row["stage"]
        elapsed = float(row["seconds"])
        durations[stage] = durations.get(stage, 0) + elapsed - previous
        previous = elapsed
    print(samples.stem, "peak bytes and TIFF count", peaks, "final bytes", rows[-1]["disk"],
          "budget less peak", budget - peaks["disk"], "total seconds", previous,
          "stage seconds", {stage: round(value, 1) for stage, value in durations.items()}, flush=True)


def run(cli, source, root, phase):
    movie = root / "out.mov"
    command = [cli, "render", source, "--work-dir", root, "--out", movie,
               "--engine", "rawtherapee", "--frames", "1-1000", "--deflicker",
               "--keyframe", "1:exposure=0", "--keyframe", "1000:exposure=0.5"]
    log = root.parent / (phase + ".log")
    started = time.monotonic()
    sample_file = log.with_suffix(".csv")
    with log.open("w") as output, log.open() as lines, sample_file.open("w", buffering=1) as samples:
        rows = csv.writer(samples)
        rows.writerow(["seconds", "frames", "jvm", "engine", "disk", "tiffs", "stage"])
        process = subprocess.Popen(command, stdout=output, stderr=subprocess.STDOUT)
        stage = "import"
        frames = 0
        interrupted = resumed = False
        chunk = budget = 0
        try:
            while True:
                code = process.poll()
                for line in lines:
                    if line.startswith("Rendering frames"):
                        stage = "verification"
                    if line.startswith("Deflicker measuring"):
                        stage = "deflicker"
                    if line.startswith("Final render budget:"):
                        budget, chunk = map(int, re.findall(r"\d+", line))
                        stage = "finals"
                    if re.search(r"Continuing an earlier render: [1-9]\d* chunks", line):
                        resumed = True
                    progress = re.match(r"Frames (\d+) of 1000 ", line)
                    if progress:
                        frames = int(progress[1])
                        if frames == 1000:
                            stage = "join"
                        if phase == "interrupt" and not interrupted:
                            process.send_signal(signal.SIGINT)
                            interrupted = True
                disk, tiffs = usage(root)
                rows.writerow([round(time.monotonic() - started, 3), frames, memory(process.pid),
                               engine_memory(process.pid), disk, tiffs, stage])
                if chunk and tiffs > chunk:
                    raise RuntimeError("TIFF count exceeded chunk size")
                if code is not None:
                    break
                time.sleep(0.5)
        finally:
            if process.poll() is None:
                process.terminate()
                process.wait()
    summarize(sample_file, budget, chunk)
    if phase == "interrupt":
        if not interrupted or code not in (130, -signal.SIGINT) or movie.exists():
            raise RuntimeError("Failed to interrupt after a verified segment")
        return
    if code or frames != 1000 or not budget or (phase == "resume" and not resumed):
        raise RuntimeError(f"Render or resume failed, see {log}")
    stream, = json.loads(subprocess.check_output([
        "ffprobe", "-v", "error", "-select_streams", "v", "-count_frames",
        "-show_entries", "stream=width,height,nb_read_frames,pix_fmt,codec_name", "-of", "json", movie
    ]))["streams"]
    if (stream["nb_read_frames"] != "1000" or stream["codec_name"] != "prores"
            or stream["pix_fmt"] != "yuv422p10le" or min(stream["width"], stream["height"]) <= 0):
        raise RuntimeError(stream)
    work = root / "render"
    if tiffs or any((work / "segments").iterdir()) or any((work / "finals").iterdir()):
        raise RuntimeError("Final render scratch files left behind")
    print(phase, stream, "movie bytes", movie.stat().st_size, "budget", budget, flush=True)
    return stream


def main(cli):
    source = Path(os.environ["KEYLAPSE_TEST_SEQUENCE"]).resolve(strict=True)
    base = Path("build").resolve()
    if source == base or source in base.parents:
        raise ValueError("Build folder must be outside source")
    base.mkdir(exist_ok=True)
    private = Path(tempfile.mkdtemp(prefix="endurance-", dir=base))
    root = private / "work"
    root.mkdir()
    print(private, flush=True)
    before = snapshot(source)
    first = run(cli, source, root, "continuous")
    if snapshot(source) != before:
        raise RuntimeError("Source changed during first run")
    (root / "out.mov").unlink()
    run(cli, source, root, "interrupt")
    second = run(cli, source, root, "resume")
    if second != first or snapshot(source) != before:
        raise RuntimeError("Video properties or source changed")
    print("Both runs verified. Source unchanged.")


if __name__ == "__main__":
    main(sys.argv[1])
