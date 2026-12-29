# 4169 — Linux and Windows packages

[DESIGN] Packages come from Compose Desktop's jpackage tasks (`packageDeb`, `packageMsi`) and the Linux app image. The `Package` workflow runs on `v*` tags and by hand, with `contents: read` (and `actions: read` in the two install jobs, which fetch the build jobs' artifacts with `gh run download`). It has no publishing step.

## What a package holds

- The desktop app, its Java runtime (jlink with the modules in `app/build.gradle.kts`), the pinned tools from [4160](4160-bundled-tools.md), the licence and the third-party notices.
- The `keylapse` command: the CLI jars and a launcher under `resources/cli`, staged by `:app:stageAppResources`. The launcher runs the package's own runtime and sets `compose.application.resources.dir`, which `cliResources()` now prefers, so the CLI finds the same bundled tools as the app.
- Our own icon, drawn by `packaging/make_icons.py` (`packaging/icons`).

## Decisions

- **Linux command on PATH.** jpackage cannot add `/usr/bin` entries, so `packaging/finish_linux.py` repacks the deb to add the `/usr/bin/keylapse` symlink, restore execute bits that Compose drops, and add `perl` to Depends (ExifTool on Linux uses the system Perl). It also adds the empty folders `/usr/share/applications` and `/usr/share/desktop-directories`: jpackage's install script runs `xdg-desktop-menu`, which fails without them on a system that has no desktop. Nothing else changes.
- **Java for the command.** The `keylapse` command runs the package's own `runtime/bin/java`. Compose strips the runtime's programs by default, so `app/build.gradle.kts` keeps them for the Linux and Windows packages and fails the build if `java` is missing.
- **Windows command on PATH.** The MSI does not edit PATH. The command is `keylapse.cmd` in the install folder and the user guide says so. [UNTESTED] A PATH entry would need a custom WiX fragment.
- **Version.** Tags `vX.Y.Z` give `X.Y.Z`; hand runs take an input (default 1.0.0). MSI needs three numbers and major 1 or more, so anything else fails early. `upgradeUuid` never changes.
- **Test-only fake engine.** The install jobs use a compiled stand-in `rawtherapee-cli` (`packaging/test-support/fake-rawtherapee.c`) put on PATH from a separate artifact. It writes 16-bit gradient TIFFs that follow the exposure and temperature in the sidecar, so the 16-bit and settings checks run for real. It is not in any package, and the jobs check that.
- **Uninstall.** The install jobs write a file in the user data folder, uninstall and require the file to remain. Packages install nothing outside their own folder, `/usr/bin/keylapse` and the menu entries.
- **RawTherapee.** A separate job with `continue-on-error` installs the distribution's `rawtherapee`, renders one synthetic DNG (`packaging/make_dng.py`) and records version and result in the job summary and an artifact.
- **Unsigned.** Windows installers are unsigned until the owner supplies a certificate. These artifacts are verification builds: a public release also needs the JDK source inputs in 4160 step 3.

[TESTED] 2026-12-29, commit 6914f81, GitHub's `ubuntu-24.04` and `windows-2022` x86_64 runners, [Package run 52558728177](https://github.com/brianm998/keylapse/actions/runs/52558728177): the `.deb` and `.msi` build, install without prompts, run `keylapse doctor` with the three bundled tools, render six generated frames through the test-only fake engine, and uninstall without removing a user file. The Linux portable archive passed the same doctor and render steps. [UNTESTED] Opening the desktop app from either package, and real raw photos on Linux or Windows. [TESTED] On Apple silicon macOS with a stand-in package layout, the Linux launcher, `keylapse doctor`, the six-frame render through the fake engine and ffprobe readback passed.
