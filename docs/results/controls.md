# Control proof (task 4375)

A control is exposed by an engine only when it has passed the slider check for that engine version on a machine.
The check renders one raw at every default twice and once with the control moved halfway to its farther end. It passes
when the change is more than 3 times the difference between the two default renders and at least 0.0005 of full scale
(`verify/.../SliderCheck.kt`). It is slow and runs on demand; the unit tests use a fake engine.

Status of the data in `engine-adobe/.../Controls.kt` and `engine-rawtherapee/.../Controls.kt`:

| Engine | Version | Machine | Control | Key | Status |
|---|---|---|---|---|---|
| adobe | 11.0 process | see spikes | Exposure, Temperature, Tint | `Exposure2012`, `Temperature`, `Tint` | [TESTED] by the settings check (task 4373 notes) |
| adobe | 19.1 (DNG Converter) | see "Vibrance and Saturation" below | Vibrance, Saturation | `Vibrance`, `Saturation` | [TESTED] exposed, open version range. Photoshop finals [UNTESTED] for these two |
| adobe | 19.1 (DNG Converter) | see "Tone and Presence" below | Contrast, Highlights, Shadows, Whites, Blacks, Clarity, Dehaze | `<Name>2012`, `Dehaze` | [TESTED] exposed, open version range. Photoshop finals [UNTESTED] |
| rawtherapee | 5.13 | see "Vibrance and Saturation" below | Vibrance/Pastels, Exposure/Saturation | `Vibrance/Pastels`, `Exposure/Saturation` | [TESTED] exposed, open version range |
| rawtherapee | 5.13 | see "Tone and Presence" below | Exposure/Brightness, Contrast, Black; Shadows & Highlights/Highlights, Shadows | `Section/Field` | [TESTED] exposed, open version range |

[UNTESTED] No raw sequence or Photoshop session was available when this was written. To get evidence on the coordinator
Mac (ask the owner before driving Photoshop): call `SliderCheck.run(engine, version, sample)` for each engine, paste
`SliderCheck.table(...)` into this file with the machine name, then set `proof = ControlProof.PASSED` for each control that passed.
Controls are never converted between engines: RawTherapee command-line names start with `rt-`.

## Vibrance and Saturation (task 4491)

[TESTED] Run with `./scripts/real-checks.sh --sliders` on the coordinator Mac (hardware model Mac17,15, macOS 27.2, Apple
silicon, JDK 21.0.13.1), one Sony FX3 frame of the test sequence, slider moved to 50 (halfway to 100). Differences are
fractions of full scale; the two default renders were identical (noise 0), so the floor of 0.0005 decided.
The check limits were not changed.

| Engine | Version | Machine | Control | Key | Tested at | Difference | Noise | Result |
|---|---|---|---|---|---|---|---|---|
| rawtherapee | RawTherapee 5.13 | Mac17,15, macOS 27.2, aarch64, JDK 21.0.13.1 | Vibrance | `Vibrance/Pastels` | 50 | 0.00817 | 0.00000 | PASS |
| rawtherapee | RawTherapee 5.13 | Mac17,15, macOS 27.2, aarch64, JDK 21.0.13.1 | Saturation | `Exposure/Saturation` | 50 | 0.11198 | 0.00000 | PASS |
| adobe | Adobe DNG Converter 19.1 (2837) (8-bit route) | Mac17,15, macOS 27.2, aarch64, JDK 21.0.13.1 | Vibrance | `Vibrance` | 50 | 0.01555 | 0.00000 | PASS |
| adobe | Adobe DNG Converter 19.1 (2837) (8-bit route) | Mac17,15, macOS 27.2, aarch64, JDK 21.0.13.1 | Saturation | `Saturation` | 50 | 0.01072 | 0.00000 | PASS |

- The Adobe rows come from DNG Converter's 8-bit route (`renderEightBitFinals`); the slider check reads those 8-bit TIFFs scaled to the 16-bit range. This is for the slider check only; the bit-depth check still requires 16-bit files.
- [UNTESTED] Photoshop finals for Vibrance and Saturation: Photoshop was not driven. The control entries have an open version range, like Exposure, Temperature and Tint.
- [TESTED] Default identity: rendering with both controls written at 0 gave the same picture as rendering with neither written (difference 0.00000), in both engines.
- The source folder was unchanged (names, sizes and times compared before and after).

## Photoshop finals for Vibrance and Saturation (task 4492)

