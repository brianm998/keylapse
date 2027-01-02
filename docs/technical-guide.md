# Keylapse technical guide

Condensed from the owner's feasibility guide of December 27, 2026. Labels: **[TESTED]**, **[DOCUMENTED]**, **[DESIGN]**, **[UNTESTED]**, as defined in [STARTUP.md](../STARTUP.md). Keep them when copying facts into tickets.

## 1. Default engine

| Installed | Default | Previews | Finals |
| --- | --- | --- | --- |
| DNG Converter and a working Photoshop | Adobe | DNG Converter, 8-bit | Photoshop, 16-bit |
| Lightroom Classic too (Mac only) | Changes no default; offered for the finals in the Export dialog and with `--finals lightroom` | DNG Converter, 8-bit | Lightroom, 16-bit |
| No working Photoshop | RawTherapee | RawTherapee, 8-bit | RawTherapee, 16-bit |
| DNG Converter only | Offered, never the default if RawTherapee is available | DNG Converter, 8-bit | 8-bit, clearly labelled |

### Feasibility results [TESTED]

Mac: M5 Ultra, macOS 27.2, DNG Converter 18.6, Photoshop 27.11. Cloud: 2 CPU cores, Ubuntu 24.04, RawTherapee 5.10, darktable 4.6.1, FFmpeg 6.1.1, ExifTool 12.76. Images: one 12 MP Sony A7S II night ARW, and synthetic gradient DNGs. Speeds on the two machines are not comparable.

| Engine | Applies settings | Distinct levels per channel | Speed |
| --- | --- | --- | --- |
| DNG Converter | Yes, sidecar XMP | 8-bit JPEG preview only | 24 full-size previews in 1.88 s in parallel; 0.6 to 1.5 s for one |
| Photoshop | Yes, sidecar XMP and XMP embedded in a DNG | 22,387 to 26,544 (+2 EV) | About 0.4 s open plus 0.6 s save; first open 1.5 to 2.4 s |
| RawTherapee | Yes, PP3 | 17,902 to 26,680 (photo); about 35,000 (synthetic) | 2 to 3 s at 12 MP; about 4.1 s at 24 MP |
| darktable | Yes, own XMP | 32,500 to 37,500 (synthetic) | About 6.7 s at 24 MP |
| Core Image | Sliders not tested | About 6,700 | About 0.15 s at 12 MP |

- Adobe previews match Photoshop finals: at +2 EV, median difference 1 of 255, mean 1.46, 99th percentile 7.
- DNG Converter has no 16-bit route for developed images: `-jxl` still embedded an 8-bit preview, and `-l` data was identical at 0 and +2 EV.
- RawTherapee and darktable exposure is linear: +0.5 EV gave 1.414x in linear light. Adobe's is not: +2 EV brightened midtones about 5.9x rather than 4x.
- Across a gradient row, 10-bit ProRes 422 HQ held 417 luma levels, against 269 with an 8-bit step in between. 12-bit ProRes 4444 held 1,517.
- After a 6x contrast stretch into 10-bit, a 16-bit gradient filled 1,024 levels; the 8-bit version filled 45.
- Four 25-frame ProRes segments joined by stream copy were frame-for-frame identical to one 100-frame encode.

**Not tested:** other cameras; a sequence over 100 frames; RawTherapee or darktable on a Mac; Core Image sliders or shimmer; DNG sources through DNG Converter; Lightroom Classic finals beyond 100 frames, one camera and version 16.1 ([plan](plans/lightroom-finals.md)); anything driven from Kotlin.

## 2. Engine interface [DESIGN]

```kotlin
interface RawEngine {
    val id: String                       // "adobe", "rawtherapee", ...
    suspend fun detect(): Detection      // not installed / installed(version, path) / broken(reason)
    fun controls(version: String): List<ControlSpec>
    suspend fun canOpen(sample: Path): OpenResult
    suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult>
    suspend fun renderFinals(jobs: List<FrameJob>, format: PhotoFormat = TIFF16): Flow<FrameResult>
    fun supportedFormats(): Set<PhotoFormat>        // which formats renderFinals can write
    fun approximatePreview(): ApproximatePreview?   // for live sliders, optional
}

data class ControlSpec(
    val key: String,             // engine-native, e.g. "Exposure2012"
    val shared: SharedControl?,  // EXPOSURE, TEMPERATURE, TINT, or null
    val label: String,
    val min: Double, val max: Double, val default: Double, val step: Double,
    val interpolation: Interpolation  // LINEAR, MIRED, HOLD
)

data class FrameJob(val source: Path, val index: Int, val settings: Map<String, SettingValue>)

sealed interface FrameResult {
    data class Ok(val index: Int, val file: Path, val bitsVerified: Boolean) : FrameResult
    data class Failed(val index: Int, val reason: String, val retryable: Boolean) : FrameResult
}
```

- `PhotoFormat` is `TIFF16` (16 bits per sample, `.tif`), `TIFF8` (8 bits, `.tif`) or `JPEG` (8 bits, `.jpg`). An output in a different format or depth from the one asked for is rejected. Adobe supports only `TIFF16` for now and refuses the others with a non-retryable failure.
- Jobs are batches: DNG Converter and RawTherapee are faster with many files at once, and Photoshop is costly to start.
- One engine may use different programs for previews and finals, as Adobe does.
- Sliders are built from `controls()`.

### Project file and working folder [DESIGN]

- Versioned JSON with `kotlinx.serialization`: source folder, frame list with size and modified time, the active engine, one record per engine id (version, base values, keyframes, deflicker offsets and analysis), preview and export settings. Save atomically.
- Each engine has its own record (D17 in `STARTUP.md`). `Project.base`, `keyframes`, `deflicker` and `analysis` read the active engine's record; `setUpEngines` lists engines with keyframes and `viewedThrough(id)` shows the project through another set-up engine without changing the active one. Edits, deflicker runs and stale marking touch the active engine only. Switching engine starts an empty record or brings back the engine's own, including its deflicker result, not marked stale.
- A stored version that differs from the installed one after switching back shows the version notice; an unknown version (from migration) takes the installed one.
- If the installed engine version differs from the project's, warn and offer to re-render every frame.
- Implemented in the `project` module: `ProjectFile` (schema version 9, atomic save via temp file and rename, newer versions refused), `Migration` (from version 1; version 5 moved the shared base, deflicker and analysis into the record of the engine that was active, and the other engines keep their keyframes with unknown version, no deflicker and default base; version 9 adds the optional `exportFinals`, the remembered program for the finals), `WorkingFolder` (settings, previews, proxies, finals, segments, logs; refused inside the source folder, also through symlinks) and `FrameDiff` (missing, changed, new frames).
- Project files live in the app data folder under `projects`, apart from the cache. Opening a folder that has one opens it and never replaces it (docs/decisions/4147-import-project-location.md).
- Working folder: app cache folder by default, configurable. Use APFS clones (`cp -c`) on the same volume **[UNTESTED with the engines]**; otherwise copy a chunk at a time and delete it afterwards. Symlinks may work **[UNTESTED]**.

### Test corpus format [DESIGN]

Module `corpus` (depends on `core`, `project` and `process`; `app` depends on it for Export Test Data); the rules are pure logic in `core` (`core/corpus`). Nothing here is tested against real raws yet. Real raws stay in the local corpus and a private repository (D16).

- **Sequence** (versioned JSON, `formatVersion` 1; a newer or missing version is refused): `id`, neutral `label` such as `seq-24mp-01` (resolution class in the label must match the picture size; no place, date or owner), `width`, `height`, frames (name, size, SHA-256), settings per engine, cases.
- **ID**: SHA-256 over the ordered frame hashes, each followed by a newline. File names, folders and dates are not part of it, so the same photos give the same ID from any folder. A changed byte or a different order gives another ID. A stored ID that does not match the hashes is refused.
- **Settings per engine**: engine ID and version, base values, keyframes, deflicker offsets, export settings. The types are the project file's.
- **Keypoints**: frames that have a keyframe. A valid sequence has at least 2 frames and a keypoint at its first and its last frame, for every engine.
- **Case**: start keypoint, end keypoint, active or inactive. Start is not after end. The whole sequence (first to last frame) is the default case.
- **Rendering a case**: with the layers of the WHOLE sequence over the frame range. Keyframes are never cut or renumbered, because interpolation depends on the neighbouring keyframes. A case resolves to the same per-frame settings as the whole sequence does for those frames.
- **Classes**: size from the frame count (small below 100, about 20; medium 100 to 499, about 200; long 500 and more, 1000 to 2000); resolution from the picture size (12 MP below 18 MP, 24 MP below 33 MP, else 42 MP). The thresholds are chosen here.
- Hashing only reads the photos. Files are saved atomically, as the project file is.

### Private GitHub store [DESIGN]

Package `corpus/github`. Uploads a sequence to a private repository and downloads only the frames a case needs. Tested only against a loopback fake server with generated files **[TESTED: fake server, generated files, JDK 21, 2026-12-29]**. The run against the real repository **[UNTESTED]** until the real corpus is added (item 4 of the plan).

- **Repository and token**: `KEYLAPSE_CORPUS_TOKEN` and `KEYLAPSE_CORPUS_REPO` from the environment, else from `~/.config/keylapse/github.env`. The repository is `owner/name`, or a bare name resolved through `GET /user` (default `keylapse-corpus`). Upload is refused unless GitHub reports `private: true` (public or unknown: refused before any POST).
- **Catalogue**: ordinary files `sequences/<id>/sequence.json` (manifest, settings, cases) and `sequences/<id>/packs.json` (pack name, release, size, frame range), written through the Contents API only after every pack is in its release and checked (`sequence.json` last). Inline reading of a file over 1 MB is not handled.
- **Photos**: release files, uncompressed packs of consecutive frames. Pack = `KLPK`, 8-byte index length, JSON index (name, size, SHA-256, offset), raw bytes. Extraction takes only indexed names, writes through a temporary name and refuses names with folders, `..` or a drive part, and bytes that do not match their hash.
- **Limits** [DOCUMENTED: docs.github.com, About releases, read 2026-12-29]: each file under 2 GiB, up to 1000 files per release, no stated limit on total size or bandwidth. Packs stay at or below 1 GiB (a frame bigger than that gets its own pack); a frame that cannot fit under 2 GiB is refused; releases are tagged `<sequenceId>-r<n>` and hold up to 1000 packs. Git LFS is not used (10 GiB included).
- **Plan before upload**: size, pack count, release count and whether it fits the limits and the owner's cap (`Settings.sizeCapGb`, passed in as bytes), worked out from the manifest alone.
- **Resume**: per pack. An upload skips packs whose asset has the right name and size, replaces a half-finished asset, and checks the size GitHub reports. A download keeps packs that verify, discards `.part` files and fetches what is missing.
- **Token**: only in the `Authorization` header to the configured API and upload origins. Redirects are followed by hand (at most 5); the file storage a download is redirected to gets no token. Error text is fixed wording: no header, body or token. Nothing is logged. Messages are distinct for an expired token (401), missing rights or an invisible repository (403, 404), a rate limit (429, or 403 with rate-limit headers) and a public repository.
- Tests: `FakeGithub` (loopback API plus a second port for file storage, scripted cuts, 401, 403, 429, 500), `UploadResumeTest`, `FetchCaseTest`, `GithubClientTest`, `TokenLeakTest`, `PackFormatTest`, `PackPlannerTest`, `GithubConfigTest`.

### Corpus runner [DESIGN]

