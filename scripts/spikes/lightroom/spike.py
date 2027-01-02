#!/usr/bin/env python3
"""Spike: can Lightroom Classic make Keylapse's 16-bit finals with no clicks? See docs/spikes/lightroom-classic.md.

LIGHTROOM AND PHOTOSHOP APPEAR ON THE SCREEN. Only the owner runs this; no pipeline may.

  spike.py setup              make the workspace and say how to create the throwaway catalog (once)
  spike.py run                the whole test; prints and writes report.md
  spike.py run --skip-photoshop
  spike.py catalog            does a catalog Keylapse builds open every time? Starts Lightroom --tries times; no Photoshop
  spike.py report RUN_FOLDER  write the report again from a finished run
  spike.py remove-plugin      remove the test plug-in, if a run was interrupted

Standard library only. Needs macOS, ffmpeg, ffprobe and exiftool. The raws folder is KEYLAPSE_TEST_SEQUENCE, or the
line in ~/.config/keylapse/test-sequence; it is only read, and its path is not written to the report.
"""
import argparse
import os
import shutil
import sqlite3
import statistics
import subprocess
import sys
import time
import uuid
from array import array
from pathlib import Path

HERE = Path(__file__).resolve().parent
ADOBE = HERE.parent / "adobe"
PLUGIN = "KeylapseSpike.lrplugin"
PLUGIN_ID = "io.github.brianm998.keylapse.spike"
MODULES = Path.home() / "Library/Application Support/Adobe/Lightroom/Modules"
LIGHTROOM = Path("/Applications/Adobe Lightroom Classic/Adobe Lightroom Classic.app")
CONVERTER = Path("/Applications/Adobe DNG Converter.app")
RAW_TYPES = {".arw", ".nef", ".cr2", ".cr3", ".raf", ".orf", ".rw2", ".pef"}
PREVIEW_WIDTH = 1024
CONTROLS = ("0 EV", "+1 EV", "warmer")  # the first three frames: one raw, three settings

XMP = """<?xpacket begin="\ufeff" id="W5M0MpCehiHzreSzNTczkc9d"?>
<x:xmpmeta xmlns:x="adobe:ns:meta/">
 <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
  <rdf:Description rdf:about=""
    xmlns:crs="http://ns.adobe.com/camera-raw-settings/1.0/"
    crs:Version="15.4"
    crs:ProcessVersion="11.0"
    crs:WhiteBalance="Custom"
    crs:Temperature="{kelvin}"
    crs:Tint="{tint}"
    crs:Exposure2012="{ev:+.2f}"
    crs:Contrast2012="0"
    crs:Highlights2012="0"
    crs:Shadows2012="0"
    crs:Whites2012="0"
    crs:Blacks2012="0"
    crs:Sharpness="0"
    crs:LuminanceSmoothing="0"
    crs:ColorNoiseReduction="0"
    crs:ToneCurveName2012="Linear"
    crs:HasSettings="True"
    crs:AlreadyApplied="False"/>
 </rdf:RDF>
</x:xmpmeta>
<?xpacket end="w"?>
"""


def stop(message):
    sys.exit(f"spike: {message}")


def tool(args, **kw):
    return subprocess.run([str(a) for a in args], capture_output=True, text=True, **kw)


def version(app):
    return tool(["/usr/bin/defaults", "read", app / "Contents/Info", "CFBundleShortVersionString"]).stdout.strip() or "unknown"


# ---- preparing

def sequence():
    value = os.environ.get("KEYLAPSE_TEST_SEQUENCE")
    note = Path.home() / ".config/keylapse/test-sequence"
    if not value and note.is_file():
        value = note.read_text().splitlines()[0].strip()
    if not value or not Path(value).is_dir():
        stop("set KEYLAPSE_TEST_SEQUENCE to a folder of raws")
    return Path(value)


def snapshot(folder):
    return sorted((e.name, e.stat().st_size, e.stat().st_mtime_ns) for e in os.scandir(folder))


