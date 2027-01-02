# Working on Keylapse

Read [STARTUP.md](STARTUP.md) for scope, decisions and milestones, and [docs/technical-guide.md](docs/technical-guide.md) for commands, templates and pitfalls.

## Build and test

- Run `./scripts/test.sh` before every merge. It needs JDK 21; on a Mac it rejects Intel builds.
- `native-bundle` runs in the landing batch, not in the test step. For a change to `packaging/**`, `scripts/native-bundle.sh` or a `*.gradle.kts` file, run `run_check` with `suite: "native-bundle"` before submitting.
- Where each system is tested: macOS runs `./scripts/test.sh` in the task's test step and the landing batch; Linux and Windows run the `test` legs of `ci.yml` on the candidate branch `mason/ci/<batch>` before `develop` moves (`direct-ci`), and again after the push. A documentation-only batch skips those legs. Details: `docs/technical-guide.md`, "Where each system is tested".
- Code must run on macOS, Linux and Windows. Keep operating-system differences behind the platform interfaces, and use `Path`, never hand-built path strings.
- When a relative `Path` becomes text that is shown, stored or compared (tests included), write `path.joinToString("/")`, never `toString()`: on Windows `relativize(...).toString()` gives backslashes.
- Names of files and folders in tests must be legal on Windows: none of `< > : " / \ | ? *`. Use spaces, an apostrophe, accents, `%` or `#` for an awkward name.
- Branch from `develop` and merge back to `develop`.
- Tests must pass without raw engines or real photos. Tests that need them read `KEYLAPSE_TEST_SEQUENCE` and report themselves as skipped when it is unset.
- If `KEYLAPSE_TEST_SEQUENCE` is unset, read the folder from the one-line file `~/.config/keylapse/test-sequence` and export it for the run; ask the owner only if that file is missing too. Never write the path into the repository.
- The interface follows the Lightroom-like layout in STARTUP.md. Don't model it on LRTimelapse, and don't copy Adobe's icons or artwork.
- The app bundles no font, and Linux's system font is wider than the Mac's: size a label, column or bar from its measured text, with any fixed width only as the minimum.
- Never open windows on screen in tests. Render interface tests offscreen.

## Rules that must not break

- Never create, change or delete anything in the user's source folder. The one exception is card import (D15 in STARTUP.md): it may add new files to the destination folder the user chose, never replaces one, and never writes to the card.
- Never trust an exit code. Check that the output exists, opens and has the right size.
- Finals are 16-bit unless the user chooses 8-bit (8-bit TIFF or JPEG) or the engine offers nothing else, and are then labelled 8-bit. Never let 16-bit final frames pass through 8-bit image classes. Finals go from engine to FFmpeg as files.
- Never call an engine 16-bit before the bit-depth check passes for that version on that machine.
- Pass process arguments as a list, never as a shell string.
- Keep `core` pure Kotlin with no I/O.
- Keep the settings layers separate until an engine's settings are written.

## Public repository

- Don't commit raw photos, tokens, personal paths or photo metadata.
- Don't bundle Adobe software or imply that Adobe endorses the project.

## Evidence

Keep the labels [TESTED], [DOCUMENTED], [DESIGN] and [UNTESTED] in docs and tickets. Change one only with evidence, and say which versions and machine it came from.

## Filing work for the pipeline

If you file a task that already contains the plan (the files to change, the
approach and the acceptance criteria), mark it explored so the pipeline skips
its exploring step: pass `explored: true` to `file_proposal`, or `--explored` to
`mason task add`, or put `explored: true` in the task's front matter. Only do
this when the task body really is the plan. Run `mason help filing` for details.

Say how much testing the task needs with `testing: none|smoke|medium|full` (front
matter, `--testing` on `mason task add`). Pick it from what the task changes; use
`medium` when you cannot tell. See `docs/testing-levels.md`.
