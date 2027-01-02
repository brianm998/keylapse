# Release checklist for the first public release

Delivers STARTUP.md Milestone 5 and the project-wide acceptance criteria. Written 2026-12-28 from the files in `docs/results` and `docs/legal`; no long run was repeated.

## Verdict

**The release is NOT ready.** These items are open: the hand trials on Linux, Windows, a clean Apple silicon Mac and macOS 14 (section 3); the signed and notarized macOS build; the name check; the camera results for Canon, Nikon, Fujifilm and DNG; and the real-Photoshop checks. Nothing is tagged, published or announced. Nothing may be until every "open" below has evidence.

Labels: [TESTED], [DOCUMENTED], [DESIGN], [UNTESTED] as in AGENTS.md. "open" means no evidence yet.

## 1. Milestone 5 criteria

| Criterion | Status | Evidence |
|---|---|---|
| The owner has the results of the name check and confirms the name | **open** | `docs/legal/name-check.md`: no searches were run ([UNTESTED]). The owner's confirmation of the name is not recorded; STARTUP.md D1 only says the owner accepted the risk for now. |
| FFmpeg and ExifTool are bundled, with the licence check done and notices included | **partly: decided, bundling built, hand check open** | Owner's decision on 2026-12-28 recorded in `docs/legal/bundling.md` section 8 [DOCUMENTED] (GPLv3 FFmpeg with libx265, ProRes 422 HQ and 4444, no H.264, Perl bundled on macOS and Windows, system Perl on Linux). Notices: `keylapse.notices` build plugin and `docs/decisions/4160-bundled-tools.md`. Patent clearance is not asserted. A lawyer's review is not recorded. Bundled tools in installed packages: see trials. |
| Linux and Windows packages are built in CI, and each has been installed and used by hand to render a sequence | **open** | `.github/workflows/package.yml` builds both and smoke-tests them on clean runners ([DESIGN]; no run is recorded here). Hand trials: section 3, all blank. |
| A signed and notarized macOS build installs, gets its permissions and renders on a clean Apple silicon Mac, and is tested on macOS 14 | **open** | `docs/release/macos.md`: unsigned build and checks [TESTED]; signing, notarization, stapling and `spctl` [UNTESTED] (no Developer ID certificate yet). A full unsigned build with the real FFmpeg passes on the default Mac [TESTED: macOS 27.2]. |
| A results table covers every engine with raws from Canon, Nikon, Sony, Fujifilm and one DNG source | **open** | `docs/results/cameras.md`: every row "not tested" [UNTESTED]. A Sony A9 and a Sony FX3 sequence were used in milestones 1 and 4 with RawTherapee 5.13 [TESTED], but not through the camera matrix. No Adobe row was run. |
| A sequence of 1,000 frames or more finishes without intervention, with time, memory and disk use recorded | **met, with a note** | `docs/results/endurance.md` [TESTED] on an Apple M5 Ultra Mac, macOS 27.2: 1,000 frames of 6016 x 4016, ProRes 422 HQ, 65 min 57 s, peak Keylapse RSS 2.07 GB, peak disk 22.6 GB. Both movies decoded to 1,000 frames. Note: that run used 0.1.0-SNAPSHOT and RawTherapee only, and one process was deliberately stopped and restarted. |
| A first-run guide explains installing engines, permissions, and what 8-bit and 16-bit finals mean | **met** | `docs/user-guide.md`, "Set up a raw engine" [DESIGN]; the in-app guide uses `FirstRun.properties`. Read by a person: **open**. |

## 2. Project-wide criteria