`keylapse corpus run [CASE...] [--engine rawtherapee|adobe] [--size small|medium|long] [--video] [--photoshop] [--junit FILE] [--out-dir DIR]` and the Gradle task `:cli:corpusTest` (outside `check`; narrow it with `-Pkeylapse.corpus.size`, `.engine` and `.cases`) run the same code: `corpus/run` (`CorpusRunner`, `OutputChecker`, `JUnitReport`) with the CLI's `RenderRunnerCaseRenderer`, which calls the real `RenderRunner` (the code behind `keylapse render`). Tested only with the fake engine and generated files **[TESTED: fake engine, generated files, JDK 21, 2026-12-30]**; a run with the real engines and the real corpus is **[UNTESTED]**.

- **Which runs**: every active case of a complete local sequence, with every engine that has settings for it and is installed here. A missing engine gives a skipped result with its reason. With none left the case is skipped with a `WARNING` line and a `[no engine]` result, never a pass. No corpus on this computer: one skipped result, exit code 0.
- **Settings**: the whole sequence's keyframes (and a base value no keyframe overrides, as a constant at the first and last frame) are passed to the render path by control name. The recorded deflicker offsets of the engine are applied as they are, by the frame numbers of the whole sequence (`RenderRequest.recordedDeflicker`), and no measuring run is started; a case that starts after frame 1 therefore gets the offsets of its own frames. A case with no offsets renders as before and the result notes "no deflicker correction is recorded for this engine".
- **Output**: the photos go to a new folder under a temporary output folder, and with `--video` a `.mov` too. Each frame's image must exist (found by its frame number), open (`OutputProbe`), have the sequence's size and have the right bit depth: 16-bit, or 8-bit only on the explicit 8-bit route or when the engine offers nothing else. The number of images must equal the case's frame count. A video is probed with ffprobe, counting frames, and must match frame count, size, pixel format and colour tags (`ProbeParser.mismatches`). The exit code of the render is one more problem, never the only check.
- **Adobe**: runs use DNG Converter's 8-bit route (labelled "8-bit final"). `corpusWiring` hides Photoshop from the engine choice unless `--photoshop` is given, so neither the availability check nor the render can start it. `--photoshop` is refused when the environment has `CI` or a name starting with `MASON`.
- **Version**: an installed engine version that differs from the recorded one is run and noted in the result (`system-out`).
- **Disk and cleanup**: free space is checked first (frames x size x bytes per pixel, doubled with a video, plus 256 MB); too little skips the case. A pass deletes its output; a failure keeps `render.log`, `problems.txt` and the first image. The corpus is only read, and an output folder inside the corpus folder is refused.
- **JUnit XML**: one `testcase` per case and engine, `classname` the sequence label, `name` such as `case 1-6 [rawtherapee]`, with a time. Messages are the runner's own wording: no paths, no photo names, no metadata.
- Tests: `CorpusRunnerTest` (pass, missing image, wrong size, 8-bit where 16 was expected, missing engine, no engine, video checks, XML, corpus unchanged) and `CorpusRunCommandTest` (the real render path with a fake engine, Photoshop never used without the flag).

#### Corpus time groups [DESIGN]

`corpus run --group small|medium|long [--night YYYY-MM-DD] [--require-pass]` and `:cli:corpusTest -Pkeylapse.corpus.group=<g>` run one time group. Tested only with the fake renderer and generated files **[TESTED: fake renderer, generated files, JDK 21, 2026-12-30]**; the timings of the real corpus and the nightly schedule are **[UNTESTED]**. mason's own recording and filtering of suite times was not checked (its `docs/test-groups.md` is not in this checkout), so nothing here depends on it: the runner groups the cases itself and each group is its own suite, so no mason ticket is needed.

