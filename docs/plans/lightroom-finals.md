# Plan: Lightroom Classic as an export option

Status, 2027-01-01: part 1 is built; the rest is proposed. Evidence is in [the spike notes](../spikes/lightroom-classic.md).

## What the user gets

On a Mac with Lightroom Classic and Adobe DNG Converter, the Export dialog and `keylapse render` can make the finals with Lightroom instead of Photoshop.

- After a one-time check, an export needs no clicks.
- It also gives 16-bit Adobe finals to people who have Lightroom but not Photoshop.
- Photoshop stays the default wherever it is the default today. Lightroom is used only when chosen.

What the user must accept, and is told before starting:

- Lightroom must be closed when the export starts, and cannot be used until it ends. Its window is visible.
- macOS asks once whether Keylapse may control Lightroom. Keylapse needs this to quit it.
- Afterwards, Lightroom opens again with the user's own catalog.

Not in this plan: Windows, DNG source files (the Adobe engine already refuses them), previews made by Lightroom, and comparing Photoshop and Lightroom in one export.

## Design

### 1. Lightroom is a way to make finals, not a third engine

Settings, keyframes, previews and deflicker all stay with the `adobe` engine. Only the program that makes the finals changes.

There is a trap. The `adobe` engine's version is Photoshop's version when Photoshop is in use, and projects, stored checks and unfinished exports all depend on it (`AdobeEngine.detect`). If Lightroom changed that version, choosing it would look like an engine update, and the app would ask to render every frame again.

So the program that makes the finals gets an identity of its own:

| Used for | Photoshop | Lightroom |
|---|---|---|
| Project version lock, controls, preview cache | as today | the same as without Lightroom |
| Stored 16-bit check | `adobe` + Photoshop version | `adobe-lightroom` + Lightroom version |
| Export journal, version check before every chunk | `adobe` + Photoshop version | `adobe-lightroom` + Lightroom version |

Existing projects, checks and unfinished exports stay valid. An unfinished Photoshop export cannot be continued with Lightroom, or the reverse, so the two never mix in one video.

### 2. A new empty catalog for each export

Keylapse builds a catalog from the structure of the user's own, as the spike did, in `<cache>/lightroom/Keylapse/Keylapse.lrcat`. The path is always the same, so Lightroom's list of recent catalogs gains one entry, not hundreds.

- macOS's own `/usr/bin/sqlite3` does the work, so no library is added. It rebuilt all 135 table definitions, 302 indexes and 29 triggers, passed the integrity check and left the source unchanged **[TESTED: sqlite3 3.54.0, macOS 27.2, a copy of a Lightroom 16.1 catalog; structure only, Lightroom did not open this one]**.
- The user's catalog must be opened with `immutable=1`. Plain `mode=ro` failed on a closed catalog with "unable to open database file" **[TESTED: same versions]**.
- `immutable=1` ignores changes still in a `-wal` file. If that file exists and is not empty, Keylapse stops and asks the user to open and quit Lightroom once.
- Only the rows and settings listed in `build_catalog` of `scripts/spikes/lightroom/spike.py` are copied. Copying more stopped the plug-in from starting **[TESTED, once]**.
- No catalog found: say "Open Lightroom Classic once, then quit it".

### 3. One Lightroom session per export

Keylapse develops frames in chunks of 25. Lightroom starts at the first chunk that needs it and stays open until the last frame is made.

1. Take a lock, so the app and the command line cannot both use Lightroom.
2. Check that Lightroom is not running. If it is, stop with a clear message.
3. Save which catalog the user had (`libraryToLoad20`), before changing anything.
4. Build the catalog, copy the plug-in into Lightroom's `Modules` folder, and start Lightroom with the new catalog in the background.
5. Wait up to 90 s for the plug-in to report ready. It took 4 to 6 s in the spike.
6. Send each chunk as a job file. The plug-in adds the photos, checks that each one has the requested settings, exports, and writes one result line per frame.
7. Ask Lightroom to quit, remove the plug-in and the catalog, and open the user's catalog again.

Keylapse and the plug-in exchange files in one private folder. The `lightroom://` link from the spike is dropped, so no web page can reach the plug-in.

The plug-in keeps the spike's safeguards: it works only in Keylapse's catalog, and only if every photo in it lies inside Keylapse's working folder. Without a session file it does nothing.

It exports through `session:renditions()` and `waitForRender()`, which return each failure as a value **[DOCUMENTED: SDK 8.0]**. The spike used `doExportOnCurrentTask()`, which reports nothing back and might show a dialog when a photo fails **[UNTESTED]**.

