# Changelog

## 1.0.0 (not released)

**Not ready for release.** Nothing is tagged or published. The open items are in [docs/release/checklist.md](docs/release/checklist.md).

The version is 1.0.0, kept in the `VERSION` file (the build number is in `BUILD_NUMBER`). Installers and the command-line tool (`keylapse --version`) read it. Release builds can override it with `-Pkeylapse.version`. `scripts/bump-version.sh <version> <build>` writes both files.

### Added

<<<<<<< HEAD
- Each sequence in the **Recent** list shows a dim status line, such as "832 frames · 12 keyframes · Deflickered · Not exported", kept in `sequence-status.json` next to the recent list, so the start screen loads no project. It is the last known state (preview counts are from when the sequence was last open; a run or export that was going on at quitting counts as not finished), and older entries show only the name until opened. Tested offscreen with the fake engine; a real screen and real engines are [UNTESTED].
=======
- With the Keyframes filter on, filmstrip and grid tiles read `FRAME (K/N)` such as `1429 (21/30)` and no longer show the solid ◆ (◇ for unreviewed keyframes stays); on narrow tiles the marks move to a line above the number. With All frames nothing changes. Compare and the Frame view are unchanged. Covered by offscreen tests [TESTED]; not yet tried by hand [UNTESTED].
- Deflicker shows its stage (measuring, testing the response to exposure, passes 1 to 5), a progress bar, frames done of the total and, once known, the time left in that stage. It keeps running through changes that do not matter to it (reviewing keyframes, the export photo format) and keeps them with its result, and stops at once, applying nothing, when the keyframes, base values, engine or frames change. Tested offscreen with the fake engine; not tried on a real screen or with real engines [UNTESTED].
- Export progress, part 1 of 6: while an export runs, the renderer reports which stage it is in (developing, encoding, saving photos, joining, compressing) and how far that stage is, so the dialog and the command line no longer look stuck at "1569 of 1569 frames" while the video is joined, checked and compressed. The Copy diagnostics text names the stage, and `keylapse render` prints one line when joining starts and one when HEVC compression starts. Counts move once per chunk for now; the frame counts, the journal and the way a stopped export continues are unchanged. Covered by tests with the fake engine and encoder, offscreen; the look of the dialog is not changed yet and nothing was tried on a real screen or with real engines **[UNTESTED]**.
>>>>>>> origin/develop
- A **Steps** group at the top of the left panel shows, for the active engine, whether Keyframes, Preview, Deflicker and Export are done, working, not started or need attention, with a symbol as well as a colour. Preview gives the time left once enough real renders have finished. Export compares the last render record with the current settings, so an edit marks it as edited since and an undo restores it, also after a restart. Clicking a step opens the group, view or dialog it belongs to. Tested offscreen with the fake engine; the look on a real screen and with real engines is [UNTESTED].
- While Boost is shown, the Vibrance and Saturation sliders show the engine's maximum, are disabled and say "Set to maximum by Boost", so they can no longer write keyframes that do nothing on screen. The real values return when Boost goes off or playback runs. Turning Boost on mid-drag ends the drag as one undo step.
- Undoing a slider change before its real render is ready brings back the original picture, unmarked, instead of leaving the approximate one showing.
- Pressing a slider or arrow key again before the sharp render has arrived goes on with the last drag's sharp picture instead of starting from a softer or older one. A change of frame, engine, control, Boost or any other setting in between starts afresh.
- The right panel's label column is wider, so "Temperature" stays on one line. Longer RawTherapee labels may still wrap to two lines.
- The right panel splits COLOR in two and sets the group order: WHITE BALANCE (Temperature, Tint), CONTROLS (Exposure), COLOR (Vibrance, Saturation), TONE, PRESENCE (Adobe only). Control keys, ranges, defaults and saved files are unchanged.
- Temperature sliders use even steps of mired (1,000,000 / kelvin) and RawTherapee's Tint is logarithmic, so the defaults sit nearer the middle of the track. Only the thumb position changes; values, ranges and steps do not.
- Coloured slider tracks: blue to yellow for Temperature, green to magenta for Tint (magenta to green in RawTherapee, direction not yet checked against a render), and for Vibrance and Saturation one shared track that is grey for the left third, then olive, green, teal, blue, violet, purple and pink to red. The neutral point sits at the default value.
- Compact slider rows: label, slider and value share one line, with the keyframe buttons and reset on a slim line below. In a narrow right panel the slider moves to a line of its own.
- Over a slider's number the cursor is a hand with up and down arrows, and the Up and Down keys change the value by one step (Shift: ten) without a click. The look of the cursor on a real screen is [UNTESTED].
- Up and Down on a slider's number use the same fast preview as dragging the slider: each step shows at once from the prepared pictures, and the real render follows half a second after the key is released. How it feels on a real screen is [UNTESTED].
- Typing a number in a slider's value field and the Reset button use the fast preview too: typing updates the picture once you pause for 0.3 s (so `5500` does not flash 5, 55 and 550), the real render follows 0.5 s after the last keystroke or when the field loses focus, and Reset shows the default at once. How it feels on a real screen is [UNTESTED].
- Tiles in the grid and the thumbnail strip keep their last picture until the new one is loaded, with Boost on or off.
- A new look for every slider: a thin recessed track with ticks and a small grip, with hover, drag and disabled states.
- With Boost on, the boosted picture stays on screen while a new one is calculated, and a slider drag no longer shows the normal or the pre-drag picture in between.
- Export accepts big-endian 16-bit TIFFs (`rgb48be`, as Photoshop on macOS writes them) as well as little-endian ones. 8-bit TIFFs are still refused.
- Command-line tool: `doctor`, `render` and `verify`, with keyframed exposure, temperature and tint, ProRes 422 HQ, ProRes 4444 and HEVC output, resumable exports and cancellation with Ctrl-C.
- RawTherapee and Adobe (DNG Converter previews, Photoshop finals) engines, each used for 16-bit only after its depth and settings checks pass on the machine.
- Keyframe buttons and shortcuts to jump across all sliders, and dragging keyframe markers on the curves to other frames.
- Desktop app: import, frame, compare and grid views, keyframe editing with undo, playback, deflicker, export with resume, first-run guide.
- Bundled FFmpeg (GPL, with libx265), ffprobe and ExifTool in native packages; notices and licence files.
- Packages: Linux `.deb` and portable archive, Windows `.msi` (unsigned), macOS `.dmg` script (signing and notarizing untested).
- Vibrance and Saturation sliders for both engines, in a **Color** group with Temperature and Tint. Command-line names `vibrance` and `saturation` (Adobe) and `rt-vibrance` and `rt-saturation` (RawTherapee). An export interrupted by an older version is refused with a reason and must be started again.
- Boost: a view-only switch (playback bar button, View > Boost, Command/Ctrl+B) that shows photos at maximum vibrance and saturation while you set white balance. It is labelled on the photo, paused during playback, off when a sequence is opened or closed, and never affects the project or the export.
- Tone and Presence sliders, each shown only after it passed the slider check. Adobe: Contrast, Highlights, Shadows, Whites, Blacks (**Tone**), Clarity and Dehaze (**Presence**); command-line names `contrast`, `highlights`, `shadows`, `whites`, `blacks`, `clarity`, `dehaze`. RawTherapee: Brightness, Contrast, Black point and Shadows/Highlights (**Tone**); names `rt-brightness`, `rt-contrast`, `rt-black`, `rt-highlights`, `rt-shadows`. All start at 0 and leave the picture as it was.
- **All frames | Keyframes** selector at the right end of the playback bar, always visible (the transport controls scroll, it does not). It filters the grid, filmstrip and curves together, shows the current keyframe's number and the number of keyframes, such as `21/30` (`–/30` when the current frame is not a keyframe, nothing with no keyframes), in both modes, in a fixed width so the controls do not move, and agrees with View > Show only keyframes (Command/Ctrl+K).
- Grid tiles show temperature and tint, with ◆ for values keyed on that frame, when **Keyframes** is selected in the playback bar selector; nothing changes with **All frames**.
- Grid **Fit** button beside the Thumbnail size slider: shows all shown frames as large as possible without scrolling (down to the minimum photo size). On by default with **Keyframes** selected, off with **All frames**; moving the slider turns it off.

