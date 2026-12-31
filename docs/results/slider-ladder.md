# Slider ladders with the real engines

[UNTESTED] in the stage that added them (task 4834): run `./scripts/real-checks.sh --ladder` on a Mac with RawTherapee, Adobe DNG Converter, ExifTool and `KEYLAPSE_TEST_SEQUENCE`; it replaces this file with the table (three frames of different brightness, both engines, mean error of 255 against a real render of the same 4x proxy, target under 2).

Earlier throwaway measurement (decision 4637, [TESTED] with Adobe DNG Converter 19.1 (2837), RawTherapee 5.13, Apple M5 Ultra, macOS 27.2): Adobe, one frame, mean error of the ladder blend 0.7 to 1.2 against 5.3 to 14.4 for the estimate; RawTherapee 0.7 to 1.2.
