"""Inspect a staged tree or the actual CLI and Compose application images."""
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def dll_names(program):
    dump = subprocess.check_output(["objdump", "-p", program], text=True)
    return re.findall(r"DLL Name: (\S+)", dump)


def perl_dependencies(perl):
    """Windows only says that Perl did not start, not which compiler library is missing."""
    programs = [p for p in perl.rglob("*") if p.suffix.lower() in (".exe", ".dll")]
    require(programs, f"No programs in {perl}")
    shipped = {p.name.lower() for p in programs}
    for program in programs:
        missing = [n for n in dll_names(program) if n.lower().startswith("lib") and n.lower() not in shipped]
        require(not missing, f"{program}: {missing}")


def dependencies(program, target):
    if target == "macos-arm64":
        lines = subprocess.check_output(["/usr/bin/otool", "-L", program], text=True).splitlines()[1:]
        libs = [line.strip().split(" (")[0] for line in lines]
        allowed = r"^(/System/Library/|/usr/lib/)"
        minimum = re.search(r"^\s*minos (\d+)", subprocess.check_output(["/usr/bin/otool", "-l", program], text=True), re.M)
        require(minimum and int(minimum[1]) <= 14, f"{program} needs a macOS newer than 14")
    elif target == "windows-x64":
        libs = dll_names(program)
        allowed = (r"^(api-ms-win-.*|ucrtbase|msvcrt|kernel32|user32|advapi32|shell32|"
                   r"ole32|oleaut32|ws2_32|bcrypt|secur32|gdi32|winmm|psapi|vfw32|"
                   r"shlwapi|setupapi|ntdll|comdlg32|version|mfplat|cfgmgr32)\.dll$")
    else:
        lines = subprocess.check_output(["ldd", program], text=True).splitlines()
        libs = [line.split()[0] for line in lines]
        # libmvec is glibc's vector maths, in the same package as libm. The others are on every desktop Linux.
        allowed = r"^(linux-vdso|/lib\S*/ld-linux|lib(c|m|mvec|gcc_s|stdc\+\+|pthread|dl|rt|atomic|z)\.so)"
    require(libs and all(re.match(allowed, lib, re.I) for lib in libs), f"{program}: {libs}")


def verify(root, target):
    suffix = ".exe" if target == "windows-x64" else ""
    for file in ("LICENCES.txt", "SOURCES.txt", "THIRD-PARTY-NOTICES.md", "licenses/jdk/java.base/LICENSE"):
        require((root / file).stat().st_size > 0, file)
    with tempfile.TemporaryDirectory(prefix="Keylapse tools ") as tmp:
        tools = Path(tmp) / "relocated tools"
        shutil.copytree(root / "tools", tools)
        env = {k: v for k, v in os.environ.items() if not k.upper().startswith("PERL")}
        env["PATH"] = str(tools)

        def run(name, *args):
            return subprocess.check_output([tools / (name + suffix), *args], env=env,
                                           stderr=subprocess.STDOUT, text=True, timeout=60)

        for name in ("ffmpeg", "ffprobe"):
            dependencies(tools / (name + suffix), target)
            licence = run(name, "-L")
            require("GNU General Public License" in licence and "either version 3" in licence,
                    name + " licence")
            flags = run(name, "-buildconf").split()
            for flag in ("--enable-gpl", "--enable-version3", "--enable-libx265",
                         "--disable-network", "--disable-autodetect"):
                require(flag in flags, flag)
            require(not {"--enable-nonfree", "--enable-libx264"}.intersection(flags), str(flags))
        encoders = run("ffmpeg", "-encoders")
        require(not re.search(r"^ V..... +\S*264", encoders, re.M), "Unexpected H.264 encoder")
        for codec in ["libx265", "prores_ks", "mjpeg"] + (["prores_videotoolbox"] if target == "macos-arm64" else []):
            require(codec in encoders, codec)
        if target == "windows-x64":
            perl_dependencies(tools / "exiftool_files/perl")
        image = Path(tmp) / "sample frame.tif"
        run("ffmpeg", "-nostdin", "-f", "lavfi", "-i", "color=size=80x48",
            "-frames:v", "1", "-pix_fmt", "rgb48le", image)
        require(run("exiftool", "-s3", "-ImageWidth", "-ImageHeight", image).split() == ["80", "48"],
                "ExifTool failed to read the TIFF without host tools")
        fmt = run("ffprobe", "-v", "error", "-show_entries", "stream=pix_fmt", image)
        require("pix_fmt=rgb48le" in fmt, fmt)
        for name, pix_fmt, expected in (("sample frame.jpg", "yuvj444p", "yuvj444p"),
                                        ("sample frame 8-bit.tif", "rgb24", "rgb24")):
            out = Path(tmp) / name
            run("ffmpeg", "-nostdin", "-i", image, "-frames:v", "1", "-pix_fmt", pix_fmt, out)
            require(out.is_file() and out.stat().st_size > 0, f"{name} was not written")
            info = run("ffprobe", "-v", "error", "-show_entries", "stream=width,height,pix_fmt", out)
            require({"width=80", "height=48", "pix_fmt=" + expected} <= set(info.split()), f"{name}: {info}")


def distributions():
    from bundle import BUILD, digest, host
    target = host()
    app = BUILD.parent / "app/build/compose/binaries/main/app"
    cli = BUILD.parent / "cli/build/install/keylapse"
    offer, = app.rglob("SOURCES.txt")
    for root in (offer.parent, cli / "resources"):
        verify(root, target)
        for line in (root / "SOURCES.txt").read_text().splitlines():
            if re.match(r"^[0-9a-f]{64} ", line):
                sha, name = line.split(" ", 1)
                require(digest(BUILD / "native-tools/sources" / name) == sha, name)
    windows = target == "windows-x64"
    launcher = cli / "bin" / ("keylapse.bat" if windows else "keylapse")
    for override in (False, True):
        env = {k: v for k, v in os.environ.items() if not k.startswith("KEYLAPSE_")}
        if override:
            env["KEYLAPSE_FFMPEG"] = str(cli / "resources/tools")
        # RawTherapee can be missing on runners.
        report = subprocess.run([launcher, "doctor"], capture_output=True, text=True, env=env)
        require(report.stdout.count("BUNDLED") == (2 if override else 3), report.stdout + report.stderr)
        if override:
            require("USER_PATH" in report.stdout, report.stdout)


if __name__ == "__main__":
    distributions()
