# 4177: Deflicker skips frames whose preview does not respond to exposure

**Decision [DESIGN].** Before the passes, every active frame is probed once at +/-0.2 EV. A response below 0.25 per EV (or reversed, or NaN) skips the frame with a visible reason.

- Threshold 0.25: the lowest usable response measured was 0.54 (Adobe, frame 20); dead RawTherapee frames measured about 0.2 (frame 10) or negative (frames 1-3).
- Probe step 0.2 EV: large enough to beat preview noise, small enough to stay in the near-linear range.
- Cost: one extra preview per active frame per run.
- Template cause (extra [Exposure] fields) is [UNTESTED]; Pp3Writer is unchanged.
