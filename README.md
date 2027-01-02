# Keylapse

Keylapse keyframes raw development settings across a timelapse sequence and renders high-quality video. It drives raw engines you already have, instead of developing raw files itself, and never writes to your photo folder.

**Status:** The desktop app and command-line tool are in development. Start with the [desktop user guide](docs/user-guide.md). See [STARTUP.md](STARTUP.md) for the plan and [docs/technical-guide.md](docs/technical-guide.md) for the technical detail.

## Requirements

- macOS 14 or later on Apple silicon, Linux, or Windows (Intel Macs are not supported)
- JDK 21 (on a Mac, an Apple silicon build)
- RawTherapee or a supported Adobe engine to render real frames
- ExifTool and FFmpeg for development runs. Native packages include both and ffprobe. Linux packages require system Perl.

**Help → About Keylapse** and `keylapse doctor` show the selected programs. Set `KEYLAPSE_FFMPEG`, `KEYLAPSE_FFPROBE` or `KEYLAPSE_EXIFTOOL` to an executable or its directory to override the bundled copy. See [native packaging](docs/decisions/4160-bundled-tools.md) for build prerequisites.

On a Mac:

```bash
brew install openjdk@21 ffmpeg exiftool
```

Install RawTherapee from [rawtherapee.com](https://www.rawtherapee.com/downloads/).

## Start the desktop app

From the repository root with JDK 21, run `./gradlew :app:run` on macOS or Linux, or `.\gradlew.bat :app:run` in Windows PowerShell. Check the tools in the first-run guide, then choose **Open folder…** or drop a folder of raws onto the window. Choose an export folder outside the photo folder.

## Command-line tools

```bash
./cli/build/install/keylapse/bin/keylapse doctor
./cli/build/install/keylapse/bin/keylapse render "$FOLDER" --out ~/Movies/test.mov --frames 1-100 --fps 24 \
  --keyframe "1:exposure=0,temperature=5200" \
  --keyframe "100:exposure=1,temperature=4200"
```

(`./gradlew :cli:installDist` builds the `keylapse` launcher. It uses the ExifTool and FFmpeg installed on your system.)

- `doctor` lists each tool's path and version and says what is missing.
- `render` renders the raw files directly in `<folder>` to one `.mov`. Choose `--format prores-422-hq` (default), `prores-4444` or `hevc` (10-bit libx265 via a temporary 4444 master). Use `--width 1920` or another even width to scale proportionally. Frame numbers start at 1, in the order of capture time, then file name. `--frames` and `--fps` default to the whole sequence and 24. `--keyframe "FRAME:control=value,..."` can be repeated; the controls are `exposure`, `temperature` (kelvin) and `tint`, and decimals use a dot. `--work-dir` chooses the working folder. `--engine rawtherapee|adobe` overrides the default engine (RawTherapee unless DNG Converter and a Photoshop that passed its check are both there); the engine, version and final bit depth are printed before rendering. Adobe without Photoshop gives an "8-bit final". `--finals photoshop|lightroom` names the program that makes the Adobe finals; Lightroom Classic is experimental, Mac only, and must be closed first. `--photo-format tiff16|tiff8|jpeg` chooses the format of the developed photos (not the video codec, which is `--format`): `tiff16` by default, `tiff8` when the engine cannot make 16-bit; an engine that cannot make the chosen format is an input error naming the formats it can. 8-bit photos can show banding in skies and are never called 16-bit.
- `verify <folder>` runs the engine checks on request and stores the result.
- `corpus list|add-case|activate|deactivate|remove|fetch|sync` manages the test corpus: see the user guide. `remove` shows what it deletes, says it cannot be undone and asks first (`--yes` when there is no terminal).
- Bad ranges, unknown controls, values outside the engine's range and repeated keyframes are refused before anything renders. `--out` must be a new `.mov` file, and neither it nor the working folder may be inside the source folder.
- The first time an engine version is used, `render` runs the 16-bit and settings checks on your frames (the first, middle and last of the render, until one has mid-tones) and remembers the result; if they fail it stops and explains.
- Exit codes: 0 done, 1 failed, 2 bad input, 3 incomplete (some frames or files are missing; the problems are listed), 130 cancelled with Ctrl-C.

## Build and test

```bash
./scripts/test.sh
```

On Windows, run it from Git Bash. The script finds a JDK 21, then runs Gradle's `check` task. It uses the committed Gradle wrapper, so no Gradle install is needed. Set `KEYLAPSE_JAVA_HOME` to choose a specific JDK. GitHub Actions (`.github/workflows/ci.yml`) runs the same script on Linux and Windows for pushes to `develop` and for pull requests, and checks the native tools and the app image there. On a Mac, MASON runs the script for every task and landing, and the native tools checks (`scripts/native-bundle.sh`) for changes that can affect them. For a clean-machine check, start the CI workflow by hand (**Run workflow**, or `gh workflow run ci.yml --ref <branch>`): only that run has macOS legs.

With `make` and Bash you can use short names for the same work:

- `make develop` (the default) compiles every module and its tests. It does not package anything or download tools.
- `make run` builds what changed and starts the desktop app.
- `make release` builds the macOS `.dmg` in `build/mac-release`. It needs an Apple silicon Mac and is unsigned by default; see [docs/release/macos.md](docs/release/macos.md).
- `make clean` deletes the modules' and root `build` output, including the downloaded packaging tools.

Without `make`, use `./gradlew` (`gradlew.bat` on Windows) directly, for example `./gradlew classes testClasses`, `./gradlew :app:run` and `./gradlew clean`.

Tests on real raws need `KEYLAPSE_TEST_SEQUENCE` set to a folder of raw frames. Don't commit raw photos: their metadata can reveal locations and serial numbers.

## Licence

GPL-3.0. See [LICENSE](LICENSE).

Keylapse is an independent project, not affiliated with or endorsed by Adobe, RawTherapee or LRTimelapse.
