import io
from pathlib import Path
import tarfile
import tempfile
import unittest
from unittest.mock import patch

import bundle
import smoke

from bundle import MANIFEST, acquire, digest, unpack


class BundleToolsTest(unittest.TestCase):
    def test_manifest(self):
        targets = MANIFEST["targets"]
        self.assertEqual(set(targets), {"macos-arm64", "linux-x64", "windows-x64"})
        for target, names in targets.items():
            expected = {"ffmpeg", "x265", "exiftool"}
            if target != "linux-x64":
                expected.add("perl")
            self.assertEqual(set(names), expected)
            for name in names:
                pin = MANIFEST["sources"][name]
                self.assertRegex(pin["sha256"], "^[0-9a-f]{64}$")
                self.assertIn(pin["version"], pin["url"])
                self.assertTrue(pin["url"].startswith("https://"))

    def archive(self, root, entry):
        file = root / "input.tar.gz"
        with tarfile.open(file, "w:gz") as tar:
            item = tarfile.TarInfo(entry)
            item.size = 4
            tar.addfile(item, io.BytesIO(b"tool"))
        return file

    def test_download_and_cache_are_both_checked(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            cache = root / "cache"
            cache.mkdir()
            file = self.archive(root, "source/tool")
            pin = dict(url=file.as_uri(), sha256=digest(file))
            cached = acquire(pin, cache)
            self.assertEqual((unpack(cached, root / "src") / "tool").read_bytes(), b"tool")
            cached.write_bytes(b"corrupt")
            with self.assertRaisesRegex(ValueError, "SHA-256"):
                acquire(pin, cache, offline=True)
            cached.unlink()
            file.write_bytes(b"changed")
            with self.assertRaisesRegex(ValueError, "SHA-256"):
                acquire(pin, cache)
            self.assertFalse(cached.exists())

    def test_offer_and_licences_match_staged_sources(self):
        with tempfile.TemporaryDirectory() as tmp:
            build = Path(tmp)
            assets = build / "assets"
            assets.mkdir()
            archive = self.archive(assets, "source/tool")
            resources = build / "resources"
            resources.mkdir()
            jdk = build / "jdk"
            (jdk / "legal/java.base").mkdir(parents=True)
            (jdk / "legal/java.base/LICENSE").write_text("Java licence")
            (jdk / "release").write_text('JAVA_RUNTIME_VERSION="21.0.9"')
            (build / "notices").mkdir()
            (build / "notices/THIRD-PARTY-NOTICES.md").write_text("Library notices")
            sources = {}
            for name, files in {"ffmpeg": ["COPYING.GPLv3"], "x265": ["COPYING"],
                                "exiftool": ["README"], "perl": ["Copying", "Artistic"]}.items():
                sources[name] = build / name
                sources[name].mkdir()
                for file in files:
                    (sources[name] / file).write_text(name + " " + file)
            with patch.object(bundle, "BUILD", build), patch.dict(bundle.os.environ, {}, clear=True):
                bundle.documents(resources, sources, assets, jdk)
            offer = (resources / "SOURCES.txt").read_text()
            self.assertEqual(offer, (assets / "SOURCES.txt").read_text())
            self.assertIn(digest(archive) + " " + archive.name, offer)
            self.assertIn("21.0.9", offer)
            licences = (resources / "LICENCES.txt").read_text(encoding="utf-8")
            self.assertIn("Java licence", licences)
            self.assertIn("perl Artistic", licences)
            self.assertIn("exiftool README", licences)
            notices = (resources / "THIRD-PARTY-NOTICES.md").read_text()
            self.assertIn("Library notices", notices)
            self.assertIn("FFmpeg and ffprobe", notices)
            with self.assertRaises(FileNotFoundError):
                smoke.verify(resources, "linux-x64")

    def test_refuses_escaping_archive(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            with self.assertRaises(tarfile.FilterError):
                unpack(self.archive(root, "../escape"), root / "src")
            self.assertFalse((root / "escape").exists())


if __name__ == "__main__":
    unittest.main()
