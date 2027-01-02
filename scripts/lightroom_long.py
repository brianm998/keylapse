"""Gate B of docs/plans/lightroom-finals.md: one long unattended export with Lightroom Classic, measured from outside.

Started by scripts/lightroom-long.sh, by the owner only: Photoshop and Lightroom open on the screen. The photos and the
owner's catalog are only read. The report names no folder; the logs beside it do, so they stay private.
"""
import argparse
import csv
import datetime
import hashlib
import json
import os
from pathlib import Path
import platform
import plistlib
import re
import shutil
import subprocess
import sys
import tempfile
import time

from endurance import memory, snapshot, usage

LIGHTROOM = "/Contents/MacOS/Adobe Lightroom Classic"
PHOTOSHOP = "/Contents/MacOS/Adobe Photoshop"
RAW = {".arw", ".cr2", ".cr3", ".nef", ".raf", ".rw2", ".orf", ".pef"}
FULL = 1000  # fewer frames than this is a rehearsal, not Gate B
INTERVAL = 1.0  # seconds between two samples
COMPARED = 100  # frames made with Photoshop
SUPPORT = Path.home() / "Library/Application Support"
PREFERENCES = SUPPORT / "Adobe/Lightroom/Preferences"
MODULES = SUPPORT / "Adobe/Lightroom/Modules"
CACHE = Path.home() / "Library/Caches/Keylapse/lightroom"
RECORD = SUPPORT / "Keylapse/lightroom-catalog.properties"


def processes():
    """Process id to program, for every process."""
    out = subprocess.run(["/bin/ps", "-axo", "pid=,comm="], capture_output=True, text=True, errors="replace").stdout
    return {int(pid): name for pid, name in (line.strip().split(None, 1) for line in out.splitlines() if " " in line.strip())}


def running(program, table=None):
    found = processes() if table is None else table
    return {pid: name for pid, name in found.items()
            if name.endswith(program) or (program == PHOTOSHOP and PHOTOSHOP in name)}


def version(executable):
    """The version of the app that holds [executable]."""
    with open(Path(executable).parents[1] / "Info.plist", "rb") as stream:
        return plistlib.load(stream)["CFBundleShortVersionString"]


def in_front():
    front = subprocess.run(["/usr/bin/lsappinfo", "front"], capture_output=True, text=True).stdout.strip()
    if not front.startswith("ASN:"):
        return None
    about = subprocess.run(["/usr/bin/lsappinfo", "info", "-only", "bundleid", front], capture_output=True, text=True).stdout
    return "com.adobe.LightroomClassic" in about


def start_catalog(preferences=None, record=None, own=None):
    """The owner's catalog, found as LightroomPrefs.kt and RestoreRecord.kt do; None when there is none.

    Lightroom's settings can still name Keylapse's own catalog after an export. Then Keylapse's note names the owner's.
    """
    preferences, record, own = preferences or PREFERENCES, record or RECORD, own or CACHE
    files = [p for p in preferences.glob("Lightroom Classic* Startup Preferences.agprefs") if p.is_file()]
    if files:
        text = max(files, key=lambda p: p.stat().st_mtime).read_text(errors="replace")
        found = re.findall(r'^\s*libraryToLoad(\d*)\s*=\s*"((?:[^"\\]|\\.)*)"', text, re.M)
        if found:
            path = Path(re.sub(r"\\(.)", r"\1", max(found, key=lambda m: int(m[0] or 0))[1]))
            if not path.resolve().is_relative_to(own.resolve()):
                return path if path.is_file() else None
    if record.is_file():
        noted = re.search(r"^catalog=(.*)$", record.read_text(errors="replace"), re.M)
        if noted:
            text = re.sub(r"\\u([0-9a-fA-F]{4})", lambda m: chr(int(m[1], 16)), noted[1])
            path = Path(re.sub(r"\\(.)", r"\1", text))
            return path if path.is_file() else None
    return None


