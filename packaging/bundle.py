"""Release-only native build. Requires Python 3.12+ (tarfile data filter)."""
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import stat
import subprocess
import sys
import tarfile
import tempfile
import time
import tomllib
from urllib.request import urlopen

HERE = Path(__file__).resolve().parent
MANIFEST = tomllib.loads((HERE / "tools.toml").read_text())
BUILD = HERE.parent / "build"
MACOS_MINIMUM = "14.0"


def host():
    cpu = platform.machine().lower()
    return {("Darwin", "arm64"): "macos-arm64", ("Linux", "x86_64"): "linux-x64",
            ("Windows", "amd64"): "windows-x64"}[platform.system(), cpu]


def use_host_tools(target):
    """Make every child build use this system's own tools. Returns the Bash to run."""
    if target == "macos-arm64":
        # Old MacPorts or Fink nm, ar and ranlib do not understand arm64 objects. FFmpeg's configure then
        # misreads the symbol prefix, and linking fails with undefined *_neon symbols.
        os.environ["PATH"] = os.pathsep.join(["/usr/bin", "/bin", "/usr/sbin", "/sbin", os.environ["PATH"]])
        # The app's minimum macOS, whatever the build machine runs.
        os.environ["MACOSX_DEPLOYMENT_TARGET"] = MACOS_MINIMUM
    # Given a bare name, Windows looks in System32 before PATH and starts the WSL stub instead of MSYS2.
    bash = shutil.which("bash")
    if bash is None:
        raise FileNotFoundError("bash is not on PATH")
    return bash


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def download(url, destination):
    """The source sites drop a connection now and then, so try three times."""
    for wait in (5, 20, None):
        try:
            with urlopen(url, timeout=120) as response, destination.open("wb") as out:
                shutil.copyfileobj(response, out)
            return
        except OSError as error:
            if wait is None:
                raise
            print(f"Download of {url} failed ({error}). Trying again in {wait} s.", flush=True)
            time.sleep(wait)


def acquire(pin, cache, offline=False):
    archive = cache / Path(pin["url"]).name
    if not archive.exists():
        if offline:
            raise FileNotFoundError(archive)
        with tempfile.TemporaryDirectory(dir=cache) as tmp:
            part = Path(tmp) / "download"
            download(pin["url"], part)
            if digest(part) != pin["sha256"]:
                raise ValueError(f"SHA-256 mismatch downloading {archive.name}")
            part.replace(archive)
    if digest(archive) != pin["sha256"]:
        raise ValueError(f"SHA-256 mismatch in cache: {archive}")
    return archive


def unpack(archive, destination):
    with tarfile.open(archive) as tar:
        tar.extractall(destination, filter="data")
    root, = destination.iterdir()
    if not root.is_dir() or root.is_symlink():
        raise ValueError(f"Expected one source directory in {archive}")
    return root


def build_exif(sources, tools, target):
    files = tools / "exiftool_files"
    shutil.copytree(sources["exiftool"] / "lib", files / "lib")
    shutil.copyfile(sources["exiftool"] / "exiftool", files / "exiftool")
    if target == "windows-x64":
        win = sources["perl"] / "win32"
        prefix = win.parent.parent / "runtime"
        compiler = Path(shutil.which("gcc")).parent
        # Perl's makefiles call GNU Make "gmake". MinGW names the same program mingw32-make.
        gmake = win.parent.parent / "make" / "gmake.exe"
        gmake.parent.mkdir()
        shutil.copyfile(shutil.which("mingw32-make"), gmake)
        gmake.chmod(0o755)
        for goal in ("all", "install"):
            subprocess.run([gmake, "-f", "GNUmakefile", "WIN64=define",
                            f"CCHOME={compiler.parent}",
                            # Perl links every program and extension with these flags. -static keeps out
                            # MinGW's own DLLs, which users do not have. -s is Perl's default.
                            "LINK_DBG=-s -static",
                            f"INST_TOP={prefix}", goal], cwd=win, check=True,
                           env={**os.environ, "PATH": os.pathsep.join([
                               str(gmake.parent), str(compiler),
                               str(Path(os.environ["SystemRoot"]) / "System32")])})
        shutil.copytree(prefix, files / "perl")
        subprocess.run(["g++", "-municode", "-static", HERE / "exiftool.cpp",
                        "-o", tools / "exiftool.exe"], check=True)
        return
    interpreter = "/usr/bin/perl"
    if target == "macos-arm64":
        perl = sources["perl"]
        prefix = perl.parent / "runtime"
        subprocess.run(["sh", "Configure", "-des", "-Duserelocatableinc",
                        "-Uinstallusrbinperl", "-Dman1dir=none", "-Dman3dir=none",
                        f"-Dprefix={prefix}"], cwd=perl, check=True)
        subprocess.run(["make", "-j4"], cwd=perl, check=True)
        subprocess.run(["make", "install"], cwd=perl, check=True)
        shutil.copytree(prefix, files / "perl")
        interpreter = '"$dir/perl/bin/perl"'
    launcher = tools / "exiftool"
    launcher.write_text('#!/bin/sh\ndir="${0%/*}/exiftool_files"\n'
                        f'exec {interpreter} "$dir/exiftool" "$@"\n')
    launcher.chmod(0o755)


