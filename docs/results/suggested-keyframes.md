# Suggested keyframes on real sequences (tasks 4474 and 4610)

## Summary

- Two real sequences were run: a 1472-frame night with a dawn (task 4474) and the 832-frame FX3 sequence (task 4610, section "FX3 sequence" at the end).
- **No limit was changed on either.** Defaults (`maxGap` 250, brightness 1.0, colour 1.0, `minGap` 12) gave a sensible plan on both. [TESTED] for these two sequences, one engine version and one machine only.
- FX3: the ~100 clipped frames get **no keyframes** while they stay white (only frame 1); keyframes start at frame 105 where the highlights come back. The ISO 6400/8000 cluster gave no keyframes from the switching itself.

# Sequence 1: 1472 frames, steady ISO 4000 night with a dawn (task 4474)

Everything below up to "FX3 sequence" is about this first sequence.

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

## What was not shown (sequence 1)

- The ISO 6400/8000 switching and the long clipped start are not in this sequence; see the FX3 section.
- One engine (RawTherapee 5.13), one machine, one sequence.

# FX3 sequence: 832 frames (task 4610)

## Setup

- Same test and settings as above: `./gradlew :cli:suggestReal` with `KEYLAPSE_TEST_SEQUENCE` set to the FX3 folder for that run only. RawTherapee 5.13, macOS 27.2, Apple M5 Ultra, JDK 21.0.9. [TESTED]
- Source folder (1670 entries): names, sizes, modification times and SHA-256 identical before and after. [TESTED]
- Raw report: `cli/build/suggest/suggest-raw.md`.

## Runs

| Run | Kept | Rendered | Elapsed | Frames and reasons |
|---|---|---|---|---|
| Default | 13 | 13 | 10 s | 1 End, 105 B, 118 B, 131 B, 144 B, 157 B, 170 C, 183 C, 196 C, 209 L, 417 L, 624 L, 832 End |
| Maximum 5 | 5 | 13 | 12 s | 1 End, 104 B, 208 B, 416 B, 832 End |
| Maximum 10 | 10 | 14 | 13 s | 1 End, 105 B, 118 B, 131 B, 157 B, 183 C, 209 L, 417 L, 624 L, 832 End |
| Sensitivity lowest (0.5) | 12 | 12 | 11 s | 1 End, 105 B, 118 B, 131 B, 144 B, 157 B, 170 C, 183 C, 209 L, 417 L, 624 L, 832 End |
| Sensitivity highest (2.0) | 17 | 17 | 15 s | 1 End, 105 B, 118 B, 131 B, 144 B, 157 B, 170 C, 183 C, 196 C, 209 L, 222 C, 235 C, 261 C, 313 C, 417 L, 624 L, 832 End |

## Judgement

- **Clipped frames.** The share of clipped pixels is 1.000 from frame 1 to about 80, 0.93 at 90, 0.85 at 100, 0.66 at 110, 0.13 at 120 and 0 from frame 140. Brightness and colour steps are exactly 0 up to frame 80. The planner kept only frame 1 in frames 2 to 104 (the default plan), then put keyframes at 105 to 157 (brightness, about 13 frames apart, the `minGap`), where the exposure comes down by 1.5 to 2 stops per 10 frames. That is the wanted behaviour: nothing is wasted on white frames, and the recovery is dense. The one keyframe pair that is arguably early is 105 (about 0.65 clipped); it is where the measurable change starts. No tuning needed.
- **ISO ramp (frames about 140 to 209).** ISO goes 100, 125, 320, 640, 2000, 3200, 6400, 8000 with brightness steps 0.1 to 0.5 and colour steps 0.5 to 1.0 stops per 10 frames. The colour keyframes at 170, 183 and 196 follow this. Dense where it changes: 8 keyframes in frames 101 to 200.
- **ISO 6400/8000 switching.** From frame 209 ISO stays at 8000, with two isolated drops to 6400 in the reference frames (frame 426 and 802). Brightness step at 426 is 0.41 (then 0.29 at 436 on return) and at 802 is 0.09; the colour steps stay under 0.09. Neither produced a keyframe at the default settings (0.41 is below the brightness limit once split by `minGap`), and the sensitivity-highest run adds none there either. The exposure compensation from the metadata absorbs the switch. So the cluster does not cause keyframe noise. Only 2 of 85 reference frames showed it, so the reference every ~10th frame may have missed shorter clusters. [TESTED] for the sampled frames, [UNTESTED] for the frames between.
- **Steady night (frames 209 to 832).** Brightness steps 0.01 to 0.2 and colour steps 0.01 to 0.1 per 10 frames: noise. Only the length rule fires (209, 417, 624, about 208 frames apart, within `maxGap` 250). The sequence ends at the same exposure it ran at, so `maxGap` could be larger, but two sequences are not enough to raise it.
- **Maximum.** 5 and 10 gave exactly 5 and 10. With 5 the splits fall at 104, 208 and 416: the clipped start does not use any of them while it is white, which is the reverse of the problem seen in sequence 1.
- **Sensitivity.** 12 / 13 / 17 keyframes from lowest to highest; the highest adds colour keyframes at 222 to 313, still usable.
- **Elapsed time.** 12 to 17 frames rendered (not 832) in 10 to 15 s; the reference of 85 frames took 19 s.
- **Limits.** No change needed. Both sequences stay on `maxGap` 250, brightness 1.0, colour 1.0, `minGap` 12.

## What was not shown

- Only the 85 sampled reference frames were measured: short ISO switching between them could not be seen.
- One engine (RawTherapee 5.13), one machine, two sequences.
