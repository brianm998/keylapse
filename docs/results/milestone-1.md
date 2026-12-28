# Milestone 1 acceptance results

Task 4367. Real render of frames 1 to 100 of the owner's Sony FX3 sequence (832 raws, 4288x2848 by metadata). The test is `cli/src/test/kotlin/io/github/brianm998/keylapse/cli/RealSequenceTest.kt`. It reads `KEYLAPSE_TEST_SEQUENCE`, is skipped when that or a tool is missing, and writes `cli/build/real-sequence-report.txt`, from which the numbers below come. Run it with `KEYLAPSE_TEST_SEQUENCE=<folder> ./gradlew :cli:test --tests '*RealSequenceTest*'`; it takes about 6 minutes. No source path and no photo metadata is recorded here.

## Setup

| | |
| --- | --- |
| Machine | Apple M5 Ultra, 36 cores, macOS 27.2, arm64 JDK 21.0.13.1 |
| RawTherapee | 5.13 (universal binary; the arm64 slice ran) |
| ExifTool | 13.68 |
| FFmpeg and ffprobe | 9.1, arm64 |
| Date | December 28, 2026 |

## Results

| Criterion | Result |
| --- | --- |
| `ffprobe -count_frames` on the render of frames 1-100 (`--fps 24`, keyframes `1:exposure=0,temperature=5200` and `100:exposure=1,temperature=4200`) | ProRes (`apch`, 422 HQ), 100 frames decoded, 24/1 fps, `yuv422p10le`, 4248x2840, `bt709` primaries, transfer and matrix, limited range **[TESTED]** |
| Bit-depth check (guide 8.1) on a real final | PASS: 16-bit, at least 59,994 levels in every channel, no padding **[TESTED]** |
| Settings check (guide 8.2) | PASS: +1 EV raised brightness x2.00; the warmer setting raised red-to-blue x8.01 **[TESTED]** |
| FFmpeg reading a final | `rgb48le`, 4248x2840, 72,394,284 bytes per TIFF **[TESTED]** |
| Source folder before and after | 1,670 entries (every file in the folder, not only the 100 rendered), names, sizes, modification times and SHA-256 identical after each of the renders **[TESTED]** |
| Damaged copy | See below **[TESTED]** |
| Time | 113 s and 138 s for two runs of the 100-frame render, 1.1 to 1.4 s per frame, including the first-use engine check |
| Disk | Video 31.6 MB; the working folder peaked at 0.87 GB (chunked renders delete their TIFFs after each verified segment), sampled once a second |

### Direction of the edit

The first frames of the sequence were taken in daylight at a long exposure: about the first 90 frames are **clipped white by the sensor**, and the scene then darkens quickly (mean brightness of an unedited render falls from 1.0 at frame 50 to 0.1 at frame 148). In the 100-frame render the measured brightness therefore rises from 0.89 to 0.996 and falls back to 0.96 at the end, and blue over red rises from 0.96 to 1.00 and then 1.05. That is the sequence, not the edit, and the +1 EV ramp cannot show on white. **[TESTED]** The criterion "brightness and colour move steadily in the requested direction" was therefore measured differently, on frames 121 to 148 (constant exposure settings, mid-tones), by rendering them with the ramp and with the first keyframe held, and dividing the two. That removes the scene's own change; what is left must grow steadily from nothing:

| Block of 7 frames | 1 | 2 | 3 | 4 |
| --- | --- | --- | --- | --- |
| Brightness, edited over unedited | 1.021 | 1.079 | 1.157 | 1.255 |
| Blue over red, edited over unedited | 1.114 | 1.532 | 2.249 | 3.373 |

Both series rise block by block and follow the frame number with a correlation above 0.9 **[TESTED]**. The rise of the blue-over-red ratio is steep because RawTherapee's temperature control acts on the raw white balance, while the first frame of the ramp is already 5200 K against the as-shot value.

### Damaged copy

Five frames were copied to a temporary folder and the third copy was cut to 64 KiB. Result: exit code 3, the file named in the retry message, in the failure message and in the incomplete summary ("1 of 5 frames could not be rendered"), no video at the target, the four other frames rendered, and the source folder unchanged **[TESTED]**. ExifTool reported a different image size for that copy and a "different size" warning named it as well; whether the size comes from the truncation or from the frame itself was not checked.

## Defects found and fixed here

- `keylapse doctor` and `render` called RawTherapee 5.13 on a Mac broken: the version probe `rawtherapee-cli -v` exits 255 although it prints the banner. The probe is now a call without arguments, which exits 0. Regression test: the fake RawTherapee now exits 255 for `-v` and `--version`.
- The first-use engine check used the first frame of the range. Frame 1 of the FX3 sequence is clipped white, so both checks were INCONCLUSIVE ("only 1 distinct level") and no render could start. The check now tries the first, middle and last frame in turn and stops on a FAIL or when all are inconclusive. Regression tests in `RenderCommandTest`.

## Not covered

- **[UNTESTED]** Real renders on Linux and Windows. Nobody has run one.
- **[UNTESTED]** The no-argument RawTherapee probe on 5.10 and on Linux and Windows.
- The look of the video is the owner's to judge (decision D7), see below.

## For the owner in QuickTime Player

Nothing was opened on screen. To judge the look, render and open the video yourself:

1. `export KEYLAPSE_TEST_SEQUENCE="<folder with the FX3 raws>"` and run the README render from `README.md` (frames 1 to 100).
2. Open the `.mov` in QuickTime Player. It should last a little over 4 seconds. Because the first frames are clipped white, expect a bright start; the ramp is easier to see in a render of frames 121 to 148 with the same keyframe form (`--frames 121-148`, keyframes at 121 and 148).
3. Open the same frame in RawTherapee and compare the look to judge the Rec. 709 tagging (D7).
4. Check that the source folder contains only your original files.