- **Groups** (`run/TimeGroups`): by the median of a case's last 20 passing times (item 11's `RunTimes`). Borders 5 min and 30 min, slack 20%: up only above 6 min / 36 min, down only below 4 min / 24 min, replayed oldest first from the third pass, so a time hovering inside the band keeps its group. Under 3 passes the guess decides (20 frames at 24 MP small, 200 medium, 1000 long). A case with several engines takes its slowest engine key. Only this machine's key counts: `runner` under MASON or CI, else `local`.
- **Nights** (`run/NightlyRotation`): `--group long --night D` runs the one long case at index `epochDay(D) mod count` of the sorted case IDs, so every long case runs within as many nights as there are long cases. `--night` defaults to today.
- **`--require-pass`**: exit 1 when nothing passed, which includes no corpus, no case in the group, or only skipped results. `corpusTest` always passes it, so a machine without a corpus is red, not green. An empty group is therefore red too: register a group's suite only once it has cases.
- **Suites** (`.mason/mason.toml`): `corpus-small`, `corpus-medium`, `corpus-long`, all `remote = false`, sharing the `corpus-run` resource (one corpus run at a time) and writing `cli/build/test-results/corpusTest/TEST-corpus-<g>.xml`, one test per case and engine. No corpus suite is in `[step.test]` or the impact lines: `corpus-small` stays out until the local corpus has small cases, and re-adding it to `[step.test]` and the `"**"` line turns it back on; medium and long are in no step. No command passes `--photoshop`, and `corpus run` refuses it in automated runs.
- **Owner steps** (the registration lives on the owner's Mac and is not changed by the repository): register the nightly schedule to run `corpus-medium` and `corpus-long` there. Check the exact syntax with `mason help` first.
- Tests: `TimeGroupsTest`, `NightlyRotationTest`, `CorpusRunnerTest` (group and night), `MasonConfigTest`, `CorpusRunCommandTest` (`--require-pass`).

### Corpus on GitHub runners [DESIGN] [UNTESTED]

`.github/workflows/corpus.yml` runs small corpus cases on `ubuntu-24.04` (Linux x86_64) with RawTherapee and FFmpeg from the distribution, as `package.yml` installs RawTherapee. It starts on pushes to `develop` and by hand; macOS and Windows come later. The arithmetic and the plan are tested with generated files and the fake GitHub **[TESTED: fake server, generated files, JDK 21, 2026-12-30]**; a run on a runner with the real corpus is **[UNTESTED]** until item 4 is done and a sequence is uploaded (item 14).

- **Gate**: job `gate` warns (`::warning::`) when `KEYLAPSE_CORPUS_READ_TOKEN` is empty (not set up, or a run from a fork) and the job `corpus` is skipped, not failed. The value is never read there. No `pull_request_target`.
- **Budget**: `keylapse corpus plan` (`CorpusPlan`, `core/corpus/CaseBudget`) works out, from `sequence.json` and `packs.json` only, the packs that hold the case, the unpacked frames, the developed 16-bit images (6 bytes per pixel, doubled for a video) and a 256 MiB margin, and compares it with the free space of the runner (standard runners have 14 GB [DOCUMENTED: docs.github.com, GitHub-hosted runners, read 2026-12-29]). A case that does not fit, or a sequence of 100 frames or more, is left out with a warning before any download; frames of planned cases count against later ones. Exit code 3 when some sequence could not be read.
- **Secret**: mapped to `KEYLAPSE_CORPUS_TOKEN` in the plan and fetch steps only; the render step has none.
- **Logs**: public. Only the case selectors (`seq-24mp-NN:A-B`), counts, statuses, timings and the runner image are printed; lines with a `/` are dropped. No artifact, no cache of corpus data; `contents: read`; actions pinned to SHAs. The photos are deleted in a last step that always runs.
- **Timing** is recorded under the runner image label (`ImageOS`, `ImageVersion`); the machine type of item 11 had not landed.

### Flicker check [DESIGN]

`core/deflicker/FlickerCheck.kt` (`FlickerAccumulator`, `measureFlicker`, `judgeFlicker`) and `corpus/run/FlickerReport` decide whether a rendered case flickers. Tested only with generated frames **[TESTED: synthetic, JDK 21, 2026-12-30]**; every limit below for real photos is **[UNTESTED]**.

- **Measure**: the final images (and the decoded video when there is one), never the previews. Per frame, `measureLuminance` of the whole picture and of each cell of a 4x4 grid; `smoothTarget` (window 15) per region; the residual is the deviation. Reported: the worst region's RMS, the largest jump between neighbouring frames' deviations (EV), and the worst frames with their values.
- **Limit**: baseline (RMS and jump of the render the owner accepted at export, per engine; the settings store it) times 1.5 plus 0.01 EV, never above the ceilings 0.08 EV RMS and 0.25 EV jump. Evidence for the ceiling: clean photos 0.021 to 0.027 EV, 0.2 EV added flicker 0.18 to 0.21 (docs/results/milestone-4.md). Factor, margin and ceilings are **[UNTESTED]** on real cases.
- **No value**: clipped or too dark frames (and regions) have none; they are counted. With fewer than 70% of frames (or 10) measurable the result is `not judged`. With no baseline the run makes one and is `not judged`. Never a pass.
- **Real changes** (sunset, exposure steps, headlights) pass because the accepted baseline contains them.
- Saving the baseline in the settings and the run with deliberately added flicker on a real case wait for the corpus to have a case **[UNTESTED]**.
- Tests: `FlickerCheckTest` (ramp passes; random, one bright frame and one corner fail), `FlickerReportTest`.

## 3. RawTherapee

Final, 16-bit TIFF **[TESTED]**:

```bash
rawtherapee-cli -q -Y -t -b16 -p settings.pp3 -o out.tif -c input.ARW
```

Finals in the other formats, written directly from the raw (never convert a 16-bit file ourselves). Finals never use the fast export pipeline (`-f`), which stays for previews:

| Format | Flags |
| --- | --- |
| `TIFF16` | `-t -b16` |
| `TIFF8` | `-t -b8` |
| `JPEG` | `-j95 -js3` (quality 95, 4:4:4; fixed, no quality setting) |

**[TESTED: three 6000x4000 ARW frames, RawTherapee, owner's Mac, 2026-12-29]** 144 MB per 16-bit TIFF, 72 MB per 8-bit TIFF, 15 to 18 MB per JPEG with these flags; render time about the same. FFmpeg 9.1 reads them as `rgb48le`, `rgb24` and `yuvj444p`. Full-size JPEGs have no edge limit; the strip check needs 3 bytes per pixel for 8-bit TIFFs and 6 for 16-bit.

Preview JPEG through the fast export pipeline **[TESTED]**:

```bash
rawtherapee-cli -q -Y -f -j90 -p settings.pp3 -p resize.pp3 -o previewDir -c a.ARW b.ARW c.ARW
```

Whole folder, each frame with its own sidecar **[TESTED]**:

```bash
rawtherapee-cli -q -Y -t -b16 -s -o outDir -c inDir
```

`rawtherapee-cli -v` and `--version` print the banner but exit with 255 and 2; run with no arguments, it prints the banner (`RawTherapee, version 5.13, command line.`) and exits 0, so that is the version probe **[TESTED: 5.13, Apple M5 Ultra, macOS 27.2]**. `keylapse doctor` reported 5.13 as broken before this was found; the other systems and 5.10 are **[UNTESTED]** for the no-argument probe.

`-c` (input) must be last. `-s` uses the sidecar `frame.ARW.pp3` (full file name plus `.pp3`). `-p` is repeatable, and later files override earlier ones. `-Y` overwrites.

PP3 that worked in 5.10 **[TESTED]**:

```ini
[Version]
AppVersion=5.10
Version=349

[Exposure]
Auto=false
Compensation=0.50000

[White Balance]
Enabled=true
Setting=Custom
Temperature=4000
Green=1

[Color Management]
OutputProfile=RTv4_sRGB
```

`Setting=Camera` keeps the camera's white balance. Resize section for previews:

```ini
[Resize]
Enabled=true
Scale=1
AppliesTo=Cropped area
Method=Lanczos
DataSpecified=1
Width=1920
Height=1280
```

- The same ARW gave 4248x2840 here and 4240x2832 in Adobe. Never assume dimensions; read them from the output.
- Tint is `Green`, a multiplier around 1.0.
- `Version` is tied to the RawTherapee release (349 for 5.10, 353 for 5.13). Check a current release and adjust the template.
- Default rendering is darker and flatter than Adobe's. RawTherapee can use Adobe DCP profiles **[DOCUMENTED]**.
- It is GPL-licensed. Run it as a separate program that the user installs.
- On a Mac, 5.13 (universal build, macOS 26 or later on Apple silicon) the tool is `/Applications/RawTherapee.app/Contents/MacOS/rawtherapee-cli`. All three commands above, the `-O` option and the exposure and temperature checks (8.2) worked, and the finals passed 8.1 **[TESTED: 5.13, Apple M5 Ultra, macOS 27.2]**; details in [docs/spikes/rawtherapee-mac.md](spikes/rawtherapee-mac.md).
- 5.13 writes PP3 `Version=353` **[TESTED: 5.13]**; it also read `Version=349` files.
- The binary is universal and runs as Intel when its parent is Intel; the Intel slice gave slightly different pixels, so launch it natively (`arch -arm64`) **[TESTED: 5.13]**.
- On a Mac, pass absolute paths (a relative `-p` was not found), always pass `-o` (without it the output lands beside the input), and set `RT_SETTINGS` (works) and `RT_CACHE` to Keylapse's own folders **[TESTED: 5.13]**.
- Best parallelism on that Mac was about 12 processes, the performance core count, at 0.2 s per 12-megapixel frame **[TESTED: 5.13]**.
- A first run on a fresh install (Gatekeeper prompts) is **[UNTESTED]**.

## 4. Adobe

### Finding the apps

Bundle IDs: DNG Converter `com.adobe.DNGConverter`, Photoshop `com.adobe.Photoshop`, Lightroom Classic `com.adobe.LightroomClassicCC7`.

```bash
mdfind "kMDItemCFBundleIdentifier == 'com.adobe.DNGConverter'"
defaults read "/Applications/Adobe DNG Converter.app/Contents/Info" CFBundleShortVersionString
```

`mdfind` fails if Spotlight is off: fall back to `/Applications`, then ask. Several versions can be installed at once. DNG Converter is a separate free download. There is no known supported way to query a subscription, so a test render decides whether Photoshop is usable.

### XMP sidecar [TESTED]

`frame.ARW` and `frame.xmp`. Both programs read it. The `begin` attribute held a byte-order mark (U+FEFF) in the tested file.

```xml
<?xpacket begin="" id="W5M0MpCehiHzreSzNTczkc9d"?>
<x:xmpmeta xmlns:x="adobe:ns:meta/">
 <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
  <rdf:Description rdf:about=""
    xmlns:crs="http://ns.adobe.com/camera-raw-settings/1.0/"
    crs:Version="15.4"
    crs:ProcessVersion="11.0"
    crs:WhiteBalance="Custom"
    crs:Temperature="4000"
    crs:Tint="0"
    crs:Exposure2012="+0.50"
    crs:Contrast2012="0"
    crs:Highlights2012="0"
    crs:Shadows2012="0"
    crs:Whites2012="0"
    crs:Blacks2012="0"
    crs:Sharpness="0"
    crs:LuminanceSmoothing="0"
    crs:ColorNoiseReduction="0"
    crs:ToneCurveName2012="Linear"
    crs:HasSettings="True"
    crs:AlreadyApplied="False"/>
 </rdf:RDF>
</x:xmpmeta>
<?xpacket end="w"?>
```

- `crs:WhiteBalance="As Shot"` without `Temperature` and `Tint` keeps the camera's white balance.
- `ProcessVersion` must be the same on every frame. Only `11.0` was tested.
- Only exposure, temperature and tint were tested.
- Whether more than two exposure decimals are honoured is **[UNTESTED]** (`ADOBE-1`).
- Preserve every element of a user's XMP that the app does not understand.
- Exposure range is -5 to +5 EV. Temperature is stored as whole kelvin.

### DNG Converter previews [TESTED]

```bash
"/Applications/Adobe DNG Converter.app/Contents/MacOS/Adobe DNG Converter" \
  -mp -c -p2 -d /path/to/out /path/to/work/r00.ARW /path/to/work/r01.ARW
exiftool -b -JpgFromRaw out/r00.dng > r00.jpg
```

`-mp` parallel; `-p0`/`-p1`/`-p2` no, medium or full-size preview; `-d` output folder; `-o` output name; `-c`/`-u`/`-l` compressed, uncompressed or linear; `-lossy`; `-side <n>`.

- It exits with 0 even when a conversion fails; the failure is only in its output as `*** Error: Failed to convert 'name' ***`.
- The engine extracts the JPEGs of a whole batch with one ExifTool call (`exiftool -b -JpgFromRaw -w <jpgDir>/%f.jpg dng1 dng2 ...`, split with `batchArguments`; arguments are a list), not one start per frame. Its timeouts grow with the number of DNGs. The exit code is not believed: each JPEG is probed afterwards. A frame whose JPEG is missing after the shared call gets one call of its own before it fails, so one bad DNG cannot fail its neighbours. A DNG is deleted only after its own checks pass. One start took about 0.2 s, and one call for 48 DNGs 2.6 s. **[TESTED: DNG Converter 19.1, Apple M5 Ultra, macOS 27.2, 24 MP Sony ILCE-9 ARW; machine busy]**
- `RawTherapeeEngine` reads the `rawtherapee-cli` version (about 0.12 s) once per engine and program file, keyed by path, size and modified time. A changed file is looked at again, a missing or broken result is never kept, and concurrent renders share one check. `detect()` still checks every time. **[TESTED: RawTherapee 5.13, same machine]**
- One source it refuses (an unsupported type such as `.xmp`, or a missing file) stops the whole batch before anything is converted: exit code 1 and `*** Error: Not a supported source file: "path" ***` or `Invalid source file`. A corrupt, truncated or empty `.ARW` fails alone and its neighbours convert. The engine drops a refused file and runs the rest again. **[TESTED: 19.1, Apple M5 Ultra, macOS 27.2]**
- **Orientation.** The converter copies EXIF Orientation into the DNG's first directory but does not apply it: the JPEG inside is always as the sensor saw it and has no tag. `DngConverter` reads the tag from the DNG (`DngOrientation`, no extra ExifTool start) and turns every output upright, for all eight values: previews after shrinking, `TIFF8` pixel for pixel, and `JPEG` by compressing it once more (quality 0.98, 4:4:4). A DNG that cannot be read fails its frame; one without the tag counts as upright. A proxy keeps the tag, so previews from 4x and 8x proxies are upright too. For orientation 1 the three outputs are byte for byte what they were before. **[TESTED: DNG Converter 19.1, Apple M5 Ultra, macOS 27.2, copies of one 24 MP Sony ILCE-9 ARW with the tag set by ExifTool, 2027-01-01]** Photoshop's and Lightroom's handling of the tag, and other cameras, are **[UNTESTED]**.
- RawTherapee turns 3, 6 and 8 and ignores the mirrored values 2, 4, 5 and 7 (5 and 7 stay landscape). The engines differ there; cameras do not normally write those values. **[TESTED: RawTherapee 5.13, same copies]**
- `ExifToolJson` swaps width and height for orientations 5 to 8, so `FrameInfo` holds the size of the upright picture. RawTherapee finals with the mirrored values 5 and 7 are the exception: they stay landscape.
- `RawEngine.previewRevision` and `finalsRevision` are raised when Keylapse itself changes the picture an engine version gives. They are written into the preview key and the render journal's export hash only when they are not 1. They are 2 for Adobe previews and for finals made by DNG Converter, so its older previews are rendered again and an export stopped before the change is refused instead of mixing sideways and upright photos.
- The `GPU3 disabled via cr_config` warning is harmless.
- It can hang (LRTimelapse's changelog describes ending converter processes after five minutes). Kill it on a stall and retry the unfinished files.
- `-lossy -side 1600` was slower than full size, and stored previews as JPEG XL. Use full-size previews and shrink them in the app.
- The XMP behaviour is undocumented, so run the settings check on every new version. Pass files in chunks.

### Raw proxies [TESTED, one camera]

A **proxy** is a small raw file (DNG) made once from the original raw, 4x or 8x smaller on each side. Later previews can be rendered from it; finals never are. Item 2 of the raw proxies plan builds and stores them; item 3 renders previews from them. The accuracy check below decides when the app uses them; until it has passed, every preview comes from the full raw.

Evidence **[TESTED: Adobe DNG Converter 19.1, RawTherapee 5.13, Apple M5 Ultra, macOS 27.2, 24-megapixel Sony ILCE-9 compressed ARW, 2026-12-29; the Mac was busy with other work]**:

- `Adobe DNG Converter -mp -u -p0 -d OUT raws...` writes an uncompressed mosaic DNG (one 16-bit strip). Averaging same-colour samples gives a mosaic with the same 2x2 pattern, which is written as a smaller DNG. Both engines open it.
- Size per frame: 4x (1512 x 1006) about 3.2 MB, 8x (756 x 502) about 1.1 MB. For 1,472 frames about 4.8 GB and 1.5 GB.
- Time for 48 frames: the converter 1.5 s, shrinking to both sizes about 10 s with a slow prototype that started one JVM per file.
- Adobe's `-lossy -side N` DNGs do **not** work: RawTherapee refuses them (JPEG XL), and when they are made uncompressed it opens them with badly wrong colours (linear RGB).
- `NewRawImageDigest` (tag 51111) **must be removed**. If it stays, DNG Converter still writes a correct-looking DNG but prints `Failed to convert`, which the engine rightly rejects. Without it there were no errors. Keylapse removes tags 50972 and 51111 from the first directory.
- Other cameras are **[UNTESTED]**. So are cameras whose DNG carries opcode lists (gain maps, bad-pixel lists): the code leaves them as they are, though their coordinates would no longer fit the smaller image **[DESIGN]**.

Engine time for 1920 px previews **[TESTED: same versions and machine, 48 frames]**:

| | Full raw | 4x proxy | 8x proxy |
|---|---|---|---|
| Adobe, 48 frames, one process | 9.4 to 9.9 s | 1.0 to 1.2 s | 0.6 to 0.7 s |
| RawTherapee, 48 frames, 12 processes of 4 | 5.2 to 8.7 s | 1.2 to 1.7 s | 0.8 to 1.2 s |
| Adobe, one frame | 1.17 s | 0.56 s | 0.58 s |
| RawTherapee, one frame | 0.66 s | 0.25 s | 0.24 s |

Two findings **[TESTED: same]**:

- An XMP sidecar beside a proxy (`frame.dng` with `frame.xmp`) **is** used by DNG Converter and wins over embedded settings, so the engine's normal staging works for DNGs. The same holds for RawTherapee with `frame.dng.pp3`.
- From an 8x proxy the converter writes **no `JpgFromRaw`**; the picture is in `PreviewImage` (752 x 498). From a 4x proxy `JpgFromRaw` is there (1504 x 998).

Rendering from proxies **[DESIGN]**:

- `PreviewQueue` makes the choice, not the engines. An optional `PreviewInputProvider` says, for a job and a wanted `PreviewDetail` (full, 4x, 8x), which input to use and opens the file (held in use in `ProxyStore` until the render ends). The queue renders a copy of the job whose `source` is that file and `fromProxy` is true. Without a provider the queue works as before.
- `PreviewKey` still reads path, size and time from the original and adds the input (factor and proxy format version). The line is written only for proxies, so the key and cached previews of full raws are unchanged, and a picture from a proxy never answers a request for a full one.
- One engine call never mixes full raws and proxies, or two factors (RawTherapee rejects different output sizes within one call). A missing proxy means the original is used. If a render from a proxy fails, that frame is rendered once from the original and its proxy is not used again in the session.
- `XmpWriter.write` refuses a `.dng` unless the caller says it is a Keylapse proxy (`isProxy`; `AdobeEngine` passes `job.fromProxy`), so a user's own DNG is still refused.
- A proxy that does not render at the default settings leaves the engine "not checked" with the engine's own reason (it is tried again later); a control whose proxy render is missing is not checked, never a measured failure. The format of `proxy-check.properties` is `keylapse-proxy-check-2`; results of the old format are ignored.
- `comparePreviews` compares the centred area of the reference with the preview's shape when at most 3% has to be trimmed (RawTherapee trims a border from small raws [UNTESTED]).
- `DngConverter` asks ExifTool, in one call for all such frames of a batch, for `PreviewImage` when `JpgFromRaw` is absent, only for preview output and only for a frame marked `fromProxy`. A full raw without `JpgFromRaw` still fails, because its `PreviewImage` is a 1024 px picture. The 8-bit final route never uses `PreviewImage`.
- `FinalRender` takes original sources only: it refuses a job marked `fromProxy` and, when given the proxies folder, any source inside it, in every format.

Format **[DESIGN]**, in `render/.../proxy`:

- `MosaicDng` reads and writes the converter's own output only. It finds the full-size image through the first directory's `SubIFDs` (330) and accepts it only if it is a classic TIFF with photometric 32803, a 2x2 `CFARepeatPatternDim`, one sample of 16 bits, compression 1 and one strip that ends the file. Anything else (X-Trans, linear, tiles, compression, data after the pixels) is "not supported", which is not an error; a file that ends too early or points outside itself is "damaged".
- For a factor f, output sample (x, y) is the rounded mean of the f x f same-colour samples of its block: the block starts at (x/2*2f + x%2, y/2*2f + y%2) and steps by 2. The output is (w / 2f * 2) x (h / 2f * 2), so the pattern and its phase never change. Samples are 16-bit integers from file to file; no image classes are used.
- Updated in the full-size directory: width (256), height (257), rows per strip (278), strip byte count (279), `DefaultCropOrigin` (50719), `DefaultCropSize` (50720) and `ActiveArea` (50829). Values are scaled from the source's own, the active area and crop origin keep even edges, and the crop stays inside the image. The file is cut off after the new strip. Both byte orders work.
- `ProxyStore` keeps `<sha256 of key>.dng` in the `proxies` area of the working folder. The key is the source path, size and modified time, the converter version, the factor and a format version (`ProxyKey.FORMAT_VERSION`), so replacing a source or updating the converter makes the old proxy stale. Files are written under a temporary name and renamed; the index is rebuilt from the files at start (last use from the modified time); leftovers are deleted and a damaged file counts as missing. The limit is 12 GiB per sequence; the least recently used go first, never a file held by a lease.
- `ProxyBuilder` clones raws into `proxies/scratch` (as the engines do), runs the converter in chunks of at most 12 frames (4 while the current or a visible frame is waiting) through `ProcessRunner` with a stall timeout, reads its `Failed to convert` lines (the exit code is never believed), retries frames it never reported on once each alone, makes the 4x and 8x proxies, reopens and checks each, and deletes the large DNG at once, so scratch holds one chunk (about 64 MB per frame is reserved).
- Order: the current frame, the visible frames, then the rest by distance from the current frame. One converter process at a time. Playback, an export and a user render (a picture the user needs now or soon) each pause the work and end a converter run in progress; the frames in it are tried again afterwards.
- Without DNG Converter, on Linux, with an unsupported mosaic, or with too little free disk space, nothing is built and `ProxyBuilder.status` keeps one short reason, which the app writes to its log. A frame that failed is not tried again until its source or the converter changes. Previews then work exactly as without proxies.

### Proxies in Deflicker and Suggest Keyframes [DESIGN, comparison UNTESTED]

`DeflickerRun` and `SuggestRun` take an optional `RunProxies` (`render/.../preview/RunProxies.kt`). One run uses one kind of source: `prepare` builds missing proxies and returns the detail for the whole run (8x, or 4x when 8x is under the preview edge) or null for full raws; a frame served from the full raw, a lost proxy or a failed proxy render ends the attempt and the run starts again on full raws. The queue's frame-by-frame fallback is off in these runs. The app does not pass a provider yet and the command line never does: see docs/results/proxies.md for why.

### Proxy accuracy check [DESIGN, UNTESTED on real files]

A proxy may stand in for the full raw only where its preview matches the preview from the full raw. Results: `docs/results/proxies.md`.

- `ProxyCheck` (in `verify`) picks one frame of the open sequence that has all its proxies and is neither clipped nor black (mean of the 8-bit channels 8 to 245, under 1 % of pixels at 254 or more; up to 6 evenly spaced frames are tried; none usable means "not checked"). It renders that frame at 640 px from the full raw and from each proxy size: at default settings, then once per exposed control at a third of the way from its default to each end of its range (on the control's step; a side with no room is skipped).
- `PreviewMatch.comparePreviews` compares the two previews with the same reduction and the same limits as the preview-versus-final check: median difference at most `MAX_MEDIAN_DIFFERENCE` (2.0), every channel bias under `MAX_CHANNEL_BIAS` (1.0). The limits are not loosened. If the default settings fail the median limit on noisy frames, that proxy size stays off for that engine, version and camera, and docs/results/proxies.md says so.
- The result per proxy size is whether the default passed, the engine keys of the controls that failed (on either side) and the keys that were checked.
- `ProxyCheckStore` keeps results in `proxy-check.properties` next to the engine verification results (a new file: stored bit-depth results are untouched). The key is engine id, exact engine version, machine id, camera model, converter version and proxy format version; any change finds nothing. A file that cannot be read in full counts as "not checked".
- In the app (`ProxyAccuracy`, `SequencePreviews`): the check for an engine runs in the background once one frame has all its proxies, only while no render the user needs is waiting and nothing plays or exports, and stops when the user needs the engine again. After "not checked" it is tried again when twice as many frames have proxies. A sequence whose frames do not all have the same known camera model is never checked, so it uses full raws. **Until a result has passed, the queues use full raws.**
- A frame uses a proxy size when the default passed and every control that differs from its default (in the frame's resolved settings) was checked and passed; a setting the engine does not expose counts as not safe. Otherwise that frame uses the full raw (or the next larger proxy, if that one is allowed). So the previews of one frame can change source when a slider moves. The proxy size asked for is the smallest whose long edge is at least the preview size; `ProxyInputProvider` (in `render`) gives the queue the file and holds it in use.
- Finals never use proxies; nothing here changes that.

### Photoshop finals [TESTED]

```bash
osascript -e 'with timeout of 900 seconds' \
  -e 'tell application id "com.adobe.Photoshop" to do javascript file (POSIX file "/path/render.jsx")' \
  -e 'end timeout'
```

```javascript
var old = app.displayDialogs;
app.displayDialogs = DialogModes.NO;
var o = new CameraRAWOpenOptions();
o.bitsPerChannel = BitsPerChannelType.SIXTEEN;
o.colorSpace = ColorSpaceType.SRGB;
// Do NOT set o.settings. See below.
var doc = app.open(new File(rawPath), o);
var s = new TiffSaveOptions();
s.imageCompression = TIFFEncoding.NONE;
s.embedColorProfile = true;
s.layers = false;
doc.saveAs(new File(outPath), s, true, Extension.LOWERCASE);
doc.close(SaveOptions.DONOTSAVECHANGES);
app.displayDialogs = old;
```

| Approach | Result |
| --- | --- |
| `o.settings` unset | **Correct.** Follows the XMP, 16-bit, chosen colour space |
| `CameraRAWSettingsType.CAMERA` | **Wrong.** Ignores the XMP but gives valid 16-bit output |
| `CameraRAWSettingsType.SELECTED` | Error: invalid enumeration value |
| `app.open(file)` without options | Follows the XMP, but depth and colour space come from user preferences |

Formats **[UNTESTED]** (the real Photoshop has not been run for them; they are covered by fakes only):

| Format | Open as | Save with |
| --- | --- | --- |
| `TIFF16` | `BitsPerChannelType.SIXTEEN` | `TiffSaveOptions` as above **[TESTED]** |
| `TIFF8` | `BitsPerChannelType.EIGHT` | the same `TiffSaveOptions` |
| `JPEG` | `BitsPerChannelType.EIGHT` | `JPEGSaveOptions`, `quality = 12`, `embedColorProfile = true` |

- Photoshop develops every format when it is in use, so changing the format never changes the program behind the look. All keep sRGB and leave `o.settings` unset.
- The generated `jobs.json` carries one `["raw URI","target URI","FORMAT"]` line per frame; `render.jsx` accepts only `TIFF16`, `TIFF8` or `JPEG` there. `PhotoshopFinals` checks the file against the requested format (3 or 6 bytes per pixel for TIFF, `OutputProbe` for JPEG, and the reported size for all).
- Without Photoshop, DNG Converter makes `TIFF8` (decoded from its preview) and `JPEG` (its extracted full-size JPEG moved into place unchanged, not compressed again unless the photo has to be turned upright). `TIFF16` is refused, not retryable. Its finals are labelled "8-bit final". `AdobeEngine.supportedFormats()` reports the formats for the case in use.

- `osascript` returns success even when files fail. Have the script log one result line per frame.
- Close only documents the script opened, and restore `displayDialogs` even after an error. Tell the user before starting.
- A notarized build needs the `com.apple.security.automation.apple-events` entitlement and `NSAppleEventsUsageDescription` **[DOCUMENTED, not tested]**.
- Photoshop's 16-bit mode has 32,769 levels.
- Warn if the Camera Raw versions of DNG Converter and Photoshop differ.

### Lightroom Classic finals

Mac only and experimental. The command line has passed 13 real checks with up to 100 frames **[TESTED: Lightroom Classic 16.1, DNG Converter 19.1, macOS 27.2, one camera]**. An export from the app has only been tested with stand-ins **[UNTESTED with Lightroom itself]**. Design and evidence: [plan](plans/lightroom-finals.md), [spike](spikes/lightroom-classic.md).

- **Not a third engine.** `FinalsProgram.LIGHTROOM` changes only who makes the finals. `AdobeEngine.detect()` keeps reporting the version it reports without Lightroom, so the version lock, controls and preview cache stay. `RawEngine.finalsRef` gives `adobe-lightroom` and the Lightroom version; stored checks and export journals use that.
- **Never picked by itself.** `EngineChoice.decide` ignores Lightroom. The app uses `EngineChoice.lightroomFinals`, whose option remembers in `versionFrom` where the engine's version comes from. The command line uses `--finals`.
- **Session.** `LightroomSession` checks that Lightroom is closed, notes the user's catalog, builds an empty one (`CatalogBuilder`, with `/usr/bin/sqlite3`), installs the plug-in and starts Lightroom. Chunks go to the plug-in as text files in a private folder. At the end it quits Lightroom, removes all of this and opens the user's catalog again.
- **One run.** The 16-bit check and the render each start Lightroom. Wrap them in `LightroomSession.openUserCatalogOnce` (app: `LightroomHost.asOneRun`; command line: `EngineSet.asOneRun`), or the user's catalog opens in between.
- **Crash.** The app calls `cleanUpAfterCrash()` at start-up. If Lightroom would open Keylapse's catalog next, the app offers to open the user's.
- **Automated runs.** Lightroom appears on screen, so the app does not offer it and the command line refuses it when `CI` or a `MASON…` variable is set (`isAutomatedRun`).
- **Long run.** `scripts/lightroom-long.sh` is Gate B, for the owner only. `python3 scripts/test_lightroom_long.py` tests it with stand-ins on a Mac with FFmpeg; `scripts/test.sh` does not run that.

Pitfalls:

- Open the user's catalog with `immutable=1`, and stop if its `-wal` file is not empty. `mode=ro` fails on a closed catalog **[TESTED]**.
- Copy only the rows that `CatalogBuilder` lists. With more settings copied, the plug-in did not start **[TESTED, once]**.
- Write "never" for the catalog's backup setting. Without it, Lightroom asked about a backup when told to quit, and stayed open **[TESTED]**.
- Asking Lightroom to quit does not prove that it closed. Wait until it is gone.
- A photo is exported only after the plug-in has read back the settings that the sidecar asks for.
- The JPEG quality is not yet matched to Photoshop's 12 **[UNTESTED]**.

### DNG source files and licence

Photoshop follows settings embedded in a DNG **[TESTED]**. A sidecar beside a DNG (`frame.dng` with `frame.xmp`) **is** used by DNG Converter and wins over embedded settings **[TESTED: DNG Converter 19.1, Apple M5 Ultra, macOS 27.2, proxy DNGs made from a Sony ILCE-9 ARW, 2026-12-29]**, so the engine's staging needs no embedding for DNGs. Whether it rebuilds the preview after settings embedded in the DNG itself is not needed for that and stays **[UNTESTED]**.

The DNG Converter licence has been read and summarised in [docs/legal/dng-converter.md](legal/dng-converter.md) (`LEGAL-1`). The owner decided **allow** on 2026-12-28. Keylapse never bundles it: the user installs it, we link to Adobe's download page, and we never imply endorsement.

## 5. Later engines

### Core Image

Needs a small Swift helper. Opening an ARW, choosing a decoder version and writing 16-bit TIFF were **[TESTED]**; `exposure` and `neutralTemperature` are **[UNTESTED]**.

```swift
let ctx = CIContext(options: [.workingFormat: CIFormat.RGBAf, .cacheIntermediates: false])
let srgb = CGColorSpace(name: CGColorSpace.sRGB)!
guard let f = CIRAWFilter(imageURL: url) else { /* unsupported */ }
f.decoderVersion = CIRAWDecoderVersion(rawValue: "7")   // from f.supportedDecoderVersions
f.exposure = 0.5
f.neutralTemperature = 4000
try ctx.writeTIFFRepresentation(of: f.outputImage!, to: out,
        format: .RGBA16, colorSpace: srgb, options: [:])
```

For previews: `scaleFactor = 0.4`, `isDraftModeEnabled = true`. Lock the decoder version per sequence, check for shimmer, and read the actual channel layout (sometimes 4).

### darktable

```bash
darktable-cli input.ARW settings.xmp out.tif \
  --core --library :memory: --configdir /path/to/private/config \
  --conf plugins/imageio/format/tiff/bpp=16
```

Without `bpp=16` it silently wrote 8-bit **[TESTED]**. Module parameters are encoded binary structures tied to module versions (in 4.6.1, exposure version 6: `int mode, float black, float exposure, float deflicker_percentile, float deflicker_target_level, int compensate_exposure_bias`, little-endian hex). Support a named range of versions.

## 6. Algorithms [DESIGN]

**Interpolation.** Monotone cubic (Fritsch-Carlson) by default; linear, hold and ease as options. Temperature in mireds (`1,000,000 / kelvin`). Non-numeric settings hold until the next keyframe. Hold the nearest value outside the keyframes.

**Luminance.** Take the preview inside the reference area (default whole frame), convert sRGB to linear, combine as `0.2126 R + 0.7152 G + 0.0722 B`, drop clipped and near-black pixels, use a trimmed mean or median, and work in `log2`.

**Deflicker.**

```
target = smooth(first measured L)     # once only; user sets the window
repeat up to 5 times:
    render previews for frames whose settings changed
    L[i]     = measured log2 luminance
    error[i] = target[i] - L[i]
    stop when RMS(error) < tolerance  # start with 0.01 EV and tune
    deflicker[i] += error[i] / gain[i]
```

`gain` is EV of picture change per EV of slider: about 1.0 for RawTherapee and darktable, roughly 1.3 averaged over +2 EV for Adobe. **[TESTED: RawTherapee 5.13 gain 0.996 to 1.001; Adobe DNG Converter 19.1 gain 1.2 to 1.4 depending on brightness, 0.3 to 0.6 on near-clipped frames; Apple M5 Ultra, macOS 27.2; docs/results/milestone-4.md]** The tolerance of 0.01 EV RMS is kept **[TESTED: same runs; 0.0023 EV on RawTherapee in 1 pass, 0.0056 to 0.0080 EV on Adobe in 2 to 4 passes; 0.005 would have failed Adobe]**. On the first bright frames of the test sequence the RawTherapee preview does not respond steadily to exposure (exposure -0.1 brightens by 1.6 EV, +0.1 does not), so a run over them does not converge; the same run over frames 21 to 100 does in 1 pass **[TESTED: RawTherapee 5.13]**. Run `./gradlew :cli:milestone4Real` to repeat it (opt-in, needs the sequence). Estimate it per sequence from a few frames with a small offset, clamped to 0.5 to 2. Deflicker never edits user keyframes.

**Deflicker convergence (part 2).** `DeflickerRun` is converged when the RMS error over the usable frames is below `tolerance` (0.01 EV) and every usable frame is within `DeflickerOptions.frameLimit` (0.02 EV **[DESIGN]**) of its target; skipped frames do not count but are reported. Once the RMS over the frames that can still improve is met, later passes render only the frames over the limit. Each frame has its own gain (the probe's response, then the slope between its last two measurements, clamped to 0.5 to 2); a try that is not closer than the best value so far keeps the best, and the next try starts from it with half the step (a quarter after two); a frame gives up after 2 failed tries in a row. A frame whose request hits the exposure limit is tried once and then left alone, and such frames, frames that gave up and unresponsive frames neither use up passes nor keep the others going. A frame's offset is only ever replaced by a measured improvement, so no frame ends further from its target than before the run. `DeflickerResult.overLimit` lists the usable frames still over the limit (derivable from `target` and `after`; the saved analysis is unchanged); the state is BEST_EFFORT when it is not empty. Limit of 5 passes. Covered by `DeflickerRunTest` with the fake engine wrapped to give frames their own responses **[TESTED: fake engine only]**; real engines, including Adobe's nonlinear response, are **[UNTESTED]**.

**Deflicker result check (part 3).** `PreviewMeasure.read` takes an optional `regions` map and fills it from the decode it already does: `measureRegions` (`core/deflicker/FlickerCheck.kt`) gives per frame the EV of the picture (measured in the run's reference area or saved pixels when set) followed by a 4 x 4 grid of cells that always cover the whole picture. `DeflickerRun` keeps the first measurement of each frame ("before") and the rows of each frame's best measurement ("after"), so no frame is rendered again. `summarizeFlicker` makes `FlickerSummary`, saved as `DeflickerAnalysis.flicker` (`flicker` in the project file's analysis; no schema bump: the field is optional and older files have none): RMS of the EV change between frames n and n+1 before and after, the worst cell before and after, the number of skipped frames (`notChecked`, never counted as smooth), and the frames whose jump to a checked neighbour is above 0.05 EV **[DESIGN]**, worst first. A jump is between two frames, so a single odd frame is listed with its neighbours. A gap (skipped frame) is not compared across. `FlickerSummary.lines()` gives the text for the panel (`StillJumping` lists up to 10 frames as buttons that call `chooseFrame`) and for `RenderRunner`. Covered by `FlickerCheckTest`, `DeflickerRunTest`, `ProjectTest` and `DeflickerPanelTest` with the fake engine and synthetic frames **[TESTED]**; the fake engine changes the whole picture at once, so the cell numbers are tested only with synthetic frames. Real engines and real sequences are **[UNTESTED]**; the 0.05 EV limit is **[DESIGN]** until real cases confirm it.

**Curves without a run.** `lightCurves` (`app/.../curves/Series.kt`) draws one line `Brightness` (id `luminance`, unchanged, so saved hidden/shown choices still load) from the previews when the project has no analysis, with no Target and no After. `deflickerNote` gives the legend note: "Deflicker not run", or "Deflicker applied, no measurements saved" when offsets exist without an analysis (old projects). With an analysis the lines are Before, Target (draft target after a smoothing change) and After as before. `curveSeries` takes the project's `DeflickerLayer`; when it has offsets it appends one series `deflicker-amount` ("Deflicker amount", " EV", two decimals, no keyframe markers) after the setting curves, so the colours and dashes of existing lines (by position) do not move. Values are the saved offsets in slider EV, 0 for frames without one (not After minus Before); its scale is its own and always includes 0 (±0.1 when all are 0), and `CurvesStrip` draws a thin dim line at 0 EV while it is shown. It stays when the analysis is out of date or missing. `CurvesStrip` rebuilds from the project, so run, Clear, undo and redo switch between the cases. Covered in `CurvesTest` with the fake engine, offscreen **[TESTED]**; a real screen and real engines **[UNTESTED]**.

**Deflicker smoothing.** The target is `Smoothing.target`: `Auto` (default) runs `adaptiveTarget`, `Fixed(n)` runs `smoothTarget` with a window of n frames, unchanged. `adaptiveTarget` estimates local noise from neighbour differences within 30 frames, smooths with windows 15, 21, 31, 45, 61, 91 and 121, takes the widest window whose +/- 2 standard error interval still meets those of all narrower ones, smooths the logarithm of the chosen windows over 31 frames and fits once more with each frame's own window. Constants are in `AdaptiveDesign` **[DESIGN]**. The run, the draft target on the curves and `--deflicker-window auto|N` use the same function. Project schema version 8 saves the choice (`window` null is Auto); older projects keep their fixed window and their result. Measurements behind it: `docs/decisions/4703-adaptive-deflicker-smoothing.md` **[TESTED: one real night sequence of 1569 frames, simulated on exported frames]**. Covered with synthetic series in `DeflickerTest`; a real run with Auto on DNG Converter previews is in the next paragraph.

**Deflicker on a whole real night (part 6).** `RealDeflickerSequenceTest` (`cli`, tag `deflicker-night-real`, outside `check`; `KEYLAPSE_DEFLICKER_PROJECT=<saved project file> ./gradlew :cli:deflickerNightReal`, about 1.6 hours for 1569 frames) runs `DeflickerRun` with default options on every frame, using the project's keyframes and base values for the Adobe engine without its deflicker layer and previews from DNG Converter only (Photoshop is never started, no window opens). It reads a copy of the project file, renders into temporary preview caches, checks that the project file, the keyframes and the photo folder are unchanged, then renders every frame again with the final offsets in a fresh cache and measures that. The report (no names or paths) goes to `cli/build/deflicker-night/deflicker-night-sequence.md` with a per-frame table; without the variable the test is skipped. A missed limit fails the test after the report is written; limits are never loosened. Metrics are in `DeflickerNightMetrics` (neighbour change, largest step, and the RMS of the 12 to 50 frame period band from a windowed Fourier sum), covered by `DeflickerNightMetricsTest`. **[TESTED: 1569 frames, Sony A7S II, Adobe DNG Converter 19.1, Apple M5 Ultra, macOS 27.2, 2027-01-01; docs/results/deflicker-night-sequence.md]** frames 101-1480 went from 0.312 to 0.0061 EV RMS between neighbours and the 12 to 50 frame pulse from 0.076 to 0.0016 EV, in 2 passes with no frame skipped or clamped and none more than 0.02 EV from its target; the adaptive target stayed within 0.068 EV (frames 1-100) and 0.050 EV (frames 1481-1569) of the fixed 15-frame target. Run 3533 s, fresh measurement 1491 s. Photoshop finals from this correction are **[UNTESTED]**.

**Holy grail.** `c[i] = log2(t[i]) + log2(ISO[i] / 100) - 2 * log2(N[i])`; `holyGrail[i] = S(c)[i] - c[i]`, where `S` smooths. Use true exposure values ("1/60" is really 1/64). Detect steps over about 0.1 EV. Treat a missing aperture as constant. Warn beyond about 2 EV.

**Suggested keyframes.** `core/suggest` chooses frames; the caller measures them. `FrameSignature` holds normalised histograms (bins of 1/8 stop) of log2 linear luminance (near-black and clipped pixels stay in the two end bins) and of log2(R/G) and log2(B/G) (clipped and near-black pixels left out; fewer than 5% of pixels left means no colour evidence, which counts as no colour difference). The difference of two signatures is the 1-D earth mover's distance of each histogram in stops: one brightness number and one colour number (the larger ratio). `KeyframePlanner.step` is a pure step function: it returns the frames still to measure (all of the round) or the plan. It starts from the first and last frames plus `ceil((frames - 1) / maxGap) - 1` evenly spaced frames, then splits a pair in the middle when `max(brightness / limit, colour / limit)` is above 1 and neither half is shorter than `minGap`. With a maximum, the first guess uses at most half of it (never under 2) and splits go to the highest score, then the longest gap, then the lowest frame; the maximum is a ceiling. Unmeasurable frames count by length only. **[DESIGN]** The values (250 frames, 1.0 stop, 1.0 stop, 12 frames) are **[TESTED]** on one real sequence only (1472 frames, RawTherapee 5.13, task 4474, docs/results/suggested-keyframes.md): denser in the clipped and dusk parts and at dawn than in the steady night, maximums respected, no change needed. Not yet tested on the FX3 sequence, nor with ISO 6400/8000 switching **[UNTESTED]**. Limits: it only sees whole-frame histograms, so a local change (a moving subject) is missed; a slow drift under the limit between two ends is only caught when a frame in between differs by more than the limit from an end; with a maximum, all splittable pairs are measured before the choice, so more frames are measured than kept. **Camera exposure.** `KeyframePlanner.step` takes an optional camera exposure per frame (`cameraExposure` in `core/suggest`: log2(N^2 / t) - log2(ISO / 100), NaN when a field is missing; the curves strip uses the same function). When the plan is otherwise finished, for each neighbouring pair of keyframes it finds the frame (at least `minGap` from both ends) whose exposure differs most from both ends; if that is more than 1 stop it asks for that one frame to be measured (no other rendering). The frame becomes a keyframe only if its signature differs from at least one neighbour by more than the brightness or colour limit, so exposure the camera compensated for adds nothing; the maximum and `minGap` still hold and the new halves are checked as usual. Frames without metadata are skipped; with none, or on fixed exposure, the plan is exactly the one without it. **[DESIGN]** Covered by `KeyframePlannerTest` **[TESTED]** on synthetic sequences only. Limit: a day-night-day stretch on fixed exposure can still be missed when it falls between two first-guess frames.

**Suggested keyframes, measuring.** `render/suggest/SuggestRun` loops: ask `KeyframePlanner` what it needs, render those frames as 640 px previews with its own `PreviewQueue` and app-owned `PreviewCache` (never the main preview queue), decode each preview (`decodePreview`, shared with deflicker) to a `FrameSignature`, repeat until the plan is finished. The caller passes jobs resolved from the base layer only, without keyframes or deflicker, with fixed white balance so camera auto white balance does not look like a scene change. Signatures live as long as the run object, so a new maximum or sensitivity renders only frames not measured yet. An unreadable frame is replaced by the nearest readable neighbour within 3 frames that the plan does not use (before wins a tie); the first and last frame stay and borrow the neighbour's signature; with no neighbour the frame is unmeasurable and counts by length only. Every substitution is reported; if nothing could be measured the result is the plan by length, marked not measured. Progress is frames measured, and keyframes suggested once the plan is finished. Cancelling cancels this run's own render jobs and returns no result. **[DESIGN]** Covered by `SuggestRunTest` with the fake engine, and run against RawTherapee 5.13 on one real sequence (`./gradlew :cli:suggestReal`, `RealSuggestTest`, outside `check`) **[TESTED]**; other engines **[UNTESTED]**.

**Live sliders.** While dragging, apply an approximate exposure and white-balance change to the last real preview on the GPU, and mark it as approximate. When the slider rests, swap in a real render. Cancel outdated requests.

## 7. Video export

**Export deflicker line.** [DESIGN] `EngineSummary.deflickerText` comes from `ExportController.deflickerLineOf(hasOffsets, analysis)` over the engine's own record (`project.withEngine` for a non-active engine): offsets with CONVERGED, no analysis or any other state give "applied" (BEST_EFFORT and STALE add the reason), no offsets and no analysis give a "not applied" fallback that `summaryOf` never shows (see the never-run notice below), an analysis without offsets says it was run and needs no correction. `summaryOf` clears it for an engine whose `DeflickerWarning` is showing, so the fact is stated once; `summarizeFor` always fills it, and `runEngine` copies it into `ExportRun.Running.deflicker` from the project read at the start, so later edits, Clear and deflicker runs do not change it. `describe` (Copy diagnostics) carries it. `ExportDialog` shows it per ticked engine and `ExportProgressView` under the stage list, with no symbol or count. Export still does not measure flicker. [TESTED, fake engine, offscreen] [UNTESTED] real screen, real engines.

**Opening the results.** `FileOpener` (`platform/Interfaces.kt`, implemented in `platform/FileOpeners.kt`, picked by `Platform.forSystem`) has `open`, `reveal` and the reveal button's words; each returns null or the reason. Paths are made absolute and checked to exist just before; programs start through `ProgramLauncher` with an argument list and are not waited for (a run that ends within 2 s with a non-zero code is a failure, except Explorer's). `ExportController.openFile/revealFile` run on the IO dispatcher and keep a note per path for the dialog. `Wiring.opener` is `NoFileOpener` unless given; tests pass `RecordingOpener`. A `Path` is an `Iterable`, so never remove one from a map with `-`. **[UNTESTED]** with real viewers on each system.

10-bit ProRes 422 HQ from 16-bit TIFFs **[TESTED]**:

```bash
ffmpeg -framerate 24 -start_number 0 -i f%03d.tif -frames:v 25 \
  -vf "scale=out_color_matrix=bt709:out_range=tv:flags=accurate_rnd+full_chroma_int,format=yuv422p10le" \
  -c:v prores_ks -profile:v 3 \
  -color_primaries bt709 -color_trc bt709 -colorspace bt709 -color_range tv \
  segment000.mov
```

- 12-bit master: `format=yuv444p12le`, `-profile:v 4`. 10-bit HEVC: `format=yuv420p10le`, `-c:v libx265`, encoded once from a ProRes 4444 master.
- FFmpeg must read the TIFFs as 16-bit RGB: `rgb48le` or `rgb48be` (Photoshop on macOS writes big-endian; byte order does not change depth). `rgb24` means depth was lost. Always give an explicit `format=`.
- Dimensions must be even for 4:2:0. Crop or scale before `format`.
- The TIFFs use the sRGB curve and the video is tagged Rec. 709, which can shift apparent contrast slightly.
- Hardware encoders (`prores_videotoolbox`, `hevc_videotoolbox`) **[TESTED]** on the default arm64 Mac, macOS 27.2, FFmpeg 9.1. See the [comparison](results/hardware-encoders.md) (`VID-3`).
- FFmpeg's licence depends on its build; including `libx265` makes it GPL.

Finals are 16-bit unless the user chooses 8-bit or the engine offers nothing else, and are then labelled 8-bit. The encoder accepts only the source pixel formats of the chosen format: `rgb48le`/`rgb48be` (16-bit TIFF), `rgb24` (8-bit TIFF), `yuvj444p`/`yuvj422p`/`yuvj420p` (JPEG); anything else is refused. The filter needs no change for JPEG **[TESTED: one 6000x4000 frame, RawTherapee, FFmpeg 9.1, ProRes 422 HQ at 3000x2000, 2026-12-29: average luma 402.0 from 16-bit TIFF, 400.7 from 8-bit TIFF and from JPEG; PSNR against the 16-bit version 53.3 dB and 49.4 dB]**. The settings check must pass for any render; the bit-depth check is needed only for a 16-bit choice. The disk estimate is 6 bytes per pixel for 16-bit TIFF, 3 for 8-bit TIFF and 1.5 for JPEG **[DESIGN: about twice the 0.6 to 0.75 measured at quality 95]**.

A 16-bit TIFF takes `width x height x 6` bytes: about 72 MB at 12 MP. Render 25 to 50 frames, encode a segment, verify its frame count, delete the TIFFs, then join:

```bash
ffmpeg -f concat -safe 0 -i list.txt -c copy joined.mov
```

### Typical camera for white balance conversion

When the camera's colour data cannot be read (no proxy, no ExifTool, or an unreadable DNG), the conversion uses `CameraColour.TYPICAL`: one D65 matrix from the Sony ILCE-9 entry of RawTherapee's `camconst.json` (GPL v3, as Keylapse is). `SequenceCameraColour.get()` returns the camera's own colour or `TYPICAL` and marks which, so the interface and the log can tell. It is approximate. **[TESTED]** calculated, not rendered: against each camera's own matrices it costs a median of 0.10 stop and at most 0.16 on the ILCE-9, and 0.00 and 0.08 on the ILCE-7SM2. Other brands are **[UNTESTED]**. No illuminant A matrix is included.

### Re-create converts temperature and tint

`EditCommand.RecreateKeyframes` takes an optional `WhiteBalanceConversion` (old engine's `WhiteBalanceScale`, new engine's, and the `CameraColour`). At each keyframe frame it takes the old engine's temperature and tint as used there (curve, else base value, else default), converts the pair through the camera neutral, limits it to the new range and rounds it to the file format (whole kelvin; whole tint where the engine's step is 1 or more, else three decimals). `apply` stays pure: `EngineController.confirmSwitch` looks up the scales and the camera colour on `ioContext` (a failed lookup uses `CameraColour.TYPICAL`), then checks that the sequence and its engine are unchanged before executing. Without a scale on either engine, temperature is copied and tint takes the new default. Only Re-create converts; existing keyframes and frames added later by `syncKeyframeFrames` are left as they are. **[TESTED]** previews of 16 keyframes on two Sony cameras, Adobe to RawTherapee: mean Lab a/b distance median 2.5, max 4.5 (copying the numbers: 13.6 and 34.3). Photoshop and Lightroom finals and other camera brands are **[UNTESTED]**.

## Where each system is tested

| System | Before a task lands | After the push to `develop` |
|---|---|---|
| macOS arm64 | `./scripts/test.sh` (suite `gradle`) in the task's test step and the landing batch; `native-bundle` in the batch | only by hand (`workflow_dispatch` on a branch other than `mason/ci/*`) |
| Linux x86_64, Windows x86_64 | the `test` legs of `ci.yml`, dispatched by the landing on the candidate branch `mason/ci/<batch>` (`mode = "direct-ci"` in `.mason/landing.toml`); `develop` moves only when both are green | both `test` legs and the `native` jobs run again on the push |

- A test that starts background work waits for it to end before it returns (`TestWork.kt`: `cancelAndWait`, `runTestAndWait`, `SceneWork`). Cancelling is not enough: a thread still writing into a `@TempDir` makes the delete fail on Windows.
- A red candidate run is rerun once (`rerun-failed`) before a task is blamed; then blame and bisect follow.
- A batch that changes only `docs/**` or top-level `*.md` files skips the `test` legs (job `changes`).
- The `native` jobs do not run on candidate branches; `native-bundle` runs on the Mac in the batch tier.
- The batch window is 5 min, so one CI run serves several tasks. **[TESTED]** GitHub runners, two sampled `develop` runs of 2027-01-01: Linux leg 4.5 and 5.7 min, Windows leg 6.2 and 6.6 min. The dispatch on a candidate branch is **[UNTESTED]** until the first batch has run.

## 8. Verification

Run on first use of an engine and after every version change. Store results by engine, version and machine.

**8.1 Real bit depth.** At native size, straight from the engine (resizing or colour conversion can invent values): the type is 16-bit, each channel has well over 256 distinct levels (suggested pass mark above 1,024 on a smooth, bright gradient), and values are not all multiples of 257.

```python
import numpy as np, tifffile
a = tifffile.imread(path)[..., :3]
levels = [len(np.unique(a[40:-40, 40:-40, c])) for c in range(3)]
padded = a.dtype == np.uint16 and bool(np.all(a % 257 == 0))
ok = a.dtype == np.uint16 and min(levels) > 1024 and not padded
```

8-bit data padded to 16 gave 139 levels and `padded = True` **[TESTED]**.

The check needs a frame with mid-tones. A frame clipped white by the sensor renders as one flat colour (1 level per channel) and the verdict is INCONCLUSIVE **[TESTED: first 90 or so frames of the owner's FX3 sequence, RawTherapee 5.13]**. `keylapse render` therefore tries the first, middle and last frame of the render in turn and stops only on a FAIL or when all three are inconclusive.

**8.2 Settings apply.** Render one raw at 0 and +1 EV, and at two temperatures. Outputs must differ in the right direction. An engine that makes no 16-bit files (DNG Converter without Photoshop) is checked with 8-bit TIFFs instead: its settings can pass, which allows 8-bit renders, but its bit-depth check fails, so it is never called 16-bit.

**8.3 Preview matches final.** Shrink the final to preview size in the same colour space. Suggested limits: median difference 2 of 255 or less, channel bias under 1.

**8.4 Video depth.** Encode a gradient, decode the luma plane and count levels. 10-bit should show well over 256.

**8.5 Test files.** The synthetic DNGs worked in RawTherapee, darktable and LibRaw, but DNG Converter, Photoshop and Core Image rejected them, for unknown reasons. Converting a real raw with `-u` and replacing its pixels with a gradient is **[UNTESTED]**.

**8.6 Milestone 2 real runs.** `./scripts/real-checks.sh` (add `--photoshop` when Photoshop may appear on the screen, or `--refused` for the permission check after revoking Automation by hand) runs the real DNG Converter, RawTherapee and Photoshop checks, and writes `docs/results/milestone-2.md`. A label in this guide changes only when that report records a pass, with its versions and machine. Until then the real-run rows stay **[UNTESTED]**.

**8.7 Photo-format real run.** [DESIGN] `./scripts/real-checks.sh --formats` exports the first three raws of the test sequence in `tiff16`, `tiff8` and `jpeg` with RawTherapee and with DNG Converter alone, and writes `docs/results/photo-formats.md` (versions, frame format, bytes per frame, time, video probe; no personal paths). Photoshop is opened only when `--photoshop` is added. It is skipped, and says so, when the sequence or a program is missing. [UNTESTED] until that report exists.

**8.8 Whole-workflow real run.** [DESIGN] `./scripts/real-checks.sh --workflow` (Gradle task `:app:workflowReal`, `RealWorkflowTest`, tag `workflow-real`, left out of `test`) opens the whole test sequence with the real `AppState`, `Session`, `EngineController` and `SequencePreviews` (Adobe through DNG Converter's 8-bit route, no proxies, no Photoshop, no window), sets four keyframes with changing exposure and temperature, plays Preview Sequence, changes one keyframe, runs Update and preview, plays again with the Deflicker switch off and exports the whole sequence. Playback runs at 24 fps on a real clock with a 60 Hz frame callback through the `Viewer`'s image ring and an offscreen scene; frames not ready when due count as dropped. It records step times, frames rendered again against frames whose settings changed, the Steps states after each step, the Steps and Preview Sequence time estimates at 25, 50 and 75 percent against the real time left, dropped frames, the deflicker result, memory and disk. `KEYLAPSE_WORKFLOW_TEMP` names the folder for the working files (they can take tens of GB); `KEYLAPSE_WORKFLOW_FRAMES=n` is a trial on the first n photos and writes no result file. The test records first and fails afterwards; a missed limit is in the report with its numbers and is not loosened. Writes `docs/results/whole-workflow.md`. [UNTESTED] as a full run: see that file. A 40-frame trial ran through to the end on one Mac, which tested only the test itself.

`keylapse render --photo-format tiff16|tiff8|jpeg` chooses the photo format; `--format` is the video codec. The default is `tiff16`, or `tiff8` when the engine cannot make 16-bit. A format the engine cannot make is an input error (exit 2) naming those it can. An 8-bit choice follows `EngineCheckRecord.allows`: the settings check must pass, the bit-depth check need not. The start of a render reports the format and depth, and the snapshot written by `--deflicker` records the real depth.

**8.7a Export stages.** [DESIGN] `FinalRender` emits `RenderEvent.StagesPlanned(stages)` right after `Started` (DEVELOP always; ENCODE and JOIN with a video; SAVE_PHOTOS with photos; COMPRESS with HEVC; in the order of `RenderStage`) and `RenderEvent.StageProgress(stage, done, total?)`. DEVELOP counts settled frames (made or skipped); ENCODE and SAVE_PHOTOS count good frames with total = plan frames less those missing so far, one event per chunk; a resumed render first emits every count from the finished chunks. JOIN and COMPRESS are announced with `(0, null)` before `encoder.join` and `encoder.transcode` and reported `(frames, frames)` after their check; a reused verified master reports JOIN done only. `SegmentReady`, `PhotosReady`, the journal and the fingerprint are unchanged, so an older journal resumes. `ExportRun.Running.stages` holds the `StageCount`s and `stage` is the first unfinished one; `describe` (Copy diagnostics) names it. Part 2: `ExportProgressView` draws one `StageRow` per stage (`ExportRun.Running.stateOf`: DONE when finished, WORKING for the first unfinished stage and for DEVELOP, ENCODE and SAVE_PHOTOS once they have counts, otherwise WAITING; symbol ●, ◐, ○ plus a merged content description). `StageTimer` (injected `nanoTime`) takes each stage's first count in this run as its starting point, so carried frames are not in the rate, and gives `Running.secondsLeft` for the first unfinished stage only (none without a count or before a frame of it is done in this run; while DEVELOP is unfinished that is the time of the whole alternating part). `ExportController.headline` and `progressLine` name the stage for the heading and `ExportStrip`; the strip's run state is collected in `StripBody`, and `ExportStrip` only watches whether a run is active. `RenderRunner` prints one line at JOIN and one at COMPRESS. [TESTED, fake engine and encoder, offscreen] [UNTESTED] real screen, real engines, real FFmpeg.

**8.7b Live frame counts.** [DESIGN] `FfmpegCommand.encodeSegment` and `hevc` add `-progress pipe:1 -nostats` after `-v error`; `joinSegments` does not (it copies). `ProcessSpec.lineListener(stream, line)` sees every complete line on a reader thread; returning true consumes the line, which then stays out of the `JobLog` (its tail and Copy diagnostics) but still counts as progress for the stall timeout; an exception in it is ignored and the line is logged. `FfmpegJob` installs a listener on stdout that consumes the `-progress` keys (`frame`, `fps`, `bitrate`, `total_size`, `out_time*`, `dup_frames`, `drop_frames`, `speed`, `progress`, `stream_*`) and passes a usable `frame=N` to the optional `onFrames` of `SegmentEncoder.encode` and `HevcEncoder.encode`; malformed, repeated or missing lines change nothing. `RenderEncoder` keeps its signatures (several test encoders implement or delegate to it): the callback travels in the coroutine context as `EncodeProgress`, which `ProResEncoder` reads. `FinalRender.counting` runs the encoder in a child coroutine (`async`) with that element, receives counts on a conflated channel and emits from the flow's own coroutine (not `channelFlow`, so the next chunk never starts before the collector saw the last event). It sends at most one event every 250 ms, always the last, never a lower count, and for COMPRESS holds the reported count one below the total and sends `RenderEvent.StageChecking(COMPRESS)` when the last frame is written; the join sends `StageChecking(JOIN)` after `encoder.join` returns. The stage's own final `StageProgress` follows and clears the flag (`StageCount.checking`: not finished while set). [TESTED: fake process (`FakeTool progress`) in `ProcessRunnerTest`, command and parser in `CommandAndProbeTest`, fake reporting encoder in `FinalRenderTest`; `FfmpegEncodeTest` with real FFmpeg runs only where it is installed] [UNTESTED] real screen, real engines.

**8.7c Live develop counts.** [DESIGN] Each engine develops a batch in one program run and returns results when it ends, so the Develop count used to jump by a batch. `FinalsProgress` (engine-api) is a coroutine context element with a callback "n photos of this call look finished"; `RawEngine.renderFinals` keeps its signature because wrappers written `RawEngine by inner` (for example `EightBitFinalEngine`) would forward an overload past their override and give the wrong format. Each engine reads it into a `FinalsTally` (counts a frame index once, across batches, reruns and retries, reports only a rise) and feeds it from the `progressProbe` it already has, with no new polling loop and the stall rules unchanged. RawTherapee and DNG Converter count the outputs that exist except the most recently written one (order is not assumed), and the whole batch when the program ends; the DNG count can reach the batch size a little before extraction ends. Photoshop counts the complete lines of `results.log`. `FinalRender` installs the element around the chunk's `attempt` through `counting(RenderStage.DEVELOP, ...)`, so the count is capped at the chunk, never goes down and the settled count replaces it once the chunk is inspected; a single-photo retry installs no element. The count never decides whether a frame is good: a photo that looked finished and fails inspection is still retried and then skipped. Previews, engine checks and deflicker install no element and are unchanged. [TESTED: fake programs with a `slow` mode in `RawTherapeeEngineTest`, `DngConverterTest` (including the 8-bit route), `PhotoshopFinalsTest`, and a fake reporting engine in `FinalRenderTest`] [UNTESTED] real engines, real screen.


**8.8 Saving the photos.** `keylapse render --save video|photos|both --photos-dir <new folder>`; `--out` is required only when a video is saved, `--photos-dir` only when photos are. `FinalRender` takes a `SaveMode`. Photos alone use no encoder, segments or video settings, and the CLI starts without FFmpeg then (`MissingEncoder` answers only if a video is asked for). Per chunk, after every frame passed its checks (and, for Both, after the segment is verified), each photo goes to `<name>.unfinished` beside the new folder as `<name>_00001.<ext>` (the frame's number in the sequence): a rename on one volume, otherwise a copy checked for size and checksum, then the working copy is deleted. The folder is renamed only when no frame is missing; otherwise the set keeps the temporary name and the render reports it as incomplete. The photo folder must not exist and its real parent must be outside the source folder. The journal records each photo's size and SHA-256 per chunk; a stopped export continues only through chunks whose segment and photos still match, and files in the unfinished folder that the journal does not list are removed. The save choice and the folder are part of the fingerprint only when photos are saved, so a Video render has the fingerprint it always had and an older journal continues as Video. Disk check: `DiskSpace.requiredBytes(…, save)` for working space plus `DiskSpace.photoBytes` (6, 3 or 0.75 bytes per pixel [DESIGN, JPEG at the top of the measured 0.6 to 0.75]) on the volume that holds the photos; on one volume the two add up. [TESTED, fake engine, macOS] Each choice in all three formats, an existing folder, a folder in the source folder (and through a link), a failed frame, too little space, and stopping and continuing with a photo missing or changed. [UNTESTED] A copy between two real volumes beyond the unit test of the copy.

## 9. Process handling

- Never trust exit codes; check that the expected file exists, opens and has the right size.
- Read standard output and error continuously, or a full pipe blocks the process.
- Time out on lack of progress as well as total time. Cancel only processes the app started.
- Retry failed frames once, individually, then report and carry on.
- Write to a temporary name, then rename. Pass arguments as a list.
- Keep a log per job and offer "copy diagnostics". Check free disk space before starting.
- `ProcessRunner` (module `process`) implements these rules: list arguments, both streams read into a `JobLog` file with a bounded tail, separate total and no-progress timeouts (output or a caller probe), and cancel that ends only the started process and its descendants. The result has no success flag of its own; the caller's `OutputCheck` decides. `batchFiles` splits long file lists under 30,000 characters. [TESTED] on macOS (JDK 21); Linux and Windows [UNTESTED] until CI runs. Windows argument quoting is [DESIGN].

### Card copy (module `transfer`)

`CardCopy` copies the photos chosen from a card (D15). Before anything is created it refuses a destination that is the card, inside it, or holds it (real paths, symbolic links followed, also for a destination that does not exist yet), a source folder, an unwritable destination, and too little space (the files still to copy plus 1 GiB; unknown free space is a warning). Each photo goes to `.<name>.keylapse-part`, is hashed with SHA-256 while read, forced to disk, read back and compared by size and hash, given the source's modification time and moved to its name with `Files.move` without replace and without atomic move. An existing file is never changed: identical content (size and SHA-256) means already imported, anything else gives the next `-2`, `-3` name. A failed photo is retried once, then reported by its card path. A vanished card or a full disk ends the import with one message. Nothing on the card is opened for writing. **[DESIGN]** Tests use invented files and run offscreen on this Mac's JDK 21 build; Linux and Windows **[UNTESTED]** until CI runs.

The read-back may be served by the system's file cache, so it proves the content of the copy but not every failure of the disk itself. **[DESIGN]**

## 10. Risks

| Risk | Response |
| --- | --- |
| An Adobe update changes undocumented XMP behaviour | Settings check per version; RawTherapee as fallback |
| DNG Converter licence forbids this use | Read it early; RawTherapee is independent |
| Photoshop scripting is changed or removed | Same adapter boundary; Lightroom Classic can make the finals instead (experimental) |
| A Lightroom update changes its catalog or plug-in interface | The catalog is rebuilt from the user's own each time; a stored check counts for one Lightroom version only; Photoshop stays the default |
| Adobe's developer terms limit what may be distributed | [Summary for the owner](legal/lightroom-sdk.md), to be decided before release |
| Other cameras behave differently | Test several makers before release |
| DNG sources fail through DNG Converter | Spike `ADOBE-1`; fall back to RawTherapee |
| macOS permission prompts confuse users | Explain before the prompt; detect refusal |
| Mac App Store sandbox | Notarized direct download |
| Engine looks differ | Explain at engine choice; show one frame side by side |

## Versions and build numbers

- [DESIGN] `VERSION` (one line, `MAJOR.MINOR.PATCH`, major 1 or more) and `BUILD_NUMBER` (one whole number, starts at 1) at the repository root are the only place the version and build number are kept.
- [DESIGN] `scripts/bump-version.sh <version> <build>` writes both files and nothing else. It refuses a malformed version, a version below the current one and a build number that does not grow. It runs under `bash` on all three systems.
- [DESIGN] `app/build.gradle.kts` reads `VERSION` and `BUILD_NUMBER`; `-Pkeylapse.version` and `-Pkeylapse.build` win. `./gradlew -q :app:keylapseVersion` prints `<version> <build>`. The CLI's `keylapse --version` is generated from `VERSION` at build time and ignores `-Pkeylapse.version`.
- [DESIGN] The build number is in the dmg name (`Keylapse-<version>-<build>-arm64.dmg`), the portable Linux archive, the deb file name and macOS `CFBundleVersion` (Compose `packageBuildVersion`). MSI and deb internal versions stay `MAJOR.MINOR.PATCH`, and the MSI file name stays jpackage's `Keylapse-<version>.msi`.
- [UNTESTED] `CFBundleVersion` in a packaged app: checked by the `native-bundle` suite step `bundle_build_number`.

### Release assets

[DESIGN] The one place asset names are written down. `.github/workflows/package.yml` (dispatch with `version`, `build`, `tag`, `dry_run`) attaches these to the existing draft release for the tag `v<version>-<build>`, and the locally built dmg uses the same name:

| Asset | Name |
|---|---|
| macOS (Apple silicon) | `Keylapse-<version>-<build>-arm64.dmg` (unsigned test builds: `...-arm64-UNSIGNED-test.dmg`, never uploaded) |
| Debian | `keylapse_<version>-<build>_amd64.deb` |
| Linux portable | `keylapse-<version>-<build>-linux-x86_64.tar.gz` |
| Windows | `Keylapse-<version>.msi` |
| Checksums | `SHA256SUMS`, one file over the four packages, written by `packaging/checksums.py` in the upload job |

The workflow uploads with `gh release upload --clobber`, fails if the draft does not exist or is not a draft, and never creates, edits or publishes a release. [UNTESTED] on GitHub until the dry-run exit test (`scripts/exit/s4890-real.sh`) has run.

#### Local fallback (macOS runner down)

[DESIGN] When GitHub's macOS runner is not available, build the dmg on an Apple silicon Mac:

```
KEYLAPSE_SIGN_IDENTITY="<Developer ID Application: ...>" KEYLAPSE_NOTARY_PROFILE=<keychain profile> \
    ./scripts/release-mac-local.sh <version> <build> <tag>
```

The identity and profile come only from the environment, never from the repository. The script checks the arguments against `VERSION` and `BUILD_NUMBER`, requires that the draft of `<tag>` exists (before the build starts), runs `package-mac.sh` signed and notarized, then uploads the dmg and `SHA256SUMS` with `gh release upload --clobber`. It keeps the other packages' lines of an existing `SHA256SUMS`, and reads the draft's assets back: it fails unless the dmg is listed with the local size. It prints `::release-step macos-local start|done|fail`.

It replaces the CI `macos-package` job's asset for that build only. It never creates, edits or publishes a release. [TESTED, fake `gh` and stub package script, `packaging/test_bundle.py`]; the real run is [UNTESTED] until the first-release step has run it.

## 11. References

- [DNG Converter command line](https://community.adobe.com/havfw69955/attachments/havfw69955/camera-raw/23452/1/DNG%20Converter%20Command%20Line.pdf)
- [Camera Raw supported cameras](https://helpx.adobe.com/camera-raw/desktop/dng-and-file-formats/camera-raw-plug-supported-cameras.html)
- [Camera Raw in Bridge needs a subscription](https://helpx.adobe.com/nz/bridge/desktop/troubleshoot/camera-raw-editing-not-enabled.html)
- [RawTherapee command line](https://rawpedia.rawtherapee.com/Command-Line_Options)
- [RawTherapee colour management](https://rawpedia.rawtherapee.com/Color_Management)
- [darktable command line](https://docs.darktable.org/usermanual/stable/en/special-topics/program-invocation/darktable-cli/)
- [Apple CIRAWFilter](https://developer.apple.com/documentation/coreimage/cirawfilter)
- [WWDC26: RAW with Core Image](https://developer.apple.com/videos/play/wwdc2026/305/)
- [LRTimelapse without Lightroom](https://lrtimelapse.com/?p=53032)
- [LRTimelapse changelog](https://mac.softpedia.com/progChangelog/LRTimelapse-Changelog-134588.html)
- Similar free tools: [Purelapse](https://github.com/Purelapse/purelapse), [GlideLapse](https://github.com/a15600712/glidelapse)

**Exports per engine.** [DESIGN] `RenderJournal.runDirectory(segments, source, engine)` names the chunk directory from the source folder and engine id; the app's request file is `export-request-<engine>.properties` and records the engine. Work left by the old scheme (`final-<hash of source>`, `export-request.properties`) is used only by the engine its journal names and is otherwise left alone. [TESTED, fake engine, macOS]

Drag renders (decisions 4531, 4607) come from the 4x proxy through their own `ProxyInputProvider` that skips the accuracy check; resting previews still need the check.

### Update and preview

`SequencePreview.updateAndPreview(open)` (state `UpdatingDeflicker`) starts `DeflickerController.start` with the caller's opener (`Session::deflickerEngine`; `AppState` has no session) or joins the run going on (`DeflickerRuns.current`). It goes on to the waiting state only when `DeflickerRuns.applied(job)` says that run applied a result; the outcome is read from the run, not from the job ending. Otherwise it ends idle with the controller's message. Cancel cancels the run; ordinary Play, an engine switch and closing end the update (Play leaves the run going). The controller's lock is never taken while the holder's monitor is held. `deflickerNotice(project)` gives the bar's notice. [TESTED with the fake engine, offscreen; UNTESTED on a real screen and with real engines.] **Deflicker switch.** `AppState.deflickerShown` (view-only like Boost; reset to on by `open`, `closeSequence`, `ApplyDeflicker`, `ClearDeflicker`, and any project or engine switch without offsets). `PreviewJobs.job(frame, deflicker = false)` resolves base and keyframes with an empty `DeflickerLayer`. `EngineQueues.uncorrected` shares the cache and is filled for the active engine only while the switch is off (jobs recomputed on a change of the engine record, as `appliedRecord` does for `normal`). While off it takes `normal`'s place for viewport, reach, hold, busy tracking (`EngineQueues.plain`, `counted`) and `readiness`; `normal` is set to `Reach.NONE` and keeps its jobs, so progress and the Steps list do not change. `PreviewReadiness.uncorrected` ties a reading to the setting; `SequencePreview` ignores a reading for the other setting, and `settingChanged()` re-evaluates after a switch. The viewer reads `uncorrectedStatuses` in ring slots `plainSlot(n)` (n + 500,000: below the boost distance of 1,000,000 and above any frame). Compare, filmstrip and grid read the normal statuses. [TESTED with the fake engine, offscreen; UNTESTED on a real screen and with real engines.]

**Export never-run notice.** [DESIGN] `deflickerWarnings` also returns a `DeflickerWarning` (text `NEVER_RUN_TEXT`, `canRun` only for the active engine) for a ticked engine whose record has no analysis and no offsets, instead of the "not applied" line; Clear gives the same record, so the text claims only the present state. Not for a one-frame range, and while a run is going the running notice wins. One message per engine; out-of-date text is unchanged. [TESTED, fake engine, offscreen] [UNTESTED] real screen, real engines.
