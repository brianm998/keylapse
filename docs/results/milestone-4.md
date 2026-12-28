# Milestone 4 acceptance: deflicker with the real engines

Produced by `RealDeflickerTest` (`./gradlew :cli:milestone4Real`, outside `check`, tag `milestone4-real`), run on 2026-12-28 on the coordinator Mac. The numbers below are copied from the test's own report (`cli/build/milestone4/milestone-4-raw.md`, which holds the per-frame tables). The sequence folder is not named here.

- Machine: Mac OS X 27.2, aarch64, Apple M5 Ultra, 36 cores, JDK 21.0.13.1.
- Engines: RawTherapee 5.13, Adobe DNG Converter 19.1 (2837) for previews. Photoshop was not started. ExifTool 13.68, FFmpeg 9.1.
- Sequence: a night Sony A9 sequence, 1472 raws. Frames 1 to about 14 are bright and near clipped; the scene darkens by about 2.5 EV over frames 1 to 40 and then changes slowly.
- Previews: 640 px long edge, default smoothing window 15, tolerance 0.01 EV RMS, at most 5 passes. One preview batch at a time.

## How the flicker is added **[TESTED]**

A test-only layer: a random sign times 0.2 EV (RMS 0.2 EV) from `Random(4397)`, one value per frame, added to the exposure of the jobs the run measures. The user's keyframes (exposure 0 at the first and last frame) are never touched, and the deflicker layer is the only thing the run writes. The same seed gives the same flicker on every run.

## Added flicker, error per pass **[TESTED]**

Error is the RMS (EV) of target minus measurement, before each pass, and after the last pass.

| Engine | Frames | Error before passes 1, 2, ... | After | Passes | Result | Estimated gain | Time |
|---|---|---|---|---|---|---|---|
| RawTherapee 5.13 | 21-100 | 0.178 | 0.0023 | 1 | below 0.01 | 0.996 | 96 s |
| RawTherapee 5.13 | 1-100 | 0.203, 0.057, 0.037, 0.030, 0.028 | 0.0265 | 5 | **not below 0.01** | 0.998 | 288 s |
| Adobe 19.1 | 21-100 | 0.211, 0.012 | 0.0056 | 2 | below 0.01 | 1.207 | 119 s |
| Adobe 19.1 | 1-100 | 0.196, 0.029, 0.016, 0.011 | 0.0080 | 4 | below 0.01 | 1.207 | 270 s |

Measured again with fresh previews after applying the layer, the brightness roughness (RMS of the preview curve against its own window-15 smooth curve) fell from 0.178 to 0.021 EV (RawTherapee, frames 21-100), the same as the unflickered photos' own roughness of 0.021 EV, and from 0.211 to 0.023 EV (Adobe, frames 21-100). On frames 1-100 it fell from 0.203 to 0.048 EV (RawTherapee, the unflickered roughness is 0.025) and from 0.196 to 0.028 EV (Adobe, unflickered 0.027).

### RawTherapee on bright frames (frames 1 to about 14) **[TESTED]**

The criterion is met on Adobe for frames 1-100. It is **not met on RawTherapee for frames 1-100**, and met when the first 20 frames are left out. The cause is the engine's response, not the deflicker loop. Preview brightness change (EV) against exposure, relative to exposure 0:

| Frame | -0.4 | -0.2 | -0.1 | 0 | +0.1 | +0.2 | +0.4 |
|---|---|---|---|---|---|---|---|
| 1 | +1.24 | +1.53 | +1.64 | 0 | -0.05 | -0.03 | +0.01 |
| 3 | +1.03 | +1.30 | +1.37 | 0 | -0.04 | -0.05 | -0.04 |
| 10 | +0.28 | +0.08 | 0.00 | 0 | +0.01 | +0.04 | +0.05 |
| 14 | -0.01 | -0.05 | -0.02 | 0 | +0.02 | +0.04 | +0.06 |
| 20 | -0.39 | -0.19 | -0.09 | 0 | +0.05 | +0.08 | +0.12 |
| 30 | -0.40 | -0.20 | -0.10 | 0 | +0.10 | +0.20 | +0.40 |

On the first frames a negative exposure makes the picture much brighter and a positive one does not brighten it, so a correction cannot find the way. From about frame 30 on the response is linear with gain 1.0. Adobe's response on the same frames is monotonic (frame 1: -0.10, -0.06, -0.03, 0, +0.03, +0.06, +0.14), with a gain of about 0.3 to 0.6 on the brightest frames (the rendering compresses the highlights) and about 1.2 from frame 30. The preview of frames 1 to 14 is close to clipped. **[UNTESTED]**: whether RawTherapee's own highlight handling or the settings file this tool writes causes the jump; filed as a separate task. The gain probe uses frames 1, 50 and 100 of the run, so on frames 1-100 it still read 0.998.

## Tolerance **[TESTED]**

The starting tolerance of 0.01 EV RMS is **kept**. Reasons from the measurements:

