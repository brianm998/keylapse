# Spike ADOBE-1: exposure precision and DNG sources (Mac)

Delivers STARTUP.md Milestone 2, `ADOBE-1`. Open facts: [technical-guide.md](../technical-guide.md) section 4.

## Status: measurements NOT yet taken

The task needs real raws, and the folder holding them was not given to the pipeline. So no measurement was made and **no label in the guide was changed**. Everything below the table of questions is [UNTESTED] until the owner runs the scripts and fills in the results.

Photoshop is not driven by the pipeline: it appears on screen, and the owner's rule is that automated work must not. The owner runs that part.

## Machine and versions (seen, not yet used for a measurement)

| Item | Value |
|---|---|
| Machine | coordinator Mac, Apple silicon, macOS 27.2 (Darwin 27.2.0) |
| Adobe DNG Converter | 18.6 (2698) |
| Photoshop | 2026 (build not recorded) |
| ExifTool | 13.68 |
| DNG Converter licence summary | exists: [docs/legal/dng-converter.md](../legal/dng-converter.md). The owner's decision is pending, so DNG Converter is tested, as the task allows when no decision against it exists. |

## How to run

1. Copy nothing into the repository. Pick a scratch folder outside it.
2. DNG Converter part (no window opens):
   `scripts/spikes/adobe/dng-converter.sh RAW_FOLDER SCRATCH NAME.ARW` (the raw folder is only read; the raw is copied). Output: `SCRATCH/report.txt`.
3. Photoshop part (owner, on screen): for each case folder in `SCRATCH` (`exp-pv11.0-0.50`, `exp-pv11.0-0.503`, `exp-pv11.0-0.51`, same for `15.4`, then `bom-yes`, `bom-no`, and the `dng-*` folders), write `jobs.txt` beside `photoshop-render.jsx` with `INPUT<TAB>OUTPUT.tif` lines, run the `osascript` line in the script's header, then compare the TIFFs with `compare_pixels.py` after converting to BMP, or by `md5`. Input is the raw for `exp-*` and `bom-*` (sidecar beside it) and the DNG for `dng-*`.
4. Fill in the results below, with the Photoshop and Camera Raw versions.

## Questions and results

| Question | DNG Converter | Photoshop |
|---|---|---|
| Do 0.50, 0.503, 0.51 give different pixels? | [UNTESTED] | [UNTESTED] |
| Is the preview rebuilt after XMP embedded in a DNG changes? | [UNTESTED] | n/a |
| Is a sidecar beside a DNG used? | [UNTESTED] | [UNTESTED] |
| Which process version for the installed releases? Does 11.0 still work? | [UNTESTED] | [UNTESTED] |
| Is the byte-order mark in `begin` needed? | [UNTESTED] | [UNTESTED] |

## Guide labels to change after the run

- Guide section 4, "Whether more than two exposure decimals are honoured is [UNTESTED]".
- Guide, "DNG source files": the preview rebuild and the sidecar beside a DNG.
- Guide, "XMP sidecar": the byte-order mark; and "Only `11.0` was tested" for the process version.

## Known limits of the scripts

- Previews are compared as JPEG decoded to BMP, so differences smaller than JPEG quantisation can hide. For the final answer, also compare Photoshop's 16-bit TIFFs.
- `dng-converter.sh` uses the first process-version pair `11.0` and `15.4`. Replace `15.4` with the Camera Raw version's own process version if the measurements show it differs.

## Photoshop acceptance check: scratch image (task 4686)

[TESTED, docs/results/milestone-2.md, 2026-12-29, Photoshop 27.11.0, macOS 27.2] `open (POSIX file ...)` inside `tell application id` failed with error 1230 (File/Folder expected) in the check's own preparation step, so Photoshop finals were never tried: they are [UNTESTED], not failed.
[UNTESTED] The check now makes the file an alias first (`set f to (POSIX file (item 1 of argv)) as alias`, then `open f`). A failure in this step is recorded as "not run" with the step named. The owner reruns `./scripts/real-checks.sh --photoshop`.
