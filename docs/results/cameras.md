# Camera results (task 4404)

Produced by `CameraMatrixTest.realCameras` when `KEYLAPSE_CAMERA_SAMPLES` names a folder of raws; the test is skipped without
it. Per engine, engine version and camera it checks: open, final as shot, final with an explicit 5000 K, orientation,
bit-depth, settings and preview match (docs/technical-guide.md 8). Only maker and model are read from the files; serial
numbers, locations and owner names are neither read nor written. Run it with the folder set, and optionally
`KEYLAPSE_CAMERA_PHOTOSHOP=yes` at a time the owner agrees to Photoshop appearing on screen.

| Engine | Version | Camera | Result | Reason |
|---|---|---|---|---|
| rawtherapee | any | Canon | not tested | [UNTESTED] No sample supplied. |
| rawtherapee | any | Nikon | not tested | [UNTESTED] No sample supplied. |
| rawtherapee | any | Sony | not tested | [UNTESTED] The checks so far (preview-match.md) are untested on real files too. |
| rawtherapee | any | Fujifilm | not tested | [UNTESTED] No sample supplied. |
| rawtherapee | any | DNG | not tested | [UNTESTED] No sample supplied. |
| adobe | any | Canon | not tested | [UNTESTED] No sample supplied; Photoshop not driven. |
| adobe | any | Nikon | not tested | [UNTESTED] No sample supplied; Photoshop not driven. |
| adobe | any | Sony | not tested | [UNTESTED] No sample supplied; Photoshop not driven. |
| adobe | any | Fujifilm | not tested | [UNTESTED] No sample supplied; Photoshop not driven. |
| adobe | any | DNG | not tested | [UNTESTED] No sample supplied; Photoshop not driven. |

Portrait orientation: not tested, no sample was available. The matrix fails a file whose EXIF orientation is 5 to 8 unless
its final is taller than wide (tested with a fake engine in `CameraMatrixTest`).

Unsupported cameras: the matrix records the engine's `canOpen` message as the reason for a failure. [UNTESTED] on a real
unsupported file; `RenderRunner` does not call `canOpen`, so what a render shows for one has not been checked.

The owner has not yet supplied raws from Canon, Nikon, Sony (in this task), Fujifilm or a DNG source, so every row is not
tested. Needed: a folder with at least one raw from each, and for portrait one shot rotated.