### 4. When something goes wrong

| Problem | What Keylapse does |
|---|---|
| Lightroom is open at the start | Does not start. "Quit Lightroom Classic, then start the export." |
| The plug-in is not ready in 90 s | Stops. Says to look at Lightroom for a message, suggests opening and quitting it once after an update, and offers Photoshop if it is available |
| macOS refuses control of Lightroom | Explains where to allow it. This comes up during the one-time check, not at the end of a long export |
| One frame fails | Reported and retried once, as today |
| Lightroom quits or stalls for 3 minutes | Stops the export. Finished chunks are kept and it can be continued |
| The user cancels | The plug-in stops after the current photo, then Lightroom is asked to quit |
| Keylapse itself crashes | The plug-in stops working when Keylapse's "alive" file is 2 minutes old. At its next start Keylapse removes the plug-in and offers to open the user's catalog |

Keylapse never force-quits Lightroom. If it does not quit, the user is told and the finished video is unaffected.

Today a failure of the whole engine is retried once for every frame, which would start Lightroom 25 times. It can also be stored as a failed 16-bit check. Part 3 adds a separate "engine stopped" error that ends the render and stores nothing.

## Parts

Each part is merged to `develop` on its own after `./scripts/test.sh` passes. Automated tests never start Lightroom.

### Part 1: separate identity for the finals program (built)

No visible change, except that a cancelled 16-bit check is no longer stored as a failed one.

- `RawEngine.kt`: an engine may name a `separateFinalsMaker()`. Everything reads it through the extensions `finalsMaker()` and `finalsRef()`, because an engine wrapped with `by` would otherwise report the version of the engine inside it. No engine names one yet.
- `EngineVerifier.kt` stores results under that identity, and nothing when the check is cancelled.
- `FinalRender.kt` uses it for the journal and for the version check before every chunk.
- `RenderRunner.kt`, `VerifyCommand.kt` and `ExportState.kt` use it for the stored check and the version lock.

### Part 2: the catalog

New files in `engine-adobe/.../adobe/lightroom/`.

- `LightroomPrefs.kt`: find the newest `Lightroom Classic CC * Startup Preferences.agprefs` and read `libraryToLoad20`. Never writes to it.
- `CatalogBuilder.kt`: build the catalog as in design 2. Run `sqlite3` with an argument list and send its output to files, because `ProcessRunner` keeps only the last lines.
- `RestoreRecord.kt`: remember the user's catalog in the app's data folder. Never record a path inside Keylapse's own folder, or a crash would lose the user's catalog path.

Done when:
- a made-up source catalog, with quotes, spaces and accents in its path, gives a catalog that passes `integrity_check` and has the same structure
- the source file's checksum and folder listing are unchanged
- test names, keywords, photo paths and personal settings placed in the source do not appear anywhere in the bytes of the result
- a non-empty `-wal`, a missing catalog and a damaged catalog each give their own message
- tests needing `sqlite3` are reported as skipped where it is missing.

Testing: medium.

### Part 3: the plug-in and the session

- `engine-adobe/src/main/resources/lightroom/`: `Info.lua`, `Init.lua`, `Job.lua`, `Menu.lua`, based on the spike. Plug-in ID `io.github.brianm998.keylapse.lightroom`.
- `LightroomSession.kt`: steps 1 to 7 above. Starting, quitting and finding a running Lightroom sit behind a small interface, so tests use a stand-in.
- `LightroomFinals.kt`: turns a chunk into a job file and checks every result. Move the TIFF and JPEG checks out of `PhotoshopFinals.kt` so both use the same ones.
- `RawEngine.kt`: add `suspend fun finishFinals()`, which does nothing by default, and `EngineStoppedException`.
- `FinalRender.kt`: let `EngineStoppedException` end the render. Call `finishFinals()` after the last chunk, before videos are joined, and again on every way out.
- `EngineVerifier.kt`: store nothing after `EngineStoppedException`, and always call `finishFinals()`.
- `AdobeEngine.kt`: accept `LightroomFinals` beside `photoshop`. `detect()` stays as it is; `separateFinalsMaker()` and `finishFinals()` go to Lightroom.
- `AdobeApps.kt` and `AdobeSupport.kt`: add `LIGHTROOM` (`com.adobe.LightroomClassicCC7`), marked proven on macOS only after Gate A.

The settings check in the plug-in compares every value Keylapse wrote, and accepts "As Shot" when no temperature was set.

