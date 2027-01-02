"""Gate B's run with stand-ins for Keylapse, Lightroom and Photoshop: python3 scripts/test_lightroom_long.py

Needs macOS and FFmpeg. Nothing opens on the screen and no Adobe program is asked anything.
"""
import contextlib
import io
import os
from pathlib import Path
import plistlib
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).parent))
import lightroom_long as gate

CLI = r'''#!/usr/bin/env python3
import os, pathlib, subprocess, sys, time
a = sys.argv
value = lambda name: a[a.index(name) + 1]
frames = int(value("--frames").split("-")[1]); lightroom = value("--finals") == "lightroom"
if len(list(pathlib.Path(a[2]).iterdir())) < frames: sys.exit("too few photos")
work = pathlib.Path(value("--work-dir")) / "render"
(work / "finals").mkdir(parents=True); (work / "segments").mkdir()
app = pathlib.Path(os.environ["STANDINS"]) / ("LR.app" if lightroom else "PS.app") / "Contents/MacOS"
program = subprocess.Popen([next(app.iterdir()), "60"])
print("Final render budget: 1000000000 bytes, 5 frames per chunk", flush=True)
for done in range(5, frames + 1, 5):
    for n in range(5): (work / "finals" / f"{n}.tif").write_bytes(b"x" * 1000)
    time.sleep(0.4)
    for n in range(5): (work / "finals" / f"{n}.tif").unlink()
    print(f"Frames {done} of {frames} (1%)", flush=True)
program.terminate(); program.wait()
print("Joining the segments and checking the video", flush=True)
time.sleep(0.4)
made = frames - int(os.environ.get("LOSE", "0"))
subprocess.run(["ffmpeg", "-v", "error", "-f", "lavfi", "-i", "color=s=64x64:r=24", "-frames:v", str(made), "-c:v", "prores_ks",
                "-profile:v", "3", "-pix_fmt", "yuv422p10le", value("--out")], check=True)
if lightroom:
    pathlib.Path(os.environ["CATALOG"] + ".lock").touch()
    subprocess.Popen([next(app.iterdir()), "5"])
'''


class Long(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name).resolve()
        for app, name in (("LR", "Stand-in L"), ("PS", "Stand-in P")):
            contents = self.root / f"{app}.app/Contents"
            (contents / "MacOS").mkdir(parents=True)
            (contents / "MacOS" / name).symlink_to("/bin/sleep")
            (contents / "Info.plist").write_bytes(plistlib.dumps({"CFBundleShortVersionString": "1.2"}))
        self.cli = self.root / "keylapse"
        self.cli.write_text(CLI)
        self.cli.chmod(0o755)
        self.photos = self.root / "photos"
        self.photos.mkdir()
        for n in range(3):
            (self.photos / f"{n}.ARW").write_text(str(n))
        self.catalog = self.root / "mine" / "mine.lrcat"
        self.catalog.parent.mkdir()
        self.catalog.write_text("catalog")
        self.preferences = self.root / "preferences"
        self.preferences.mkdir()
        self.own = self.root / "own"
        self.settings(self.catalog)
        work = self.root / "here"
        work.mkdir()
        before = os.getcwd()
        os.chdir(work)
        self.addCleanup(os.chdir, before)
        for name, value in dict(LIGHTROOM="/Contents/MacOS/Stand-in L", PHOTOSHOP="/Contents/MacOS/Stand-in P", FULL=10, COMPARED=5, INTERVAL=0.05,
                                PREFERENCES=self.preferences, MODULES=self.root / "modules", CACHE=self.own,
                                RECORD=self.root / "record.properties", in_front=lambda: False).items():
            self.patch(mock.patch.object(gate, name, value))
        environment = {k: v for k, v in os.environ.items() if k != "CI" and not k.startswith("MASON")}
        self.addCleanup(lambda: gate.wait_until_gone("/Contents/MacOS/Stand-in L", 20))
        self.patch(mock.patch.dict(os.environ, {**environment, "STANDINS": str(self.root), "CATALOG": str(self.catalog)}, clear=True))

    def patch(self, patcher):
        patcher.start()
        self.addCleanup(patcher.stop)

    def settings(self, catalog):
        (self.preferences / "Lightroom Classic CC 7 Startup Preferences.agprefs").write_text(
            f'prefs = {{\n\tlibraryToLoad20 = "{catalog}",\n}}\n')

    def run_gate(self, *more):
        said = io.StringIO()
        with contextlib.redirect_stdout(said), contextlib.redirect_stderr(said):
            code = gate.main([str(self.photos), "--cli", str(self.cli), "--frames", "20", *more])
        reports = list(Path("build").glob("*/gate-b.md"))
        return code, said.getvalue(), reports[0].read_text() if reports else ""

    def test_a_good_run_passes_and_names_no_folder(self):
        code, said, report = self.run_gate("--repeat")
        self.assertEqual(0, code, said)
        self.assertNotIn("FAILED", report)
        self.assertIn("20 frames from 3 different photos", report)
        self.assertIn("Lightroom Classic 1.2", report)
        self.assertIn("Frames 1–5, making and encoding them: Photoshop", report)
        self.assertNotIn(str(self.root), report)
        self.assertEqual(3, len(list(self.photos.iterdir())))
        self.assertEqual([], list(Path("build").glob("*/photos")))

    def test_a_missing_frame_fails(self):
        with mock.patch.dict(os.environ, LOSE="1"):
            code, said, report = self.run_gate("--repeat", "--skip-photoshop")
        self.assertEqual(1, code)
        self.assertIn("19 frames decoded", report)

    def test_a_run_that_was_not_in_order_says_what_failed(self):
        (self.root / "modules" / "Keylapse.lrplugin").mkdir(parents=True)
        real = gate.checksum
        seen = []
        def changed(path):
            seen.append(path)
            return real(path) + str(len(seen))
        with mock.patch.object(gate, "checksum", changed):
            code, said, report = self.run_gate("--repeat", "--skip-photoshop")
        self.assertEqual(1, code)
        self.assertIn("| Your catalog did not change | FAILED", report)
        self.assertIn("| Nothing of Keylapse is left in Lightroom | FAILED", report)

    def test_nothing_starts_when_it_cannot_end_well(self):
        program = subprocess.Popen([self.root / "LR.app/Contents/MacOS/Stand-in L", "60"])
        self.addCleanup(program.wait)
        self.addCleanup(program.terminate)
        with mock.patch.dict(os.environ, CI="true"):
            code, said, _ = self.run_gate()
        self.assertEqual(2, code)
        for text in ("automated run", "Lightroom Classic is open", "has 3 raw photos; 20 are needed"):
            self.assertIn(text, said)
        self.assertEqual([], list(Path("build").iterdir()))

    def test_the_catalog_comes_from_keylapses_note_when_the_setting_names_keylapses_own(self):
        self.settings(self.own / "Keylapse" / "Keylapse.lrcat")
        self.assertIsNone(gate.start_catalog())
        gate.RECORD.write_text("#note\ncatalog=" + str(self.catalog).replace(":", "\\:") + "\n")
        self.assertEqual(self.catalog, gate.start_catalog())


if __name__ == "__main__":
    unittest.main()