[UNTESTED] The rows above for Adobe come from DNG Converter's 8-bit route. 16-bit Adobe finals come from Photoshop, so
the same check must also pass through Photoshop. It has not been run: only the owner runs Photoshop, because it comes
to the front of the screen. [DESIGN] Until a run is pasted below, every Photoshop row stays [UNTESTED].

Command for the owner, from the repository root, at a time when Photoshop may take over the screen:

```
./scripts/real-checks.sh --sliders --photoshop --skip-unit
```

- Expect a few minutes: two default renders plus one per control, each through Photoshop, on one raw of the test sequence. Allow about 10 minutes the first time, since Photoshop has to start.
- Photoshop comes to the front, and macOS may ask for Automation access. Do not quit Photoshop or use the Mac for other work in it until the command ends.
- It tests every Adobe control the engine exposes beyond Exposure, Temperature and Tint, so controls exposed later are covered without a change. `--sliders` alone never starts or addresses Photoshop.
- It prints one row per control with the Photoshop version (also in `cli/build/sliders/sliders.md`). Paste the rows under this heading, set the status words from [UNTESTED] to [TESTED] with the Photoshop version, machine and date, and remove the personal paths if any show up.
- To also set the `sliders-real` row of `docs/results/milestone-2.md`, run `./scripts/real-checks.sh --skip-unit` afterwards; it reads the outcome the Photoshop run left in `cli/build/sliders/`.

If a control fails in finals (`FAIL`, or "not rendered"): hide it again, because the export would not match the preview.
Set its entry in `engine-adobe/.../Controls.kt` back to not exposed (`proof` not `PASSED`), rerun the check, and note the
failure here. A result of "not run" (Photoshop missing, access refused, no renders) says nothing about the control:
fix the cause and run it again.

| Engine | Version | Machine | Control | Key | Tested at | Difference | Noise | Result |
|---|---|---|---|---|---|---|---|---|
| adobe | Photoshop (not run yet) | - | Vibrance | `Vibrance` | - | - | - | [UNTESTED] |
| adobe | Photoshop (not run yet) | - | Saturation | `Saturation` | - | - | - | [UNTESTED] |

## Tone and Presence (task 4496)

[TESTED] Run with `./scripts/real-checks.sh --sliders --controls ...` on the coordinator Mac (Mac17,15, macOS 27.2, Apple
silicon, JDK 21.0.13.1), one frame of the test sequence (the first one; no retry on another frame was needed), each control
moved to 50 (Black point to 1000), one way only. The two default renders were identical (noise 0). The check limits were not changed.
The frame was not classified by hand; that Highlights, Blacks and Black point all passed shows it has both bright and dark areas.

| Engine | Version | Machine | Control | Key | Tested at | Difference | Noise | Result |
|---|---|---|---|---|---|---|---|---|
| rawtherapee | RawTherapee 5.13 | Mac17,15, macOS 27.2, aarch64, JDK 21.0.13.1 | Brightness | `Exposure/Brightness` | 50 | 0.10273 | 0.00000 | PASS |
| rawtherapee | RawTherapee 5.13 | Mac17,15, macOS 27.2, aarch64, JDK 21.0.13.1 | Contrast | `Exposure/Contrast` | 50 | 0.08612 | 0.00000 | PASS |
| rawtherapee | RawTherapee 5.13 | Mac17,15, macOS 27.2, aarch64, JDK 21.0.13.1 | Black point | `Exposure/Black` | 1000 | 0.00494 | 0.00000 | PASS |
| rawtherapee | RawTherapee 5.13 | Mac17,15, macOS 27.2, aarch64, JDK 21.0.13.1 | Shadows/Highlights: highlights | `Shadows & Highlights/Highlights` | 50 | 0.06582 | 0.00000 | PASS |
| rawtherapee | RawTherapee 5.13 | Mac17,15, macOS 27.2, aarch64, JDK 21.0.13.1 | Shadows/Highlights: shadows | `Shadows & Highlights/Shadows` | 50 | 0.00951 | 0.00000 | PASS |
| adobe | Adobe DNG Converter 19.1 (2837) (8-bit route) | Mac17,15, macOS 27.2, aarch64, JDK 21.0.13.1 | Contrast | `Contrast2012` | 50 | 0.01425 | 0.00000 | PASS |
| adobe | Adobe DNG Converter 19.1 (2837) (8-bit route) | Mac17,15, macOS 27.2, aarch64, JDK 21.0.13.1 | Highlights | `Highlights2012` | 50 | 0.00681 | 0.00000 | PASS |
| adobe | Adobe DNG Converter 19.1 (2837) (8-bit route) | Mac17,15, macOS 27.2, aarch64, JDK 21.0.13.1 | Shadows | `Shadows2012` | 50 | 0.02513 | 0.00000 | PASS |
| adobe | Adobe DNG Converter 19.1 (2837) (8-bit route) | Mac17,15, macOS 27.2, aarch64, JDK 21.0.13.1 | Whites | `Whites2012` | 50 | 0.02367 | 0.00000 | PASS |
| adobe | Adobe DNG Converter 19.1 (2837) (8-bit route) | Mac17,15, macOS 27.2, aarch64, JDK 21.0.13.1 | Blacks | `Blacks2012` | 50 | 0.00452 | 0.00000 | PASS |
| adobe | Adobe DNG Converter 19.1 (2837) (8-bit route) | Mac17,15, macOS 27.2, aarch64, JDK 21.0.13.1 | Clarity | `Clarity2012` | 50 | 0.02575 | 0.00000 | PASS |
| adobe | Adobe DNG Converter 19.1 (2837) (8-bit route) | Mac17,15, macOS 27.2, aarch64, JDK 21.0.13.1 | Dehaze | `Dehaze` | 50 | 0.07021 | 0.00000 | PASS |

