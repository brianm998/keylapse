# 4472: Test data copy

- **Token key.** The Settings window writes `KEYLAPSE_CORPUS_TOKEN` to `github.env`, the name `GithubConfig` reads. `GITHUB_TOKEN` in the file stays readable as a fallback after the new name, so files written earlier keep working.
- **Cap and repository.** The cap is the Settings size cap times a GiB; the repository is the Settings value, else the one in `github.env`, else the default name resolved through the token's account at upload time (the only request before the upload starts). The local folder is the Settings corpus folder, else `test-corpus` in the data folder.
- **Label.** `seq-<class>mp-<nn>`, `nn` the next free number in that resolution class among the stored sequences. A sequence already stored keeps its label.
- **Blocking and not blocking.** Proceed is disabled for too little local space (the copy, the largest pack staged in `<corpus>/.upload`, and the margin), an engine with no keypoint at the first or last frame, mixed or unknown picture sizes, and a missing source photo. A missing key, a file over GitHub's limit or the cap do not block: Proceed then saves locally only, and the dialog says so before.
- **No remaining-space claim.** GitHub publishes no remaining-space figure for release files, so the dialog never states one.
