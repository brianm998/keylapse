# Slider drags with the real engines

No run yet: [UNTESTED]. Run `./scripts/real-checks.sh --drag` on a Mac with RawTherapee, Adobe DNG Converter and ExifTool, with
`KEYLAPSE_TEST_SEQUENCE` set; it replaces this file with a table of versions, machine, step times, what each picture was made
from and its error against a real render. Without `KEYLAPSE_TEST_SEQUENCE` the check reports itself as skipped.

Targets [DESIGN]: under 16 ms for each slider step, and a mean error under 2 of 255 between the drag picture and the real render.
They are reported as met or missed and do not fail the check until the later parts of "Fast sliders" have landed.

Smoothness on screen: [UNTESTED] until the owner has measured it by hand with Settings, Debug behaviours, "Log slider drag times".
