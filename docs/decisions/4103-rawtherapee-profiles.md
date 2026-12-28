# RawTherapee profile compatibility and output size

[DESIGN] Emit PP3 version 353 for RawTherapee 5.13, including patch releases. Use 349 for 5.10 and as the compatibility fallback until another release's saved profile has been checked. Keep the detected release in AppVersion. The [Mac spike](../spikes/rawtherapee-mac.md) found that 5.13 accepted both schemas [TESTED, Apple M5 Ultra, macOS 27.2]. Other schema mappings remain [UNTESTED].

[DESIGN] An absent Temperature selects camera white balance. The 5500 K slider default is only a starting point for an explicit edit. Green is a multiplier with neutral value 1.

[DESIGN] Fit previews inside a square whose side is the requested long edge. Omit resize settings for finals. The first valid output establishes dimensions across all batches of one render call. A fresh call can render another sequence or preview size. Only the verification module can establish effective bit depth.