def make_writable(root):
    """Perl and some JDKs install read-only files. Gradle cannot copy over those in the next build, or sign them."""
    for path in root.rglob("*"):
        if not path.is_symlink():
            path.chmod(path.stat().st_mode | stat.S_IWUSR)


def documents(root, sources, assets, jdk):
    licenses = root / "licenses"
    licenses.mkdir()
    shutil.copytree(jdk / "legal", licenses / "jdk")
    shutil.copyfile(HERE.parent / "LICENSE", licenses / "Keylapse-GPL-3.0")
    for name, file in [("ffmpeg", "COPYING.GPLv3"), ("x265", "COPYING"),
                       ("exiftool", "README"), ("perl", "Copying"), ("perl", "Artistic")]:
        if name in sources:
            shutil.copyfile(sources[name] / file, licenses / f"{name}-{file}")
    with (root / "LICENCES.txt").open("w", encoding="utf-8") as out:
        seen = set()
        for path in sorted(licenses.rglob("*")):
            if path.is_file() and digest(path) not in seen:
                seen.add(digest(path))
                print(path.relative_to(licenses), path.read_text(encoding="utf-8", errors="replace"),
                      sep="\n\n", file=out)
    notices = (BUILD / "notices" / "THIRD-PARTY-NOTICES.md").read_text(encoding="utf-8")
    terms = {"ffmpeg": "FFmpeg and ffprobe, GPL-3.0-or-later",
             "x265": "x265, GPL-2.0-or-later", "exiftool": "ExifTool by Phil Harvey, Perl terms (GPL)",
             "perl": "Perl, GPL-1.0-or-later or Artistic"}
    for name in sources:
        notices += f"\n{terms[name]}, version {MANIFEST['sources'][name]['version']}\n"
    notices += "\nOpenJDK, GPL-2.0 with Classpath Exception. See licenses/jdk and SOURCES.txt.\n"
    (root / "THIRD-PARTY-NOTICES.md").write_text(notices, encoding="utf-8")
    for file in ("bundle.py", "tools.toml", "ffmpeg.sh", "exiftool.cpp", "smoke.py"):
        shutil.copyfile(HERE / file, assets / file)
    # A release builder supplies the vendor's full corresponding source, including patches.
    if "KEYLAPSE_JDK_SOURCE" in os.environ:
        source = Path(os.environ["KEYLAPSE_JDK_SOURCE"])
        if digest(source) != os.environ["KEYLAPSE_JDK_SOURCE_SHA256"]:
            raise ValueError("JDK source SHA-256 mismatch")
        shutil.copyfile(source, assets / ("jdk-" + source.name))
    release = (jdk / "release").read_text().splitlines()
    with (assets / "SOURCES.txt").open("w", encoding="utf-8") as out:
        if "KEYLAPSE_JDK_SOURCE" not in os.environ:
            print("Verification image only. JDK source has not been staged for publication.", file=out)
        print("Corresponding source and build recipes for public releases are available at",
              "https://github.com/brianm998/keylapse/releases for as long as it is distributed.",
              "Java runtime (see the matching JDK source asset):", sep="\n", file=out)
        for line in release:
            if line.startswith(("JAVA_RUNTIME_VERSION=", "IMPLEMENTOR=", "OS_ARCH=")):
                print(line, file=out)
        for path in sorted(assets.iterdir()):
            if path.name != "SOURCES.txt":
                print(digest(path), path.name, file=out)
    shutil.copyfile(assets / "SOURCES.txt", root / "SOURCES.txt")


MANIFEST_NAME = "SHA256SUMS.json"


