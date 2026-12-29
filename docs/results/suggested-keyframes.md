# Suggested keyframes on a real sequence (task 4474)

## Summary

- **The sequence this ran on is not the one the task names.** The folder the test finds (`KEYLAPSE_TEST_SEQUENCE`, else the config file) holds **1472** raw frames from a different local shoot, not the 832-frame FX3 sequence of STARTUP.md. It also behaves differently: ISO climbs from 100 to 4000 over frames 41 to 160, stays at 4000 for about 1200 frames, then comes back down to ISO 100 at the end (dawn). There is no ISO 6400/8000 switching, so that check **could not be made**. The FX3 sequence still needs a run.
- Defaults gave a sensible plan on this sequence, so **no limit was changed** (`maxGap` 250, brightness 1.0, colour 1.0, `minGap` 12).
- The limits' label becomes **[TESTED]** for this one sequence and one engine version only; everything else stays as it was.

## Setup

- Test: `RealSuggestTest` (tag `suggest-real`, outside `check`): `./gradlew :cli:suggestReal`. Skipped when no sequence folder is found.
- Engine: RawTherapee 5.13. Machine: macOS 27.2, Apple M5 Ultra, 36 cores, JDK 21.0.9 (the JVM reported `os.arch` x86_64).
- 640 px previews, fixed white balance and exposure at the engine's defaults, camera exposure from the metadata passed to the planner, as the app does.
- Each run used its own empty preview cache, so frames rendered and time are per run.
- The reference set is every 10th frame (149 frames, 41 s), measured the same way, with no limit able to split.
- Source folder: names, sizes, modification times and SHA-256 of every file (11,948 entries) identical before and after. [TESTED]

## Runs

Frame numbers start at 1. "Rendered" is the frames the run rendered (measured), "kept" the keyframes.

| Run | Kept | Rendered | Elapsed | Frames and reasons |
|---|---|---|---|---|
| Default | 20 | 22 | 16 s | 1 End, 16 B, 31 B, 46 B, 62 B, 123 B, 153 C, 184 C, 246 L, 491 L, 737 L, 982 L, 1227 L, 1288 C, 1318 C, 1349 B, 1410 B, 1441 B, 1456 B, 1472 End |
| Maximum 5 | 5 | 19 | 18 s | 1 End, 79 B, 157 B, 314 B, 1472 End |
| Maximum 10 | 10 | 19 | 20 s | 1 End, 24 B, 47 B, 93 B, 185 B, 369 L, 737 L, 1104 L, 1288 B, 1472 End |
| Sensitivity lowest (0.5) | 15 | 17 | 18 s | 1 End, 16 B, 31 B, 62 B, 123 B, 246 L, 491 L, 737 L, 982 L, 1227 L, 1349 B, 1410 B, 1441 B, 1456 B, 1472 End |
| Sensitivity highest (2.0) | 27 | 27 | 20 s | 1 End, 16 B, 31 B, 46 B, 62 B, 92 C, 107 C, 123 B, 138 C, 153 C, 184 C, 246 L, 491 L, 737 L, 982 L, 1227 L, 1288 C, 1318 C, 1333 C, 1349 B, 1364 C, 1379 C, 1410 B, 1425 B, 1441 B, 1456 B, 1472 End |

B is Brightness, C is Colour, L is Length (the `maxGap` rule), End is the first or last frame.

## Reference curves (every 10th frame)

Brightness step and colour step are the distances to the previous reference frame, in stops.

- **Clipped start.** The share of clipped pixels falls from about 80% at frame 1 to 0 at frame 31. Brightness steps are 0.9 to 1.3 stops per 10 frames up to frame 51, then fall to under 0.1.
- **Dusk, ISO 100 to 4000 (about frames 41 to 160).** Brightness steps are small (0.03 to 0.09 per 10 frames), but the colour steps are 0.15 to 0.32 per 10 frames, so the colour drifts by several stops over 100 frames.
- **Steady night (about frames 200 to 1290).** Brightness steps are mostly 0.005 to 0.06 and colour steps 0.003 to 0.04 per 10 frames: noise, not change.
- **Dawn (about frames 1300 to 1472).** Colour steps rise to 0.32 per 10 frames around frame 1350, and from frame 1442 brightness steps rise to 0.7 to 1.1 as the frame clips again.

## Judgement

- **Density with default settings.** Keyframes per 100 frames: 5, 3, 1, 0, 1, 0, 0, 1, 0, 1, 0, 0, 2, 2, 4 (the last bin is 72 frames). Dense in the clipped and dusk start (8 in the first 200) and in the dawn (8 from frame 1288), sparse in the steady night (4, all from the length rule, in frames 301 to 1200). That is what was wanted; the test material on hand is a sunset and a dawn, not only a sunset.
- **Clipped part.** Here the clipped part is only about the first 30 frames and it changes very fast, so it still gets 4 keyframes (16, 31, 46, 62) at nearly `minGap` spacing. That is right for this sequence: the brightness changes by about a stop per 10 frames. On the FX3 sequence, where about 90 frames are clipped, this needs checking again: the frames are not worth keyframes while they stay white. [UNTESTED]
- **Maximum.** Respected on the real sequence: 5 and 10 gave exactly 5 and 10. With 5, none of them fall in the dawn, because the splits go to the pairs with the highest score first and the early dusk wins. A low maximum therefore describes the first third of this sequence and not the end. It is a consequence of the rule (strongest split first), not a bug, and not changed.
- **Sensitivity.** Lowest 15, default 20, highest 27 keyframes: the whole range stays usable. The extra ones at the highest setting are colour keyframes in the dusk and dawn drifts.
- **Length rule.** The five length keyframes in the steady night (246 to 1227) are about 245 frames apart, as `maxGap` 250 asks. The reference curves show the night is steady there, so a larger `maxGap` would also have been safe; one sequence is not enough to raise it, so it stays.
- **Elapsed time.** A run measured 17 to 27 frames (not the 1472) in 16 to 20 s, including the planner's rounds; the reference of 149 frames took 41 s.
- **ISO 6400 to 8000 switching.** Not present in this sequence. [UNTESTED]

## What was not shown

- The FX3 sequence (832 frames) has not been run. Rerun `./gradlew :cli:suggestReal` with `KEYLAPSE_TEST_SEQUENCE` set to it. The test asserts the maximum and the unchanged source folder, and writes the raw report to `cli/build/suggest/suggest-raw.md`.
- One engine (RawTherapee 5.13), one machine, one sequence.