def plan(raws, count):
    """(raw, ev, kelvin, tint): three control frames from one raw, then a ramp over `count` frames."""
    first = max(0, (len(raws) - count) // 2)
    chosen = raws[first:first + count]
    middle = chosen[len(chosen) // 2]
    jobs = [(middle, 0.0, 5000, 0), (middle, 1.0, 5000, 0), (middle, 0.0, 7000, 0)]
    last = max(1, len(chosen) - 1)
    for i, raw in enumerate(chosen):
        jobs.append((raw, round(-1 + 2 * i / last, 2), round(4500 + 2000 * i / last), round(10 * i / last)))
    return jobs


def stage(jobs, folder):
    folder.mkdir(parents=True)
    staged = []
    for i, (raw, ev, kelvin, tint) in enumerate(jobs, 1):
        target = folder / f"frame-{i:03d}{raw.suffix.lower()}"
        if tool(["/bin/cp", "-c", raw, target]).returncode != 0:  # clone when the disk can
            shutil.copyfile(raw, target)
        target.with_suffix(".xmp").write_text(XMP.format(ev=ev, kelvin=kelvin, tint=tint), encoding="utf-8")
        staged.append(target)
    return staged


def find_catalog(workspace):
    found = [p for p in workspace.glob("**/*.lrcat") if "Backups" not in p.parts and "runs" not in p.parts]
    if len(found) != 1:
        stop(f"expected one throwaway catalog in {workspace}, found {len(found)}. Run: spike.py setup")
    return found[0]


# ---- making a catalog

# Rows a new catalog starts with. Everything else, and every setting not named here, stays behind: a catalog also
# holds the owner's name (in the identity plate), a sync account id, folder paths and a hardware address.
CATALOG_ROWS = ("AgLibraryCollection", "AgLibraryKeyword", "MigrationSchemaVersion")
CATALOG_SETTINGS = ("Adobe_CrsVersion", "Adobe_DBVersion", "Adobe_entityIDCounter", "AgLibraryKeyword_rootTagID",
                    "AgMetadata_autoWriteXmp", "CullingSchemaVersion", "LR4ToneCurvesOkOrWereRepaired",
                    "didRepairLR4StackData", "libraryDefaultSmartCollectionsHaveBeenAdded")
BUILT_IN = "com.adobe.ag.library."


def build_catalog(source, target):
    """An empty catalog with the structure of `source`, which is opened read-only. No photo or personal data is copied."""
    if target.exists():
        raise FileExistsError(target)
    old = sqlite3.connect(f"{source.as_uri()}?mode=ro", uri=True)
    new = sqlite3.connect(target, isolation_level=None)
    try:
        new.execute("pragma page_size = 4096")
        new.execute("begin")
        parts = old.execute("select type, name, sql from sqlite_master where sql is not null and name not like 'sqlite_%'").fetchall()
        for name, sql in ((n, q) for t, n, q in parts if t == "table"):
            new.execute(sql)
            if name in CATALOG_ROWS:
                rows = old.execute(f'select * from "{name}"').fetchall()
                columns = [c[1] for c in old.execute(f'pragma table_info("{name}")')]
                if name == "AgLibraryKeyword":  # only the nameless root, never the owner's keywords
                    rows = [x for x in rows if x[columns.index("parent")] is None]
                if name == "AgLibraryCollection":  # only the quick collection, never the owner's own
                    rows = [x for x in rows if x[columns.index("creationId")] == BUILT_IN + "collection"
                            and x[columns.index("systemOnly")] not in (0, 0.0, "", None)]
                new.executemany(f'insert into "{name}" values ({",".join("?" * len(columns))})', rows)
        settings = [(n, v) for n, v in old.execute("select name, value from Adobe_variablesTable order by id_local")
                    if n in CATALOG_SETTINGS]
        settings.append(("Adobe_storeProviderID", str(uuid.uuid4()).upper()))
        new.executemany("insert into Adobe_variablesTable (id_local, id_global, name, value) values (?, ?, ?, ?)",
                        [(i, str(uuid.uuid4()).upper(), n, v) for i, (n, v) in enumerate(settings, 1)])
        for kind in ("index", "trigger", "view"):
            for sql in (q for t, _, q in parts if t == kind):
                new.execute(sql)
        new.execute("commit")
        if new.execute("pragma integrity_check").fetchone()[0] != "ok":
            raise ValueError("the new catalog is damaged")
    finally:
        old.close()
        new.close()


# ---- the plug-in

def is_ours(plugin):
    info = plugin / "Info.lua"
    return not plugin.is_symlink() and info.is_file() and PLUGIN_ID in info.read_text()


def remove_plugin(modules=MODULES):
    plugin = modules / PLUGIN
    if not plugin.exists():
        return False
    if not is_ours(plugin):
        stop(f"{plugin} is not the test plug-in; left alone")
    shutil.rmtree(plugin)
    return True


def install_plugin(run, catalog, workspace, modules=MODULES):
    remove_plugin(modules)
    modules.mkdir(parents=True, exist_ok=True)
    shutil.copytree(HERE / PLUGIN, modules / PLUGIN)
    (modules / PLUGIN / "config.txt").write_text(f"{run}\n{catalog}\n{workspace}\n", encoding="utf-8")


# ---- running the programs

def lightroom_running():
    return tool(["/usr/bin/pgrep", "-f", "Adobe Lightroom Classic.app/Contents/MacOS/Adobe Lightroom Classic"]).returncode == 0


def wait_for(check, seconds):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        if check():
            return True
        time.sleep(0.5)
    return False


def read_log(path):
    return [line.split("\t") for line in path.read_text(encoding="utf-8").splitlines()] if path.is_file() else []


def drive_lightroom(run, app, catalog, patience=180):
    log = run / "log.txt"
    began = time.time()
    subprocess.run(["/usr/bin/open", "-a", str(app), str(catalog)], check=True)
    print("Lightroom is starting. Please do not touch it; note any dialog that appears.")
    if not wait_for((run / "ready.txt").is_file, patience):
        return "the plug-in never reported ready"
    (run / "startup.txt").write_text(f"{time.time() - began:.1f}\n")
    subprocess.run(["/usr/bin/open", "-a", str(app), f"lightroom://{PLUGIN_ID}/run"], check=False)
    if not wait_for(log.is_file, 30):
        print("The lightroom:// link did nothing in 30 s; trying the trigger file.")
        (run / "trigger.txt").write_text("go\n")
        if not wait_for(log.is_file, 30):
            return "neither the link nor the trigger file started the job"
    seen, changed = None, time.monotonic()
    while True:
        lines = read_log(log)
        if lines and lines[-1][0] == "DONE":
            return None
        if lines and lines[-1][0] == "FAILED":
            return lines[-1][1]
        progress = log.stat().st_size, sum(e.stat().st_size for e in os.scandir(run / "lightroom-out"))
        if progress != seen:
            seen, changed = progress, time.monotonic()
        elif time.monotonic() - changed > 180:
            return "no progress for 180 s (is a dialog open in Lightroom?)"
        time.sleep(1)


def drive_photoshop(run, staged):
    folder = run / "photoshop"
    out = run / "photoshop-out"
    out.mkdir()
    shutil.copyfile(ADOBE / "photoshop-render.jsx", folder / "photoshop-render.jsx")
    (folder / "jobs.txt").write_text("".join(f"{p}\t{out / (p.stem + '.tif')}\n" for p in staged), encoding="utf-8")
    print("Photoshop is rendering the same frames.")
    began = time.monotonic()
    done = tool(["/usr/bin/osascript", "-e", "on run argv", "-e", "set f to POSIX file (item 1 of argv)",
                 "-e", "with timeout of 1800 seconds",
                 "-e", 'tell application id "com.adobe.Photoshop" to do javascript file f',
                 "-e", "end timeout", "-e", "end run", folder / "photoshop-render.jsx"])
    (run / "photoshop-seconds.txt").write_text(f"{time.monotonic() - began:.1f}\n")
    return done.stderr.strip() or "osascript failed" if done.returncode else None


def make_previews(run, staged):
    """DNG Converter's 8-bit previews, as Keylapse makes them. No window opens."""
    dng, out = run / "preview-dng", run / "preview-out"
    dng.mkdir()
    out.mkdir()
    tool([CONVERTER / "Contents/MacOS/Adobe DNG Converter", "-c", "-p2", "-d", dng, *staged])
    for p in staged:
        file = dng / (p.stem + ".dng")
        if file.is_file():
            data = subprocess.run(["exiftool", "-b", "-JpgFromRaw", str(file)], capture_output=True).stdout
            if data:
                (out / (p.stem + ".jpg")).write_bytes(data)
            file.unlink()


# ---- measuring

def image_info(path):
    done = tool(["ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries", "stream=width,height,pix_fmt",
                 "-of", "csv=p=0", path])
    parts = done.stdout.strip().split(",")
    return (int(parts[0]), int(parts[1]), parts[2]) if len(parts) == 3 else None


def sample(path, step=7, shrink_to=None):
    """(width, height, [R, G, B]) with every step-th pixel, as 16-bit values. 8-bit files are scaled by 257.
    With shrink_to, the image is first averaged down to that width and every pixel is kept."""
    info = image_info(path)
    if not info:
        return None
    width, height, _ = info
    wide = "48" in info[2]
    scale = []
    if shrink_to and shrink_to < width:
        height, width, step, wide = max(1, round(height * shrink_to / width)), shrink_to, 1, True
        scale = ["-vf", f"scale={width}:{height}:flags=area+accurate_rnd+full_chroma_int"]
    done = subprocess.run(["ffmpeg", "-v", "error", "-i", str(path), *scale, "-frames:v", "1", "-f", "rawvideo",
                           "-pix_fmt", "rgb48le" if wide else "rgb24", "-"], capture_output=True)
    data = array("H" if wide else "B")
    data.frombytes(done.stdout)
    if wide and sys.byteorder == "big":
        data.byteswap()
    if len(data) != width * height * 3:
        return None
    channels = [array("H"), array("H"), array("H")]
    for y in range(0, height, step):
        row = y * width * 3
        for c in range(3):
            part = data[row + c:row + width * 3:3 * step]
            channels[c].extend(part if wide else (v * 257 for v in part))
    return width, height, channels


def compare(a, b):
    """Differences on the 0..255 scale, or None when the images cannot be compared."""
    if not a or not b or a[:2] != b[:2]:
        return None
    diffs, bias = [], []
    for x, y in zip(a[2], b[2]):
        signed = [(p - q) / 257 for p, q in zip(x, y)]
        bias.append(statistics.fmean(signed))
        diffs.extend(map(abs, signed))
    diffs.sort()
    return {"median": diffs[len(diffs) // 2], "mean": statistics.fmean(diffs),
            "p99": diffs[int(len(diffs) * 0.99)], "bias": max(bias, key=abs)}


def within_limits(result):  # technical guide 8.3
    return result["median"] <= 2 and abs(result["bias"]) < 1


def depth(image, pix_fmt):
    """Technical guide 8.1: real 16-bit has many levels and is not 8-bit data stretched to 16."""
    levels = [len(set(c)) for c in image[2]]
    padded = all(v % 257 == 0 for c in image[2] for v in c)
    return "48" in pix_fmt and min(levels) > 1024 and not padded, min(levels), padded


def mean(channel):
    return max(statistics.fmean(channel), 1e-9)


# ---- the report

def outputs(run, folder, suffix, count):
    return {i: p for i in range(1, count + 1) if (p := run / folder / f"frame-{i:03d}{suffix}").is_file()}


def verdict(ok):
    return "not run" if ok is None else "**passed**" if ok else "**FAILED**"


def comparison_row(name, left, right, cache):
    pairs = sorted(set(left) & set(right))
    if not pairs:
        return [name, verdict(None), "no pair of files to compare"]
    results = [compare(cache(left[i]), cache(right[i])) for i in pairs]
    usable = [r for r in results if r]
    if len(usable) < len(results):
        return [name, verdict(False), f"{len(results) - len(usable)} of {len(results)} pairs have different sizes or do not open"]
    worst = {k: max((r[k] for r in usable), key=abs) for k in usable[0]}
    detail = (f"{len(usable)} frames; worst median {worst['median']:.2f}, mean {worst['mean']:.2f}, "
              f"99th percentile {worst['p99']:.2f}, channel bias {worst['bias']:+.2f} (of 255)")
    return [name, verdict(all(map(within_limits, usable))), detail]


def report(run):
    jobs = [line for line in (run / "jobs.txt").read_text().splitlines() if line]
    count = len(jobs)
    log = read_log(run / "log.txt")
    notes = dict(read_log(run / "notes.txt"))
    lightroom = outputs(run, "lightroom-out", ".tif", count)
    photoshop = outputs(run, "photoshop-out", ".tif", count)
    previews = outputs(run, "preview-out", ".jpg", count)

    cached = {}

    def cache(path, shrink_to=None):
        # Only the samples are kept; they are small.
        if (path, shrink_to) not in cached:
            cached[path, shrink_to] = sample(path, shrink_to=shrink_to)
        return cached[path, shrink_to]

    def preview_size(path):  # guide 8.3 compares at preview size, so noise and JPEG detail average out
        return cache(path, PREVIEW_WIDTH)

    rows = []
    times = {line[1]: float(line[2]) for line in log if line[0] == "TIME"}
    start = next((line for line in log if line[0] == "START"), None)
    done = bool(log) and log[-1][0] == "DONE"
    error = notes.get("lightroom-error") or (log[-1][1] if log and log[-1][0] == "FAILED" else "")
    rows.append(["Lightroom ran the job with no clicks", verdict(done),
                 (f"started by: {start[1]}" if start else "never started") + (f"; {error}" if error else "")])
    rows.append(["Every frame was exported", verdict(len(lightroom) == count), f"{len(lightroom)} of {count} files"])
    for kind, name in (("SIDECAR", "Adding a photo applies its XMP sidecar"), ("PRESET", "Settings applied through the SDK instead")):
        seen = [line for line in log if line[0] == kind]
        if seen or kind == "SIDECAR":
            applied = sum(line[2] == "applied" for line in seen)
            rows.append([name, verdict(applied == len(seen) if seen else None), f"{applied} of {len(seen)} frames"])

    checked = [(p, cache(p)) for i, p in lightroom.items() if i <= 3]
    checked = [(p, s) for p, s in checked if s]
    if checked:
        results = [depth(s, image_info(p)[2]) for p, s in checked]
        best = max(results, key=lambda r: (r[0], r[1]))
        rows.append(["The TIFFs are really 16-bit", verdict(best[0]), f"at least {best[1]} levels per channel in the sample; padded 8-bit: {'yes' if best[2] else 'no'}"])
    else:
        rows.append(["The TIFFs are really 16-bit", verdict(None), "no readable TIFF"])
    if len(checked) == 3:
        base, brighter, warmer = (s[2] for _, s in checked)
        gain = mean(brighter[1]) / mean(base[1])
        warmth = (mean(warmer[0]) / mean(warmer[2])) / (mean(base[0]) / mean(base[2]))
        rows.append(["Settings change the picture", verdict(gain > 1.1 and warmth > 1.05),
                     f"+1 EV: green x{gain:.2f}; 5000 to 7000 K: red-to-blue x{warmth:.2f}"])
    else:
        rows.append(["Settings change the picture", verdict(None), "the three control frames are not all readable"])
    rows.append(comparison_row("Lightroom matches Photoshop", lightroom, photoshop, cache))
    rows.append(comparison_row("Lightroom matches DNG Converter previews", lightroom, previews, preview_size))
    if photoshop:
        rows.append(comparison_row("Photoshop matches DNG Converter previews (for reference)", photoshop, previews, preview_size))
    same = notes.get("source-unchanged")
    rows.append(["The source folder is unchanged", verdict(None if same is None else same == "yes"), "names, sizes and times"])

    speed = []
    if "export" in times and "end" in times and lightroom:
        speed.append(["Lightroom, export only", f"{(times['end'] - times['export']) / len(lightroom):.2f}"])
        speed.append(["Lightroom, with adding and settings", f"{(times['end'] - times['add']) / len(lightroom):.2f}"])
    if (run / "photoshop-seconds.txt").is_file() and photoshop:
        name = "Photoshop" + (" (was already open)" if notes.get("photoshop-open") == "yes" else " (includes its start)")
        speed.append([name, f"{float((run / 'photoshop-seconds.txt').read_text()) / len(photoshop):.2f}"])

    text = ["# Lightroom Classic spike: results", "", "Written by `scripts/spikes/lightroom/spike.py`.", "",
            f"Versions: {notes.get('versions', 'not recorded')}. Date: {notes.get('date', 'not recorded')}. "
            f"Frames: {count} ({len(CONTROLS)} control, {count - len(CONTROLS)} ramp).", "",
            "| Question | Result | Detail |", "|---|---|---|", *(f"| {' | '.join(r)} |" for r in rows), "",
            "| Program | Seconds per frame |", "|---|---|", *(f"| {' | '.join(r)} |" for r in speed), ""]
    if (run / "startup.txt").is_file():
        text.append(f"Lightroom start until the plug-in was ready: {(run / 'startup.txt').read_text().strip()} s.\n")
    if notes.get("photoshop-error"):
        text.append(f"Photoshop: {notes['photoshop-error']}\n")
    text.append(f"Dialogs seen by the owner: {notes.get('dialogs', 'not recorded')}\n")
    result = "\n".join(text).replace(str(Path.home()), "~")
    (run / "report.md").write_text(result, encoding="utf-8")
    return result


# ---- commands

def setup(workspace):
    workspace.mkdir(parents=True, exist_ok=True)
    print(f"""Workspace: {workspace}

Create the throwaway catalog once:
  1. In Lightroom Classic choose File > New Catalog.
  2. Save it as "Spike" inside the workspace above.
  3. When Lightroom has reopened with the empty catalog, quit Lightroom.

Then run: python3 scripts/spikes/lightroom/spike.py run
Your own catalog opens again with File > Open Recent.""")


def run_all(args):
    workspace = args.workspace
    if sys.platform != "darwin":
        stop("needs macOS")
    for name in ("ffmpeg", "ffprobe", "exiftool"):
        if not shutil.which(name):
            stop(f"{name} is missing")
    for app in (args.lightroom, CONVERTER):
        if not app.is_dir():
            stop(f"not installed: {app}")
    if lightroom_running():
        stop("Lightroom Classic is open. Quit it first, then run this again")
    catalog = find_catalog(workspace)
    if Path(str(catalog) + ".lock").exists():
        stop("the throwaway catalog is locked; is Lightroom still closing?")
    source = sequence()
    raws = sorted(p for p in source.iterdir() if p.suffix.lower() in RAW_TYPES and not p.name.startswith("."))
    if not raws:
        stop("the test sequence has no raws")
    jobs = plan(raws, args.frames)
    need = len(jobs) * 700_000_000
    if shutil.disk_usage(workspace).free < need:
        stop(f"needs about {need // 10**9} GB free in the workspace")
    before = snapshot(source)

    run = workspace / "runs" / time.strftime("%Y%m%d-%H%M%S")
    staged = stage(jobs, run / "lightroom")
    (run / "lightroom-out").mkdir()
    (run / "jobs.txt").write_text("".join(f"{p}\t{j[1]:.2f}\t{j[2]}\t{j[3]}\n" for p, j in zip(staged, jobs)), encoding="utf-8")
    notes = {"date": time.strftime("%Y-%m-%d"),
             "versions": f"Lightroom Classic {version(args.lightroom)}, DNG Converter {version(CONVERTER)}, "
                         f"macOS {tool(['/usr/bin/sw_vers', '-productVersion']).stdout.strip()}"}

    def save():
        (run / "notes.txt").write_text("".join(f"{k}\t{' '.join(str(v).split())}\n" for k, v in notes.items()), encoding="utf-8")

    save()
    try:
        print("Making DNG Converter previews (nothing appears on screen).")
        make_previews(run, stage(jobs, run / "preview"))
        install_plugin(run, catalog, workspace)
        try:
            error = drive_lightroom(run, args.lightroom, catalog)
        finally:
            remove_plugin()
        if error:
            notes["lightroom-error"] = error
            print(f"Lightroom: {error}")
        if not args.skip_photoshop:
            notes["photoshop-open"] = "yes" if tool(["/usr/bin/pgrep", "-x", "Adobe Photoshop.*"]).returncode == 0 else "no"
            error = drive_photoshop(run, stage(jobs, run / "photoshop"))
            if error:
                notes["photoshop-error"] = error
            notes["versions"] += f", Photoshop {tool(['/usr/bin/osascript', '-e', 'version of application id \"com.adobe.Photoshop\"']).stdout.strip() or 'unknown'}"
    finally:
        notes["source-unchanged"] = "yes" if snapshot(source) == before else "NO"
        save()
    if sys.stdin.isatty():
        notes["dialogs"] = input("Which dialogs appeared in Lightroom? (Enter for none) ").strip() or "none"
        save()
    print("Measuring; this takes a few minutes.\n")
    print(report(run))
    print(f"Report: {run / 'report.md'}\nQuit Lightroom when you are ready. To free the space, delete {run}")


def quit_lightroom():
    """Asks Lightroom to quit, as its own menu does, and waits. It is never killed."""
    if lightroom_running():
        tool(["/usr/bin/osascript", "-e", 'tell application id "com.adobe.LightroomClassicCC7" to quit'], timeout=60)
    while not wait_for(lambda: not lightroom_running(), 45):
        input("Lightroom is still open. Close any dialog, quit it, then press Enter. ")


def start_catalog():
    """The line in Lightroom's start-up settings that names the catalog it opens next, or None."""
    file = Path.home() / "Library/Application Support/Adobe/Lightroom/Preferences/Lightroom Classic CC 7 Startup Preferences.agprefs"
    for line in file.read_text(errors="replace").splitlines() if file.is_file() else []:
        if line.strip().startswith("libraryToLoad"):
            return line.split('"')[1] if '"' in line else None
    return None


def try_catalogs(args):
    if not sys.stdin.isatty():
        stop("run this in a terminal; it asks questions")
    if lightroom_running():
        stop("Lightroom Classic is open. Quit it first, then run this again")
    known = find_catalog(args.workspace)
    raws = sorted(p for p in sequence().iterdir() if p.suffix.lower() in RAW_TYPES and not p.name.startswith("."))
    if not raws:
        stop("the test sequence has no raws")
    top = args.workspace / "runs" / time.strftime("catalog-%Y%m%d-%H%M%S")
    rows = []
    for name in (f"try-{i}" for i in range(1, args.tries + 1)):
        run = top / name
        jobs = plan(raws, 1)
        staged = stage(jobs, run / "lightroom")
        (run / "lightroom-out").mkdir()
        (run / "jobs.txt").write_text("".join(f"{p}\t{j[1]:.2f}\t{j[2]}\t{j[3]}\n" for p, j in zip(staged, jobs)), encoding="utf-8")
        catalog = run / "catalog" / "Keylapse.lrcat"
        catalog.parent.mkdir()
        build_catalog(known, catalog)
        print(f"\nStarting {name}.")
        install_plugin(run, catalog, args.workspace)
        try:
            error = drive_lightroom(run, args.lightroom, catalog, 90)
        finally:
            remove_plugin()
        made = len(outputs(run, "lightroom-out", ".tif", len(jobs)))
        dialogs = input("Which dialogs or messages appeared? (Enter for none) ").strip() or "none"
        quit_lightroom()
        next_start = start_catalog()  # Lightroom saves this when it quits
        opened = "yes" if (run / "ready.txt").is_file() and read_log(run / "ready.txt")[0][1] == str(catalog) else "no"
        rows.append([name, opened, f"{made} of {len(jobs)}", dialogs, error or "",
                     "yes" if next_start == str(catalog) else "no"])
    text = "\n".join(["# Lightroom catalog spike: results", "",
                      f"Lightroom Classic {version(args.lightroom)}, macOS {tool(['/usr/bin/sw_vers', '-productVersion']).stdout.strip()}, {time.strftime('%Y-%m-%d')}", "",
                      "| Try | Opened | Exported | Dialogs | Error | Lightroom would open it next time |", "|---|---|---|---|---|---|",
                      *(f"| {' | '.join(r)} |" for r in rows), ""]).replace(str(Path.home()), "~")
    (top / "report.md").write_text(text, encoding="utf-8")
    print(f"\n{text}\nReport: {top / 'report.md'}\nTo get your own catalog back, open it once from Finder or with File > Open Recent.")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("command", choices=["setup", "run", "catalog", "report", "remove-plugin"])
    parser.add_argument("folder", nargs="?", type=Path, help="run folder, for report")
    parser.add_argument("--workspace", type=Path, default=Path.home() / "keylapse-lightroom-spike")
    parser.add_argument("--frames", type=int, default=25)
    parser.add_argument("--tries", type=int, default=3, help="for catalog")
    parser.add_argument("--lightroom", type=Path, default=LIGHTROOM)
    parser.add_argument("--skip-photoshop", action="store_true")
    args = parser.parse_args()
    args.workspace = args.workspace.expanduser().resolve()
    if args.command == "setup":
        setup(args.workspace)
    elif args.command == "run":
        if args.frames < 1:
            stop("--frames must be at least 1")
        run_all(args)
    elif args.command == "catalog":
        try_catalogs(args)
    elif args.command == "report":
        if not args.folder or not (args.folder / "jobs.txt").is_file():
            stop("give the run folder")
        print(report(args.folder.resolve()))
    else:
        print("Removed." if remove_plugin() else "The test plug-in is not installed.")


if __name__ == "__main__":
    main()
