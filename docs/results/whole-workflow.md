# Whole workflow on a real sequence: not run

**Not run** for the whole sequence. No result is given here and none is estimated.

The check is `RealWorkflowTest` (tag `workflow-real`), run with `./scripts/real-checks.sh --workflow` (task 5034). It was written and tried out in the task, but the full run did not happen: the pipeline allows three diagnostic script runs per task, and two were spent on a 40-frame trial of the test itself and on its first full attempt, which ended at the report's last step because of a formatting mistake in the test (fixed afterwards, untested). The fix was not run on the whole sequence. The trial (first 40 photos, a copy) ran to the end on an Apple M5 Ultra with macOS 27.2; it proves only that the steps and the report work, and its numbers are not a result.

Everything below stays **[UNTESTED]** until the owner runs `./scripts/real-checks.sh --workflow` (an hour or more; set `KEYLAPSE_WORKFLOW_TEMP` to a volume with tens of GB free). The run writes this file.

- Time of each step; frames rendered again after a keyframe edit against frames whose settings changed.
- Steps and Preview Sequence time estimates at 25, 50 and 75 percent against the real time left (limit: 30 percent).
- Frames dropped in each playback at 24 fps offscreen (limit: 1 percent). This never proves smoothness on a real screen.
- Deflicker passes, skipped frames, flicker before and after; the Steps states after each step.
- The export: size, frame count, labelled 8-bit; peak memory and disk; the source folder unchanged.

Follow-up: run the check on the whole sequence and paste its report here; any missed limit gets its own task.
