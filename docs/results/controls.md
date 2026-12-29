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

## Live estimate in Boost mode (task 4495)

While a slider is dragged with Boost on, the on-screen estimate no longer applies gains to the boosted picture (many of its colours are already clipped). It starts from the frame's normal picture: gains in linear light without clipping, then our own saturation and vibrance, then clip and encode to sRGB. The real boosted render replaces it when the slider rests. The estimate is on screen only: it never reaches the preview cache, deflicker or finals.

- [DESIGN] Model (`CpuApproximation.apply` with a `BoostModel`; the shader `ExposureShader.SKSL_BOOST` is its twin): per pixel, `chroma = (max - min) / max` of the gained linear colour, `k = (1 + saturation) * (1 + vibrance * (1 - chroma))`, `c' = luma + (c - luma) * k` with Rec. 709 luma. Greys have `c = luma`, so they stay grey. An engine without a `BoostModel` is approximated as before.
- [UNTESTED] Parameters, not yet fitted to real renders: Adobe `saturation 0.8, vibrance 0.5`; RawTherapee `saturation 1.0, vibrance 0.5`. They are starting guesses taken from the size of the maximum settings. The fit (a raw rendered with boost at two or three temperatures through DNG Converter and RawTherapee, mean error against gains-on-the-boosted-picture) has **not** been run, so the "lower mean error" claim is open; when it is, record the parameters, the mean error of both methods, the engine versions and the machine here and change the label to [TESTED].
- [TESTED] (unit tests, JDK 21) The CPU version and the shader agree within 2 levels per channel on synthetic colours, including clipped ones, greys, and gains alone; greys stay grey under the boost alone; with boost off the pictures are identical to before (`LivePreviewTest`).
- Time per update at 1920x1280 on the CPU path is recorded by `LivePreviewTest` (`live-approximation-ms.txt` and `live-approximation-boost-ms.txt` in `keylapse.test.outputDir`).

