# Keylapse

Keylapse keyframes raw development settings across a timelapse sequence and renders high-quality video. It drives raw engines you already have, instead of developing raw files itself, and never writes to your photo folder.

**Status:** just started. There is no working application yet. The first version will be a command-line tool that uses RawTherapee; a desktop app, Adobe engines and deflicker follow. See [STARTUP.md](STARTUP.md) for the plan and [docs/technical-guide.md](docs/technical-guide.md) for the technical detail.

## Requirements

- macOS 14 or later on Apple silicon, Linux, or Windows (Intel Macs are not supported)
- JDK 21 (on a Mac, an Apple silicon build)
- RawTherapee, ExifTool and FFmpeg, to render real frames

On a Mac:

```bash
brew install openjdk@21 ffmpeg exiftool
```

Install RawTherapee from [rawtherapee.com](https://www.rawtherapee.com/downloads/).

## Build and test

```bash
./scripts/test.sh
```

On Windows, run it from Git Bash. The script finds a JDK 21, then runs Gradle's `check` task. It uses the committed Gradle wrapper, so no Gradle install is needed. Set `KEYLAPSE_JAVA_HOME` to choose a specific JDK. GitHub Actions (`.github/workflows/ci.yml`) runs the same script on macOS (Apple silicon), Linux and Windows for pushes to `develop` and for pull requests.

Tests on real raws need `KEYLAPSE_TEST_SEQUENCE` set to a folder of raw frames. Don't commit raw photos: their metadata can reveal locations and serial numbers.

## Licence

GPL-3.0. See [LICENSE](LICENSE).

Keylapse is an independent project, not affiliated with or endorsed by Adobe, RawTherapee or LRTimelapse.
