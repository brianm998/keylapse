# Keylapse: specification

Evidence labels: **[TESTED]** we ran it and saw the result; **[DOCUMENTED]** stated by the vendor, not run by us; **[DESIGN]** a recommendation, open to change; **[UNTESTED]** needs a spike or test before anyone relies on it. Keep the labels when copying facts into tickets.

Commands, templates, algorithms and pitfalls are in [docs/technical-guide.md](docs/technical-guide.md) ("the guide" below). IDs such as `CORE-3` are the backlog IDs used in both files.

## Problem

Timelapse photographers who shoot raw need to change development settings gradually across hundreds of frames, remove flicker, and render a high-quality video. LRTimelapse does this; Keylapse aims to be a free app that covers its core with a choice of raw engines.

Keylapse is for photographers with a folder of raw frames who want a free, open-source tool. The first iteration is a command-line tool; the desktop app follows.

## Goals

- Import a folder of raw frames and read its metadata.
- Keyframe development settings, with interpolation between keyframes.
- Drive existing raw engines (RawTherapee, Adobe DNG Converter, Photoshop or Lightroom Classic), several per sequence, each with its own settings and its own locked version.
- Edit against fast 8-bit previews, then render finals again from the raws in 16-bit, unless the user chooses 8-bit or the engine offers nothing else; those finals are labelled 8-bit.
- Remove flicker by measuring previews and correcting exposure in the raw settings.
- Export 10-bit or better video.
- Verify every engine on each machine and version: real 16-bit output, and settings that take effect.
- Run on macOS, Linux and Windows from one Kotlin code base.
- Copy raw photos from a memory card into a folder the user chooses, with names that start with the capture date.
- Never create, change or delete anything in the user's source folder.

## Non-goals

Not planned:

- A raw decoder or developer of our own.
- Matching one engine's look to another, or converting edits between engines. Copying shared values (exposure, temperature, tint) as a starting point (D17) is not matching.
- Intel Macs, or macOS older than 14.
- Importing from a card never moves, erases or ejects anything, does not convert to DNG, and makes no second backup copy.

After the first public release: holy grail (day-to-night exposure compensation), Apple Core Image engine, darktable engine, curves, masks, gradients, animated crop, Lightroom Classic round trip.

## Approach

### Stack

Kotlin on JDK 21, Gradle multi-module build, `kotlinx.serialization`, coroutines, and Compose Desktop for the interface from Milestone 3. ExifTool, FFmpeg and the raw engines run as external programs. Base package and bundle ID: `io.github.brianm998.keylapse`.

### Platforms

| | macOS 14 or later, Apple silicon | Linux, x86_64 | Windows, x86_64 |
| --- | --- | --- | --- |
| Command line and desktop app | Yes | Yes | Yes |
| RawTherapee | Yes **[TESTED: 5.13, Apple M5 Ultra, macOS 27.2]**, needs macOS 26 or later for that build | Yes **[TESTED: 5.10 on Ubuntu 24.04]** | Yes **[UNTESTED]** |
| DNG Converter previews | Yes **[TESTED]** | No, Adobe has no Linux version | Milestone 2 spike **[UNTESTED]** |
| Photoshop finals | Yes, through AppleScript **[TESTED]** | No, Adobe has no Linux version | Milestone 2 spike; needs a different bridge from AppleScript **[UNTESTED]** |
| Lightroom Classic finals (experimental) | Yes, with its own plug-in **[TESTED: 16.1, macOS 27.2, 100 frames, command line]** | No, Adobe has no Linux version | Not planned yet **[UNTESTED]** |

- Kotlin and Compose carry over, but finding tools, paths, process control, file cloning and packaging differ. Keep these behind small platform interfaces; no other module checks the operating system.
- File cloning is an optimisation. Where it is unavailable, copy a chunk at a time.
- Windows limits a command line to about 32,000 characters, so batches must be sized by length as well as by frame count.
- The owner's machines are all Macs. Linux and Windows are tested in CI on GitHub, which does not replace trying the app by hand on each before release.

### Pipeline

1. **Import:** ExifTool reads the whole folder in one batch.
2. **Choose engines:** one or more per sequence, one active at a time. Each engine keeps its own version, base values, keyframes and deflicker result in the project. An engine is set up for a sequence when it has at least one keyframe. All set-up engines keep keyframes on the same frames: an edit that adds, moves or removes a keyframe frame in one engine does the same in the others, in the same undo step; added frames keep the other engine's curve value there.
3. **Edit:** the user sets keyframes.
4. **Resolve:** combine the settings layers for each frame.
5. **Write settings** in the engine's format, in an app-owned working folder.
6. **Preview:** the engine renders 8-bit frames into a cache.
7. **Deflicker:** measure previews, adjust the deflicker layer, repeat.
8. **Final:** the engine renders finals in chunks: 16-bit TIFFs unless the user chooses 8-bit (TIFF or JPEG) or the engine offers nothing else, and then they are labelled 8-bit. The user chooses whether to save the video (default), the photos, or both; photos are kept only in a new folder the user chose.
9. **Encode:** FFmpeg encodes each chunk to ProRes, then joins them by stream copy.

