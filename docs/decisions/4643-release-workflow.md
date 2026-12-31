# 4643: release workflow

- **Dispatch only.** `package.yml` has no tag trigger; MASON creates the tag and draft and starts the run with `version`, `build`, `tag` and `dry_run` (default true).
- **Never publishes.** It uploads to an existing draft with `--clobber` and fails if the release is missing or not a draft. `packaging/test_bundle.py` (`ReleaseWorkflowTest`) forbids `draft: false`, `make_latest` and release create/edit/publish.
- **Real runs check the files.** `VERSION` and `BUILD_NUMBER` must equal the inputs and the tag must be `v<version>-<build>`, because the CLI version ignores `-Pkeylapse.version` (4626). Dry runs only warn.
- **One SHA256SUMS.** Per-job checksum files would collide by name, so the upload job writes one over the four packages.
- **Secrets** are mapped only into the steps that use them; the temporary keychain and key files are removed in an `always()` step.
