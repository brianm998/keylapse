"""Try an installed Keylapse package the way a user would: `keylapse doctor`, then render a generated sequence.

    python -B packaging/package_check.py COMMAND --fake-dir DIR --work DIR [--home DIR]

COMMAND is the installed `keylapse` launcher. DIR holds the test-only fake rawtherapee-cli built from
packaging/test-support, which is never part of a package. Every step checks the files it makes, not exit codes alone.
The last step leaves a file where Keylapse keeps user data, so the uninstall step can check it survives.
"""
import argparse
import os
from pathlib import Path
import platform
import struct
import subprocess
import sys

FRAMES = 6
WINDOWS = platform.system() == "Windows"


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def tiff(path, width=64, height=48):
    """A small 8-bit RGB TIFF. ExifTool then adds the capture time; the fake engine never reads the pixels."""
    pixels = bytes((x * 4 + y) % 256 for y in range(height) for x in range(width) for _ in range(3))
    bits_at = 8 + len(pixels)
    entries = [(256, 4, 1, width), (257, 4, 1, height), (258, 3, 3, bits_at), (259, 3, 1, 1), (262, 3, 1, 2),
               (273, 4, 1, 8), (277, 3, 1, 3), (278, 4, 1, height), (279, 4, 1, len(pixels))]
    out = b"II" + struct.pack("<HI", 42, bits_at + 6) + pixels + struct.pack("<3H", 8, 8, 8)
    out += struct.pack("<H", len(entries))
    for tag, kind, count, value in entries:
        out += struct.pack("<HHI", tag, kind, count)
        out += struct.pack("<HH", value, 0) if kind == 3 and count == 1 else struct.pack("<I", value)
    path.write_bytes(out + struct.pack("<I", 0))


def listing(folder):
    return sorted((p.name, p.stat().st_size, p.stat().st_mtime_ns) for p in folder.iterdir())


