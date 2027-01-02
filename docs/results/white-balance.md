# White balance conversion against the local corpus

[TESTED] 2027-01-02, Mac17,15, macOS 27.2, aarch64, JDK 21.0.13.1, ExifTool 13.68, RawTherapee 5.13, Adobe DNG Converter 19.1 (2837) (its preview route; Photoshop and Lightroom were not used).
Previews only. Photoshop and Lightroom finals, and camera brands other than Sony, are [UNTESTED].

Errors are in stops (log2). Settings part: the raw R/G and B/G of the converted settings, and of today's rule (temperature copied, tint at its default), against the raw R/G and B/G of the owner's settings in the target engine, through the engine's own model and the camera's colour matrices. Render part: previews of each target engine against the preview of the source engine at the owner's settings, with every other control at its default; mean Lab a/b distance over a 48 x 48 grid of cells that are neither clipped nor near black in both pictures, and the R/G and B/G error of the mean linear RGB (picture minus reference; negative is less red or blue).
Frames the owner had marked "to review" in the target or source engine are listed apart and are in no median.

## seq-12mp-01 (1569 frames)

### adobe to rawtherapee

Settings part: 27 frames counted, 3 to review.

| Settings | Median R | Median B | Median worst | Max worst |
|---|---|---|---|---|
| converted | 0.03 | 0.07 | 0.07 | 0.16 |
| today's rule | 0.06 | 0.09 | 0.09 | 0.34 |

To review, kept out of the medians:

| Frame | Owner's setting | Converted | Converted R / B | Today's rule R / B |
|---|---|---|---|---|
| 1541 | 50000 K, 1.000 | 36928 K, 0.839 | -0.021 / -0.250 | +0.000 / +0.000 |
| 1555 | 50000 K, 1.000 | 36928 K, 0.839 | -0.021 / -0.250 | +0.000 / +0.000 |
| 1569 | 50000 K, 1.000 | 36928 K, 0.839 | -0.021 / -0.250 | +0.000 / +0.000 |

Render part: 8 frames spread over the range of temperatures (frames 1, 43, 99, 1471, 1443, 169, 225, 1121).

| Settings | Frames | Mean a/b | Median a/b | Max a/b | Median R/G | Median B/G | Median worst | Max worst |
|---|---|---|---|---|---|---|---|---|
| copied | 8 | 5.14 | 3.85 | 13.26 | -0.107 | -0.161 | 0.24 | 0.61 |
| hand-set | 8 | 3.22 | 2.07 | 9.13 | -0.050 | -0.065 | 0.13 | 0.29 |
| converted | 8 | 2.83 | 1.12 | 12.33 | +0.019 | +0.061 | 0.07 | 0.46 |

