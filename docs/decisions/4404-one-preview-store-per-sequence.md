# One preview store per sequence, engines render in the background

Task 4679.

## Decision

- One cache of 12 GiB per sequence (`previews/cache`), the sum of the 8 GiB Frame view cache and the 4 GiB strip cache it replaces. Keys already contain engine, version and size, so engines share it safely.
- Every set-up engine keeps its own queues for the life of the sequence's preview owner; switching engine reuses them.
- Priority: the active engine first. Other engines start only while the active engine has nothing waiting or rendering and nothing plays; they are cancelled when the active engine gets new work. During playback the active engine renders only what is needed now or soon.
- An engine whose installed version differs from its stored one (or that is not installed, or has no stored version) renders nothing; versions are never mixed.
- Leftover JPEGs directly in `previews/` are deleted; the folder is the app's own.

## Trade-off

A cancelled background batch is rendered again later, so edits on the active engine waste some background work. Chosen so edits are never slower.