def checksum(path):
    digest = hashlib.sha256()
    with open(path, "rb") as stream:
        for block in iter(lambda: stream.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def wait_until_gone(program, seconds=60):
    limit = time.monotonic() + seconds
    while running(program):
        if time.monotonic() > limit:
            return False
        time.sleep(1)
    return True


class Run:
    """What one export did. [rows] are the samples; times are seconds from its start."""

    def __init__(self, name, frames, log):
        self.name, self.frames, self.log = name, frames, log
        self.rows = []
        self.times = {}  # when the first line with that many frames was seen; 0 is the start of making them
        self.code = None
        self.budget = self.chunk = 0
        self.starts = set()
        self.version = None
        self.catalog = None
        self.front = self.looks = 0
        self.checked = False

    def at_frame(self, frame):
        return next((t for done, t in sorted(self.times.items()) if done >= frame), None)

    def finals(self, upto=None):
        """Seconds of making and encoding the frames, without the 16-bit check, the join or anything before."""
        end = self.at_frame(upto or self.frames)
        return None if 0 not in self.times or end is None else end - self.times[0]

    def peak(self, key, first=None, last=None):
        """The highest sample of the whole run, or only while frames [first] to [last] were made."""
        rows = self.rows if first is None else [
            r for r in self.rows if r["stage"] == "finals" and first <= r["frames"] + 1 <= last]
        return max((r[key] for r in rows), default=0)


def export(cli, source, root, name, frames, finals, program=None, catalog=None, on_going=lambda: None):
    """Runs one `keylapse render` and samples it until it ends."""
    folder = root / name
    folder.mkdir()
    work = folder / "work"
    movie = folder / "out.mov"
    command = [str(cli), "render", str(source), "--work-dir", str(work), "--out", str(movie), *finals,
               "--frames", f"1-{frames}", "--keyframe", "1:exposure=0", "--keyframe", f"{frames}:exposure=0.5"]
    run = Run(name, frames, root / (name + ".log"))
    started = time.monotonic()
    stage, done = "start", 0
    with open(run.log, "w") as output, open(run.log) as lines, open(root / (name + ".csv"), "w", buffering=1) as samples:
        writer = None
        # The launcher becomes the Java process, so this is Keylapse itself.
        process = subprocess.Popen(command, stdout=output, stderr=subprocess.STDOUT)
        # -i only keeps the Mac from going to sleep until Keylapse ends; it never wakes the display.
        subprocess.Popen(["/usr/bin/caffeinate", "-i", "-w", str(process.pid)])
        try:
            while True:
                code = process.poll()
                for line in lines:
                    print("  " + line.rstrip(), flush=True)
                    if line.startswith("Checking ") and stage == "start":
                        stage = "check"
                        run.checked = True
                    elif line.startswith("Final render budget:"):
                        run.budget, run.chunk = map(int, re.findall(r"\d+", line)[:2])
                        run.times.setdefault(0, time.monotonic() - started)
                        stage = "finals"
                    elif line.startswith("Joining the segments"):
                        stage = "join"
                        if catalog:  # Lightroom has not been given the owner's catalog again yet
                            run.catalog = checksum(catalog)
                    progress = re.match(r"Frames (\d+) of (\d+) ", line)
                    if progress:
                        if done == 0:
                            on_going()
                        done = int(progress[1])
                        run.times.setdefault(done, time.monotonic() - started)
                table = processes()
                apps = running(program, table) if program else {}
                if stage != "start" and code is None:
                    run.starts.update(apps)
                if apps and not run.version:
                    run.version = version(next(iter(apps.values())))
                if program == LIGHTROOM and code is None:
                    front = in_front()
                    run.looks += front is not None
                    run.front += front is True
                disk, tiffs = usage(folder)
                row = {"seconds": round(time.monotonic() - started, 2), "stage": stage, "frames": done,
                       "keylapse": memory(process.pid), "program": sum(memory(p) for p in apps),
                       "disk": disk, "tiffs": tiffs, "catalog": usage(CACHE)[0] if program == LIGHTROOM else 0,
                       "free": shutil.disk_usage(root).free}
                run.rows.append(row)
                if writer is None:
                    writer = csv.DictWriter(samples, row)
                    writer.writeheader()
                writer.writerow(row)
                if code is not None:
                    break
                time.sleep(INTERVAL)
        except KeyboardInterrupt:
            # Ctrl-C reached the export too. It closes Lightroom and opens the owner's catalog before it ends.
            print("Stopping. Wait until Lightroom has been closed and opened again.", flush=True)
            process.wait(300)
            raise
        finally:
            if process.poll() is None:
                process.terminate()
                process.wait(300)
    run.code = code
    run.movie = movie
    run.work = work / "render"
    return run


def probe(movie):
    return json.loads(subprocess.check_output([
        "ffprobe", "-v", "error", "-select_streams", "v", "-count_frames",
        "-show_entries", "stream=width,height,nb_read_frames,pix_fmt,codec_name", "-of", "json", str(movie)]))["streams"][0]


def leftovers(folder):
    return [p for p in folder.iterdir()] if folder.is_dir() else []


def repeated(source, folder, frames):
    """Copies the raws of [source] into [folder] often enough for [frames]. On APFS a copy takes no space at first."""
    photos = sorted(p for p in source.iterdir() if p.is_file() and p.suffix.lower() in RAW)
    folder.mkdir()
    for number in range(frames):
        photo = photos[number % len(photos)]
        subprocess.run(["/bin/cp", "-c", str(photo), str(folder / f"{number // len(photos):03d}_{photo.name}")], check=True)
    return len(photos)


class Report:
    def __init__(self):
        self.rows = []

    def add(self, check, good, detail):
        status = good if isinstance(good, str) else "PASSED" if good else "FAILED"
        self.rows.append((check, status, detail))
        print(f"== {status}: {check}: {detail}", flush=True)

    @property
    def failed(self):
        return any(status == "FAILED" for _, status, _ in self.rows)


def judge_video(report, run):
    done = run.code == 0 and run.movie.is_file()
    stream = probe(run.movie) if done else {}
    good = (stream.get("nb_read_frames") == str(run.frames) and stream.get("codec_name") == "prores"
            and stream.get("pix_fmt") == "yuv422p10le")
    report.add(f"{run.name}: {run.frames} frames in one video", good,
               f"exit code {run.code}; " + (f"{stream['nb_read_frames']} frames decoded, {stream['width']}x{stream['height']}, "
                                            f"{run.movie.stat().st_size / 1e9:.1f} GB" if stream else "no video"))
    if not good:
        return False
    scratch = [n for n in ("segments", "finals") if leftovers(run.work / n)]
    tiffs = run.peak("tiffs")
    report.add(f"{run.name}: working files are removed on the way", not scratch and 0 < tiffs <= run.chunk,
               f"at most {tiffs} TIFFs at once, {run.chunk} in a chunk; left at the end: {', '.join(scratch) or 'nothing'}")
    peak = run.peak("disk")
    report.add(f"{run.name}: disk use stays within what Keylapse asked for", peak <= run.budget,
               f"at most {peak / 1e9:.1f} GB in the working folder, video included; asked for {run.budget / 1e9:.1f} GB")
    return True


def judge_growth(report, run, label):
    """Memory in the last part against the first: a leak shows over 1,000 frames."""
    part = max(run.chunk, run.frames // 4)
    for key, who in (("keylapse", "Keylapse"), ("program", label)):
        first, last = run.peak(key, 1, part), run.peak(key, run.frames - part + 1, run.frames)
        if not first or not last:
            report.add(f"Memory of {who}", "LOOK", "not enough samples")
            continue
        report.add(f"Memory of {who} does not keep growing", last <= first * 1.5 or "LOOK",
                   f"peak {first / 1e9:.2f} GB in the first {part} frames, {last / 1e9:.2f} GB in the last {part}")
    first, last = run.finals(part), run.finals() - run.finals(run.frames - part)
    report.add("It does not get slower", last <= first * 1.5 or "LOOK",
               f"{first / part:.2f} s per frame in the first {part} frames, {last / part:.2f} in the last {part}")


def table(run, step):
    lines = ["| Frames | Seconds per frame | Keylapse, GB | Program, GB | Temporary catalog, GB | Free disk, GB |", "|---|---:|---:|---:|---:|---:|"]
    for first in range(1, run.frames + 1, step):
        last = min(run.frames, first + step - 1)
        begin = run.at_frame(first - 1)
        end = run.at_frame(last)
        rows = [r for r in run.rows if begin <= r["seconds"] <= end]
        lines.append(f"| {first}–{last} | {(end - begin) / (last - first + 1):.2f} | " + " | ".join(
            f"{max((r[k] for r in rows), default=0) / 1e9:.2f}" for k in ("keylapse", "program", "catalog")) + f" | {min((r['free'] for r in rows), default=0) / 1e9:.0f} |")
    return lines


def compare(slow, fast):
    """The two programs over the same first frames. Both times include encoding the video."""
    frames = min(slow.frames, fast.frames)
    a, b = slow.finals(frames) / frames, fast.finals(frames) / frames
    return (f"Frames 1–{frames}, making and encoding them: {slow.name} {a:.2f} s per frame, {fast.name} {b:.2f} s per frame "
            f"(all {fast.frames}: {fast.finals() / fast.frames:.2f}). Neither time has the 16-bit check or the join.")


def write(report, runs, target, rehearsal, versions, comparison):
    lines = [f"# Gate B: a long export with Lightroom Classic{' (REHEARSAL, not a result)' if rehearsal else ''}", "",
             f"[{'UNTESTED' if rehearsal else 'TESTED, once'}] {datetime.date.today()}, {versions}.", "",
             *(["RawTherapee made both parts, whatever their names say: no Adobe program was used.", ""] if rehearsal else []),
             "| Check | Result | What was seen |", "|---|---|---|"]
    lines += [f"| {c} | {s} | {d.replace('|', '/')} |" for c, s, d in report.rows]
    if comparison:
        lines += ["", "## Speed", "", comparison]
    for run in runs:
        if run.code == 0 and run.finals():
            lines += ["", f"## {run.name}, sampled about once a second", "", f"{run.rows[-1]['seconds'] / 60:.0f} minutes in all.", "",
                      *table(run, max(run.chunk, run.frames // 10))]
    text = "\n".join(lines) + "\n"
    target.write_text(text.replace(str(Path.home()), "<home>"))


def problems(source, raws, frames, rehearse, photoshop, base, repeat=False):
    """Everything that can be known to be wrong before anything starts."""
    found = []
    if not rehearse and (os.environ.get("CI") or any(k.startswith("MASON") for k in os.environ)):
        found.append("Adobe programs appear on the screen, so this is refused in an automated run.")
    if raws == 0 or raws < frames and not repeat:
        found.append(f"That folder has {raws} raw photos; {frames} are needed. Name another folder, or add --repeat to use them more than once.")
    if not rehearse and frames < FULL:
        found.append(f"Gate B needs {FULL} frames or more. Fewer are only possible with --rehearse.")
    if source == base or source in base.parents:
        found.append("The working folder would be inside the photo folder.")
    free = shutil.disk_usage(base).free
    if free < frames * 60e6:  # the endurance run asked for 52 GB for 1,000 frames
        found.append(f"Only {free / 1e9:.0f} GB are free; about {frames * 60e6 / 1e9:.0f} GB are needed.")
    if not rehearse:
        if running(LIGHTROOM):
            found.append("Lightroom Classic is open. Quit it.")
        if photoshop and running(PHOTOSHOP):
            found.append("Photoshop is open. Save your work and quit it; this run opens it and quits it afterwards.")
        if start_catalog() is None:
            found.append("Lightroom's settings name no catalog of yours. Open Lightroom once, then quit it.")
    for tool in ("ffprobe", "ffmpeg", "exiftool"):
        if not shutil.which(tool):
            found.append(f"{tool} was not found.")
    return found


def main(arguments=None):
    parser = argparse.ArgumentParser(prog="scripts/lightroom-long.sh", description="Gate B: one long export with Lightroom Classic.")
    parser.add_argument("folder", type=Path, help=f"a folder with at least {FULL} raw photos; it is only read")
    parser.add_argument("--frames", type=int, default=FULL)
    parser.add_argument("--repeat", action="store_true", help="use the photos more than once when there are too few; the report says so")
    parser.add_argument("--skip-photoshop", action="store_true", help="leave out the speed comparison")
    parser.add_argument("--rehearse", action="store_true", help="RawTherapee instead of both Adobe programs; nothing opens")
    parser.add_argument("--cli", type=Path, required=True, help=argparse.SUPPRESS)
    options = parser.parse_args(arguments)
    source = options.folder.resolve(strict=True)
    raws = sum(p.is_file() and p.suffix.lower() in RAW for p in source.iterdir())
    base = Path("build").resolve()
    base.mkdir(exist_ok=True)
    photoshop = not options.skip_photoshop
    wrong = problems(source, raws, options.frames, options.rehearse, photoshop, base, options.repeat)
    if wrong:
        print("Not started:\n" + "\n".join("- " + w for w in wrong), file=sys.stderr)
        return 2

    root = Path(tempfile.mkdtemp(prefix="lightroom-long-", dir=base))
    report, runs = Report(), []
    comparison, versions = "", []
    print(f"Logs and results: {root}\nLooking at your photos first; for 1,000 raws this takes some minutes.", flush=True)
    before = snapshot(source)
    photos = source
    if raws < options.frames:
        print("Copying the photos until there are enough", flush=True)
        photos = root / "photos"
        repeated(source, photos, options.frames)
    report.add("The photos", "NOTE", f"{options.frames} frames from {min(raws, options.frames)} different photos")
    catalog = None if options.rehearse else start_catalog()
    catalog_before = catalog and checksum(catalog)
    try:
        slow = None
        if photoshop:
            count = min(COMPARED, options.frames)
            print(f"\nPart 1: {count} frames with Photoshop, while Lightroom is closed. macOS may ask about Photoshop: allow it.", flush=True)
            finals = ["--engine", "rawtherapee"] if options.rehearse else ["--finals", "photoshop"]
            slow = export(options.cli, photos, root, "Photoshop", count, finals, None if options.rehearse else PHOTOSHOP)
            runs.append(slow)
            versions.append(f"Photoshop {slow.version}")
            judge_video(report, slow)
            if slow.movie.exists():
                slow.movie.unlink()
            if not options.rehearse and running(PHOTOSHOP):
                subprocess.run(["/usr/bin/osascript", "-e", 'tell application id "com.adobe.Photoshop" to quit'], capture_output=True)
                gone = wait_until_gone(PHOTOSHOP)
                report.add("Photoshop is closed while Lightroom works", gone or "LOOK", "closed" if gone else "it stayed open, which may slow Lightroom down")

        def leave():
            print("\n*** The long part is under way. You can leave now; do not use Lightroom. ***\n", flush=True)

        print(f"\nPart 2: {options.frames} frames with Lightroom Classic. Stay until this says you can leave: macOS may ask about Lightroom.", flush=True)
        finals = ["--engine", "rawtherapee"] if options.rehearse else ["--finals", "lightroom"]
        long = export(options.cli, photos, root, "Lightroom", options.frames, finals,
                      None if options.rehearse else LIGHTROOM, catalog, leave)
        runs.append(long)
        versions.append(f"Lightroom Classic {long.version}")
        if judge_video(report, long):
            judge_growth(report, long, "Lightroom")
            if slow and slow.code == 0:
                comparison = compare(slow, long)
        if not options.rehearse:
            # One start for the 16-bit check, when it was not stored yet, and one for all the frames.
            allowed = 2 if long.checked else 1
            report.add("Lightroom stayed open for all the frames", 1 <= len(long.starts) <= allowed + 1,
                       f"{len(long.starts)} start(s) seen, at most {allowed} for the work and one with your catalog")
            report.add("Lightroom stays in the background", long.front == 0 or "LOOK", f"in front in {long.front} of {long.looks} looks")
            report.add("Your catalog did not change", long.catalog == catalog_before, "the whole file compared, before the start and just before it was opened again")
            lock = catalog.with_name(catalog.name + ".lock")
            limit = time.monotonic() + 60
            while not lock.exists() and time.monotonic() < limit:
                time.sleep(1)
            report.add("Your catalog is open again at the end", lock.exists() and bool(running(LIGHTROOM)), "Lightroom is running and holds it open")
            left = [p for p in leftovers(MODULES) if "keylapse" in p.name.lower()] + [p for p in leftovers(CACHE) if p.name != "logs" and p.is_dir()]
            report.add("Nothing of Keylapse is left in Lightroom", not left, f"{len(left)} folder(s) left")
    except KeyboardInterrupt:
        report.add("The run was not interrupted", False, "stopped with Ctrl-C")
    except Exception as e:  # hours of work must not end without a report
        report.add("The run was judged to the end", False, f"{type(e).__name__}: {e}")
    report.add("The photos did not change", snapshot(source) == before, "names, sizes, times and contents of every entry")
    if photos != source:
        shutil.rmtree(photos)
    target = root / "gate-b.md"
    model = subprocess.run(["/usr/sbin/sysctl", "-n", "hw.model"], capture_output=True, text=True).stdout.strip()
    write(report, runs, target, options.rehearse, f"{model}, macOS {platform.mac_ver()[0]}. Versions: {', '.join(versions)}", comparison)
    print(f"\n{comparison}\nFinished{' with failures' if report.failed else ''}. Report: {target}", flush=True)
    if runs and runs[-1].code == 0:
        print(f"The video is kept so you can look at it: {runs[-1].movie}", flush=True)
    return 1 if report.failed else 0


if __name__ == "__main__":
    sys.exit(main())
