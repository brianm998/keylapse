# Control proof (task 4375)

A control is exposed by an engine only when it has passed the slider check for that engine version on a machine.
The check renders one raw at every default twice and once with the control moved halfway to its farther end. It passes
when the change is more than 3 times the difference between the two default renders and at least 0.0005 of full scale
(`verify/.../SliderCheck.kt`). It is slow and runs on demand; the unit tests use a fake engine.

Status of the data in `engine-adobe/.../Controls.kt` and `engine-rawtherapee/.../Controls.kt`:

| Engine | Version | Machine | Control | Key | Status |
|---|---|---|---|---|---|
| adobe | 11.0 process | see spikes | Exposure, Temperature, Tint | `Exposure2012`, `Temperature`, `Tint` | [TESTED] by the settings check (task 4373 notes) |
| adobe | all | none yet | Contrast, Highlights, Shadows, Whites, Blacks, Clarity, Dehaze, Vibrance, Saturation | `<Name>2012`, `Dehaze`, `Vibrance`, `Saturation` | [UNTESTED] not exposed |
| rawtherapee | 5.13 | none yet | Exposure/Brightness, Contrast, Saturation, Black; Shadows & Highlights/Highlights, Shadows; Vibrance/Pastels | `Section/Field` | [UNTESTED] not exposed |

[UNTESTED] No raw sequence or Photoshop session was available when this was written. To get evidence on the coordinator
Mac (ask the owner before driving Photoshop): call `SliderCheck.run(engine, version, sample)` for each engine, paste
`SliderCheck.table(...)` into this file with the machine name, then set `proof = ControlProof.PASSED` for each control that passed.
Controls are never converted between engines: RawTherapee command-line names start with `rt-`.
