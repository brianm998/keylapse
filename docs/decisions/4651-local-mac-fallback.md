# 4651: local macOS fallback

- **Command.** `scripts/release-mac-local.sh <version> <build> <tag>`; identity and notary profile come from `KEYLAPSE_SIGN_IDENTITY` and `KEYLAPSE_NOTARY_PROFILE` only.
- **Tag and files.** The tag must be `v<version>-<build>` (4643), and `VERSION` and `BUILD_NUMBER` (4626) must equal the arguments.
- **Draft first.** The draft is checked before the build, so nothing is sent to Apple for a release that cannot take the file.
- **Merged checksums.** The draft's `SHA256SUMS` may list other packages; their lines are kept and only the dmg's line is replaced.
- **Never publishes.** Upload with `--clobber` only, then the asset list is read back and the dmg size must match.