Done when, with a stand-in for Lightroom:
- three chunks run in one session, with one start and one quit
- an engine that stops in a chunk is called once, not once per frame, and finished chunks can be continued
- `finishFinals()` runs after success, failure and cancellation
- every row of the "goes wrong" table has a test
- ignored settings, a missing file, a half-written file and a wrong bit depth each fail only that frame
- the `Modules` folder ends as it began, also after an error
- the plug-in refuses another catalog, and a photo from outside the working folder.

Testing: full.

### Part 4: command line

- `verify/.../EngineChoice.kt`: add `FinalsProgram` (`PHOTOSHOP`, `LIGHTROOM`, `DNG_CONVERTER`), `lightroomInstalled` in `EngineFacts`, and the program in `EngineOption`. The table of defaults does not change.
- `cli/.../Wiring.kt`, `RenderCommand.kt`, `VerifyCommand.kt`: `--finals photoshop|lightroom`. Refuse it with RawTherapee, and refuse Lightroom in CI and pipeline runs, as `corpus run --photoshop` already is.
- `DoctorCommand.kt`: list Lightroom as optional.
- `CorpusRender.kt`: hide Lightroom from corpus runs.
- `scripts/real-checks.sh --lightroom`: the owner's run for Gate A. It writes a report without personal paths.

Done when:
- without `--finals`, every existing command behaves as before
- choosing Lightroom does not change the engine version of a project
- a test proves that Lightroom cannot start when `CI` or a `MASON` variable is set.

Testing: medium.

### Gate A: the owner runs it once

`./scripts/real-checks.sh --lightroom`, about 100 frames, with the owner's real catalog as the source of the structure. The app gets no Lightroom option until this passes.

| Must pass | Why it is open |
|---|---|
| The catalog opens every time, from a real, large catalog | once so far, from a small one |
| Four chunks in one session, started by file | the spike did one job per start, started by link |
| Lightroom starts in the background | not tried |
| Stored 16-bit and settings checks; previews match | measured by the spike's own script, not by Keylapse |
| Every Adobe slider changes the picture | only exposure, temperature and tint tried |
| 8-bit TIFF and JPEG, and a photo in portrait orientation | not tried; the JPEG quality value is to be matched to Photoshop's 12 |
| A damaged raw gives an error for that frame and no dialog | not tried |
| Cancel, then continue | not tried |
| The user's catalog is open again at the end, unchanged | not tried |

If the catalog does not open reliably, stop here. The fallback is to ask the user to create an empty catalog once, by hand.

### Part 5: the app

- `ExportState.kt`, `ExportDialog.kt`: a "Finals made with" choice, Photoshop or Lightroom Classic, shown only when the Adobe engine exports and Lightroom is installed. `photoshopNotice` becomes `finalsNotice`. The button says "Start export (opens Lightroom)".
- The choice is saved in the export request file, so continuing uses the same program. It is remembered in the project as an optional field with a new schema version; older files have none.
- `unavailableFormats` and "Install Photoshop for 16-bit" mention Lightroom when it is installed.
- `EngineController.kt`: the 16-bit status shown in the dialog follows the chosen program. The Engine panel and version lock do not change.
- `FirstRun.kt`, `FirstRun.properties`: a Lightroom entry with a Check button. This is where macOS asks for permission.
- On start-up: clean up after a crash, and offer to open the user's catalog.
- `packaging/macos/Info-extra.xml` and `entitlements.plist`: mention Lightroom in the permission text. Run the `native-bundle` check.

Done when:
- offscreen pictures cover the dialog with Photoshop, with Lightroom, with both and with neither
- a project saved before the change opens and exports as before
- switching between the programs never asks to accept an engine update
- an export stopped with one program is not offered for continuing with the other.

Testing: full.

### Part 6: documents

Update the user guide (set up, export, common problems), the technical guide (Lightroom finals, pitfalls, its "Not tested" line), D5 and the backlog in `STARTUP.md`, and the spike notes with Gate A's results. Before release, read Adobe's SDK terms and record them in `docs/legal/`; the plug-in itself contains only our code.

Testing: none.

### Gate B: a long run

One export of 1,000 frames or more with Lightroom, unattended. Record time, memory and disk use, and repeat the speed comparison with Lightroom closed while Photoshop works. Until then the app calls the option "experimental" and promises no speed gain.

## Order

Part 1 is done. Then 2, 3, 4, Gate A, 5, 6, Gate B.

## Speed, later

Adding photos took 32 of 51 s in the spike, more than exporting them. The first thing to try is adding the next chunk while the current one exports. Measure it after Gate B, and only if the time matters.
