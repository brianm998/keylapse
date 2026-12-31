"""Finish the Linux packages after Gradle: fix the deb and make the portable archive.

    python -B packaging/finish_linux.py DEB APP_IMAGE OUTPUT_DIR VERSION [BUILD]

jpackage cannot add a command to /usr/bin, set execute bits Compose drops while copying resources, or declare the
Perl that ExifTool needs. Its install script also fails where the system menu folders are missing, as on a server.
This repacks the deb with those four changes and no others. The portable archive is
the app image with the `keylapse` command beside the desktop launcher.
Run on Linux with dpkg-deb.
"""
from pathlib import Path
import shutil
import subprocess
import sys
import tarfile
import tempfile

PROGRAMS = ("tools/ffmpeg", "tools/ffprobe", "tools/exiftool", "tools/exiftool_files/perl/bin/perl", "cli/keylapse")


def artifact_names(version, build=None):
    """File names of the deb and the portable archive. The build number goes in the name only; the deb's
    own version stays MAJOR.MINOR.PATCH. Without a build number the names are the old ones."""
    if not build:
        return {"deb": None, "portable": f"keylapse-{version}-linux-x86_64"}
    return {"deb": f"keylapse_{version}-{build}_amd64.deb", "portable": f"keylapse-{version}-{build}-linux-x86_64"}


def fix_modes(resources):
    for name in PROGRAMS:
        program = resources / name
        if program.is_file():
            program.chmod(0o755)
    for name in ("ffmpeg", "ffprobe", "exiftool"):
        if not (resources / "tools" / name).is_file():
            raise SystemExit(f"{resources}/tools/{name} is missing")


def resources_of(root):
    found = [p.parent.parent for p in root.rglob("cli/keylapse") if p.parent.parent.name == "resources"]
    if len(found) != 1:
        raise SystemExit(f"Expected one resources/cli/keylapse in {root}, found {found}")
    return found[0]


def add_menu_folders(tree):
    """xdg-desktop-menu, which the install script runs, needs both to exist. dpkg removes them if left empty."""
    for name in ("applications", "desktop-directories"):
        folder = tree / "usr/share" / name
        folder.mkdir(parents=True, exist_ok=True)
        folder.chmod(0o755)


def repack_deb(deb, out, name=None):
    with tempfile.TemporaryDirectory() as tmp:
        tree = Path(tmp) / "tree"
        subprocess.run(["dpkg-deb", "-R", deb, tree], check=True)
        resources = resources_of(tree)
        fix_modes(resources)
        command = "/" + resources.joinpath("cli/keylapse").relative_to(tree).as_posix()
        link = tree / "usr/bin/keylapse"
        link.parent.mkdir(parents=True, exist_ok=True)
        link.symlink_to(command)
        add_menu_folders(tree)
        control = tree / "DEBIAN/control"
        lines = control.read_text().splitlines()
        # ExifTool is a Perl program and the Linux package uses the system Perl.
        for i, line in enumerate(lines):
            if line.startswith("Depends:"):
                lines[i] = line + (", " if line.strip() != "Depends:" else " ") + "perl"
                break
        else:
            lines.append("Depends: perl")
        control.write_text("\n".join(lines) + "\n")
        target = out / (name or deb.name)
        subprocess.run(["dpkg-deb", "--root-owner-group", "-b", tree, target], check=True)
    return target


def portable(image, out, name):
    with tempfile.TemporaryDirectory() as tmp:
        tree = Path(tmp) / "Keylapse"
        shutil.copytree(image, tree, symlinks=True)
        fix_modes(resources_of(tree))
        link = tree / "bin/keylapse"
        link.symlink_to(Path("..") / resources_of(tree).joinpath("cli/keylapse").relative_to(tree))
        target = out / f"{name}.tar.gz"
        with tarfile.open(target, "w:gz") as archive:
            archive.add(tree, arcname=name)
    return target


if __name__ == "__main__":
    deb, image, out, version = Path(sys.argv[1]), Path(sys.argv[2]), Path(sys.argv[3]), sys.argv[4]
    build = sys.argv[5] if len(sys.argv) > 5 else None
    names = artifact_names(version, build)
    out.mkdir(parents=True, exist_ok=True)
    print(repack_deb(deb, out, names["deb"]))
    print(portable(image, out, names["portable"]))
