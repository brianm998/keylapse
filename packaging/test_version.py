"""Tests of scripts/bump-version.sh, always on a temporary copy of the repository root files."""
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parent.parent


def bash_command():
    """Plain bash, except on Windows where a bare bash is the System32 WSL stub: use Git Bash."""
    if sys.platform != "win32":
        return "bash"
    git = shutil.which("git")
    candidates = []
    if git:
        candidates.append(Path(git).resolve().parents[1] / "bin" / "bash.exe")
    candidates.append(Path("C:/Program Files/Git/bin/bash.exe"))
    for candidate in candidates:
        if candidate.exists():
            return str(candidate)
    raise RuntimeError("Git Bash (bash.exe) was not found")


class BumpVersionTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.copy = Path(self._tmp.name)
        (self.copy / "scripts").mkdir()
        shutil.copy(ROOT / "scripts/bump-version.sh", self.copy / "scripts")
        (self.copy / "VERSION").write_text("1.2.3\n")
        (self.copy / "BUILD_NUMBER").write_text("5\n")
        (self.copy / "other.txt").write_text("untouched\n")

    def bump(self, version, build):
        return subprocess.run([bash_command(), (self.copy / "scripts/bump-version.sh").as_posix(), version, build],
                              capture_output=True, text=True)

    def assert_rejected(self, version, build):
        result = self.bump(version, build)
        self.assertNotEqual(result.returncode, 0, (version, build, result.stdout))
        self.assertIn("bump-version:", result.stderr, (version, build, result.stdout))
        self.assertEqual((self.copy / "VERSION").read_text(), "1.2.3\n")
        self.assertEqual((self.copy / "BUILD_NUMBER").read_text(), "5\n")

    def test_lower_version_is_rejected(self):
        for version in ("1.2.2", "1.1.9", "1.0.99"):
            self.assert_rejected(version, "6")

    def test_build_must_grow(self):
        self.assert_rejected("1.2.4", "5")
        self.assert_rejected("1.2.4", "4")

    def test_malformed_input_is_rejected(self):
        for version in ("1.0", "01.0.0", "0.9.0", "1.0.0-rc1", "", "a.b.c"):
            self.assert_rejected(version, "6")
        for build in ("", "0", "06", "x", "-1", "6.0"):
            self.assert_rejected("1.2.4", build)

    def test_success_writes_both_files_and_nothing_else(self):
        for version in ("1.2.3", "1.10.0", "2.0.0"):
            (self.copy / "VERSION").write_text("1.2.3\n")
            (self.copy / "BUILD_NUMBER").write_text("5\n")
            result = self.bump(version, "6")
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual((self.copy / "VERSION").read_text(), version + "\n")
            self.assertEqual((self.copy / "BUILD_NUMBER").read_text(), "6\n")
            self.assertEqual((self.copy / "other.txt").read_text(), "untouched\n")
        self.assertEqual(sorted(p.name for p in self.copy.iterdir()), ["BUILD_NUMBER", "VERSION", "other.txt", "scripts"])


class ShippedFilesTest(unittest.TestCase):
    def test_files_are_valid(self):
        self.assertRegex((ROOT / "VERSION").read_text(), r"^[1-9]\d*\.\d+\.\d+\n$")
        self.assertRegex((ROOT / "BUILD_NUMBER").read_text(), r"^[1-9]\d*\n$")


if __name__ == "__main__":
    unittest.main()