def compiler_version():
    compiler = shutil.which("cc") or shutil.which("gcc")
    if compiler is None:
        return "no compiler"
    try:
        out = subprocess.run([compiler, "--version"], capture_output=True, text=True, timeout=60).stdout
    except (OSError, subprocess.SubprocessError):
        return "unknown compiler"
    return out.splitlines()[0] if out else "unknown compiler"


def cache_key(target):
    """Names the built tools: the target, the pins of its sources, the build scripts and the compiler."""
    parts = [target, compiler_version()]
    for name in MANIFEST["targets"][target]:
        pin = MANIFEST["sources"][name]
        parts.append(f"{name} {pin['version']} {pin['sha256']}")
    for file in ("ffmpeg.sh", "exiftool.cpp"):
        parts.append(f"{file} {digest(HERE / file)}")
    return hashlib.sha256("\n".join(parts).encode()).hexdigest()[:32]


def cache_root():
    return Path(os.environ.get("KEYLAPSE_NATIVE_CACHE") or Path.home() / ".cache/keylapse/native-tools")


def fingerprint(root):
    """Maps every file under root to its SHA-256, and every link to its target."""
    sums = {}
    for path in sorted(root.rglob("*")):
        name = path.relative_to(root).as_posix()
        if path.is_symlink():
            sums[name] = "link:" + os.readlink(path)
        elif path.is_file():
            sums[name] = digest(path)
    return sums


def cache_fetch(key, tools):
    """Copies the cached tools into tools and returns True. A damaged entry is deleted and gives False."""
    entry = cache_root() / key
    try:
        if not entry.is_dir():
            return False
        recorded = json.loads((entry / MANIFEST_NAME).read_text())
        built = entry / "tools"
        if fingerprint(built) != recorded:
            raise ValueError("checksum mismatch")
    except (OSError, ValueError) as error:
        print(f"native tools: cache entry {key} is unusable ({error}); deleting it", flush=True)
        shutil.rmtree(entry, ignore_errors=True)
        return False
    shutil.copytree(built, tools, symlinks=True, dirs_exist_ok=True)
    return True


def cache_store(key, tools):
    """Writes the built tools under a temporary name, then renames. Any failure only skips the cache."""
    base = cache_root()
    try:
        base.mkdir(parents=True, exist_ok=True)
        temporary = Path(tempfile.mkdtemp(dir=base, prefix=".partial-"))
    except OSError as error:
        print(f"native tools: not cached ({error})", flush=True)
        return
    try:
        shutil.copytree(tools, temporary / "tools", symlinks=True)
        (temporary / MANIFEST_NAME).write_text(json.dumps(fingerprint(temporary / "tools")))
        temporary.rename(base / key)
    except OSError as error:
        print(f"native tools: not cached ({error})", flush=True)
    finally:
        if temporary.exists():
            make_writable(temporary)
            shutil.rmtree(temporary, ignore_errors=True)


def build_tools(bash, work, sources, tools, target):
    subprocess.run([bash, (HERE / "ffmpeg.sh").as_posix(), sources["x265"].as_posix(),
                    sources["ffmpeg"].as_posix(), tools.as_posix(), target], cwd=work, check=True)
    build_exif(sources, tools, target)


def main(jdk, offline):
    target = host()
    bash = use_host_tools(target)
    cache = BUILD / "tool-cache"
    cache.mkdir(parents=True, exist_ok=True)
    output = BUILD / "native-tools"
    if output.exists():
        shutil.rmtree(output)
    root = output / "resources" / target
    tools = root / "tools"
    tools.mkdir(parents=True)
    assets = output / "sources"
    assets.mkdir()
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        sources = {}
        for name in MANIFEST["targets"][target]:
            archive = acquire(MANIFEST["sources"][name], cache, offline)
            sources[name] = unpack(archive, work / name)
            shutil.copyfile(archive, assets / archive.name)
        # A release build never reads the cache.
        use_cache = "KEYLAPSE_JDK_SOURCE" not in os.environ
        key = cache_key(target) if use_cache else None
        if use_cache and cache_fetch(key, tools):
            print("native tools: cached", flush=True)
        else:
            build_tools(bash, work, sources, tools, target)
            if use_cache:
                cache_store(key, tools)
            print("native tools: built", flush=True)
        documents(root, sources, assets, jdk)
        make_writable(root)
        from smoke import verify
        verify(root, target)


if __name__ == "__main__":
    main(Path(sys.argv[1]), "--offline" in sys.argv)