def data_folder(home):
    """Where Keylapse keeps preferences and checks, as in docs/user-guide.md."""
    system = platform.system()
    if system == "Darwin":
        return home / "Library/Application Support/Keylapse"
    if system == "Windows":
        return Path(os.environ["APPDATA"]) / "Keylapse"
    return Path(os.environ.get("XDG_DATA_HOME") or home / ".local/share") / "keylapse"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("command", type=Path)
    parser.add_argument("--fake-dir", type=Path, required=True)
    parser.add_argument("--work", type=Path, required=True)
    parser.add_argument("--home", type=Path, help="Isolate user folders (local runs only)")
    args = parser.parse_args()
    command = args.command.resolve()
    resources = command.parent.parent
    tools = resources / "tools"
    suffix = ".exe" if WINDOWS else ""
    for name in ("ffmpeg", "ffprobe", "exiftool"):
        require((tools / (name + suffix)).is_file() and os.access(tools / (name + suffix), os.X_OK),
                f"{name} is not an executable file in {tools}")
    for file in ("LICENCES.txt", "SOURCES.txt", "THIRD-PARTY-NOTICES.md"):
        require((resources / file).stat().st_size > 0, f"{file} is missing from the package")
    require((args.fake_dir / ("rawtherapee-cli" + suffix)).is_file(), "fake rawtherapee-cli is missing")
    work = args.work.resolve()
    work.mkdir(parents=True, exist_ok=True)

    env = {k: v for k, v in os.environ.items() if not k.startswith("KEYLAPSE_")}
    home = Path(os.environ.get("HOME") or os.environ.get("USERPROFILE") or "~").expanduser()
    if args.home:
        home = args.home.resolve()
        env.update(HOME=str(home), XDG_DATA_HOME=str(home / "data"), XDG_CACHE_HOME=str(home / "cache"),
                   JAVA_TOOL_OPTIONS=f"-Duser.home={home}")
        if WINDOWS:
            env.update(USERPROFILE=str(home), APPDATA=str(home / "AppData/Roaming"),
                       LOCALAPPDATA=str(home / "AppData/Local"))
    # The fake RawTherapee is only on PATH for these processes; the other tools come from the package.
    path_name = next(k for k in env if k.upper() == "PATH")  # Windows spells it "Path"
    with_fake = dict(env, **{path_name: str(args.fake_dir.resolve()) + os.pathsep + env[path_name]})

    def keylapse(*arguments, environment=with_fake):
        return subprocess.run([command, *arguments], capture_output=True, text=True, env=environment, timeout=1800)

    # 1. doctor: the three bundled tools come from the package, RawTherapee from the fake.
    report = keylapse("doctor")
    (work / "doctor.txt").write_text(report.stdout + report.stderr)
    require(report.returncode == 0, f"keylapse doctor exited {report.returncode}:\n{report.stdout}{report.stderr}")
    require(report.stdout.count("BUNDLED") == 3,
            "doctor did not find ffmpeg, ffprobe and exiftool in the package:\n" + report.stdout)
    # Without any RawTherapee the command still runs and says what is missing (its exit code is not judged).
    bare = keylapse("doctor", environment=env)
    (work / "doctor-without-rawtherapee.txt").write_text(bare.stdout + bare.stderr)
    require(bare.stdout.count("BUNDLED") == 3, "doctor without RawTherapee lost the bundled tools:\n" + bare.stdout)

    # 2. A generated sequence: tiny TIFFs named .dng, each given a capture time one second after the last.
    source = work / "source frames"
    source.mkdir(exist_ok=True)
    for i in range(FRAMES):
        frame = source / f"GEN_{i:03d}.dng"
        tiff(frame)
        done = subprocess.run([tools / ("exiftool" + suffix), "-overwrite_original", "-m",
                               f"-DateTimeOriginal=2026:01:01 12:00:{i:02d}", "-Make=Keylapse", "-Model=Generated",
                               "-ISO=100", "-FNumber=8", "-ExposureTime=1/100", frame],
                              capture_output=True, text=True, env=env, timeout=120)
        require("1 image files updated" in done.stdout, f"ExifTool did not write {frame.name}: {done.stdout}{done.stderr}")
    before = listing(source)
    require(len(before) == FRAMES, str(before))

    # 3. Render through the fake engine and read the movie back.
    movie = work / "generated.mov"
    movie.unlink(missing_ok=True)
    render = keylapse("render", str(source), "--out", str(movie), "--work-dir", str(work / "render work"),
                      "--engine", "rawtherapee", "--fps", "24")
    (work / "render.txt").write_text(render.stdout + render.stderr)
    require(render.returncode == 0, f"keylapse render exited {render.returncode}:\n{render.stdout}{render.stderr}")
    require(movie.is_file() and movie.stat().st_size > 1000, "No movie was written")
    probe = subprocess.run([tools / ("ffprobe" + suffix), "-v", "error", "-count_frames", "-select_streams", "v:0",
                            "-show_entries", "stream=codec_name,width,height,nb_read_frames", "-of", "default=nw=1",
                            movie], capture_output=True, text=True, env=env, timeout=120)
    (work / "movie-facts.txt").write_text(probe.stdout)
    facts = dict(line.split("=", 1) for line in probe.stdout.split())
    require(facts.get("nb_read_frames") == str(FRAMES), f"Movie has the wrong frame count: {probe.stdout}")
    require(facts.get("codec_name") == "prores", f"Movie is not ProRes: {probe.stdout}")
    require((facts.get("width"), facts.get("height")) == ("2000", "100"), f"Movie has the wrong size: {probe.stdout}")
    require(listing(source) == before, "The source folder was changed")

    # 4. A file of the user's, kept where projects and checks live, that an uninstall must leave alone.
    kept = data_folder(home) / "package-check-keep.txt"
    kept.parent.mkdir(parents=True, exist_ok=True)
    kept.write_text("A user project stand-in. Uninstalling the package must not remove this file.\n")
    (work / "kept-file.txt").write_text(str(kept) + "\n")
    print(f"OK: doctor, a {FRAMES}-frame render ({facts}) and the kept file at {kept}")


if __name__ == "__main__":
    try:
        main()
    except Exception as e:
        print(f"FAILED: {e}", file=sys.stderr)
        sys.exit(1)
