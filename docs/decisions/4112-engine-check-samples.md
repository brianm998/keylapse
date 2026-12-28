# The engine check tries three frames

[DESIGN] The first-use bit-depth and settings checks run on the first frame of the render. When either verdict is INCONCLUSIVE (a flat, clipped or dark frame cannot show 16 bits or a setting at work) the check repeats on the middle and then the last frame. A FAIL stops at once, and a stored result is that of the last frame tried. If all three are inconclusive, no render starts.

Why: the first 90 or so frames of the FX3 sequence are clipped white, so the first-frame check was inconclusive and the README render could not start. Trade-off: up to twelve test renders instead of four, once per engine version and machine.