- [TESTED] Default identity: writing all of these at 0 gave the same picture as writing none (difference 0.00000) in both engines, including RawTherapee's Shadows & Highlights tool, which is written with `Enabled=true` even at 0.
- Groups: "Tone" holds Contrast, Highlights, Shadows, Whites, Blacks (Adobe) and Brightness, Contrast, Black point, Shadows/Highlights (RawTherapee); "Presence" holds Clarity and Dehaze (Adobe).
- [UNTESTED] Photoshop finals for the Adobe controls: Photoshop was not driven. The owner's on-demand Photoshop check (`--sliders --photoshop`) covers every exposed Adobe control, so these seven are included.
- The source folder was unchanged.

## Live estimate in Boost mode (removed)

The estimate of Boost made during a drag (task 4495: gains, then our own saturation and vibrance model) was removed: with Boost on, the Frame view shows real boosted renders while a slider is dragged, and nothing is estimated. Its model parameters were never fitted to real renders, and that fit is no longer planned.

## Instant estimate fitted to real renders (task 4836)

[TESTED] 2026-12-31 with `./scripts/real-checks.sh --gain-fit` on Mac17,15, macOS 27.2, aarch64, JDK 21.0.13.1, ExifTool 13.68,
RawTherapee 5.13, Adobe DNG Converter 19.1 (2837) (its 8-bit route; RawTherapee wrote 16-bit). Frames: full-size raws a
quarter, half and three quarters of the way through two sequences, one from a Sony ILCE-9 and one from a Sony ILCE-7M4 (different
days and light), six frames in all, every 7th pixel. The Mac was busy with other work. The check renders each frame at several values of one control with the others
at their defaults, reads the TIFFs in linear light (sRGB curve), and fits the natural-log gain of each channel on pixels that are
neither clipped (>= 0.98) nor near black (<= 0.004) in either picture (median ratio, then a slope through the origin).
Errors are mean absolute differences of 255 over all sampled pixels, the shipped estimate against the real render, and
leaving the picture unchanged against the real render. Each value is judged from the default and from the first fitted value.

Values fitted: exposure -1, +0.5, +1; temperature 4000 and 7000 K; Adobe tint -80 and +30;
RawTherapee Green 0.8 and 1.25. Values judged, never fitted: exposure +1.25, -0.5, -2, +2; temperature 3300, 4800, 7300 K;
Adobe tint -40 and +55; RawTherapee Green 0.9, 1.1, 1.4.

What the data showed:

- Adobe's tint direction was right (positive tint lowers green, raises red and blue), but the old estimate moved green alone, and
  both engines move all three channels, so it was worse than doing nothing. RawTherapee's Green multiplier raises green by about 0.4 and lowers red and blue by about 0.8 per ln unit.
- Neither engine is symmetric around its default, so each side is fitted apart (`ColourResponse.below` and `above`), and the
  gain is a function of each setting's distance from its default, so a value to itself, or out and back, changes nothing.
