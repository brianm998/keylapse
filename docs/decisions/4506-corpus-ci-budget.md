# 4506: Disk budget for corpus cases on runners

**Decision.** Before any download, `keylapse corpus plan` leaves out every case whose need (packs + unpacked frames + developed 16-bit images, doubled for a video, + 256 MiB) exceeds the free disk, and every sequence of 100 frames or more.

**Why.** Standard runners have 14 GB. Nothing checked free space before a fetch, and the numbers are all in `sequence.json` and `packs.json`, so the decision needs no photo. The rule matches the corpus runner's own check.

**Trade-offs.** Frames of planned cases are counted against later cases (conservative: shared frames count twice). Unknown free space leaves the case out. A case is never shortened to fit. Without the secret the job is skipped with a warning, not failed.
