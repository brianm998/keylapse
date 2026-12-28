# The deflicker tolerance stays at 0.01 EV RMS

[TESTED] Real runs (RawTherapee 5.13, Adobe DNG Converter 19.1, Apple M5 Ultra, 2026-12-28, see docs/results/milestone-4.md) reached 0.0023 EV (RawTherapee) and 0.0056 to 0.0080 EV (Adobe) within 5 passes on frames where the preview responds to exposure. A tolerance of 0.005 EV would have failed both Adobe runs, so the default of 0.01 EV RMS is kept. The estimated gain was 0.996 to 1.001 for RawTherapee and 1.2 to 1.4 for Adobe, inside the clamp 0.5 to 2, so the gain limits and the pass limit of 5 are kept too.

[TESTED] On frames 1 to 14 of the test sequence the RawTherapee preview does not respond steadily to exposure, so no tolerance would be reached there. That is an engine response problem, filed separately, not a reason to loosen the tolerance.
