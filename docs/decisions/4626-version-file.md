# 4626: VERSION and BUILD files

- **One source.** `VERSION` and `BUILD_NUMBER` at the root; only `scripts/bump-version.sh` writes them.
- **CFBundleVersion** is set through Compose's `packageBuildVersion`, not `Info-extra.xml` (static raw XML would duplicate the key Compose writes).
- **MSI** keeps three numbers and jpackage's file name; the build number is not in it.
- **Deb** is renamed to `keylapse_<version>-<build>_amd64.deb`; `finish_linux.py` takes BUILD as an optional fifth argument so the workflow keeps working until it passes it.
- **CLI** `--version` is generated from `VERSION` and ignores `-Pkeylapse.version`; match the release tag by bumping before tagging.
- **File name.** The build-number file is `BUILD_NUMBER`, not `BUILD`: on macOS's case-insensitive disk a root file `BUILD` is the same path as Gradle's root `build/` directory, and Gradle then fails ("ancestor ... is not a directory"). [TESTED] seen on the Mac build machine.
