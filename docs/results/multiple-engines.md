# Multiple engines on real photos

Run: 2026-12-30, 30 frames (copies of consecutive photos from the test sequence), machine: Mac OS X 27.2 aarch64, Apple M5 Ultra, 36 cores, JDK 21.0.13.1
Engines: rawtherapee 5.13; adobe 19.1 (2837); Adobe DNG Converter 19.1 (2837); ExifTool 13.68; FFmpeg 9.1; RawTherapee 5.13; ffprobe 9.1
Adobe route: DNG Converter 8-bit route, Photoshop not started

Evidence: [TESTED] for RawTherapee and Adobe through DNG Converter's 8-bit route on the machine and versions above, with a copy of 30 photos. Photoshop finals: [UNTESTED] until the owner runs `./scripts/real-checks.sh --engines --photoshop` (Photoshop appears on screen); the same checks run with the same tolerance.

## Keyframes
- RawTherapee keyframe frames: [1, 15, 30]; Adobe after Re-create: [1, 15, 30] (the same)
- Adobe tint after Re-create: [0.0, 0.0, 0.0], default 0.0 (neutral). This run was made before Re-create converted temperature and tint; it now converts them, so tint is no longer the default.
- One Adobe value changed: exposure at frame 15, 0.40 to 0.90; RawTherapee's keyframes unchanged

## Videos
- rawtherapee: prores apch yuv422p10le, 1280x853, 24/1, 30 frames read, 17340480 bytes, SHA-256 cab731341c8253cfb76e121add2bc7a0d53759f5a52ad79f6d5d3a1f0bb26939
- adobe: prores apch yuv422p10le, 1280x853, 24/1, 30 frames read, 17334808 bytes, SHA-256 10871bd7d021b362ddba758ef8788b9f4f73ca82e920378162a1cd00e8e4eec1
- largest per-frame brightness difference between the two videos: 0.1744 (they differ)

## Previews against each engine's own video
Mean luma of the whole frame (0 to 1, as encoded), the preview picture and the same frame of the video. Tolerance: the difference must be at most 0.02 [DESIGN].

| engine | frame | preview | video | difference | result |
|---|---|---|---|---|---|
| rawtherapee | 1 | 0.2226 | 0.2265 | -0.0038 | within |
| rawtherapee | 8 | 0.2340 | 0.2379 | -0.0040 | within |
| rawtherapee | 15 | 0.2445 | 0.2485 | -0.0040 | within |
| rawtherapee | 22 | 0.2547 | 0.2588 | -0.0041 | within |
| rawtherapee | 30 | 0.2705 | 0.2749 | -0.0044 | within |
| adobe | 1 | 0.3040 | 0.3086 | -0.0046 | within |
| adobe | 8 | 0.3753 | 0.3804 | -0.0051 | within |
| adobe | 15 | 0.4169 | 0.4223 | -0.0055 | within |
| adobe | 22 | 0.4025 | 0.4079 | -0.0054 | within |
| adobe | 30 | 0.3877 | 0.3933 | -0.0055 | within |

Largest difference: 0.0055

## Cancel and continue
- Cancel after the first chunk of adobe: 25 of 30 frames done
- the continued export reused its finished chunk: true
- end: adobe FINISHED; rawtherapee FINISHED

## Source folder
11948 entries; names, sizes, modification times and SHA-256 checksums identical before and after.

## Times (seconds)
- copy the 30 photos and take the checksums: 177
- open the folder and set the RawTherapee keyframes: 2
- switch to Adobe with Re-create: 0
- both engines' previews of 30 frames each: 23
- export until Cancel after the first chunk: 18
- continue the export: 77
- probe and measure the videos: 1

## Result
All checks passed.

## Notes

- Test: `app/src/test/kotlin/io/github/brianm998/keylapse/app/RealEngineSwitchTest.kt` (tag `engines-real`, run by `./scripts/real-checks.sh --engines`; skipped when `KEYLAPSE_TEST_SEQUENCE` or a tool is missing, and left out of `./scripts/test.sh`). It drives `Session`, `EngineController`, `AppState`, `SequencePreviews` and `ExportController` directly; no window opens.
- The 30 photos are a copy of consecutive photos from the sequence (the first ninety or so are clipped white, so the copy starts later); the source folder was only read, and the copy and the exports were deleted afterwards.
- Proxies are off, so every preview is rendered from the raw photo. Previews from proxies are not covered here.
- The tolerance (0.02 of full scale on the mean luma of a whole frame) is a [DESIGN] choice, not taken from a measured spread; the measured spread above is 0.0038 to 0.0055 and is one-sided (the video is 0.4 to 0.6 percent brighter than the preview for both engines). Mean luma of the whole frame says nothing about local differences.
- Adobe was the active engine, so it was the engine Cancel stopped (after its first chunk of 25 frames); RawTherapee was not started until the continue. Cancelling during the second engine is covered only by the fake-engine tests in `ExportTest`.
