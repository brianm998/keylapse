# Adobe and RawTherapee brightness at the same exposure value

[TESTED] 2027-01-02, Mac17,15, macOS 27.2, aarch64, JDK 21.0.13.1, ExifTool 13.68, RawTherapee 5.13, Adobe DNG Converter 19.1 (2837) (its preview route; Photoshop and Lightroom were not used).
Previews only. Photoshop and Lightroom finals, and camera brands other than Sony, are [UNTESTED].

Investigation only: no change to the app's behaviour. The owner chose equal exposure values in both engines. Whether Re-create should change that is the owner's decision; this report only says what a change would buy.

## Method [TESTED]

- Corpus `seq-24mp-01` (Sony ILCE-9) and `seq-12mp-01` (Sony ILCE-7SM2), 8 frames each (frame 1 to 1569), picked evenly by Exposure value from the frames that have Exposure, Temperature and Tint keyframes in both engines. The owner's Exposure was the same in both engines at every one of the 16 frames.
- Reference: the Adobe preview (DNG Converter route, 1024 px) at the owner's Adobe Exposure and Adobe white balance.
- Candidate: RawTherapee preview with the white balance converted through the camera neutral (the plan's conversion, so colour does not confuse the result), Exposure = the same value plus an offset of 0 to +2.5 EV in steps of 0.25 (11 renders a frame, 176 in all).
- Each picture is reduced to 48 x 48 cells of mean linear RGB (the grid of the white balance check). Compared by the green channel, in stops (log2, RawTherapee over Adobe): the mean of all cells, the median cell, and the mean of the darkest, middle and brightest third of the cells (ranked by Adobe's green, so shadows, midtones, highlights). Clipping and near-black are counted as the share of cells.
- Harness: `cli/src/test/kotlin/.../cli/EngineBrightnessRealChecks.kt`, run with `./gradlew :cli:whiteBalanceReal --tests '*EngineBrightnessRealChecks'` and `KEYLAPSE_BRIGHTNESS_OUT` set. The corpus is only read (raws are copied first). Between the grid steps the numbers are linear interpolations of the measured 0.25 steps.

## How large the gap is [TESTED]

At offset 0 (equal Exposure values) Adobe is brighter than RawTherapee by, in stops of mean linear green:

| Sequence | Frames | Mean green: min / median / max | Median cell: min / median / max |
|---|---|---|---|
| seq-12mp-01 | 8 | 1.29 / 1.37 / 1.62 | 1.20 / 1.32 / 1.46 |
| seq-24mp-01 | 8 | 0.89 / 1.11 / 1.70 | 0.65 / 0.97 / 1.41 |
| both | 16 | 0.89 / 1.31 / 1.70 | 0.65 / 1.21 / 1.46 |

This matches the earlier measurement (0.9 to 1.7). Per frame (stops, Adobe minus RawTherapee at offset 0; Exposure is the owner's value; "Adobe green" is Adobe's mean linear green):

| Sequence | Frame | Exposure | Mean | Median | Shadows | Midtones | Highlights | Adobe green |
|---|---|---|---|---|---|---|---|---|
| seq-12mp-01 | 1 | -3.00 | 1.62 | 1.46 | 1.15 | 1.46 | 1.87 | 0.274 |
| seq-12mp-01 | 20 | -1.04 | 1.41 | 1.41 | 1.06 | 1.41 | 1.48 | 0.227 |
| seq-12mp-01 | 1527 | 1.00 | 1.39 | 1.34 | 0.96 | 1.35 | 1.50 | 0.169 |
| seq-12mp-01 | 1457 | 1.35 | 1.29 | 1.20 | 0.84 | 1.21 | 1.41 | 0.154 |
| seq-12mp-01 | 1401 | 1.40 | 1.37 | 1.35 | 1.03 | 1.35 | 1.46 | 0.193 |
| seq-12mp-01 | 113 | 1.52 | 1.34 | 1.31 | 0.97 | 1.31 | 1.44 | 0.176 |
| seq-12mp-01 | 200 | 1.52 | 1.29 | 1.22 | 0.89 | 1.23 | 1.40 | 0.159 |
| seq-12mp-01 | 85 | 1.92 | 1.36 | 1.30 | 0.94 | 1.31 | 1.47 | 0.152 |
| seq-24mp-01 | 1 | -3.00 | 1.70 | 1.41 | 1.11 | 1.44 | 1.98 | 0.272 |
| seq-24mp-01 | 1456 | -1.66 | 1.28 | 1.16 | 0.72 | 1.19 | 1.43 | 0.147 |
| seq-24mp-01 | 62 | 0.00 | 1.33 | 1.21 | 0.83 | 1.22 | 1.48 | 0.108 |
| seq-24mp-01 | 138 | 0.00 | 0.95 | 0.75 | 0.34 | 0.75 | 1.13 | 0.062 |
| seq-24mp-01 | 246 | 0.00 | 0.89 | 0.65 | 0.23 | 0.66 | 1.08 | 0.050 |
| seq-24mp-01 | 982 | 0.00 | 0.91 | 0.73 | 0.27 | 0.74 | 1.09 | 0.057 |
| seq-24mp-01 | 1333 | 0.00 | 1.00 | 0.83 | 0.37 | 0.85 | 1.18 | 0.064 |
| seq-24mp-01 | 1410 | 0.00 | 1.21 | 1.10 | 0.63 | 1.11 | 1.35 | 0.121 |

## What it depends on

- **Not one fixed offset [TESTED].** The offset that matches a frame's mean green ranges from 0.89 to 1.70 EV.
- **Not the Exposure value itself [TESTED].** A straight-line fit of the best offset against Exposure is 1.27 - 0.054 x EV (correlation -0.35) and still leaves up to 0.39 stops. The darkest night frames (0.05 to 0.06 Adobe green; seq-24mp-01 frames 138, 246, 982, 1333, all at Exposure 0) have the smallest gap, 0.9 to 1.0; the bright frames at Exposure -3 (frame 1 of both sequences) have the largest, 1.6 to 1.7.
- **The brightness of the picture [TESTED].** The best offset follows the log of Adobe's mean green: offset = 2.11 + 0.286 x log2(Adobe green), correlation 0.96, largest error 0.14 stops over the 16 frames. This is a fit to 16 frames of two cameras, not a model.
- **Brightness inside a frame [TESTED].** In every frame the gap grows from shadows to highlights: shadows 0.2 to 1.15, midtones 0.7 to 1.5, highlights 1.1 to 2.0 stops. No exposure offset, however chosen, can remove a difference that changes across one picture. It is a tone curve difference: Adobe lifts midtones and highlights more than shadows, or RawTherapee (which here gets no tone curve, only Exposure and white balance) is flatter.
- **Causes.**
  - The DNG's `BaselineExposure` is 0.35 in both sequences (`ProfileName` "Adobe Standard") [TESTED: DNG Converter 19.1 output, ExifTool 13.68]. So about 0.35 stop of the gap is the baseline exposure, if DNG Converter's preview applies it, which was not separately tested [UNTESTED].
  - The rest (about 0.5 to 1.3 stops depending on the frame) is not explained by any single number; the shape above points to Adobe Standard's base tone curve [DESIGN: inference from the shape, not tested by removing the curve]. RawTherapee's neutral profile was not varied [UNTESTED].

## What is left after the best single offset [TESTED]

Best single offset for the mean: **+1.34 EV** (best for the median cell: +1.31 EV). Residual, RawTherapee minus Adobe, over the 16 frames (positive is RawTherapee brighter):

| Measure at +1.34 EV | Median | Worst low | Worst high | Mean of absolute values |
|---|---|---|---|---|
| Mean green, all cells | +0.03 | -0.36 | +0.45 | 0.17 |
| Median cell | +0.13 | -0.12 | +0.69 | 0.22 |
| Shadows (darkest third) | +0.48 | +0.19 | +1.11 | 0.57 |
| Midtones | +0.11 | -0.12 | +0.68 | 0.22 |
| Highlights | -0.10 | -0.65 | +0.26 | 0.19 |

- 10 of 16 frames end within 0.25 stop on the mean; the other 6 are the four darkest night frames of seq-24mp-01 (frames 138, 246, 982, 1333, too bright by 0.34 to 0.45) and the two Exposure -3 frames (frame 1 of each sequence, too dark by 0.29 and 0.36).
- Shadows end too bright in all 16 frames (+0.19 to +1.11) and highlights too dark in most: a single offset trades one for the other.
- Clipping: no 48 x 48 cell had a clipped channel in Adobe at offset 0, and none in RawTherapee up to +1.5 EV (0 of 2304 cells in each of the 16 frames). RawTherapee starts to clip above that: at most 4.4 % of the cells at +1.75 EV, 14 % at +2.0, 34 % at +2.5. So the best single offset (+1.34) clips nothing at cell level. Cells are means of about 300 pixels, so clipping of single pixels is not excluded. Near-black cells: Adobe up to 12.3 % of the cells (night frames), RawTherapee at +1.25 EV at most 3.6 %.

| Fit | Largest error on the mean (stops) | What it needs |
|---|---|---|
| Offset 0 (today) | 1.70 | nothing |
| One offset, +1.34 EV | 0.45 | one number |
| Offset from the Exposure value (1.27 - 0.054 x EV) | 0.39 | one line; hardly better than one offset, and it does not follow the real cause |
| Offset from the picture's brightness | 0.14 | a measurement of each frame first (a render), so not a rule of Re-create's conversion |
| Tone curve | not measured [UNTESTED] | RawTherapee's tone curve or Brightness/Contrast tuned to Adobe's; the per-third numbers above say what it must do (about +0.5 stop less in shadows than in highlights) |

## Recommendation

Do not add an Exposure offset that depends on the Exposure value: it barely beats a single offset and is not what the gap depends on. Keep Re-create copying Exposure as today unless the owner wants the two previews to look alike. If the owner does, the cheapest fit is one fixed +1.3 EV added to RawTherapee (a round +1.25 gives the same result within 0.1 stop); it brings the typical frame within about 0.2 stop but leaves shadows about half a stop too bright and the night frames and Exposure -3 frames off by 0.3 to 0.45 stop. Matching the shadows too needs a tone curve, which this check did not try. The owner decides; the copied Exposure values are unchanged until then. Photoshop and Lightroom finals are [UNTESTED] and may differ from the DNG Converter preview.
