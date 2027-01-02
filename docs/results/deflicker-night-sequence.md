# Deflicker on a real night sequence **[TESTED]**

Run on 2027-01-01. Produced by `RealDeflickerSequenceTest` (`./gradlew :cli:deflickerNightReal`, outside `check`, tag `deflicker-night-real`), task 4960. Every number below is copied from the test's own report (`cli/build/deflicker-night/deflicker-night-sequence.md`); the per-frame table is `deflicker-night-frames.tsv` next to it. The sequence is not named here.

- Machine: Mac OS X 27.2 aarch64, Apple M5 Ultra, 36 cores, JDK 21.0.13.1.
- Engine: Adobe DNG Converter 19.1 (2837) (Camera Raw unknown) for previews; the project's keyframes and base values are those of the Adobe engine (locked to version 27.11.0), without its deflicker layer. Photoshop was not started.
- Sequence: 1569 frames, 120 keyframe points on 4 controls.
- Run: default options (adaptive smoothing, tolerance 0.01 EV RMS, per-frame limit 0.02 EV, at most 5 passes), previews of 640 px on the long edge, one preview batch at a time.
- Measured on a second, separate render of every frame with the final offsets in a fresh preview cache, not on the run's own last passes.

## Limits **[TESTED: Adobe DNG Converter 19.1, Apple M5 Ultra, macOS 27.2, one night sequence of 1569 frames from a Sony A7S II]**

All five limits were met; none was loosened. Photoshop finals were not made, so the picture the owner will see from Photoshop is **[UNTESTED]**: these are measurements of DNG Converter previews.

| Limit | Result | Numbers |
|---|---|---|
| Frames 101-1480: neighbour change below 0.015 EV RMS | met | 0.0061 EV RMS |
| Frames 101-1480: pulse with a period of 12 to 50 frames below 0.015 EV | met | 0.0016 EV |
| Ramps: target within 0.10 EV of the fixed-15 target | met | Frames 1-100: 0.068 EV at frame 100; Frames 1481-1569: 0.050 EV at frame 1557 |
| No usable frame more than 0.02 EV from its target (the run's own check) | met | none |
| No usable frame more than 0.02 EV from its target (the fresh measurement) | met | none |

## Neighbour change and pulse

Neighbour change is the RMS of the whole-picture EV difference between frames f and f+1, over the pairs inside the range that were both measured. The pulse is the RMS of the part of the curve with a period of 12 to 50 frames (straight line removed, Hann window, Fourier bins of those periods; a sine of amplitude A reads A/sqrt 2).

| Range | Neighbour change before | after | Pulse 12-50 before | after | Worst grid region before | after | Largest step before | after |
|---|---|---|---|---|---|---|---|---|
| Frames 1-100 | 0.0476 | 0.0288 | 0.2228 | 0.1741 | cell row 1 column 1, 0.059 EV | cell row 4 column 4, 0.040 EV | frame 62, -0.105 EV | frame 61, -0.078 EV |
| Frames 101-1480 | 0.3122 | 0.0061 | 0.0761 | 0.0016 | cell row 1 column 4, 0.351 EV | cell row 4 column 4, 0.014 EV | frame 1312, -1.104 EV | frame 1477, -0.024 EV |
| Frames 1481-1569 | 0.0623 | 0.0331 | 0.2405 | 0.1922 | cell row 1 column 1, 0.074 EV | cell row 1 column 1, 0.047 EV | frame 1513, +0.195 EV | frame 1565, +0.066 EV |
| Whole sequence | 0.2934 | 0.0121 | 0.0767 | 0.0018 | cell row 1 column 4, 0.329 EV | cell row 4 column 4, 0.019 EV | frame 1312, -1.104 EV | frame 61, -0.078 EV |

Worst frame is the largest neighbour step in EV (the later frame of the pair, signed). Worst region is the grid cell (4 x 4 cells) with the largest neighbour-change RMS; clouds and lights can change a cell for real.

Reading the ramps: frames 1-100 and 1481-1569 are sunset and sunrise, where the brightness really moves. The pulse column for them is mostly that real movement (a straight line is removed, the curvature is not), so it is information and has no limit; the neighbour change there fell from 0.048 to 0.029 EV and from 0.062 to 0.033 EV and is not part of the limits. The worst grid region of the whole sequence after the run is a cell of the bottom-right corner at 0.019 EV, against 0.329 EV in the top-right corner before.

## Ramps against the fixed 15-frame target

Largest distance between the adaptive target the run used and the fixed 15-frame window target of the same first measurement.

- Frames 1-100: 0.068 EV at frame 100
- Frames 1481-1569: 0.050 EV at frame 1557
- For information, frames 101-1480: largest 0.167 EV, RMS 0.0589 EV.

## The run **[TESTED]**

- State: CONVERGED; passes: 2; error RMS before each pass: 0.2064, 0.0108; after the last pass 0.0040 EV.
- Estimated gain 1.235; offsets set on 1529 frames, largest 0.546 EV.
- Skipped frames: 0.
- Clamped frames (exposure at the engine's limit): 0.
- Frames the run left over the 0.02 EV limit: 0.
- Offsets that reached the range limit when resolved again: 0.
- Time: the run 3533 s; the second measurement 1491 s.
- Frames measured before: 1569 of 1569; after: 1569 of 1569; skipped in the second measurement: 0.

The project file (SHA-256) and the photo folder (names, sizes, modification times: 12814 entries) were identical before and after; the user's keyframes were not changed.
