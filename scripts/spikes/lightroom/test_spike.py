#!/usr/bin/env python3
"""Checks the Lightroom spike with no Adobe program and no real photos. Run: python3 test_spike.py
Needs lua, ffmpeg and ffprobe; tests that miss one are reported as skipped."""
import shutil
import sqlite3
import subprocess
import tempfile
import unittest
from pathlib import Path

import spike

HAS_LUA = shutil.which("lua") is not None
HAS_FFMPEG = bool(shutil.which("ffmpeg") and shutil.which("ffprobe"))


class Base(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name).resolve()
        self.source = self.root / "source"
        self.source.mkdir()
        for i in range(6):
            (self.source / f"raw{i}.ARW").write_bytes(b"raw" * (i + 1))
        self.raws = sorted(self.source.iterdir())
        self.work = self.root / "workspace"
        self.run_folder = self.work / "runs" / "one"
        self.catalog = self.work / "Spike" / "Spike.lrcat"
        self.catalog.parent.mkdir(parents=True)
        self.catalog.touch()
        self.modules = self.root / "Modules"

    def prepare(self):
        jobs = spike.plan(self.raws, 4)
        staged = spike.stage(jobs, self.run_folder / "lightroom")
        (self.run_folder / "lightroom-out").mkdir()
        (self.run_folder / "jobs.txt").write_text("".join(f"{p}\t{j[1]:.2f}\t{j[2]}\t{j[3]}\n" for p, j in zip(staged, jobs)))
        spike.install_plugin(self.run_folder, self.catalog, self.work, self.modules)
        return jobs


class PluginFolder(Base):
    def test_source_is_only_read(self):
        before = spike.snapshot(self.source)
        self.prepare()
        self.assertEqual(before, spike.snapshot(self.source))

    def test_installs_and_removes_only_its_own_plugin(self):
        self.prepare()
        self.assertTrue(spike.remove_plugin(self.modules))
        self.assertFalse(spike.remove_plugin(self.modules))
        other = self.modules / spike.PLUGIN
        other.mkdir()
        (other / "Info.lua").write_text("return { LrToolkitIdentifier = 'someone.else' }")
        with self.assertRaises(SystemExit):
            spike.remove_plugin(self.modules)
        self.assertTrue(other.is_dir())


class NewCatalog(Base):
    def old_catalog(self):
        path = self.root / "old.lrcat"
        db = sqlite3.connect(path)
        db.executescript("""
            create table Adobe_variablesTable (id_local integer primary key, id_global unique not null, name, type, value not null default '');
            create table Adobe_images (id_local integer primary key, path);
            create table AgLibraryKeyword (id_local integer primary key, name, parent);
            create table AgLibraryCollection (id_local integer primary key, creationId, name, systemOnly);
            create table AgLibraryCollectionContent (id_local integer primary key, content);
            create table MigrationSchemaVersion (version);
            create index byPath on Adobe_images (path);
            create trigger onImage after insert on Adobe_images begin update Adobe_variablesTable set value = 1 where name = 'x'; end;
            insert into Adobe_variablesTable (id_global, name, value) values ('a', 'Adobe_DBVersion', '1504001'),
                ('b', 'Adobe_identityPlate', 'SECRET'), ('c', 'Adobe_lastScannedCatalogPath', '/Users/SECRET');
            insert into Adobe_images values (1, 'SECRET.arw');
            insert into AgLibraryKeyword values (1, null, null), (2, 'SECRET', 1);
            insert into AgLibraryCollection values (1, 'com.adobe.ag.library.collection', 'quick collection', 1),
                (2, 'com.adobe.ag.library.collection', 'SECRET', 0), (3, 'com.adobe.ag.library.smart_collection', 'SECRET', 0);
            insert into AgLibraryCollectionContent values (1, 'SECRET');
            insert into MigrationSchemaVersion values (7);
        """)
        db.close()
        return path

    def test_keeps_the_structure_and_nothing_personal(self):
        old, new = self.old_catalog(), self.root / "new.lrcat"
        before = old.read_bytes()
        spike.build_catalog(old, new)
        self.assertEqual(before, old.read_bytes())
        self.assertNotIn(b"SECRET", new.read_bytes())
        shape = "select type, name, sql from sqlite_master order by name"
        a, b = sqlite3.connect(old), sqlite3.connect(new)
        self.assertEqual(a.execute(shape).fetchall(), b.execute(shape).fetchall())
        self.assertEqual(b.execute("select value from Adobe_variablesTable where name = 'Adobe_DBVersion'").fetchone(), ("1504001",))
        self.assertEqual(b.execute("select count(*) from AgLibraryCollection").fetchone(), (1,))
        a.close()
        b.close()

    def test_never_replaces_a_catalog(self):
        old = self.old_catalog()
        with self.assertRaises(FileExistsError):
            spike.build_catalog(old, old)