Green sweep (converted settings with the target's Green times the factor):

| Green x | Frames | Median R/G | Median B/G | Median worst | Mean a/b |
|---|---|---|---|---|---|
| 1.000 | 8 | +0.019 | +0.061 | 0.07 | 2.83 |
| 1.020 | 8 | -0.006 | +0.036 | 0.05 | 2.80 |
| 1.040 | 8 | -0.034 | +0.011 | 0.05 | 2.86 |
| 1.060 | 8 | -0.061 | -0.013 | 0.09 | 3.01 |
| 1.087 | 8 | -0.098 | -0.045 | 0.12 | 3.23 |
| 1.130 | 8 | -0.156 | -0.091 | 0.19 | 3.64 |

### rawtherapee to adobe

Settings part: 27 frames counted, 3 to review.

| Settings | Median R | Median B | Median worst | Max worst |
|---|---|---|---|---|
| converted | 0.04 | 0.03 | 0.08 | 0.13 |
| today's rule | 0.10 | 0.08 | 0.22 | 0.30 |

To review, kept out of the medians:

| Frame | Owner's setting | Converted | Converted R / B | Today's rule R / B |
|---|---|---|---|---|
| 1541 | 50000 K, 31.000 | 50000 K, -13.122 | +0.214 / +0.057 | +0.153 / +0.040 |
| 1555 | 50000 K, 31.000 | 50000 K, -13.122 | +0.214 / +0.057 | +0.153 / +0.040 |
| 1569 | 50000 K, 31.000 | 50000 K, -13.122 | +0.214 / +0.057 | +0.153 / +0.040 |

Render part: 8 frames spread over the range of temperatures (frames 1, 43, 1485, 1471, 1443, 169, 225, 1121).

| Settings | Frames | Mean a/b | Median a/b | Max a/b | Median R/G | Median B/G | Median worst | Max worst |
|---|---|---|---|---|---|---|---|---|
| copied | 8 | 6.25 | 6.50 | 12.86 | -0.201 | -0.253 | 0.43 | 1.06 |
| hand-set | 8 | 3.49 | 2.57 | 9.13 | +0.034 | +0.104 | 0.13 | 0.33 |
| converted | 8 | 3.15 | 1.56 | 9.53 | -0.027 | -0.088 | 0.11 | 0.31 |

## seq-24mp-01 (1472 frames)

### adobe to rawtherapee

Settings part: 25 frames counted, 0 to review.

| Settings | Median R | Median B | Median worst | Max worst |
|---|---|---|---|---|
| converted | 0.07 | 0.07 | 0.11 | 0.28 |
| today's rule | 0.31 | 0.72 | 0.72 | 1.23 |

Render part: 8 frames spread over the range of temperatures (frames 46, 16, 1441, 1379, 1318, 982, 153, 246).

| Settings | Frames | Mean a/b | Median a/b | Max a/b | Median R/G | Median B/G | Median worst | Max worst |
|---|---|---|---|---|---|---|---|---|
| copied | 8 | 24.53 | 25.89 | 36.37 | +1.050 | +1.422 | 1.42 | 2.38 |
| hand-set | 8 | 2.96 | 2.13 | 5.74 | +0.011 | +0.017 | 0.12 | 0.16 |
| converted | 8 | 2.75 | 2.11 | 6.97 | +0.093 | +0.011 | 0.09 | 0.29 |

Green sweep (converted settings with the target's Green times the factor):

| Green x | Frames | Median R/G | Median B/G | Median worst | Mean a/b |
|---|---|---|---|---|---|
| 1.000 | 8 | +0.093 | +0.011 | 0.09 | 2.75 |
| 1.020 | 8 | +0.060 | -0.009 | 0.06 | 2.74 |
| 1.040 | 8 | +0.030 | -0.028 | 0.05 | 2.80 |
| 1.060 | 8 | -0.001 | -0.048 | 0.05 | 2.91 |
| 1.087 | 8 | -0.040 | -0.074 | 0.08 | 3.13 |
| 1.130 | 8 | -0.102 | -0.113 | 0.13 | 3.58 |

### rawtherapee to adobe

Settings part: 25 frames counted, 0 to review.

| Settings | Median R | Median B | Median worst | Max worst |
|---|---|---|---|---|
| converted | 0.06 | 0.07 | 0.10 | 0.28 |
| today's rule | 0.45 | 0.38 | 0.50 | 0.70 |

Render part: 8 frames spread over the range of temperatures (frames 1, 46, 92, 1379, 138, 737, 184, 200).

| Settings | Frames | Mean a/b | Median a/b | Max a/b | Median R/G | Median B/G | Median worst | Max worst |
|---|---|---|---|---|---|---|---|---|
| copied | 8 | 22.60 | 23.28 | 35.48 | +1.234 | +0.950 | 1.23 | 1.55 |
| hand-set | 8 | 3.71 | 3.28 | 7.11 | +0.093 | -0.038 | 0.16 | 0.33 |
| converted | 8 | 3.24 | 2.44 | 7.96 | -0.058 | -0.035 | 0.10 | 0.32 |
