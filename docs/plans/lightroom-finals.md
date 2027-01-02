# Plan: Lightroom Classic as an export option

Status, 2027-01-01: all six parts are built and Gate A has passed. Gate B is ready to run; it and the owner's decision on [Adobe's developer terms](../legal/lightroom-sdk.md) are open. Evidence is in [the spike notes](../spikes/lightroom-classic.md).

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
- `immutable=1` ignores changes still in a `-wal` file. If that file exists and is not empty, Keylapse stops and asks the user to open and quit Lightroom once. Closing Lightroom normally leaves it empty or removes it **[TESTED: Lightroom Classic 16.1]**.
- Only the rows and settings listed in `build_catalog` of `scripts/spikes/lightroom/spike.py` are copied. Copying more stopped the plug-in from starting **[TESTED, once]**.
- No catalog found: say "Open Lightroom Classic once, then quit it".

### 3. One Lightroom session per export

Keylapse develops frames in chunks of 25. Lightroom starts at the first chunk that needs it and stays open until the last frame is made.

1. Take a lock, so the app and the command line cannot both use Lightroom.
2. Check that Lightroom is not running. If it is, stop with a clear message.
3. Save which catalog the user had (`libraryToLoad20`), before changing anything.
4. Build the catalog, copy the plug-in into Lightroom's `Modules` folder, and start Lightroom with the new catalog in the background.
5. Wait up to 90 s for the plug-in to report ready. It took 4 to 7 s in the spike.
6. Send each chunk as a job file. The plug-in adds the photos, checks that each one has the requested settings, exports, and writes one result line per frame.
7. Ask Lightroom to quit, remove the plug-in and the catalog, and open the user's catalog again.

Keylapse and the plug-in exchange files in one private folder. The `lightroom://` link from the spike is dropped, so no web page can reach the plug-in.

The plug-in keeps the spike's safeguards: it works only in Keylapse's catalog, and only if that holds no photo other than those the plug-in added itself. (The spike compared paths, which fails when Lightroom spells an accent in a folder name differently.) Without a session file it does nothing.

It exports through `session:renditions()` and `waitForRender()`, which return each failure as a value **[DOCUMENTED: SDK 8.0]**. The spike used `doExportOnCurrentTask()`, which reports nothing back and might show a dialog when a photo fails **[UNTESTED]**.