| Criterion | Status | Evidence |
|---|---|---|
| Nothing in the source folder is ever created, changed or deleted | **partly** | [TESTED] by source-tree snapshots (names, sizes, times, SHA-256) in `docs/results/endurance.md` and `milestone-3.md` (generated raws). Milestone 2 row not run: no raws in its folder. Not yet checked on Linux, Windows or the other Macs: section 3. |
| No frame is reported as rendered unless its file exists, opens and has the expected size | **met in tests** | Unit tests and the 1,000-frame run with independent ffprobe frame counts [TESTED] (`endurance.md`). |
| No engine is described as 16-bit until it has passed the check on that machine and version | **partly** | RawTherapee 5.13 passed on the default Mac (`endurance.md` preflight) [TESTED]. Photoshop: all milestone 2 rows "not run" [UNTESTED]; Adobe is labelled "8-bit final" without Photoshop (fakes only). |
| Finals always come from the raws, never from preview pixels | **met in design** | [DESIGN] `docs/technical-guide.md` section 8; 1,000-frame run produced finals from raws [TESTED]. |
| Lightroom Classic finals may be released | **open** | Needs the owner's decision in `docs/legal/lightroom-sdk.md`, one real export from the app, and Gate B of `docs/plans/lightroom-finals.md` before the "experimental" label goes. |
| `core` has no I/O | **checked below** | See section 5. Enforced by `./scripts/test.sh` if a test or lint covers it; confirm there. |
| No raw photos, tokens or personal paths are committed | **no finding in this scan** | Section 5. Details go to the owner in the report. |
| `./scripts/test.sh` passes before merging to `develop` | **open for the release head** | Last recorded full run: 363 passes, 9 skips, 0 failures on 2026-12-28 (`milestone-3.md`). Re-run on the release head. |

## 3. Hand trials

Each trial uses a packaged build from the **Package** workflow (or the signed dmg), not a source checkout. Use a folder of at least 30 raws that you can copy; keep an untouched copy elsewhere. Fill in the record at the end of each trial. Leave blank until a person has done it.

Steps common to all (the "check" steps):

1. **Install** as the platform notes say. Note any warning.
2. **First run.** Start Keylapse, open the first-run guide, check that FFmpeg, ffprobe and ExifTool show as found (also `keylapse doctor`), and that RawTherapee is found.
3. **Snapshot the source folder:** list names, sizes and times, and a SHA-256 of every file (commands below).
4. **Render** frames 1 to 30 of the sequence, 24 fps, with exposure 0 at frame 1 and +1 at frame 30, to a new `.mov` outside the source folder.
5. **Check the video:** it exists, opens in a player, has 30 frames and the expected size, is about 1.25 seconds long, and brightens steadily with no jumps. `ffprobe -v error -count_frames -select_streams v:0 -show_entries stream=nb_read_frames,width,height,pix_fmt -of default=nw=1 <movie>`.
6. **Check the source folder is unchanged:** repeat the snapshot and compare. No file may be added, changed or removed.

### 3.1 Linux (x86_64)

- Install: `sudo apt install ./keylapse_*.deb` (or unpack the tar.gz); install RawTherapee from the distribution.
- Snapshot: `cd <folder> && find . -type f -printf '%P %s %T@\n' | sort > /tmp/before.txt; sha256sum * >> /tmp/before.txt` (repeat to `after.txt`, then `diff`).
- Render: `keylapse render <folder> --frames 1-30 --fps 24 --out ~/test.mov --keyframe "1:exposure=0" --keyframe "30:exposure=1"`, and again once through the app.

| System (distribution, version) | Keylapse version | Date | Tester | Install | First run | Render | Video | Source unchanged | Result |
|---|---|---|---|---|---|---|---|---|---|
| | | | | | | | | | |

### 3.2 Windows (x86_64)

- Install: run the `.msi`. Expect the SmartScreen warning for the unsigned installer and write down its exact words ([UNTESTED] in the user guide). Install RawTherapee and put `rawtherapee-cli.exe` on PATH.
- Snapshot (PowerShell): `Get-ChildItem <folder> -File | Get-FileHash | Select Hash,Path > before.txt`, plus `Get-ChildItem <folder> -File | Select Name,Length,LastWriteTimeUtc`; repeat after, compare.
- Render with `keylapse.cmd` in `app\resources\cli` and once through the app.

