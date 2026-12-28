# Working on Keylapse

Read [STARTUP.md](STARTUP.md) for scope, decisions and milestones, and [docs/technical-guide.md](docs/technical-guide.md) for commands, templates and pitfalls.

## Build and test

- Run `./scripts/test.sh` before every merge. It needs JDK 21; on a Mac it rejects Intel builds.
- Code must run on macOS, Linux and Windows. Keep operating-system differences behind the platform interfaces, and use `Path`, never hand-built path strings.
- Branch from `develop` and merge back to `develop`.
- Tests must pass without raw engines or real photos. Tests that need them read `KEYLAPSE_TEST_SEQUENCE` and report themselves as skipped when it is unset.
- The interface follows the Lightroom-like layout in STARTUP.md. Don't model it on LRTimelapse, and don't copy Adobe's icons or artwork.
- Never open windows on screen in tests. Render interface tests offscreen.

## Rules that must not break

- Never create, change or delete anything in the user's source folder.
- Never trust an exit code. Check that the output exists, opens and has the right size.
- Never let final frames pass through 8-bit image classes. TIFFs go from engine to FFmpeg as files.
- Never call an engine 16-bit before the bit-depth check passes for that version on that machine.
- Pass process arguments as a list, never as a shell string.
- Keep `core` pure Kotlin with no I/O.
- Keep the settings layers separate until an engine's settings are written.

## Public repository

- Don't commit raw photos, tokens, personal paths or photo metadata.
- Don't bundle Adobe software or imply that Adobe endorses the project.

## Evidence

Keep the labels [TESTED], [DOCUMENTED], [DESIGN] and [UNTESTED] in docs and tickets. Change one only with evidence, and say which versions and machine it came from.
