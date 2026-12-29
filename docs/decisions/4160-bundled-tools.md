# 4160 — Native tool distributions

[DESIGN] Follow [the owner's distribution decision](../legal/bundling.md). Build only the current host's target from the source archives in `packaging/tools.toml`. The Mac and Windows packages include private Perl. Linux needs `/usr/bin/perl`. RawTherapee stays external.

Set `KEYLAPSE_FFMPEG`, `KEYLAPSE_FFPROBE`, `KEYLAPSE_EXIFTOOL` or `KEYLAPSE_RAWTHERAPEE` to a program or containing directory. Existing but broken explicit programs remain visible. Otherwise try Compose resources (CLI sibling of `lib`), then PATH and the usual directories. The app's Help → About Keylapse and CLI doctor show the chosen path, source and version.

## Package and verify

Use a JDK 21 matching the target, Python 3.12+ (`KEYLAPSE_PYTHON` defaults to `python3`), Bash, C/C++ toolchain, Make, CMake, Ninja and pkg-config. Windows needs the MSYS2 MinGW64 environment with both MSYS make and mingw32-make. See the native CI job for setup.

1. Run `./gradlew :app:createDistributable :cli:installDist -Pkeylapse.bundleTools`. Without that property `installDist` is a development install: it compiles nothing native and uses the system's tools. `distZip` and `distTar` always bundle. The release-only `bundleTools` task verifies every archive, including cache hits under `build/tool-cache`. With `--offline` missing archives fail. Remove a corrupt cache file before retrying. The JDK-only development workflow uses `:app:run`, `:cli:run`, `:cli:installDist` and `./scripts/test.sh`.
2. Run `python3 -B packaging/smoke.py` and `./gradlew :video:testBundledVideo`. Check both images before signing or building installers. Smoke tests relocate tools, exclude host programs from PATH, inspect native dependencies and licences, and read back generated TIFF dimensions and depth. Video tests select the actual app image pair.
3. For public releases set `KEYLAPSE_JDK_SOURCE` to the vendor's complete corresponding source archive and `KEYLAPSE_JDK_SOURCE_SHA256` to its independently verified digest before building. Compare the vendor and runtime version in SOURCES.txt with that archive. CI builds without these inputs are verification images only. Do not publish them.
4. Publish the entire per-target `build/native-tools/sources` directory beside the binaries, including SOURCES.txt, the pinned upstream sources, JDK source, recipes and launcher. Include the Keylapse source for the same commit. Identify these assets as corresponding source in release notes and retain them for the lifetime of the binary release. CI artifacts alone expire and do not fulfil the offer.

On macOS the build puts Apple's tools first on PATH and targets macOS 14, whatever the build machine runs; the smoke test checks both FFmpeg programs' minimum version. On Linux, FFmpeg links dynamically only to glibc (including `libmvec`), `libgcc_s` and `libstdc++`, and the smoke test refuses anything else.

[TESTED: Apple M5 Ultra, macOS 27.2, 2026-12-28] The macOS native build, its smoke test and the bundled video test pass.

[TESTED] 2026-12-29, commit 6914f81, GitHub's `ubuntu-24.04` and `windows-2022` x86_64 runners, [Package run 52558728177](https://github.com/brianm998/keylapse/actions/runs/52558728177): the native tools build and pass `packaging/smoke.py`, on Windows including ExifTool on the bundled Perl. [UNTESTED] Installer signing and release asset hosting need release-runner evidence.
