# 4441: managing the corpus

**Decision [DESIGN].**

- Removal is planned first (`planRemoval`, changes nothing), shown, then carried out. Local order: frames, then the manifest, then empty folders; a stopped removal is finished by running it again. Files the manifest does not name are never deleted and keep their folder.
- Removing the last case of a sequence removes the sequence with its photos; a manifest cannot have no cases. GitHub order: manifest, packs, `packs.json`, so the sequence stops being listed first.
- Sync keeps the SHA-256 of the manifest at the last sync in `.sync/<id>` in the corpus folder. Only one side changed: it wins. Both changed, or different without a record: conflict, nothing written, exit code 3.
- Inactive cases are filtered in one place, `CorpusManager.runnable()`.
- Exit codes: those of `render`; refusing the confirmation is 130.