Preview pixels never reach the final video. Final TIFFs go from engine to FFmpeg as files and never pass through Java or Compose image classes, which usually hold 8 bits per channel.

### Components [DESIGN]

| Module | Responsibility | Depends on |
| --- | --- | --- |
| `core` | Domain model, interpolation, layers, deflicker maths. Pure Kotlin, no I/O | nothing |
| `process` | External process runner: timeout, cancel, logs, stall detection | nothing |
| `transfer` | Reads a card, copies and verifies photos | `core`, `metadata`, `process` |
| `project` | Project file, migration, working folder | `core` |
| `corpus` | Test corpus format: sequences, settings per engine, cases (D16); the corpus runner and its output checks | `core`, `project`, `process`, `engine-api`, `video` |
| `metadata` | ExifTool wrapper | `core`, `process` |
| `engine-api` | Engine interface, capability model, fake engine for tests | `core` |
| `engine-rawtherapee` | RawTherapee adapter | `engine-api`, `process` |
| `engine-adobe` | DNG Converter, Photoshop and Lightroom Classic adapter (Milestone 2) | `engine-api`, `process` |
| `verify` | Bit-depth and settings checks | `engine-api` |
| `video` | FFmpeg wrapper | `process` |
| `render` | Chunking and retry; queue, cache and resume from Milestone 3 | `engine-api`, `process`, `video` |
| `cli` | Command-line tool | all of the above |
| `app` | Compose Desktop interface (Milestone 3) | all except `cli` |

The engine interface is in guide section 2. Only exposure, temperature and tint are shared between engines; every other control belongs to its engine.

### Interface

The photo is the centre of the app. The layout follows the general arrangement of Adobe Lightroom, which photographers already know. LRTimelapse is a reference for features only, never for the interface: no window dominated by a metadata table with curves drawn over the preview. **Required by the owner:** the central view, the thumbnail strip, and controls on both sides. The details below are **[DESIGN]**.

```
+--------------------------------------------------------------+
| Sequence name       Frame | Grid | Compare | Keyframes   Export |
+------------+------------------------------------+------------+
| LEFT       |                                    | RIGHT      |
| Steps      |                                    | Histogram  |
| Sequence   |                                    |            |
| Engine     |           CENTRAL VIEW             | Basic      |
| Keyframes  |                                    | controls   |
| History    |                                    | Deflicker  |
+------------+------------------------------------+------------+
| Play  |<  >|   frame 42 / 832   24 fps                       |
| Curves (can be hidden)                                       |
| Thumbnail strip (can be hidden)                              |
+--------------------------------------------------------------+
```

- **Central view**, one of:
  - **Frame:** a single frame, fitted or zoomed. Playback happens here.
  - **Grid:** a scrolling grid of frames with adjustable thumbnail size, for finding frames and selecting several. A **Fit** button beside the size slider lays out all shown frames as large as possible without scrolling (down to a minimum photo size); it is on by default for Keyframes, off for All frames, and moving the slider turns it off. **[DESIGN]**, covered by offscreen tests, not yet tried by hand.
  - **Compare:** two frames, before and after, or the same frame rendered by two engines, side by side.
  - Views share one interface, so another can be added without changing the panels or the strip.
