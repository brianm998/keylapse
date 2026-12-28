# Deflicker measurements and project schema 3

[DESIGN] Use the selected range of engine previews at a maximum long edge of 640 pixels. The initial measurement sets a fixed target with a 15-frame smoothing window by default. Missing observations retain their positions in time. Up to three probes shift exposure by 0.1 EV, reversing direction near the upper limit. Failed probe pairs do not invalidate good baseline measurements.

Allow five measured corrections after the baseline. Each frame has an independent exposure offset and fixed target, so retaining the smallest measured absolute error per frame minimizes the combined RMS. A rejected correction would give the same next proposal and can stop for that frame. Skip failed frames and preserve their old offsets. Publish the layer only after the loop returns.

Schema 3 adds nullable analysis with target EV by one-based frame number, window, pixel rectangle and state. Version 2 offsets survive as stale when present. Keyframe edits and engine changes mark analysis stale without discarding the offsets. The CLI saves an atomic working project per source under the working settings directory. Its integer export setting rounds fractional rates while the actual encode retains the requested rational rate.
