# 4419: corpus GitHub store

**Decision [DESIGN].** Photos go to a private repository as uncompressed packs (up to 1 GiB) in release files; the catalogue is ordinary files written last, only when every pack is verified.

- Own pack container (magic, JSON index with name, size, SHA-256 and offset, raw bytes): extraction reads only indexed names, so a case needs only the packs holding its frames.
- Resume is per pack and per release asset (name and size). Releases `<sequenceId>-r<n>` hold up to 1000 packs. Git LFS is not used (10 GiB included).
- A repository that is public, or not reported private, is refused before any POST.
- Redirects are followed by hand; the token goes only to the configured API and upload origins, never to a redirect target on another origin.
- Token: `KEYLAPSE_CORPUS_TOKEN`, then `github.env`. Repository: `KEYLAPSE_CORPUS_REPO` as `owner/name` or a bare name resolved through `GET /user`.
- A frame that cannot fit a release file under 2 GiB is refused; a frame over 1 GiB gets a pack of its own.