- **First view:** a sequence whose active engine already has keyframes opens in the keypoint view, Grid with the Keyframes filter, whatever view was saved in `layout.json` (the current frame is frame 1 if it has a keyframe, otherwise the first keyframe; the selection is empty). Without keyframes it opens with All frames and the view unchanged. A popped-out frame window stays out. Keyframes added by hand, an engine switch, undo and redo do not change the view. **[DESIGN]**, covered by unit tests, real-screen use **[UNTESTED]**.
- **Thumbnail strip:** the whole sequence along the bottom, with marks for keyframes, exposure steps, frames still rendering and failed frames. Dragging along it scrubs through the sequence. It shows the whole sequence unless the keyframe filter is on (the **All frames | Keyframes** selector at the right end of the playback bar, always in view, with the current keyframe's number and the number of keyframes such as `21/30` (`–/30` off a keyframe) in both modes, or View > Show only keyframes with Command/Ctrl+K); the grid and the curves follow the same filter. With the filter on, filmstrip and grid tiles read `FRAME (K/N)` (for example `1429 (21/30)`: the real frame number, then the keyframe's place among the keyframes and their count, so the gaps stay visible) and drop the solid ◆, which is redundant there (◇ for a keyframe not yet reviewed stays; on a narrow tile the marks move to a line above the number so it is never cut off); with All frames they show the plain number and ◆. With the filter on, grid tiles also show temperature and tint with a ◆ for values keyed on that frame (on lines above the frame number when the tile is narrow); with it off, or for an engine without those controls, they show none. **[DESIGN]**, with the behaviour covered by unit tests, not yet tried by hand.
- **Boost:** a view-only switch (the Boost button on the playback bar, or View > Boost with Command/Ctrl+B) that shows photos with Vibrance and Saturation at the engine's maximum, so colour casts are easy to see while setting temperature and tint. While Boost is shown, those two sliders show the engine's maximum and are disabled ("Set to maximum by Boost"; display only, the real values return when Boost goes off, and during playback they show the real values and work), a "Boost" label marks boosted pictures, playback shows normal pictures, and it never reaches the project file, undo history, curves, deflicker or exports. **[DESIGN]**, with the rendering covered by unit tests with the fake engine, not yet tried by hand.
- **Curves:** a strip above the thumbnails, on the same frame axis, showing exposure, luminance and settings over time. It never covers the photo.
- **Steps [DESIGN]:** the top group of the left panel, shown only with a sequence open. It lists the four steps of the active engine, each with a symbol as well as a colour and an accessible name: **Keyframes** (`12 set`, and how many are still to review), **Preview** (`412 of 832`, with `about 6 min left` once enough frames have really been rendered; cache hits are not counted and no time is shown while playback or a slider drag holds rendering; failed frames and an unavailable engine need attention), **Deflicker** (not run, pass number, converged, best correction kept, out of date) and **Export** (not exported, exported, only frames a to b exported, incomplete, edited since the last export, or running). Nothing is stored as "done": the steps are worked out from the project, the previews' progress, the deflicker controls and the engine's render record (`RenderEntry.fingerprint` against `RenderFingerprint.of`), so an edit, an undo or an engine switch changes them by itself, and an up-to-date export is still shown as exported after a restart. The render record is read off the UI thread when a sequence opens and after each export ends. Clicking a step expands the Keyframes group, goes to Frame view, shows the right panel with its Deflicker group open, or opens the Export dialog; no step is ever disabled because an earlier one is not done. Covered by unit tests of the derivation and the estimate and by offscreen panel tests, including clicks on the rows. [UNTESTED: on a real screen, with real engines, and the estimate against real render times.]
- **Preview Sequence [DESIGN]:** plays the whole sequence from frame 1 with the current edits and deflicker once every picture of the active engine is ready. The playback bar's **Preview Sequence** button, View > Preview Sequence (Shift+Command/Ctrl+P), a click on the Preview step and the Deflicker panel's offer after a run share one state (`SequencePreview`: idle, waiting, playing, finished with the failed frames). All ready: it plays at once. Otherwise it waits and shows `412 of 832, about 6 min left` (the Steps estimate) with **Play now** and **Cancel**, and starts by itself. While it waits nothing plays, so the queues keep `Reach.ALL`, and the normal queue is not held for Boost (playback shows the normal pictures). Readings are tied to the project the queues were last given, so an edit, undo or finished deflicker run keeps it waiting for the new pictures. Ordinary Play, an engine switch, closing the sequence and Cancel end the wait; an engine that cannot render ends it with the reason. A failed frame counts as finished and is listed, before and after playing. It uses the chosen frame rate and Loop, not the keyframe filter, and with the frame window popped out it leaves the main view alone. The Deflicker panel never starts it by itself. Covered by offscreen tests with the fake engine (state holder, Boost, bar width at 640 px). The whole workflow on a full real sequence (edit, Preview Sequence, Update and preview, the Deflicker switch off, export) has a check, `./scripts/real-checks.sh --workflow` (`RealWorkflowTest`, tag `workflow-real`, task 5034); its full run is **not run** yet ([docs/results/whole-workflow.md](docs/results/whole-workflow.md)). [UNTESTED: on a real screen, with real engines, and the time estimate against real render times.] **Update and preview [DESIGN]:** when the active engine's deflicker is STALE the bar shows "Deflicker is out of date", and when it has neither analysis nor offsets "Deflicker not applied" (an old project with offsets but no analysis gets no notice), each with **Update and preview** (also View > Update and Preview, no shortcut key, and the Deflicker panel's offer for a STALE result). One click runs the deflicker through `DeflickerController.start` (or joins the run going on), shows its stage text with **Cancel**, and only when the run applied a result (CONVERGED or BEST_EFFORT) waits as above and plays from frame 1; a cancelled, failed or edit-stopped run ends idle with the controller's message. Ordinary Play ends only the wish to play; the run goes on. Preview Sequence itself is unchanged and never starts deflicker. The run is one undo step and keyframes stay as they are. [UNTESTED: on a real screen and with real engines.] **Deflicker switch [DESIGN]:** beside Boost on the bar (and View > Show Deflicker, no shortcut key) a view-only switch, on by default, shows the same edit with or without the deflicker correction in the Frame view, the frame window and playback; the picture says "Without deflicker" while it is off. It never reaches the project file, undo history, curves, deflicker runs or exports. It is disabled without offsets on the active engine and goes back to on when a sequence opens, a deflicker run is applied, the offsets are cleared or the engine has none. Filmstrip, grid and Compare keep the corrected pictures. Preview Sequence waits for the pictures of the setting in force. With Boost on, the paused view shows the boosted corrected picture ("Boost"); playback follows the switch. [TESTED with the fake engine, offscreen; UNTESTED on a real screen and with real engines.]
- **Export and deflicker [DESIGN]:** the Export dialog warns, apart from the problems that stop a start, when a ticked engine's deflicker analysis is out of date (its offsets are kept and used) or a deflicker run is going on now. With several engines it names the engine. **Run deflicker** closes the dialog, shows the right panel with the Deflicker group open and starts the run through the deflicker controller with its current options; it is offered only for the active engine. The warning never blocks **Start export**, and the choices survive reopening. Apart from the warning, the dialog shows one neutral line for each ticked engine, from that engine's own record: `Deflicker: applied.` (also when it did not fully converge, or was measured before the last edits, with the reason added), `Deflicker: not applied. It has not been run for this engine, or was cleared.`, or, for an analysis without offsets, that it was run and needs no correction. For an engine whose out-of-date warning is showing the line is left out, so the fact is said once. The running view shows the same line under the stage list (no symbol, no count), taken from the project as read at the start, so edits, Clear and deflicker runs meanwhile do not change it; it is also in the diagnostics. Export never measures flicker; it applies the saved offsets. Covered by offscreen tests with the fake engine, including a picture of "not applied". [UNTESTED: on a real screen and with real engines.]- **Recent list status [DESIGN]:** each entry on the start screen has a second, dimmer line such as `832 frames · 12 keyframes · Deflickered · Not exported`, from `sequence-status.json` next to the recent list (never next to the project file or in the source folder). It holds the last known state of the Steps of the active engine, so the start screen loads no project and no previews. It is saved when the steps change (at most every few seconds, off the UI thread), when a sequence closes, and at quitting (the one synchronous write). Preview progress is a count from when the sequence was last open (`Previews 412 of 832`; finished previews are left out). A deflicker or export that was running when the app closed is stored as not finished. An unreadable file or unknown version means no status; an entry without a summary shows only its name and gets one when opened. Covered by `SessionTest` (status after edit and restart, edited since export, damaged file, nothing written to the source) and an offscreen render of the start screen. [UNTESTED: on a real screen, with real engines.]
- **Left panel, for getting around:** sequence details, engine and its final bit depth, the keyframe list (click to jump), and history.
- **Right panel, for changing things:** histogram, then sliders in collapsible groups built from the engine's controls. Each slider shows whether the current frame is a keyframe, and has previous and next keyframe buttons. Deflicker joins in Milestone 4.
- **Deflicker progress [DESIGN]:** a run shows its stage (measuring before correction, testing the response to exposure, then passes 1 to 5), a bar and the frames done of the total of that stage, and, once a batch of 12 frames and a few seconds are behind it, the time left in that stage, for example "Pass 2 of at most 5 · 240 of 832 · about 4 min 0 s left in this pass". There is no total time, because the number of passes is not known beforehand. A run that starts again on full raws after a proxy failure starts its count again. The run stops at once, with "Stopped because the photos' settings changed. Run again.", when the source folder, frames, engine and version, or the active engine's base values, keyframes or deflicker layer change (also by undo or redo), and applies nothing. Other changes (marking keyframes reviewed, the photo format of Export) go on, and the result is applied to the project as it is then. The run is one undo step and keyframes do not change. [TESTED offscreen with the fake engine: stage events, status text, stopping on a keyframe edit, undo, base change and closing, and continuing through review and format changes. UNTESTED: a real screen, real engines and the time estimate on a long sequence.]
- Both side panels, the curves and the strip can be hidden and resized, and the app remembers the arrangement.
- The current frame and selection are shared: choosing a frame in any view, the strip, the curves or the keyframe list updates all of them.
- There is one workspace, with no separate modes for browsing and editing. Metadata is available in the left panel, not as the main view.
- A neutral dark grey theme, so colours can be judged. Common actions have keyboard shortcuts.
- Similar layout only: don't copy Adobe's icons, artwork, wording or name.
- **Suggest Keyframes [DESIGN]:** a dialog drawn inside the window, like Export. It opens after a new folder is imported (not when a saved project is reopened) and on demand from **Edit → Suggest Keyframes…** and a button in the left panel's Keyframes section, both only with a sequence open. It shows progress, then the number of frames measured and keyframes suggested, and the suggested frames as thumbnails with their frame numbers. Controls: Maximum (empty means no limit, otherwise 2 or more), Sensitivity (fewer to more), and which sliders get keyframes, taken from the engine's controls (Exposure, Temperature and Tint ticked by default). When the project already has keyframes it also asks Add to them (the default) or Replace them; Replace affects only the ticked sliders and keeps the look roughly, but loses detail between the new keyframes. **Skip** changes nothing and works at any time, including while measuring; **Add keyframes** is one undo step. Accepting, with Add to them or Replace them, also stops playback and shows the keypoint view (Grid with the Keyframes filter on); the current frame stays where it is, and a popped-out frame window stays out. Skip, closing the dialog and a refused suggestion leave the view, the filter and playback alone, and undo does not change the view back [DESIGN] [UNTESTED: on a real screen; TESTED offscreen as state]. Changing Maximum or Sensitivity plans again from the frames already measured. Camera exposure from the metadata is passed on so changes between the proposed keyframes are caught too. The starting limits were run on one real sequence with RawTherapee 5.13 and kept **[TESTED]**; see docs/results/suggested-keyframes.md. Without a usable engine (missing, another version than the project's, or the source folder gone) it suggests by length alone and says so. Closing or switching the sequence, or quitting, stops the run and drops a late result.
- **Export progress [DESIGN]:** the running Export dialog lists the stages of this export in order (Develop photos, Encode video, Save photos, Join and check video, Compress for sharing; only those the export uses), each not started ○, working ◐ or done ● with an accessible name, a bar on working ones with a count and an indeterminate bar on those without. Developing, encoding and saving work together until each reaches its total. The heading and the strip name the stage now being done and its count. A time left shows for the current stage only, from its own rate in this run without carried frames, and no total time is shown. With several engines the list is that of the engine being made. Covered by tests with the fake engine, an injected clock and offscreen pictures [TESTED]; not tried on a real screen or with real engines [UNTESTED].
- **Opening the finished export [DESIGN]:** in the end view the video's path is a link that plays it in the system's default player, the photo folder's path opens the folder, and a button beside the video ("Show in Finder", "Show in File Explorer" or "Show in folder") shows it in its folder. Links have a pointer cursor, an underline, keyboard focus with Enter and names such as "Play video clip.mov". With several engines each FINISHED result has its own links; incomplete, failed and cancelled ones stay plain text. A missing file or a failing program is said under the path ("This file is no longer there.", "No program could open this file.") and the dialog stays open. Nothing opens by itself. **[UNTESTED]** on a real screen and opening for real on each system; covered offscreen with a recording opener and the commands of the three systems through `Platform.forSystem`.
- **Develop count [DESIGN]:** "Develop photos" counts photos one by one while an engine develops a chunk, from the files or log lines the engine's program has written so far; the count is for display only, never goes down, never passes the total, and is set to the settled count when the chunk has been checked. Offscreen tests with fake programs [TESTED]; real engines and a real screen [UNTESTED].
- **Export with several engines [DESIGN]:** when two or more engines are set up for the sequence, the Export dialog lists them with tick boxes (the active one ticked); with one, it looks as before. `EngineController` gives the installed version, bit depth, problem and version change of every set-up engine without switching. The summary shows each ticked engine's output names, bit depth and warnings, the total estimated size and one free-space check for all outputs; a problem with a ticked engine stops the start and names it. With several ticked, one base name is given and each output gets the engine id added; range, rate, size and format are shared, and an engine that cannot make the chosen format is named before starting. The project is read once at the start; each engine renders from its own keyframes and deflicker result, one after another. A failed or incomplete engine does not stop the next; Cancel stops the current one and the rest; the end view lists each engine's result and says all succeeded only when they did. Continue after quitting finishes the stopped engine and then those not started, with the choices made at the start (each engine's request file is written first); finished ones are not made again, and the existing refusal applies to an engine whose settings changed. Covered by unit tests with two fake engines and offscreen pictures, not yet tried by hand.
- **Export stages [DESIGN]:** an export is made of up to five stages, in this order: developing the frames, encoding them into segments (video), saving the photos (photos), joining the segments and checking the video (video), and compressing to HEVC and checking it (Sharing, HEVC). The renderer announces the stages the export will use and reports each stage's count: developing counts frames that are settled (made or skipped), encoding and saving photos count good frames out of the frames less those missing so far, and joining and compressing have no count while they run and are announced before their work starts. The run state keeps the list with counts and the current stage (the first not finished), and Copy diagnostics names it. Part 3: while FFmpeg encodes a segment or compresses to HEVC it is run with `-progress pipe:1 -nostats` (still `-v error`), and the frames it has written move the Encode and Compress counts a few times a second (never down; the last count is always sent); those progress lines are kept out of the job log and Copy diagnostics, while errors still go in. After the last frame of compressing, and after the join ran, the row says "checking" until the output check passes. The count is for display only: the output checks decide success. Joining copies and still has no count. Covered by tests with fake processes and a fake encoder, offscreen [TESTED]; the real FFmpeg count test runs only where FFmpeg is installed and was not tried on a real screen **[UNTESTED]**. A continued export starts each count from the finished chunks, and a reused verified master reports joining as done. Covered by unit tests with the fake engine and encoder, offscreen; not tried on a real screen or with real engines **[UNTESTED]**.
- **Photo format in the Export dialog [DESIGN]:** a row of three choices, 16-bit TIFF, 8-bit TIFF and JPEG, each with the temporary working space one chunk needs (worked out by `DiskSpace`), and one sentence that 8-bit uses less space but can show banding in skies. A format the engine cannot make is disabled with the reason (for example "16-bit needs Photoshop"). The default is 16-bit TIFF, or 8-bit TIFF when the engine has no 16-bit route; a remembered format that is not available is replaced by that default and the dialog says so. The depth text, warnings and disk check follow the chosen format, and someone who chose 8-bit is not told to install Photoshop. The choice is kept per project in the project file (schema version 6; older files load with the default) and is not an undo step; the export request file stores it so a continued export keeps its format. Covered by unit tests with the fake engine and an offscreen picture of the dialog, not yet tried by hand.
- **Import from card [DESIGN]:** a dialog drawn inside the window, like Export, not a separate window. It must not look like LRTimelapse (D14).

**Frame window [DESIGN].** A button in the photo's top right corner opens the frame in its own window, holding only the photo and its zoom controls. The Frame tab leaves the top bar and the main view becomes Grid, with the same current frame and selection. In the new window the same button, or the window's close button, puts the frame back: the Frame tab returns and the main view becomes Frame, even from Compare; zoom is kept. While popped out, requests for Frame (double-clicking a tile, View > Frame, Deflicker's "Edit area") leave the main view alone and bring the window forward. Closing the sequence docks the frame; opening another keeps the window. Keylapse always starts docked, and quitting while popped out saves the view as Frame. The frame window reopens with the size, position and maximized state it last had, in the same session and after a restart; they are saved in `layout.json` next to the main window's, and bounds on a display that is gone give the default position without touching the main window's layout [TESTED offscreen: saving, loading, an older file, a missing display] [UNTESTED: real window placement, a second display]. Zoom stays shared between Frame and Compare. One viewer feeds both windows. Play while popped out runs in the new window: it leaves the main view on Grid or Compare and does not raise or focus the window, and switching Grid/Compare, popping out or docking does not stop it. Docked, Play still goes to Frame and leaving Frame pauses. The Play controls stay in the main window, and the ticks come from the main window's frame clock. The frame window has the same menu bar as the main window, built from one list of commands; items that open something in the main window (Export, Import from Card, Suggest Keyframes, Export Test Data, Settings, About, the guide, Open Folder and recent projects) bring the main window forward first, and its Open Folder chooser belongs to the frame window. View > Open Frame in New Window (Command+Shift+F on macOS, Ctrl+Shift+F on Linux and Windows) does what the button does and reads Close Frame Window while the window is open, in either window; it is disabled, and the shortcut does nothing, with no sequence open. Left, Right, Home and End move between frames in the frame window; Up and Down move nothing there, even while the main window shows a Grid whose Up and Down still move by row. [TESTED offscreen: state changes, button click, icons, the Play and pause rules, the shared command list, the frame window's keys, and the View command's label, disabled state and shortcut. UNTESTED: menu bar on a real window, bringing the main window forward, real window focus, raising, second display, Mac menu bar, and whether playback stalls while the main window is minimized (it may, because its frame clock can stop).]

### Settings layers

Base, Keyframes, Holy grail and Deflicker are stored separately and combined only when an engine's settings are written:

`exposure(frame) = interpolate(keyframes, frame) + holyGrail(frame) + deflicker(frame)`

The sum is clamped to the engine's range, and clamping is reported. The holy grail layer exists in the model from the start but stays at zero until after the first release.

### Reliability rules

- Never trust exit codes. Success means the expected file exists, opens and has the right size.
- Time out on lack of progress, not only on total time. Cancel only processes the app started.
- Pass arguments as a list, never through a shell string.
- Write to a temporary name, then rename.
- Retry a failed frame once on its own, then report it and carry on. A final render with missing frames must say so clearly.
- Call an engine 16-bit only after the level-count test passes for that engine version on this machine.

### Known test material

The owner has a local Sony FX3 sequence: 832 ARW frames, 4288x2848 by metadata, taken over almost 8 hours from evening into night **[TESTED: metadata read with ExifTool]**. All frames are 30 s at f/2.8 and auto white balance. The first 148 are at a constant ISO 100, the next ones climb to ISO 8000, and later frames switch often between ISO 6400 and 8000.

- Frames 1 to 100 are the Milestone 1 test, because their exposure settings are constant. Their picture is not: the first 90 or so are clipped white by the sensor, because the sun was still up, and the scene darkens quickly after that **[TESTED: RawTherapee 5.13 on the coordinator Mac, task 4367]**. The format checks use all 100 frames. The direction of exposure and temperature is judged on frames 121 to 148 (ISO 100, mid-tones) against an unedited render. See docs/results/milestone-1.md.
- The later frames contain camera exposure steps of about a third of a stop. They are good material for deflicker and holy grail, and will show visible jumps until those exist.
- Because the camera chose white balance per frame, Milestone 1 tests should set an explicit temperature.

The files stay out of the repository. Tests find them through the `KEYLAPSE_TEST_SEQUENCE` environment variable and are reported as skipped when it is unset.

## Decisions

| ID | Question | Owner's answer |
| --- | --- | --- |
| D1 | Name | Keylapse. The clearance check (`REL-4`) has not been done; the owner accepted that risk for now |
| D2 | Open source and licence | Open source, GPL-3.0 |
| D3 | Oldest supported macOS | macOS 14 |
| D4 | Intel Macs | Not supported; Macs need Apple silicon |
| D5 | Photoshop finals in the first public release | Yes, in Milestone 2. Lightroom Classic can make them instead when the user chooses it (Mac, experimental, never the default). Releasing that waits for the owner's decision in [docs/legal/lightroom-sdk.md](docs/legal/lightroom-sdk.md) |
| D6 | FFmpeg and ExifTool | Installed separately for now; bundled for the public release after a licence check |
| D7 | Video colour | Tag Rec. 709 and compare in QuickTime |
| D8 | Working colour space for finals | sRGB |
| D9 | Bundle ID | `io.github.brianm998.keylapse` |
| D10 | First iteration | Command line only, RawTherapee only |
| D11 | Repository | Public, on GitHub under `brianm998`, base branch `develop` |
| D12 | Test photos | Real raws stay out of the public repository; tests read a local folder |
| D13 | Platforms | macOS, Linux and Windows, including the command line |
| D14 | Interface style | Close to Adobe Lightroom's layout: a switchable central view, a thumbnail strip at the bottom, and controls on the left and right. It must not look like LRTimelapse |
| D15 | Import from card | Copy only. The card is a source folder and is never written to. Import may create files only in the destination the user chose, and never replaces a file there. Every copy is checked against the original by checksum. Files are renamed by default to `YYYYMMDD-HHMMSS_<original name>`, on the camera's own clock. Once imported, the destination is an ordinary source folder and the usual rule applies to it |
| D16 | Test corpus | Extends D12. Real raws live only in the local corpus on the owner's machine and in a private repository, never in the public one. The public repository holds only the format, code and generated test files. Each sequence is stored once under a neutral label (`seq-24mp-01`) and an ID from its content; a test case is a frame range of a sequence, rendered with the settings of the whole sequence |
| D17 | Several engines per sequence | Each engine has its own settings, keyframes (on the same frames), version, base values and deflicker result. Shared values (exposure, temperature, tint) are copied from one engine to another only as a starting point, never kept in step. Nothing tries to make two engines look alike. Edits, deflicker runs and stale marking touch the active engine only. The playback bar and View > Next engine (Cmd/Ctrl+E) switch between engines that are set up without stopping playback; frame, zoom, reference, rate and loop are kept, and a picture of another engine is shown only marked with its own engine's name |

Design choices that follow from these, approved with this specification:

- The Compose Desktop window moves from `FND-1` to Milestone 3, because Milestone 1 has no interface.
- Milestone 1 renders finals in chunks and deletes the TIFFs after each verified segment. Resuming after a quit (`RENDER-2`) comes in Milestone 3.
- `ENG-3` is split: the RawTherapee checks are in Milestone 1, the Adobe checks and preview-to-final comparison in Milestone 2.

## Open questions

None

## Milestones

### Milestone 1: folder and two keyframes to a 10-bit video, from the command line

Backlog: `FND-1` to `FND-4`, `CORE-1` to `CORE-3`, `ENG-1`, the RawTherapee part of `ENG-3`, `RT-1` to `RT-3`, `VID-1` (ProRes 422 HQ only), and a minimal chunked render.

`RT-1` comes early: the RawTherapee results were obtained with 5.10 on Linux, and running it on a Mac was **[TESTED]** by `RT-1` with 5.13 (docs/spikes/rawtherapee-mac.md).

Commands:

- `keylapse doctor` lists each tool's path, version and processor architecture, and says what is missing.
- `keylapse render <folder> --out <file.mov> [--frames 1-100] [--fps 24] --keyframe "1:exposure=0,temperature=5200" --keyframe "100:exposure=1,temperature=4200"` renders the video. Frame numbers start at 1 and refer to the sequence sorted by capture time, then file name.

Acceptance criteria:

- The Gradle wrapper, including its `.jar`, is committed with the first module.
- `./scripts/test.sh` builds and passes on an Apple silicon Mac, and in CI on GitHub on macOS, Linux and Windows, without RawTherapee or real raws installed.
- Tool discovery and the process runner have tests for all three systems. Real renders on Linux and Windows are marked [UNTESTED] in the docs until someone has run one.
- `keylapse doctor` reports RawTherapee, ExifTool and FFmpeg, warns on a Mac when one is an Intel build, and gives a clear message for a missing one.
- Frames 1 to 100 of the FX3 sequence render to one ProRes 422 HQ file with exactly 100 frames at 24 fps, pixel format `yuv422p10le` and Rec. 709 tags, as shown by `ffprobe`.
- Exposure and temperature move smoothly in the requested direction. Interpolation never overshoots, temperature is interpolated in mireds, and values hold before the first and after the last keyframe.
- The RawTherapee finals pass the bit-depth check (guide 8.1), and the settings check (guide 8.2) shows exposure and temperature taking effect. Padded 8-bit output is rejected in a test.
- FFmpeg reads the finals as 16-bit RGB, `rgb48le` or `rgb48be` (byte order does not change depth).
- Names, sizes, modification times and checksums in the source folder are identical before and after a render.
- TIFFs are deleted only after their segment's frame count is verified, and free disk space is checked before starting.
- Process-runner tests cover a hang, a failure reported as success, heavy output, cancellation, and paths with spaces and quotes.
- An unreadable raw is reported by name and does not stop the other frames from rendering.
- Import handles 2,000 generated metadata records, and flags mixed cameras, mixed sizes and unreadable files.

### Milestone 2: Adobe engines

Backlog: `LEGAL-1` first, then `ADOBE-1` to `ADOBE-5`, a spike on DNG Converter and Photoshop under Windows, `ENG-2`, the rest of `ENG-3`, `ENG-4`, `TEST-1`.

Lightroom Classic finals ([plan](docs/plans/lightroom-finals.md)), still open: a real export from the app; Gate B, 1,000 frames or more, which also decides whether the "experimental" label goes; the owner's decision on Adobe's developer terms; catalogs of several gigabytes, other cameras and other Lightroom versions.

`ADOBE-3` must not start until the owner has read the `LEGAL-1` summary of the DNG Converter licence. If the licence forbids this use, the Adobe preview path is dropped and RawTherapee remains.

Acceptance criteria:

- Every row of the default-engine table (guide section 1) is tested, and Linux always defaults to RawTherapee.
- The Windows spike says, with evidence, whether each Adobe program can be driven there. Unproven Adobe paths are not offered on Windows.
- 500 DNG Converter previews render in chunks; a failure with exit code 0 is caught, and a simulated hang recovers.
- Photoshop finals pass the bit-depth and settings checks and match DNG Converter previews within the limits in guide 8.3.
- Photoshop documents that were already open are untouched, and a refused macOS permission gives clear guidance.
- A regression test catches the `CameraRAWSettingsType.CAMERA` mistake, which ignores the edits but still gives valid 16-bit files.
- Unknown XMP elements survive a round trip, and each exposed slider is confirmed to change the render.
- Without Photoshop, the tool labels Adobe output "8-bit final".
- A changed engine version triggers a warning, and versions never mix within one render.

### Milestone 3: desktop interface

Backlog: Compose Desktop window (from `FND-1`), `RENDER-1`, `RENDER-2`, `UI-1` to `UI-5`, `VID-2`, `VID-3`, and the ProRes 4444 and 10-bit HEVC parts of `VID-1`.

Interface tests render offscreen and never open a window on the Mac's screen.

Acceptance criteria:

- The user can import a sequence, choose an engine, see its final bit depth, set keyframes with undo and redo, and export without knowing codec terms.
- The owner approves offscreen mock-ups of the Frame, Grid and Compare views before the interface is built.
- The layout matches the Interface section: Frame, Grid and Compare views in the centre, controls on the left and right, and curves and thumbnails at the bottom.
- Choosing a frame in one place updates every other place, and switching views keeps the current frame and selection.
- The grid and the thumbnail strip scroll smoothly with 2,000 frames.
- Side panels, curves and the strip can be hidden and resized, and the arrangement survives a restart.
- Sliders are built from the engine's controls; none is hard-coded.
- Previews play at 24 fps from cache, and frames still rendering are marked.
- Only changed frames render again, visible frames go first, and the cache has a size limit.
- Dragging a slider feels immediate, approximate frames are marked, and a real render replaces them when the slider rests.
- Quitting during a final render and reopening continues from the last finished chunk.
- A curve view shows exposure, luminance and settings over time.

### Milestone 4: deflicker

Backlog: `DEFL-1` to `DEFL-3`.

Acceptance criteria:

- Added random flicker of 0.2 EV falls below the tolerance (0.01 EV RMS to start, then tuned) within 5 passes, on both RawTherapee and Adobe.
- Luminance measurement matches known synthetic values and stays stable with moving headlights in frame.
- Deflicker never changes user keyframes.
- The user can set a reference area and smoothing, and see before and after curves.

### Milestone 5: first public release

Backlog: `TEST-2`, `TEST-3`, `REL-1` to `REL-4`.

Acceptance criteria:

- The owner has the results of the name check and confirms the name.
- FFmpeg and ExifTool are bundled, with the licence check done and notices included.
- Linux and Windows packages are built in CI, and each has been installed and used by hand to render a sequence.
- A signed and notarized macOS build installs, gets its permissions and renders on a clean Apple silicon Mac, and is tested on macOS 14.
- A results table covers every engine with raws from at least Canon, Nikon, Sony, Fujifilm and one DNG source.
- A sequence of 1,000 frames or more finishes without intervention, with time, memory and disk use recorded.
- A first-run guide explains installing engines, permissions, and what 8-bit and 16-bit finals mean.

## Acceptance criteria

These hold for the whole project, at every milestone:

- Nothing in the source folder is ever created, changed or deleted. The one exception is card import (D15): it may add new files to the destination folder the user chose, never replaces one, and never writes to the card.
- No frame is reported as rendered unless its file exists, opens and has the expected size.
- No engine is described as 16-bit until it has passed the check on that machine and version.
- Finals always come from the raws, never from preview pixels.
- Finals are deleted after each chunk is made into video, unless the user asks to keep them (Photos or Both). They are then kept only in the new folder the user chose, built under a temporary name beside it and renamed when the export is complete. Keylapse refuses a folder that exists or lies inside the source folder, and never replaces a file there.
- `core` has no I/O.
- No raw photos, tokens or personal paths are committed to the public repository.
- `./scripts/test.sh` passes before anything is merged to `develop`.

## How to try it

On your Mac, after the setup steps are done and Milestone 1 is merged:

1. In Terminal, go to the project folder and set the test sequence: `export KEYLAPSE_TEST_SEQUENCE="<folder with your raws>"`.
2. Run `./gradlew :cli:installDist`, then `./cli/build/install/keylapse/bin/keylapse doctor`. Every tool should be found, with none marked as Intel.
3. Run:

   ```bash
   ./cli/build/install/keylapse/bin/keylapse render "$KEYLAPSE_TEST_SEQUENCE" \
     --frames 1-100 --fps 24 --out ~/Movies/keylapse-test.mov \
     --keyframe "1:exposure=0,temperature=5200" \
     --keyframe "100:exposure=1,temperature=4200"
   ```

4. Open the video in QuickTime Player. It should last a little over 4 seconds, and get steadily brighter and cooler relative to an unedited render, with no jumps caused by the edits. Flicker already in the photos will still be there.
5. Compare the look with one of the frames in RawTherapee, to judge the Rec. 709 tagging (D7).
6. Check that the source folder contains only your original files.