- RawTherapee, where the response is linear, went from 0.178 EV to 0.0023 EV in one pass, so the tolerance is reached with room to spare.
- Adobe, whose response is not linear, went to 0.0056 EV (frames 21-100, 2 passes) and 0.0080 EV (frames 1-100, 4 passes). A tolerance of 0.005 would have failed on both Adobe runs within 5 passes; 0.01 passes with a margin of 20 percent on the closest run.
- The unflickered photos' own roughness (0.021 to 0.027 EV) is not removed by the tolerance, because the target is the smoothed curve: the run corrects it too (the corrected video, below, is as smooth as the clean one).
- 0.01 EV is about 0.7 percent of brightness, well below the 0.2 EV flicker being removed. [DESIGN] No viewing test was made.

## Camera steps on later frames **[TESTED]**

Frames 274 to 373, no flicker added. ExifTool reports ISO 4000 with single frames at ISO 5000 (shutter 20 s, f/1.8) at frames 314 and 322, so the camera exposure steps by +0.32 stop for one frame and back (steps at frames 314/315 and 322/323, no other steps of 0.25 to 0.45 stop in this range). The sequence has no sustained third-of-a-stop step in this range.

| Engine | Error before | After | Passes | Estimated gain | Time |
|---|---|---|---|---|---|
| RawTherapee 5.13 | 0.0254 | 0.0002 | 1 | 1.001 | 126 s |
| Adobe 19.1 | 0.0362 | 0.0042 | 1 | 1.421 | 166 s |

What the picture does: on RawTherapee the brightness at frame 314 is -5.027 EV between neighbours at about -5.07 to -5.13, so a camera step of +0.32 stop shows as about +0.04 to +0.06 EV in the frame (the scene is dark, about -5 EV, and ISO gain changes the preview far less than the stop count; Adobe: +0.055 and +0.060 EV for the two steps). Deflicker took these blips out: after the layer the curve is within 0.003 EV of the smooth target, and the layer offsets are at most 0.06 EV.

What deflicker can and cannot do before holy grail exists **[DESIGN, with the measurements above for single-frame blips]**:

- It removes brightness changes that are short compared with the window (a frame darker or brighter than its neighbours), whatever the cause, including a single-frame ISO or shutter step. It measures the picture, so a camera step that does not change the picture much (as here) needs only a small correction.
- It cannot tell a wanted slow change from an unwanted one: its target is a smoothed curve of what it measured. A sustained step of a third of a stop (for example a shutter change that stays) is smoothed over about one window (15 frames): the frames around the step get offsets of up to about half the step in the wrong direction, so the step becomes a ramp instead of a cut. Removing such a step cleanly is what holy grail does, from the shutter, aperture and ISO of each frame. **[UNTESTED]** with a real sustained step: this sequence has none in the range tried.
- It cannot correct frames where the preview does not respond to exposure (clipped highlights; see above), and it spends passes on them.

## Estimated gain **[TESTED]**

| Engine | Expected | Measured (frames 21-100 / 1-100 / 274-373) |
|---|---|---|
| RawTherapee 5.13 | 1.0 | 0.996 / 0.998 / 1.001 |
| Adobe 19.1 | about 1.3 | 1.207 / 1.207 / 1.421 |

Adobe's gain depends on how bright the frames are (probe step 0.1 EV; the response table above: 0.2 at frame 20 gives +0.11, at frame 60 gives +0.24, which is 0.54 and 1.2). The expected 1.3 is an average over a range of +2 EV and the measured values around it, 1.2 on frames at about -1 to -3.5 EV and 1.4 on the darker frames -5 EV. All are inside the clamp 0.5 to 2.

## Keyframes and source folder **[TESTED]**

Every run compares the user's keyframe list before and after and the source folder before and after (name, size and modification time of all 11,948 entries including the sidecars; SHA-256 of the raws used): both identical in every run. The deflicker layer is a separate layer; the baseline jobs are not changed.

## Final video **[TESTED]** (RawTherapee, frames 21-100)

16-bit TIFFs from RawTherapee 5.13 (bit-depth and settings checks passed on this machine) through FFmpeg 9.1 to ProRes 422 HQ, 1280 px wide, three videos from the same frames. Measure: the EV of each video frame's mean brightness, then the RMS of its difference from a window-15 smooth curve of the same video.

| Video | Roughness |
|---|---|
| clean (no added flicker) | 0.0259 EV |
| flickered (0.2 EV added) | 0.2209 EV |
| corrected (flicker plus the layer from the previews) | 0.0264 EV |

The improvement measured on the previews reaches the finals: the corrected video is as steady as the clean one, 8 times steadier than the flickered one. Adobe finals were **not** made: they go through Photoshop, which was not started for this task. The Adobe preview path is therefore tested; the Adobe final is [UNTESTED].

## What was not done

- Adobe finals through Photoshop (not started, as the task says).
- A sustained camera step (none in the range tried).
- Other cameras and sequences.