To stop an export that has begun, the plug-in cancels its progress scope. Leaving the loop does not stop it, and `skipRender()` works only before the export starts **[DOCUMENTED: SDK reference, and Adobe's forum]**.

### 4. When something goes wrong

| Problem | What Keylapse does |
|---|---|
| Lightroom is open at the start | Does not start. "Quit Lightroom Classic, then start the export." |
| The plug-in is not ready in 90 s | Stops. Says to look at Lightroom for a message, suggests opening and quitting it once after an update, and offers Photoshop if it is available |
| macOS refuses control of Lightroom | Explains where to allow it. This comes up during the one-time check, not at the end of a long export |
| One frame fails | Reported and retried once, as today |
| Lightroom quits or stalls for 3 minutes (Lightroom 13 to 14.0 could wait forever for a damaged photo **[DOCUMENTED: Adobe's forum]**) | Stops the export. Finished chunks are kept and it can be continued |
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

### Part 2: the catalog (built)

Nothing in the app uses it yet. In `engine-adobe/.../adobe/lightroom/`:

- `LightroomPrefs.kt` reads which catalog Lightroom opens next. It never writes to Lightroom's settings.
- `CatalogBuilder.kt` builds the empty catalog as in design 2, then checks that every definition was copied exactly and that the result is sound. Each failure has its own message for the user.
- `RestoreRecord.kt` remembers the user's catalog. It refuses a path inside Keylapse's own folder, so a crash cannot lose the user's.

Built from a copy of a Lightroom 16.1 catalog, the result has the same structure, rows and file settings as the spike's, apart from the random IDs **[TESTED: sqlite3 3.54.0, macOS 27.2]**. Lightroom opened the ones made by this code in all 8 starts of Gate A's first run **[TESTED: Lightroom Classic 16.1]**. With the setting for no backups, added after that, they opened in all 9 starts of the second run.

### Part 3: the plug-in and the session (built)

Nothing in the app uses it yet. It ran in Lightroom itself for Gate A **[TESTED: Lightroom Classic 16.1, macOS 27.2]**.

- `engine-adobe/src/main/resources/lightroom/`: the plug-in. `Job.lua` describes the files it exchanges with Keylapse.
- `LightroomSession.kt`: steps 1 to 7 of design 3, and `cleanUpAfterCrash()` for part 5.
- `LightroomApp.kt`: starting, finding and quitting Lightroom, behind an interface so that tests use a stand-in.
- `LightroomPlugin.kt`: puts the plug-in in place and takes it away. It leaves any other plug-in alone.
- `LightroomFinals.kt`: turns a chunk into a job and opens every file. `FinalChecks.kt` holds the file checks it shares with Photoshop.
- `RawEngine.kt`: `finishFinals()` and `EngineStoppedException`. `FinalRender.kt` and `EngineVerifier.kt` use both.
- `AdobeEngine.kt` accepts `LightroomFinals`. `AdobeApps` finds Lightroom, and `AdobeSupport` marks it proven since Gate A passed.

Tests play every row of the table in "When something goes wrong". Most use a stand-in that runs on every system. The plug-in itself is run by the `lua` program with a made-up SDK, and those tests are skipped where `lua` is missing, as `CatalogBuilder`'s are without macOS's `sqlite3`.

### Part 4: the command line (built)

Lightroom is used only with `--finals lightroom`; the table of defaults has not changed. Gate A ran through these commands **[TESTED: Lightroom Classic 16.1, macOS 27.2]**.

- `verify/.../EngineChoice.kt`: `FinalsProgram`, and the program in `EngineOption`. Asking for a program does not need a check that has passed: the check runs before the first render.
- `keylapse render` and `keylapse verify` take `--finals photoshop|lightroom`. It is refused with RawTherapee, and Lightroom is refused when `CI` or a `MASON` variable is set (`EngineSelector.kt`).
- `LightroomSession.openUserCatalogOnce`: the 16-bit check and the render each start and quit Lightroom, but the user's catalog is opened again only once, at the very end, also after a failure or Ctrl-C. Part 5 needs the same around a check and an export in the app.
- Ctrl-C now lets `keylapse verify` clean up too, as `keylapse render` did.
- `keylapse doctor` lists Lightroom as optional, and corpus runs never see it.
- `scripts/real-checks.sh --lightroom` (`LightroomRealChecks.kt`) is the owner's run for Gate A.

The run for Gate A was rehearsed on a Mac with real raws and a stand-in for Lightroom that made its files with DNG Converter: nine starts, one opening of the user's catalog, every check passed except portrait orientation. That one showed that the DNG Converter route ignored the orientation of a raw. It now turns its pictures upright, so Lightroom must do the same for previews and finals to match; Gate A checks it.

### Gate A: the owner runs it once

`./scripts/real-checks.sh --lightroom`, 100 frames, with the owner's real catalog as the source of the structure. Lightroom opens about ten times. The report goes to `cli/build/lightroom/gate-a.md` and names no folder or catalog; it also asks which dialogs appeared. The app gets no Lightroom option until this passes.

| Must pass | Why it is open |
|---|---|
| The catalog opens when built from a real, large catalog | 5 of 5 opened, all built from a small one |
| Lightroom quits when asked | the spike's own script did this each time; Keylapse's has not been tried |
| Four chunks in one session, started by file | the spike did one job per start, started by link |
| Lightroom starts in the background | not tried |
| Stored 16-bit and settings checks; previews match | measured by the spike's own script, not by Keylapse |
| Every Adobe slider changes the picture | only exposure, temperature and tint tried |
| 8-bit TIFF and JPEG, and a photo in portrait orientation | not tried; the JPEG quality value is to be matched to Photoshop's 12 |
| A damaged raw gives an error for that frame and no dialog | not tried |
| Cancel, then continue | not tried |
| The user's catalog is open again at the end, unchanged | not tried |

**First run, 2027-01-01** (Lightroom Classic 16.1, DNG Converter 19.1, macOS 27.2, Mac17,15): not passed yet.

- Passed **[TESTED, once]**: stored 16-bit, settings and preview match; 100 frames in chunks of 25 in one start (412 s), never in front; 8-bit TIFF and JPEG; portrait; a damaged raw; cancel, then continue; the photos unchanged.
- Failed: the sliders could not be tried, because Lightroom was still open from the export before. It had asked whether to back up the catalog. Keylapse's catalog had no backup setting, and Lightroom's default is once a week. `CatalogBuilder` now writes "never" into it; in the second run Lightroom did not ask.
- To repeat with the owner's real catalog: this run used the small one left by the catalog test, so opening from a real catalog and leaving the owner's own unchanged were still open.
- "Lightroom quits when asked" passed wrongly, because only the asking was counted. It now needs Lightroom to be seen closed within Keylapse's 60 s limit.

**Second run, 2027-01-01: passed**, all 13 checks, same versions and machine, no dialogs **[TESTED, once]**.

- The owner's real catalog (43 MB) was the source. It was byte for byte the same until it was opened again, once, at the end.
- Lightroom started 9 times and closed each time when asked, the slowest after 9 s. It was never in front.
- 100 frames took 203 s, including starting, closing and joining the video. All nine remaining sliders changed the picture.
- A damaged raw failed alone, with "unexpected end of file" and no dialog.

Still open **[UNTESTED]**: a catalog of several gigabytes; more than 100 frames in one start; other cameras; whether the JPEG quality equals Photoshop's 12 (its first quantisation table adds up to 109; Photoshop's has not been measured beside it); other Lightroom versions.

If the catalog does not open reliably, stop here. The fallback is to ask the user to create an empty catalog once, by hand.

### Part 5: the app (built)

Tested with the fake engine, a stand-in for Lightroom and offscreen pictures. The app itself has not yet made an export with Lightroom **[UNTESTED]**; the same session and checks ran from the command line for Gate A.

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

### Part 6: documents (done)

Update the user guide (set up, export, common problems), the technical guide (Lightroom finals, pitfalls, its "Not tested" line), D5 and the backlog in `STARTUP.md`, and the spike notes with Gate A's results. Adobe's developer terms are summarised in [docs/legal/lightroom-sdk.md](../legal/lightroom-sdk.md) for the owner to decide before release; the plug-in itself contains only our code.

Testing: none.

### Gate B: a long run

One export of 1,000 frames or more with Lightroom, unattended. Record time, memory and disk use, and repeat the speed comparison with Lightroom closed while Photoshop works. Until then the app calls the option "experimental" and promises no speed gain.

The run is built but has not been done **[UNTESTED]**. Only the owner starts it, because both programs open on the screen:

```bash
./scripts/lightroom-long.sh FOLDER
```

- `FOLDER` needs 1,000 raws. With fewer, `--repeat` uses copies of them more than once, and the report gives the number of different photos. Repeated photos still test time, memory, disk use and one long session, but not 1,000 different files.
- Quit Lightroom and Photoshop first; the run stops before it starts anything if either is open. Stay until it says that you can leave: macOS may ask whether Terminal may control them.
- First, 100 frames with Photoshop while Lightroom is closed. Then 1,000 with Lightroom while Photoshop is closed. The speed of both is compared over the same first 100 frames. At the speeds seen so far (5.8 and about 2 s per frame) this takes about an hour.
- Once a second it notes the memory of Keylapse and of the Adobe program, the working folder, the temporary catalog and the free disk space. DNG Converter's memory is not measured.
- It fails when a frame is missing from the video, working files stay behind, more disk is used than Keylapse asked for, Lightroom is started again between chunks, the owner's catalog or photos change, or the catalog is not open again at the end. Growing memory or falling speed is marked "LOOK", for a person to judge.
- The report is `build/lightroom-long-*/gate-b.md`. Read it for personal paths before it goes into the repository.

`scripts/test_lightroom_long.py` tests the run with stand-ins for Keylapse, Lightroom and Photoshop. With `--rehearse` the real Keylapse uses RawTherapee for both parts and nothing opens: 100 and 160 frames from 150 photos passed on 2027-01-01 **[TESTED: RawTherapee 5.13, macOS 27.2, Mac17,15]**. What only the real programs can show, such as Lightroom's memory, was not part of that.

## Order

Parts 1 to 6 and Gate A are done. Gate B is next.

## Speed, later

Adding photos took 32 of 51 s in the spike, more than exporting them. The first thing to try is adding the next chunk while the current one exports. Measure it after Gate B, and only if the time matters.
