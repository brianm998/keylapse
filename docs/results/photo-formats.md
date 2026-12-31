# Photo formats on real programs

[TESTED] 2026-12-31, Mac17,15, macOS 27.2, aarch64. Versions: ExifTool 13.68, FFmpeg 9.1, JDK 21.0.13.1.

Frames 1-3 of the test sequence, each engine and format through `keylapse render --photo-format`. Frame format, bytes per frame and finals time come from the engine's own finals for the same frames; the video is a ProRes 422 HQ render of them probed with ffprobe and decoded with FFmpeg.
A format an engine does not offer is refused as an input error. Photoshop is included (--photoshop).

| Engine | Format | Frame format | Bytes per frame | Finals time | Video probe |
|---|---|---|---|---|---|
| RawTherapee 5.13 | tiff16 | TIFF 16-bit, 3 channels, 6000x4000 | 144014538 | 7.2 s | ok: prores yuv422p10le, 3 frames, 29260739 bytes, decode clean |
| RawTherapee 5.13 | tiff8 | TIFF 8-bit, 3 channels, 6000x4000 | 72011870 | 3.4 s | ok: prores yuv422p10le, 3 frames, 29929509 bytes, decode clean |
| RawTherapee 5.13 | jpeg | JPEG 8-bit, 3 channels, 6000x4000 | 3496037 | 3.5 s | ok: prores yuv422p10le, 3 frames, 30476967 bytes, decode clean |
| DNG Converter 19.1 (2837) alone | tiff16 | not offered by this engine | | | refused as an input error |
| DNG Converter 19.1 (2837) alone | tiff8 | TIFF 8-bit, 3 channels, 6000x4000 | 72004184 | 3.4 s | ok: prores yuv422p10le, 3 frames, 7468747 bytes, decode clean |
| DNG Converter 19.1 (2837) alone | jpeg | JPEG 8-bit, 3 channels, 6000x4000 | 919862 | 2.0 s | ok: prores yuv422p10le, 3 frames, 7220328 bytes, decode clean |
| Photoshop 27.11.0 with DNG Converter | tiff16 | TIFF 16-bit, 3 channels, 6000x4000 | 144034712 | 5.6 s | ok: prores yuv422p10le, 3 frames, 12843755 bytes, decode clean |
| Photoshop 27.11.0 with DNG Converter | tiff8 | TIFF 8-bit, 3 channels, 6000x4000 | 72034710 | 3.8 s | ok: prores yuv422p10le, 3 frames, 28127945 bytes, decode clean |
| Photoshop 27.11.0 with DNG Converter | jpeg | JPEG 8-bit, 3 channels, 6000x4000 | 6573967 | 4.4 s | ok: prores yuv422p10le, 3 frames, 23864180 bytes, decode clean |

Source folder: unchanged (names, sizes and times of every entry compared before and after).