| System (Windows version) | Keylapse version | Date | Tester | Install | First run | Render | Video | Source unchanged | Result |
|---|---|---|---|---|---|---|---|---|---|
| | | | | | | | | | |

### 3.3 Clean Apple silicon Mac (no developer tools, never ran Keylapse)

Follow trial A in `docs/release/macos.md`, with the common steps above: dmg opens without a Gatekeeper block; `spctl --assess --type execute --verbose=2 /Applications/Keylapse.app` says "accepted, source=Notarized Developer ID"; on first use of Photoshop the Automation prompt appears and can be allowed. Snapshot: `find <folder> -type f -exec stat -f '%N %z %m' {} + | sort > before.txt; shasum -a 256 <folder>/* >> before.txt`.

| System (macOS version, chip) | Keylapse version | Date | Tester | Install | First run | Render | Video | Source unchanged | Result |
|---|---|---|---|---|---|---|---|---|---|
| | | | | | | | | | |

### 3.4 macOS 14

Repeat 3.3 on a Mac running macOS 14 (trial B in `docs/release/macos.md`).

| System (macOS version, chip) | Keylapse version | Date | Tester | Install | First run | Render | Video | Source unchanged | Result |
|---|---|---|---|---|---|---|---|---|---|
| | | | | | | | | | |

### 3.5 Import from a card

[UNTESTED] On macOS, Linux and Windows: import a real camera card with **Import from card…**. Compare the checksum of every copied photo with the card's original, confirm the card is unchanged (names, sizes, times), and confirm the new sequence opens with its frames in capture order. Repeat with a cancelled import: nothing opens and the dialog says the card is still needed.

| System | Keylapse version | Date | Tester | Checksums equal | Card unchanged | Sequence opened | Result |
|---|---|---|---|---|---|---|---|
| | | | | | | | |

## 4. Owner decisions

| Decision | Status | Record |
|---|---|---|
| Name "Keylapse" confirmed after the name check | **open** | `docs/legal/name-check.md` has no search results. When the searches are run and the owner confirms, record the date and words here and in that file. |
| Bundling (FFmpeg with libx265, ExifTool, Perl, Java; ProRes; no H.264) | **recorded** | Approved 2026-12-28, task #4400: `docs/legal/bundling.md` section 8. |
| Developer ID certificate and notary profile for the macOS build | **open** | Needed for the signed build; notarizing sends the build to Apple, so the owner must agree. |
| Windows installer left unsigned | **open** | The user guide says it is unsigned. Owner to confirm. |

## 5. Repository scan

Done 2026-12-28 on every branch of this repository, including history, for: raw and image file types, video, key and certificate files, token patterns (GitHub, cloud, chat and API keys, private-key headers), personal paths (`/Users/<name>`, `/home/<name>`, `/Volumes/<name>`, Windows user folders), and photo metadata fields (GPS, serial numbers, owner names).

Public result: **no finding of a kind that needs action.** Tracked files other than the project's own artwork and generated design images are text, scripts and small icons. The paths found are invented placeholders used by tests. Details for the owner, including what the history reveals about authorship, are in the task report, not in this file. Repeat the scan on the release head, and before any tag.

## 6. Documents

| Item | Status |
|---|---|
| README | Status line says "in development"; the requirements, commands and licence are current. Change the status only when the release is ready. |
| User guide | Install, engines, permissions and 8/16-bit are covered. Windows SmartScreen wording [UNTESTED]. |
| Version number | 1.0.0 in `VERSION` (build number in `BUILD_NUMBER`), read by the installers and by `keylapse --version`; endurance results were measured on 0.1.0-SNAPSHOT. |
| Changelog | `CHANGELOG.md`, 1.0.0 marked "not released". |
| Evidence labels | Match the results above: nothing was upgraded to [TESTED] without a result file. STARTUP.md D1 still says the name check has not been done, which is true. |
