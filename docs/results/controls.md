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
| adobe | all | none yet | Contrast, Highlights, Shadows, Whites, Blacks, Clarity, Dehaze | `<Name>2012`, `Dehaze` | [UNTESTED] not exposed |
| rawtherapee | 5.13 | see "Vibrance and Saturation" below | Vibrance/Pastels, Exposure/Saturation | `Vibrance/Pastels`, `Exposure/Saturation` | [TESTED] exposed, open version range |
| rawtherapee | 5.13 | none yet | Exposure/Brightness, Contrast, Black; Shadows & Highlights/Highlights, Shadows | `Section/Field` | [UNTESTED] not exposed |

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