- Suggest Keyframes dialog: opens after importing a new folder and from **Edit → Suggest Keyframes…** and the left panel. Measures only the frames it needs, follows camera exposure changes, and applies the keyframes as one undo step. Suggests by length alone, and says so, when no usable engine is there.

### Changed

- In the single-photo view, Up and Down no longer change the frame or the selection (Left and Right do). In the grid they still move one row.
- The Keyframes tab is gone from the top bar (Command/Ctrl+4 is unassigned). Choose **Keyframes** in the playback bar selector and open **Grid** instead: it fits the keyframed frames and shows their temperature and tint. A saved window layout that had Keyframes open now opens in Grid.
- Dragging a slider in Boost mode now shows real boosted renders instead of an estimate.

- On macOS, choosing a photo folder opens the system's own panel instead of Swing's file chooser; Linux and Windows keep the Swing dialog. The panel cannot take a button label or message from AWT. [TESTED] on screen by hand (2026-12-29, macOS 27.2, OpenJDK 21.0.13.1, arm64), with `make run` and with the app from the `.dmg`: the panels for opening a photo folder, choosing the export folder and picking a raw in the first-run guide each accepted a choice, and Cancel changed nothing. The export panel opened at the folder shown in the form, and unsupported files were greyed out in the raw panel. A photo folder on an external drive and a folder made with New Folder in the export panel were accepted. The panels were light against the dark interface, the title was shown, and the purpose of each was clear.

### Known limits

- Photoshop finals, Windows Adobe support, signing and notarizing are untested: see the checklist.
- Camera results exist for a Sony sequence only. Canon, Nikon, Fujifilm and DNG rows are untested.
- Intel Macs are not supported. H.264 output is not offered.
