# 4487 Corpus runner

Decision: `corpus run` renders through the real `RenderRunner`, so a corpus pass says something about `keylapse render`. The runner and its checks live in `corpus/run`, behind a `CaseRenderer` interface the CLI fills in, so they are tested with a fake.

- **Module rule**: `corpus` may depend on `engine-api` (image probe) and `video` (video probe) in addition to `core`, `project` and `process`. The alternative, putting the checks in `cli`, would have kept the rule but left the runner untestable without the CLI.
- **Photoshop**: it appears on screen, so it is hidden from the engine choice unless `--photoshop` is given, and the flag is refused when `CI` or a `MASON*` variable is set. Adobe corpus runs are DNG Converter's 8-bit route and are labelled so.
- **A missing engine is a skip, never a pass.** A case with no engine left is skipped with a warning. This keeps `test.sh` green without engines.
- **Names**: results use the sequence label, the frame range and the engine ID only; messages are the runner's own wording.
- **Output**: a pass deletes everything; a failure keeps the log, the problems and one image.
