# 4703: deflicker smoothing adapts to the sequence

- **Decision.** The default deflicker target uses `adaptiveTarget` (window 15 to 121 frames chosen per frame). A fixed window stays a choice (`Smoothing.Fixed`, `--deflicker-window N`). There is no setting to tune.
- **Why.** Measured on one real night sequence of 1569 frames, exported through Photoshop 27.11.0 without deflicker: neighbouring frames differ by 0.31 EV RMS at night and up to 1.1 EV, and the camera changed exposure by more than 0.1 EV 743 times. A fixed 15-frame window is too short for steady night frames. The real run with fixed 15 on frames 1281-1380 (DNG Converter 19.1) converged in 2 passes, but neighbours still differed by 0.018 EV RMS, against 0.008 EV with fixed 61 **[TESTED: one sequence, simulated on the exported frames; Sony A7S II capture, 2026-12-31]**.

| Smoothing | Pulse with a period of 12 to 50 frames | Largest shift of the first 100 / last 90 frames from today's target |
|---|---|---|
| Fixed 15 (today) | 0.050 EV | - |
| Fixed 61 | 0.008 EV | 0.36 / 0.33 EV |
| Adaptive 15 to 121 | 0.007 EV | 0.07 / 0.05 EV |

- **Method.** Local noise, windows 15, 21, 31, 45, 61, 91, 121, widest window whose +/- 2 standard error intervals still meet those of the narrower ones, log of the windows smoothed over 31 frames, one more fit. Constants are in `AdaptiveDesign` **[DESIGN]**.
- **Saved files.** Schema version 8: an analysis without `window` is Auto. Version 7 and older have a window, which stays fixed; the result is not marked stale.
- **Not tried.** Real engines with Auto **[UNTESTED]**.
