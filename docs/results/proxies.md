# Proxy accuracy (task 4717)

Method: docs/technical-guide.md, "Proxy accuracy check". A preview made from a 4x or 8x proxy is compared with the
preview made from the full raw, both 640 px, at default settings and with each control a third of the way to each end
of its range. The limits are those of the preview-versus-final check: median difference at most 2.0 of 255, every
channel bias under 1.0. They are not loosened.

## Measured with the real tools

| Engine | Version | Machine | Camera | Result |
|---|---|---|---|---|
| adobe | none yet | none yet | none yet | [UNTESTED] the pipeline could not run the real-tools test (it needs `KEYLAPSE_TEST_SEQUENCE`, Adobe DNG Converter and both engines) |
| rawtherapee | none yet | none yet | none yet | [UNTESTED] same |

To measure: set `KEYLAPSE_TEST_SEQUENCE`, run `./gradlew :app:test --tests '*ProxyAccuracyRealTest*'`, and paste the table
from `app/build/proxy-accuracy.md` here with the versions and the machine. A failure is recorded as a failure, with
the engine, version and camera it applies to. If the default settings fail the median limit on noisy frames, write that
here; proxies then stay off for that case and the limit stays as it is.

## First renders from proxies (task 4830)

[TESTED: Adobe DNG Converter 19.1 (2837), RawTherapee 5.13, Apple M5 Ultra, macOS 27.2, 12-megapixel Sony ILCE-7SM2 frames and Sony ILCE-9 frames, 2026-12-30; the Mac was busy with other work] With the refusal of DNG sources lifted for proxies, four frames from each of two cameras gave:

- Adobe, 4x: default settings passed; Exposure failed at +1.67, and more controls failed on the ILCE-9 frames.
- Adobe, 8x: failed at default settings.
- These are results, not faults to fix here. Proxies stay off wherever the default fails.
- RawTherapee rendered every proxy, but each comparison failed without numbers: at 640 px a full raw gave 640x428, its 4x proxy 640x423 and its 8x proxy 528x348. That RawTherapee trims a border from the small raw is an inference [UNTESTED]. `PreviewMatch.comparePreviews` now compares the centred area of the reference that has the preview's shape, when no more than 3% of the reference has to go; the median and bias limits are unchanged and a larger difference in shape still fails.
- ExifTool calls for 25 frames: from the 4x proxy 2.4 s, from the 8x proxy 11.0 s (one call per frame for `PreviewImage`). `DngConverter` now fetches `PreviewImage` for all such frames of a batch in one call.

The measured table from the real-tools test (`ProxyAccuracyRealTest`, which now also asserts that every proxy job renders in each installed engine) is still to be pasted below by whoever runs it with `KEYLAPSE_TEST_SEQUENCE`: [UNTESTED] by this change.

## Earlier measurement (mean, not median) [TESTED]

[TESTED: Adobe DNG Converter 19.1, RawTherapee 5.13, Apple M5 Ultra, macOS 27.2, 24-megapixel Sony ILCE-9 compressed ARW, 2026-12-29; the Mac was busy with other work] Previews from proxies against previews from the full raw, both reduced to 640 px, four frames (two at dusk, two at night).

- Channel averages moved by less than 1 of 255 for most sliders at both sizes: exposure +1 EV, temperature 3200 K, contrast, highlights with shadows, clarity, saturation with vibrance (Adobe); exposure, temperature, contrast, saturation, vibrance, shadows/highlights (RawTherapee).
- Adobe Dehaze +40 did not pass: averages moved by up to 1.2 at 4x and 1.4 at 8x. The check would send frames that use Dehaze to the full raw **[DESIGN]**.
- Mean absolute difference was 1 to 6 of 255, highest on starry frames, because noise and stars are averaged differently. RawTherapee shadows/highlights reached 7. This is a mean over pixels; the median, which the limit uses, was **not** measured, so whether the default settings pass the median limit on noisy frames is **[UNTESTED]**.

## Tested without real files [TESTED]

`ProxyCheckTest` and `PreviewMatchTest` with a fake engine: matching proxies pass; a colour shift fails the default; one failing control sends only frames that use it to the full raw; no proxies, a black or clipped frame and a stopped engine give "not checked"; the stored result survives a restart and is not found after a change of engine, version, machine, camera, converter or proxy format; an unreadable file counts as not checked.

## Deflicker and Suggest Keyframes on proxies (task 4720)

**Result: proxies are off for both features, for both engines.** [UNTESTED] The comparison the owner's condition needs
(deflicker and Suggest Keyframes on 8x proxies against full raws, judged on full-raw previews, frame ranges of Milestone 4)
has not been run. It needs proxies built for those frames and a passed accuracy check for the engine, and the accuracy
check itself has no real-tools result yet (table above). The pipeline session could not run either. The app therefore
passes no proxy source to `DeflickerRun` or `SuggestRun`, and the command line never does.

What is in place [TESTED with a fake engine]: `DeflickerRun` and `SuggestRun` take an optional `RunProxies`.

- It asks for 8x, or 4x when the 8x proxy would be smaller than the run's preview edge (640 px), and builds missing proxies before the run starts.
- A run uses one kind of source. If any frame cannot have its proxy, or the accuracy check does not allow it, every frame uses the full raw.
- If a proxy is missing or its render fails during the run, the run starts again on full raws (the queue does not fall back frame by frame for these runs). A `SuggestRun` then stays on full raws.
- Fake-engine tests: no run mixes sources; one frame without a proxy, or one failed proxy render, sends the whole run to full raws; a run changes neither the keyframes nor the source files.

To finish: implement `RunProxies` in the app (build missing proxies on demand, `ProxyAccuracy.Gate.allows`), then run
`RealDeflickerTest` and `RealSuggestTest` with and without it for both engines. Enable it per engine and feature only where
the layer from proxies, measured on full-raw previews, ends below 0.01 EV wherever the full-raw run does and at most
0.002 EV worse elsewhere, and Suggest Keyframes gives the same frames (or each difference is explained). Record the times
with versions and machine here. Baseline times (full raws, Milestone 4): deflicker frames 1 to 100, 288 s RawTherapee, 270 s Adobe.
