# Milestone 3 desktop acceptance

**[TESTED] The generated workflow passed across a restart.** On December 28, 2026, the coordinator Mac ran the full Gradle check with 363 passes, 9 skips and no failures. The machine ran macOS 27.2 on Apple silicon, OpenJDK 21.0.13.1, Compose Desktop 1.8.2 and FFmpeg/ffprobe 9.1. All desktop scenes ran headless.

## Workflow

`WorkflowTest.generatedSequence` imported 30 invented raws and switched between two fake engine options. After the fake engine passed its depth check, the test added four exposure keyframes, undid the fourth edit and redid it. Pointer input in the thumbnail strip, grid, curves and keyframe list moved the visible indicators together. Switching between Frame, Compare and Grid kept frame 3 current and frames 1–3 selected. [Compare the generated captures with the approved designs](../design/README.md#desktop-captures).

The test chose **Editing** and stopped the export as the engine received its second batch. No destination movie existed at quit. Fresh app, engine, session and export controllers reopened the saved edits and found 25 finished frames. Only frames 26–30 returned to the engine. FFprobe decoded 30 frames at 24 fps, 32 × 24, `yuv422p10le`. The generated source tree matched the original by relative name, size, modification time and SHA-256.

**[UNTESTED] Real raws.** Neither `KEYLAPSE_TEST_SEQUENCE` nor the one-line fallback file `~/.config/keylapse/test-sequence` was available. With RawTherapee, ExifTool, FFmpeg, ffprobe and at least 30 usable raws, `WorkflowTest.realSequence` runs the same edits and interrupted export on frames 1–30. It compares the video size to the developed TIFF because the engine may crop sensor borders. It checks the entire source tree even on failure and saves no screenshots.

## Offscreen performance [TESTED]

| Measurement | Target | Result on merged develop |
| --- | --- | --- |
| Grid and strip together, 2,000 frames | p95 below 16 ms | 4.91 ms, met on this run |
| Cached 1920 × 1080 playback | 24 fps with no drops | 0 drops in one second at 24 fps, 246.84 fps unpaced |
| Slider pointer move through redraw | Immediate feedback | 1.04 ms median, 1.88 ms p95 for the control |
| CPU preview approximation, 1920 × 1280 | Median below 33 ms | 0.90 ms, met |

**Scrolling missed the target on the first run** at 156.40 ms p95. Subsequent runs measured 6.98, 5.24, 7.48 and 4.91 ms. The cause of the variation is unknown. `ThumbnailTest` moves the strip 48 pixels and grid 24 pixels per draw in an 800 × 540 scene with 2,000 cached 160 × 90 JPEGs. It discards 30 warm-up draws and measures 120. `PlaybackTest` checks alternating image pixels for 48 presentations before its paced run.

`RightPanelTest.sliderDragResponse` measures 60 moves after 10 warm-ups, including two Compose draws per move. `LivePreviewTest` measures 20 CPU updates after five warm-ups. **[TESTED] Pointer to a marked approximate photo, offscreen.** `LiveDragWorkspaceTest` presses a real exposure slider in an offscreen right panel, moves it, and measures until the frame shows the picture marked `approximate`. The measurement covers the pointer event, the decode of the real 320 × 240 preview on the first move, the CPU approximation and the Compose draws. Result on `Pronghorn.local` (the coordinator Mac, same run as the other numbers): median 39.0 ms over two moves (`live-drag-latency.txt`). Two moves are too few for a percentile, and the 10 ms polling pause in the test loop is part of the figure. The real render was held at a gate the whole time, so the figure does not include the engine. See [s4415](../stages/s4415.md).

**[UNTESTED] Pointer to photo with a real 1920 × 1280 preview.** The drag test uses the fake engine's small previews. No run with the owner's raw sequence has been made, so the response at full preview size is known only from the component timings above (0.90 ms for the approximation) plus a JPEG decode at drag start that has not been timed. `scripts/exit/s4415-real.sh` was not added.

## Reproduce

Run `./scripts/test.sh` from the repository root. The generated export needs FFmpeg and ffprobe. The app tests read the optional raw folder from the environment or fallback file above. See `app/build/test-results/test/` for scroll and slider output and `app/build/test-renders/` for `playback.txt`, `live-approximation-ms.txt`, `live-drag-latency.txt` and the three `desktop-*.png` captures. Only the generated test writes these captures.

## Try by hand

1. [Start the app](../../README.md#start-the-desktop-app), open a raw folder and check the engine and final depth. Edit exposure twice, then undo and redo.
2. Select a range, scrub and switch views. Check the current marker, selection and linked zoom in Compare.
3. Play cached frames at 24 fps. Drag exposure and watch for delays in the picture. Resize a panel and hide the strip.
4. Export more than 25 frames to a new folder. Quit during the second chunk, reopen the project and continue. Check the layout and play the movie through the join.
