import io
import subprocess
import sys
from pathlib import Path
import tarfile
import tempfile
import tomllib
import unittest
from unittest.mock import patch

import bundle
import finish_linux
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

    def test_every_impact_line_keeps_the_gradle_suite(self):
        definition = tomllib.loads((bundle.HERE.parent / ".mason/mason.toml").read_text(encoding="utf-8"))
        for glob, line in definition["impact"].items():
            self.assertIn("gradle", line["suites"] if isinstance(line, dict) else line, glob)
        self.assertIn("native-bundle", definition["impact"]["**"])
        # It runs once, in the landing batch, not in every task's test step.
        self.assertNotIn("native-bundle", definition["step"]["test"]["suites"])
        landing = tomllib.loads((bundle.HERE.parent / ".mason/landing.toml").read_text(encoding="utf-8"))
        tiers = {tier["name"]: tier for tier in landing["tier"]}
        self.assertIn("native-bundle", tiers["batch"]["suites"])
        # The cap on Gradle builds, which also stops the two suites sharing the checkout at once.
        for suite in ("gradle", "native-bundle"):
            self.assertIn("jvm-build", definition["suite"][suite]["uses"], suite)

    def test_bash_is_a_full_path_and_macos_uses_apple_tools(self):
        with patch.dict(bundle.os.environ, {"PATH": bundle.os.environ["PATH"]}):
            self.assertTrue(Path(bundle.use_host_tools("linux-x64")).is_absolute())
        with patch.dict(bundle.os.environ, {"PATH": "/opt/local/bin"}), \
                patch.object(bundle.shutil, "which", return_value="/bin/bash"):
            bundle.use_host_tools("macos-arm64")
            path = bundle.os.environ["PATH"].split(bundle.os.pathsep)
            self.assertLess(path.index("/usr/bin"), path.index("/opt/local/bin"))
            self.assertEqual(bundle.os.environ["MACOSX_DEPLOYMENT_TARGET"], "14.0")

    def test_read_only_files_become_writable_and_keep_execute(self):
        with tempfile.TemporaryDirectory() as tmp:
            file = Path(tmp) / "perl/bin/perl"
            file.parent.mkdir(parents=True)
            file.write_text("x")
            file.chmod(0o555)
            bundle.make_writable(Path(tmp))
            file.write_text("y")
            self.assertTrue(bundle.os.access(file, bundle.os.X_OK))

    def test_windows_perl_build_finds_gmake(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for folder in ("exiftool/lib", "perl/perl-5/win32", "mingw64/bin", "tools"):
                (root / folder).mkdir(parents=True)
            for file in ("exiftool/exiftool", "mingw64/bin/gcc", "mingw64/bin/mingw32-make"):
                (root / file).write_text(file)
            goals = []

            def run(command, env=None, **_):
                if env:
                    first = Path(env["PATH"].split(bundle.os.pathsep)[0])
                    self.assertEqual((first / "gmake.exe").read_text(), "mingw64/bin/mingw32-make")
                    self.assertIn("LINK_DBG=-s -static", command)
                    goals.append(command[-1])
                    (root / "perl/runtime").mkdir(exist_ok=True)

            with patch.object(bundle.subprocess, "run", run), \
                    patch.object(bundle.shutil, "which", lambda name: str(root / "mingw64/bin" / name)), \
                    patch.dict(bundle.os.environ, {"SystemRoot": "windows"}):
                bundle.build_exif({"exiftool": root / "exiftool", "perl": root / "perl/perl-5"},
                                  root / "tools", "windows-x64")
            self.assertEqual(goals, ["all", "install"])

    def test_windows_programs_need_no_compiler_dlls(self):
        with tempfile.TemporaryDirectory() as tmp:
            perl = Path(tmp)
            (perl / "perl.exe").touch()
            (perl / "perl544.dll").touch()

            def check(*names):
                dump = "".join(f"\tDLL Name: {name}\n" for name in names)
                with patch.object(smoke.subprocess, "check_output", return_value=dump):
                    smoke.perl_dependencies(perl)
                    smoke.dependencies("ffmpeg.exe", "windows-x64")
            check("KERNEL32.dll", "msvcrt.dll")
            with self.assertRaisesRegex(RuntimeError, "libgcc_s_seh-1"):
                check("KERNEL32.dll", "libgcc_s_seh-1.dll")

    def test_deb_brings_the_menu_folders(self):
        with tempfile.TemporaryDirectory() as tmp:
            kept = Path(tmp) / "usr/share/applications/other.desktop"
            kept.parent.mkdir(parents=True)
            kept.touch()
            finish_linux.add_menu_folders(Path(tmp))
            self.assertTrue(kept.exists())
            self.assertTrue((Path(tmp) / "usr/share/desktop-directories").is_dir())

    def test_linux_library_allow_list(self):
        def check(*names):
            listing = "".join(f"\t{name} (0x0)\n" for name in names)
            with patch.object(smoke.subprocess, "check_output", return_value=listing):
                smoke.dependencies("ffmpeg", "linux-x64")
        check("linux-vdso.so.1", "libm.so.6", "libmvec.so.1", "libgcc_s.so.1", "libstdc++.so.6", "libc.so.6",
              "/lib64/ld-linux-x86-64.so.2")
        with self.assertRaises(RuntimeError):
            check("libc.so.6", "libx265.so.215")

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

    def test_download_is_retried_then_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            part = Path(tmp) / "part"
            reset = ConnectionResetError("reset by peer")
            with patch.object(bundle.time, "sleep"), \
                    patch.object(bundle, "urlopen", side_effect=[reset, reset, io.BytesIO(b"tool")]):
                bundle.download("https://example.org/tool", part)
            self.assertEqual(part.read_bytes(), b"tool")
            with patch.object(bundle.time, "sleep"), \
                    patch.object(bundle, "urlopen", side_effect=reset) as opened:
                with self.assertRaises(ConnectionResetError):
                    bundle.download("https://example.org/tool", part)
                self.assertEqual(opened.call_count, 3)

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


class NativeCacheTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.cache = self.root / "cache"
        env = patch.dict(bundle.os.environ, {"KEYLAPSE_NATIVE_CACHE": str(self.cache)})
        env.start()
        self.addCleanup(env.stop)
        self.builds = 0

    def run_main(self, here=None, manifest=None):
        def fake_build(bash, work, sources, tools, target):
            self.builds += 1
            (tools / "ffmpeg").write_text("ffmpeg " + str(self.builds))

        def fake_unpack(archive, destination):
            destination.mkdir(parents=True)
            return destination

        patches = [patch.object(bundle, "BUILD", self.root / "build"),
                   patch.object(bundle, "host", return_value="linux-x64"),
                   patch.object(bundle, "use_host_tools", return_value="bash"),
                   patch.object(bundle, "acquire", lambda pin, cache, offline=False: self.root / "a.tar"),
                   patch.object(bundle, "unpack", fake_unpack),
                   patch.object(bundle, "build_tools", fake_build),
                   patch.object(bundle, "documents"), patch.object(bundle, "make_writable"),
                   patch.object(smoke, "verify"),
                   patch.object(bundle, "compiler_version", return_value="cc 1")]
        if here:
            patches.append(patch.object(bundle, "HERE", here))
        if manifest:
            patches.append(patch.object(bundle, "MANIFEST", manifest))
        (self.root / "a.tar").write_text("x")
        for each in patches:
            each.start()
        try:
            with patch("builtins.print") as printed:
                bundle.main(self.root / "jdk", True)
        finally:
            for each in patches:
                each.stop()
        return [call.args[0] for call in printed.call_args_list if call.args]

    def entry(self):
        entry, = [path for path in self.cache.iterdir() if not path.name.startswith(".")]
        return entry

    def test_second_run_is_a_hit(self):
        self.assertIn("native tools: built", self.run_main())
        self.assertIn("native tools: cached", self.run_main())
        self.assertEqual(self.builds, 1)
        self.assertEqual((self.root / "build/native-tools/resources/linux-x64/tools/ffmpeg").read_text(), "ffmpeg 1")

    def test_changed_script_misses(self):
        here = self.root / "here"
        here.mkdir()
        for file in ("ffmpeg.sh", "exiftool.cpp"):
            (here / file).write_text("one")
        self.run_main(here)
        (here / "ffmpeg.sh").write_text("two")
        self.assertIn("native tools: built", self.run_main(here))
        self.assertEqual(self.builds, 2)

    def test_changed_pin_misses(self):
        self.run_main()
        changed = {**MANIFEST, "sources": {**MANIFEST["sources"], "x265": {
            **MANIFEST["sources"]["x265"], "sha256": "0" * 64}}}
        self.assertIn("native tools: built", self.run_main(manifest=changed))
        self.assertEqual(self.builds, 2)

    def test_damaged_entry_is_rebuilt(self):
        self.run_main()
        (self.entry() / "tools/ffmpeg").write_text("tampered")
        self.assertIn("native tools: built", self.run_main())
        self.assertEqual(self.builds, 2)
        self.assertIn("native tools: cached", self.run_main())

    def test_release_build_ignores_the_cache(self):
        self.run_main()
        with patch.dict(bundle.os.environ, {"KEYLAPSE_JDK_SOURCE": "x"}):
            self.assertIn("native tools: built", self.run_main())
        self.assertEqual(self.builds, 2)

    def test_unusable_cache_folder_builds(self):
        blocker = self.root / "file"
        blocker.write_text("x")
        with patch.dict(bundle.os.environ, {"KEYLAPSE_NATIVE_CACHE": str(blocker / "sub")}):
            self.assertIn("native tools: built", self.run_main())
            self.assertIn("native tools: built", self.run_main())
        self.assertEqual(self.builds, 2)


class ArtifactNamesTest(unittest.TestCase):
    def test_build_number_is_in_the_names(self):
        names = finish_linux.artifact_names("1.2.3", "7")
        self.assertEqual(names["deb"], "keylapse_1.2.3-7_amd64.deb")
        self.assertEqual(names["portable"], "keylapse-1.2.3-7-linux-x86_64")

    def test_without_a_build_number_the_names_are_unchanged(self):
        names = finish_linux.artifact_names("1.2.3")
        self.assertIsNone(names["deb"])
        self.assertEqual(names["portable"], "keylapse-1.2.3-linux-x86_64")


class ReleaseWorkflowTest(unittest.TestCase):
    """package.yml is started by MASON as a release; it must never publish anything itself."""

    @classmethod
    def setUpClass(cls):
        cls.text = (Path(__file__).resolve().parent.parent / ".github" / "workflows" / "package.yml").read_text()
        head, _, rest = cls.text.partition("\njobs:\n")
        cls.head, cls.jobs = head, {}
        name = None
        for line in rest.splitlines():
            if line.startswith("  ") and not line.startswith("   ") and line.rstrip().endswith(":"):
                name = line.strip()[:-1]
                cls.jobs[name] = []
            elif name:
                cls.jobs[name].append(line)

    def code(self):
        return "\n".join(l for l in self.text.splitlines() if not l.lstrip().startswith("#"))

    def test_nothing_publishes(self):
        code = self.code()
        for bad in ("draft: false", "make_latest", "--draft=false", "gh release create", "gh release edit",
                    "gh release publish", "--notes", "publish-packages"):
            self.assertNotIn(bad, code)
        self.assertIn("--clobber", code)

    def test_only_dispatch_with_inputs(self):
        on = self.head.split("\non:\n", 1)[1].split("\npermissions:", 1)[0]
        self.assertIn("workflow_dispatch:", on)
        self.assertNotIn("push:", on)
        self.assertNotIn("tags:", on)
        for name in ("version", "build", "tag", "dry_run"):
            self.assertIn(f"      {name}:", on)

    def test_check_secrets_is_first_and_everything_needs_it(self):
        self.assertEqual(next(iter(self.jobs)), "check-secrets")
        for name, lines in self.jobs.items():
            if name != "check-secrets":
                # The install jobs reach it through their package job.
                needs = [l for l in lines if l.startswith("    needs:")]
                self.assertEqual(len(needs), 1, name)
                self.assertTrue("check-secrets" in needs[0] or "-package" in needs[0], name)
        body = "\n".join(self.jobs["check-secrets"])
        order = ["DEVELOPER_ID_CERT_P12", "DEVELOPER_ID_CERT_PASSWORD", "DEVELOPER_ID_IDENTITY", "ASC_KEY_P8",
                 "ASC_KEY_ID", "ASC_ISSUER_ID"]
        loop = body.split("for name in ", 1)[1].split(";", 1)[0].split()
        self.assertEqual(loop, order)

    def test_write_permission_only_on_publish(self):
        for name, lines in self.jobs.items():
            self.assertEqual("contents: write" in "\n".join(lines), name == "publish-assets", name)
        self.assertIn("!inputs.dry_run", "\n".join(self.jobs["publish-assets"]))

    def test_markers(self):
        for marker in ("check-secrets", "linux", "windows", "macos", "upload"):
            for state in ("start", "done", "fail"):
                self.assertIn(f"::release-step {marker} {state}", self.text)


@unittest.skipIf(
    sys.platform == "win32",
    "release-mac-local.sh is a macOS release fallback (gh, package-mac.sh); "
    "Windows bash resolves to the WSL stub. Runs on macOS and Linux.",
)
class LocalMacReleaseTest(unittest.TestCase):
    """scripts/release-mac-local.sh with a fake gh and a stub package script."""

    FAKE_GH = """#!/bin/bash
echo "$*" >> "$FAKE_LOG"
case "$2" in
  view)
    case "$*" in
      *isDraft*) [ -n "${FAKE_DRAFT:-}" ] || exit 1; echo "$FAKE_DRAFT" ;;
      *.assets[].name*) printf '%s' "${FAKE_NAMES:-}" ;;
      *assets*) printf '%s' "${FAKE_ASSETS:-}" ;;
    esac ;;
  download) while [ $# -gt 0 ]; do [ "$1" = --dir ] && d=$2; shift; done
            printf '%s' "$FAKE_PRIOR" > "$d/SHA256SUMS" ;;
  upload) cp "$4" "$5" "$FAKE_UPLOAD" ;;
esac
"""
    STUB = """#!/bin/bash
echo "notarize=$KEYLAPSE_NOTARIZE" >> "$FAKE_LOG"
mkdir -p build/mac-release
printf 'dmg-bytes' > "build/mac-release/Keylapse-1.2.3-7-arm64.dmg"
"""

    def setUp(self):
        import os, shutil
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name) / "repo"
        root = Path(__file__).resolve().parent.parent
        (self.root / "scripts").mkdir(parents=True)
        (self.root / "packaging").mkdir()
        (self.root / "VERSION").write_text("1.2.3\n")
        (self.root / "BUILD_NUMBER").write_text("7\n")
        shutil.copy(root / "scripts" / "release-mac-local.sh", self.root / "scripts")
        shutil.copy(root / "packaging" / "checksums.py", self.root / "packaging")
        (self.root / "scripts" / "package-mac.sh").write_text(self.STUB)
        (self.root / "scripts" / "package-mac.sh").chmod(0o755)
        self.bin = Path(self.tmp.name) / "bin"
        self.bin.mkdir()
        (self.bin / "gh").write_text(self.FAKE_GH)
        (self.bin / "gh").chmod(0o755)
        self.log = Path(self.tmp.name) / "log"
        self.log.write_text("")
        self.up = Path(self.tmp.name) / "up"
        self.up.mkdir()
        self.env = {**os.environ, "PATH": f"{self.bin}:{os.environ['PATH']}", "FAKE_LOG": str(self.log),
                    "FAKE_UPLOAD": str(self.up), "FAKE_DRAFT": "true",
                    "FAKE_ASSETS": "Keylapse-1.2.3-7-arm64.dmg 9\nSHA256SUMS 100\n",
                    "KEYLAPSE_SIGN_IDENTITY": "id", "KEYLAPSE_NOTARY_PROFILE": "prof"}

    def run_script(self, *args, **env):
        e = {**self.env, **env}
        e = {k: v for k, v in e.items() if v is not None}
        args = args or ("1.2.3", "7", "v1.2.3-7")
        return subprocess.run(["bash", str(self.root / "scripts" / "release-mac-local.sh"), *args],
                              capture_output=True, text=True, env=e)

    def assert_failed_early(self, r):
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("::release-step macos-local start", r.stdout)
        self.assertIn("::release-step macos-local fail", r.stdout)
        self.assertNotIn("notarize=", self.log.read_text())

    def test_missing_draft(self):
        r = self.run_script(FAKE_DRAFT="")
        self.assert_failed_early(r)
        self.assertNotIn("upload", self.log.read_text())

    def test_not_a_draft(self):
        self.assert_failed_early(self.run_script(FAKE_DRAFT="false"))

    def test_mismatches(self):
        self.assert_failed_early(self.run_script("1.2.4", "7", "v1.2.4-7"))
        self.assert_failed_early(self.run_script("1.2.3", "8", "v1.2.3-8"))
        self.assert_failed_early(self.run_script("1.2.3", "7", "v1.2.3-8"))
        self.assert_failed_early(self.run_script("1.2.3", "7"))

    def test_identity_or_profile_unset(self):
        self.assert_failed_early(self.run_script(KEYLAPSE_SIGN_IDENTITY=None))
        self.assert_failed_early(self.run_script(KEYLAPSE_NOTARY_PROFILE=None))

    def test_asset_list_lacks_dmg(self):
        r = self.run_script(FAKE_ASSETS="SHA256SUMS 100\n")
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("::release-step macos-local fail", r.stdout)

    def test_wrong_size(self):
        r = self.run_script(FAKE_ASSETS="Keylapse-1.2.3-7-arm64.dmg 5\nSHA256SUMS 100\n")
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("::release-step macos-local fail", r.stdout)

    def test_normal_run(self):
        r = self.run_script()
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn("::release-step macos-local done", r.stdout)
        log = self.log.read_text()
        self.assertIn("notarize=1", log)
        self.assertIn("--clobber", log)
        for word in ("create", "edit", "publish", "draft=false"):
            self.assertNotIn(word, log)
        self.assertTrue((self.up / "Keylapse-1.2.3-7-arm64.dmg").is_file())
        self.assertIn("Keylapse-1.2.3-7-arm64.dmg", (self.up / "SHA256SUMS").read_text())

    def test_other_packages_keep_their_lines(self):
        prior = f"{'a' * 64}  keylapse_1.2.3-7_amd64.deb\n{'b' * 64}  Keylapse-1.2.3.msi\n{'c' * 64}  Keylapse-1.2.3-7-arm64.dmg\n"
        r = self.run_script(FAKE_NAMES="SHA256SUMS\n", FAKE_PRIOR=prior)
        self.assertEqual(r.returncode, 0, r.stderr)
        lines = (self.up / "SHA256SUMS").read_text().splitlines()
        self.assertEqual(len(lines), 3)
        self.assertIn(f"{'a' * 64}  keylapse_1.2.3-7_amd64.deb", lines)
        self.assertIn(f"{'b' * 64}  Keylapse-1.2.3.msi", lines)
        self.assertNotIn("c" * 64, "".join(lines))


if __name__ == "__main__":
    unittest.main()