- Temperature moves green a little as well; the old model left it alone.
- Adobe's exposure is 1.4 EV of picture per EV below zero and 1.3 above it (not the guessed 1.25 both ways); RawTherapee's is 1.000.
- Three gains were enough for every control: no matrix or extra term was added.

Fitted numbers (log gain of red, green, blue per unit; mean over the six frames; `engine-adobe/.../AdobeEngine.kt`, `engine-rawtherapee/.../RawTherapeeEngine.kt`):

| Engine | Control (unit) | Below default | Above default |
|---|---|---|---|
| Adobe | Exposure (log2 gain per EV) | 1.40 | 1.30 |
| Adobe | Temperature (per mired, cooler positive) | -0.0056, -0.0016, 0.0049 | -0.0067, -0.0008, 0.0049 |
| Adobe | Tint (per tint unit, signed) | 0.0043, -0.0022, 0.0053 | 0.0043, -0.0043, 0.0051 |
| RawTherapee | Exposure | 1.00 | 1.00 |
| RawTherapee | Temperature (per mired) | -0.0037, -0.0011, 0.0052 | -0.0047, -0.0006, 0.0043 |
| RawTherapee | Green (per ln of the multiplier) | -0.79, 0.39, -0.73 | -0.84, 0.34, -0.77 |

Tint is a signed number for Adobe and a multiplier for RawTherapee, so the two are kept apart (the multiplier is measured on a log axis).

Error on the judged values, mean over all frames (estimate against unchanged, ratio), and the worst single row:

| Engine | Control | Estimate | Unchanged | Ratio | Worst row ratio |
|---|---|---|---|---|---|
| Adobe | Exposure | 6.55 | 49.88 | 0.13 | 0.27 |
| Adobe | Temperature | 3.49 | 10.75 | 0.32 | 0.53 |
| Adobe | Tint | 2.73 | 10.43 | 0.26 | 0.36 |
| RawTherapee | Exposure | 0.05 | 34.27 | 0.00 | 0.01 |
| RawTherapee | Temperature | 0.71 | 7.08 | 0.10 | 0.23 |
| RawTherapee | Tint | 0.62 | 5.11 | 0.12 | 0.20 |

Per camera (estimate against unchanged): Adobe ILCE-9 exposure 8.68 against 56.74, temperature 4.59 against 13.98, tint 3.53 against 13.14;
Adobe ILCE-7M4 4.43 against 43.03, 2.37 against 7.53, 1.94 against 7.72. RawTherapee ILCE-9 0.07 against 41.62, 0.83 against 8.86, 0.84 against 6.20;
RawTherapee ILCE-7M4 0.03 against 26.92, 0.57 against 5.32, 0.41 against 4.02. All 228 judged rows (Adobe 108, RawTherapee 120) are better than leaving the picture unchanged (none has a ratio above 1).

How much the fit differs between the cameras (per-frame slopes, spread over frames of one camera; the report has every frame):

- RawTherapee exposure: none (0.6932 everywhere). Temperature blue below the default is 0.0044 to 0.0053 on the ILCE-9 and 0.0056 to 0.0057 on the ILCE-7M4. Tint green is 0.26 on the ILCE-7M4 and 0.40 to 0.56 on the ILCE-9; red and blue are -0.62 to -0.93.
- Adobe exposure: above the default 0.73 to 0.86 (red), 0.81 to 0.89 (green) on the ILCE-9 but 0.94 to 1.00 on the ILCE-7M4 (log gain per EV in natural-log units; 0.693 would be 1.0); below the default 0.88 to 1.01. This is the largest difference, and depends on how bright the frame is.
- Adobe temperature red is -0.0045 to -0.0093 per mired on the ILCE-9 frames and -0.0053 to -0.0056 on the ILCE-7M4; tint green -0.0013 to -0.0063.
- One set of numbers per engine is shipped, the mean of both cameras. A first run with numbers taken from the ILCE-9 alone and judged on all six frames gave the same
  picture (Adobe ratios 0.13, 0.34, 0.27; RawTherapee 0.00, 0.14, 0.12), so the numbers hold on a camera they were not taken from. The final numbers above include both cameras, so that comparison is the out-of-sample one.
- Only two cameras, both Sony, and 12 and 24 megapixel frames, were measured. Other makes are [UNTESTED].

[DESIGN] The estimate still covers only the moments before a real picture or ladder is ready. It is a per-channel gain on the picture, so it cannot follow a change that depends on
colour or brightness (Adobe's highlight handling above +1 EV is the main case).
