# Thumbnail cache and viewport priority

[DESIGN] Keep up to 96 decoded thumbnails per browser, at most 320 pixels on the long edge (about 38 MiB of RGBA pixels at worst). Decode on a single background worker to bound allocations and avoid duplicate writes from the two views. Subsample a preview JPEG on a miss and store a checked JPEG in a separate 256 MiB cache under the working preview cache. Its key includes the preview's content-addressed name, so edits and engine changes invalidate thumbnails. The full preview cache has a separate 4 GiB limit.

[DESIGN] Report the union of the two visible sets to one preview queue. Conflate scroll updates and release leases when the browser closes. Compute exposure steps from adjacent metadata records in project order, ignoring aperture changes if either aperture is missing and skipping comparisons without shutter or ISO. Mark changes greater than 0.1 EV.