@unittest.skipUnless(HAS_LUA, "lua is not installed")
class Plugin(Base):
    def lightroom(self, entry="UrlHandler", sidecar="read", catalog=None, foreign=None):
        args = ["lua", spike.HERE / "fake_lightroom.lua", self.modules / spike.PLUGIN, catalog or self.catalog, entry, sidecar]
        done = subprocess.run([str(a) for a in args + ([foreign] if foreign else [])], capture_output=True, text=True)
        self.assertEqual(done.returncode, 0, done.stderr)
        return spike.read_log(self.run_folder / "log.txt")

    def exported(self):
        return len(list((self.run_folder / "lightroom-out").iterdir()))

    def test_link_exports_every_frame(self):
        jobs = self.prepare()
        log = self.lightroom()
        self.assertEqual(log[0][:2], ["START", "url"])
        self.assertEqual(log[-1], ["DONE", str(len(jobs))])
        self.assertEqual([x[2] for x in log if x[0] == "SIDECAR"], ["applied"] * len(jobs))
        self.assertNotIn("PRESET", [x[0] for x in log])
        self.assertEqual(self.exported(), len(jobs))

    def test_ignored_sidecars_are_reported_and_set_through_the_sdk(self):
        jobs = self.prepare()
        log = self.lightroom(sidecar="ignore")
        self.assertIn("ignored", [x[2] for x in log if x[0] == "SIDECAR"])
        self.assertEqual([x[2] for x in log if x[0] == "PRESET"], ["applied"] * len(jobs))
        self.assertEqual(log[-1][0], "DONE")

    def test_startup_reports_ready_and_waits_for_the_trigger_file(self):
        self.prepare()
        self.assertEqual(self.lightroom("Init"), [])
        self.assertTrue((self.run_folder / "ready.txt").is_file())
        (self.run_folder / "trigger.txt").touch()
        self.assertEqual(self.lightroom("Init")[0][:2], ["START", "file"])

    def test_refuses_another_catalog(self):
        self.prepare()
        log = self.lightroom(catalog="/Users/someone/Real.lrcat")
        self.assertEqual(log[-1][0], "FAILED")
        self.assertIn("REFUSED", log[-1][1])
        self.assertEqual(self.exported(), 0)

    def test_refuses_a_catalog_with_other_photos(self):
        self.prepare()
        log = self.lightroom(foreign="/Users/someone/wedding.arw")
        self.assertIn("REFUSED", log[-1][1])
        self.assertEqual(self.exported(), 0)


@unittest.skipUnless(HAS_FFMPEG, "ffmpeg is not installed")
class Measuring(Base):
    def image(self, path, red=1.0, green=1.0, blue=1.0, pix_fmt="rgb48le", eight=False):
        """A smooth 16-bit gradient, or the same gradient cut to 8 bits and stretched to 16."""
        path.parent.mkdir(parents=True, exist_ok=True)
        value = "(X*97+Y*13)*{}"
        cut = (lambda v: f"floor({v}/257)*257") if eight else (lambda v: v)
        r, g, b = (cut(value.format(k)) for k in (red, green, blue))
        flt = f"nullsrc=s=420x280,format=gbrp16le,geq=r='{r}':g='{g}':b='{b}'"
        subprocess.run(["ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", flt, "-frames:v", "1", "-pix_fmt", pix_fmt,
                        *(["-q:v", "1"] if path.suffix == ".jpg" else []), str(path)], check=True)

    def test_depth_check_tells_real_from_padded(self):
        real, padded = self.root / "real.tif", self.root / "padded.tif"
        self.image(real)
        self.image(padded, eight=True)
        self.assertTrue(spike.depth(spike.sample(real, 1), "rgb48le")[0])
        self.assertFalse(spike.depth(spike.sample(padded, 1), "rgb48le")[0])

    def test_compare(self):
        a, b = self.root / "a.tif", self.root / "b.tif"
        self.image(a)
        self.image(b, red=0.8)
        same = spike.compare(spike.sample(a), spike.sample(a))
        self.assertEqual((same["median"], same["bias"]), (0, 0))
        self.assertFalse(spike.within_limits(spike.compare(spike.sample(a), spike.sample(b))))

    def finished_run(self, lightroom_scale=1.0):
        jobs = self.prepare()
        for i in range(1, len(jobs) + 1):
            k, red = {1: (0.4, 1), 2: (0.8, 1), 3: (0.4, 1.3)}.get(i, (0.5, 1))
            for folder, suffix in (("lightroom-out", ".tif"), ("photoshop-out", ".tif"), ("preview-out", ".jpg")):
                scale = lightroom_scale if folder == "lightroom-out" else 1
                self.image(self.run_folder / folder / f"frame-{i:03d}{suffix}", k * red * scale, k * scale, k * scale,
                           "rgb48le" if suffix == ".tif" else "yuvj444p")
        lines = ["START\turl\t1", "TIME\tadd\t1", "TIME\tsettings\t2"]
        lines += [f"SIDECAR\t{i + 1}\tapplied\t0\t5000\t0" for i in range(len(jobs))]
        lines += ["TIME\texport\t3", "TIME\tend\t10", f"DONE\t{len(jobs)}"]
        (self.run_folder / "log.txt").write_text("\n".join(lines) + "\n")
        (self.run_folder / "notes.txt").write_text("source-unchanged\tyes\nversions\tfake\n")
        (self.run_folder / "photoshop-seconds.txt").write_text("14.0\n")
        return spike.report(self.run_folder)

    def row(self, text, name):
        return next(line for line in text.splitlines() if line.startswith(f"| {name}"))

    def test_report_of_a_good_run(self):
        text = self.finished_run()
        self.assertNotIn("FAILED", text)
        self.assertNotIn("not run", text)
        self.assertIn("| Lightroom, export only | 1.00 |", text)

    def test_report_catches_wrong_colours_and_missing_frames(self):
        self.finished_run(lightroom_scale=0.8)
        (self.run_folder / "lightroom-out" / "frame-005.tif").unlink()
        text = spike.report(self.run_folder)
        self.assertIn("FAILED", self.row(text, "Lightroom matches Photoshop"))
        self.assertIn("FAILED", self.row(text, "Every frame"))

    def test_report_of_a_run_that_never_started(self):
        self.prepare()
        (self.run_folder / "notes.txt").write_text("lightroom-error\tthe plug-in never reported ready\n")
        text = spike.report(self.run_folder)
        self.assertIn("never reported ready", self.row(text, "Lightroom ran"))
        self.assertIn("not run", self.row(text, "Lightroom matches Photoshop"))


if __name__ == "__main__":
    unittest.main()
