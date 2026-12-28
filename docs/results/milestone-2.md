# Milestone 2 acceptance (real runs)

Written by `scripts/real-checks.sh`; do not edit by hand. Each row is passed, failed or not run, with the versions and the date of that run.
A row that was not run says why. Nothing here is a claim beyond what the row's detail records.

Machine: Mac17,15, macOS 27.2, aarch64, JDK 21.0.13.1

| Criterion | Result | Versions | Date | Detail |
|---|---|---|---|---|
| Every row of the default-engine table is tested, and Linux always defaults to RawTherapee (fakes) | **not run** |  | 2026-12-28 | Not run: scripts/real-checks.sh was started without the unit suite. |
| The Windows spike says, with evidence, whether each Adobe program can be driven there | **not run** |  | 2026-12-28 | Not run: needs a Windows machine; see docs/spikes/adobe-windows.md. Adobe is not offered on Windows until proven. |
| 500 DNG Converter previews render in chunks, with time recorded | **not run** | DNG Converter 19.1 (2837), ExifTool 13.68 | 2026-12-28 | Not run: no raw files in the sequence folder |
| A damaged raw copy is caught although the converter exits with code 0 | **not run** | DNG Converter 19.1 (2837), ExifTool 13.68 | 2026-12-28 | Not run: no raw files in the sequence folder |
| A simulated hang recovers | **not run** | DNG Converter 19.1 (2837), ExifTool 13.68 | 2026-12-28 | Not run: no raw files in the sequence folder |
| Photoshop finals pass the bit-depth check | **not run** | Photoshop 27.11.0, DNG Converter 19.1 (2837), ExifTool 13.68, FFmpeg 9.1 | 2026-12-28 | Not run: Photoshop is brought onto the screen by this check; run scripts/real-checks.sh --photoshop at a time that suits the owner |
| Photoshop finals pass the settings check | **not run** | Photoshop 27.11.0, DNG Converter 19.1 (2837), ExifTool 13.68, FFmpeg 9.1 | 2026-12-28 | Not run: Photoshop is brought onto the screen by this check; run scripts/real-checks.sh --photoshop at a time that suits the owner |
| Photoshop finals match DNG Converter previews within the limits in guide 8.3 | **not run** | Photoshop 27.11.0, DNG Converter 19.1 (2837), ExifTool 13.68, FFmpeg 9.1 | 2026-12-28 | Not run: Photoshop is brought onto the screen by this check; run scripts/real-checks.sh --photoshop at a time that suits the owner |
| Frames 1 to 25 render through Photoshop into a valid ProRes file | **not run** | Photoshop 27.11.0, DNG Converter 19.1 (2837), ExifTool 13.68, FFmpeg 9.1 | 2026-12-28 | Not run: Photoshop is brought onto the screen by this check; run scripts/real-checks.sh --photoshop at a time that suits the owner |
| A document opened in Photoshop beforehand is still open and unchanged afterwards | **not run** | Photoshop 27.11.0, DNG Converter 19.1 (2837), ExifTool 13.68, FFmpeg 9.1 | 2026-12-28 | Not run: Photoshop is brought onto the screen by this check; run scripts/real-checks.sh --photoshop at a time that suits the owner |
| With automation permission refused, the guidance appears | **not run** | Photoshop 27.11.0 | 2026-12-28 | Not run: an owner step: revoke Automation for the terminal, then run scripts/real-checks.sh --refused (nothing was changed on the owner's settings) |
| A regression test catches the CameraRAWSettingsType.CAMERA mistake (fakes) | **not run** |  | 2026-12-28 | Not run: scripts/real-checks.sh was started without the unit suite. |
| Unknown XMP elements survive a round trip (fakes and files) | **not run** |  | 2026-12-28 | Not run: scripts/real-checks.sh was started without the unit suite. |
| Each exposed slider is confirmed on real renders to change the render | **not run** |  | 2026-12-28 | Not run: the slider check (SliderCheck) is tested with fakes only; no step here renders each slider on real files. |
| Without Photoshop, the tool labels Adobe output "8-bit final" (fakes) | **not run** |  | 2026-12-28 | Not run: scripts/real-checks.sh was started without the unit suite. |
| A changed engine version triggers a warning, and versions never mix within one render (fakes) | **not run** |  | 2026-12-28 | Not run: scripts/real-checks.sh was started without the unit suite. |
| RawTherapee passes the same bit-depth, settings and preview-match checks on real files | **not run** | RawTherapee not found | 2026-12-28 | Not run: RawTherapee was not found |
| The source folder is identical before and after (names, sizes, times, SHA-256) | **not run** |  | 2026-12-28 | Not run: the sequence folder holds no files, so there is nothing to compare |

Totals: 0 passed, 0 failed, 18 not run.
