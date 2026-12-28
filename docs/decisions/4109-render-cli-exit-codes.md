# Render command: exit codes and engine checks

[DESIGN] Exit codes: 0 done, 1 failed (tool missing, engine check failed, render failed), 2 bad input found before rendering, 3 incomplete, 130 cancelled.

[DESIGN] Incomplete (3) means the video lacks frames: frames that failed twice, or raw files whose metadata could not be read. With failed frames the partial video stays in a `.keylapse-*` folder next to `--out` and nothing is written to `--out`. When only unreadable files are missing, `--out` is written and the exit code is still 3.

[DESIGN] Only keyframed controls are sent to the engine, so an untouched control keeps the engine's own behaviour (RawTherapee keeps the camera white balance without a temperature keyframe).

[DESIGN] A stored engine result that is not a pass is checked again at the next render, so a new sample or fix can succeed; only a stored pass is trusted. The check uses the first frame to render.

[DESIGN] Cancelled renders remove their files; failed renders keep them and name the folder; finished renders remove them.
