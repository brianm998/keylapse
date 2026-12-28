# Preview match (task 4376)

Method: docs/technical-guide.md 8.3. `PreviewMatch.compare(final, preview)` shrinks the 16-bit final to the preview's
size by averaging in linear light, encodes it to 8-bit sRGB for this comparison only, and reports the median, mean and
99th percentile absolute difference and the signed bias per channel, all of 255. It passes when the median is at most
`MAX_MEDIAN_DIFFERENCE` (2.0) and every channel's bias is under `MAX_CHANNEL_BIAS` (1.0). The limits must not be
loosened to make a result pass.

`EngineVerifier.verify` renders a preview and a final at -1, 0, +1 and +2 EV (those inside the exposure control's range),
compares each pair and stores the worst verdict and the per-exposure numbers with the engine's bit-depth and settings
result (`previewMatch`, `previewMatchMessage`). The Adobe engine goes through the same verifier; Photoshop's 16-bit mode has
32,769 levels, which the bit-depth check accepts (it needs more than 1,024 levels and no padding from 8-bit).

## Status

| Engine | Version | Machine | Exposures | Result |
|---|---|---|---|---|
| rawtherapee | none yet | none yet | none yet | [UNTESTED] no run on real files |
| adobe | none yet | none yet | none yet | [UNTESTED] no run on real files, Photoshop not driven |
| fake / synthetic images | n/a | CI | 0 to +2 EV | [TESTED] by `PreviewMatchTest`, `EngineVerifierTest`, `BitDepthCheckTest` (matching pass; shifted white balance, ignored settings and wrong shape fail; one-pixel size difference aligns) |

[UNTESTED] No raw sequence or Photoshop session was available when this was written, and the owner has not yet approved
driving Photoshop. To get real results on the coordinator Mac: run `EngineVerifier(store).verify(engine, version, sample)`
for each engine, and paste the stored `previewMatchMessage` here with the engine version and machine name. A failure is
recorded here as a failure.
