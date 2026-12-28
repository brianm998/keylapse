"""Write or check SHA256SUMS for the files in a folder (same format as `sha256sum`).

    python -B packaging/checksums.py write DIR     writes DIR/SHA256SUMS
    python -B packaging/checksums.py check DIR     fails if any listed file is missing or differs
"""
import hashlib
from pathlib import Path
import sys


def digest(path):
    h = hashlib.sha256()
    with path.open("rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def main(mode, folder):
    sums = folder / "SHA256SUMS"
    if mode == "write":
        files = sorted(p for p in folder.iterdir() if p.is_file() and p.name != "SHA256SUMS")
        if not files:
            raise SystemExit(f"No packages in {folder}")
        sums.write_text("".join(f"{digest(p)}  {p.name}\n" for p in files), newline="\n")
        print(sums.read_text(), end="")
    else:
        listed = [line.split("  ", 1) for line in sums.read_text().splitlines() if line.strip()]
        if not listed:
            raise SystemExit("SHA256SUMS is empty")
        for sha, name in listed:
            if digest(folder / name) != sha:
                raise SystemExit(f"Checksum differs: {name}")
            print(f"OK {name}")


if __name__ == "__main__":
    main(sys.argv[1], Path(sys.argv[2]))
