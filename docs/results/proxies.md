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

## Earlier measurement (mean, not median) [TESTED]

[TESTED: Adobe DNG Converter 19.1, RawTherapee 5.13, Apple M5 Ultra, macOS 27.2, 24-megapixel Sony ILCE-9 compressed ARW, 2026-12-29; the Mac was busy with other work] Previews from proxies against previews from the full raw, both reduced to 640 px, four frames (two at dusk, two at night).

- Channel averages moved by less than 1 of 255 for most sliders at both sizes: exposure +1 EV, temperature 3200 K, contrast, highlights with shadows, clarity, saturation with vibrance (Adobe); exposure, temperature, contrast, saturation, vibrance, shadows/highlights (RawTherapee).
- Adobe Dehaze +40 did not pass: averages moved by up to 1.2 at 4x and 1.4 at 8x. The check would send frames that use Dehaze to the full raw **[DESIGN]**.
- Mean absolute difference was 1 to 6 of 255, highest on starry frames, because noise and stars are averaged differently. RawTherapee shadows/highlights reached 7. This is a mean over pixels; the median, which the limit uses, was **not** measured, so whether the default settings pass the median limit on noisy frames is **[UNTESTED]**.

## Tested without real files [TESTED]

`ProxyCheckTest` and `PreviewMatchTest` with a fake engine: matching proxies pass; a colour shift fails the default; one failing control sends only frames that use it to the full raw; no proxies, a black or clipped frame and a stopped engine give "not checked"; the stored result survives a restart and is not found after a change of engine, version, machine, camera, converter or proxy format; an unreadable file counts as not checked.
