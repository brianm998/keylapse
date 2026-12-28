# VideoToolbox and software export

[TESTED] Default Apple silicon Mac, macOS 27.2 (26B123), FFmpeg and
ffprobe 9.1, 2026-12-28. The MASON test runner opened both hardware
encoders with `-allow_sw 0`. A separate sandboxed invocation on the same
Mac failed to create a compression session (-12908). An encoder listing
alone is insufficient to establish availability.

## Gradient comparison

[TESTED] `FfmpegEncodeTest` runs the comparison on macOS. Each encoder
wrote 24 frames at 24 fps, 2048 × 64, to MOV. The source was a horizontal
16-bit ramp (32 times the column number), stored as RGB48 TIFFs. Both
HEVC encoders read the same software 4444 master. libx265 used CRF 16,
VideoToolbox Main 10 used 8 Mbit/s. These settings do not match bitrates.

All six counting probes returned the expected dimensions, frame count,
rate, limited range and BT.709 primaries, transfer and matrix. Levels are
distinct decoded Y values in the first row of the first frame. Difference
is mean absolute error against the software row in the same format's
native luma units. Time includes process startup, reading and writing,
and excludes verification.

| Encoder | Profile | Decoded format | MOV tag | Levels | Difference | Time |
| --- | --- | --- | --- | ---: | ---: | ---: |
| prores_ks | 422 HQ | yuv422p10le | apch | 880 | reference | 52 ms |
| prores_videotoolbox | 422 HQ | yuv422p10le | apch | 880 | 0 | 436 ms |
| prores_ks | 4444 | yuv444p12le | ap4h | 1,865 | reference | 92 ms |
| prores_videotoolbox | 4444 | yuv444p12le | ap4h | 2,048 | 0.629 | 374 ms |
| libx265 | HEVC | yuv420p10le | hvc1 | 860 | reference | 211 ms |
| hevc_videotoolbox | HEVC | yuv420p10le | hvc1 | 852 | 0.154 | 517 ms |

[TESTED] The 4444 software filter requests yuv444p12le. This build of
prores_ks lists only 10-bit input formats. The decoded 12-bit format and
level count do not establish 12 independent bits of source precision.

[DESIGN] Keep software as the default and leave hardware choices disabled.
VideoToolbox passed the stream checks but took longer in every pair.
This short, static test does not measure sustained performance or colour
accuracy on moving footage. Recheck availability, depth, tags, differences
and speed on the target Mac with representative footage before offering it.

## Owner playback check

[UNTESTED] In QuickTime Player, open a multi-chunk `--format hevc` movie
and its matching `--format prores-4444` export. Check playback and seeking
through the first chunk boundary, duration, aspect ratio, shadow contrast
and colour. Record the Mac, macOS and QuickTime versions and result.
The automated check verifies the hvc1 tag and decodes every frame with
ffprobe. It does not launch QuickTime Player.
