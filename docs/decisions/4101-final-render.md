# 4101. Final render storage and publication [DESIGN]

Use a fresh directory beside the requested movie. This keeps TIFF moves, segments
and publication on one filesystem and prevents old engine output satisfying a retry.
The output parent must exist outside the source folders. Keep segments and logs for
diagnosis. Resume and cache eviction are separate work.

Default to 25 frames to limit peak TIFF storage. Budget six bytes per pixel for
one chunk and one byte per pixel per frame for each of the two ProRes copies.
This estimates payload from metadata. Encoded size, headers, logs, rejected
files and changes in free space can still affect the actual requirement.

Only publish a verified, complete join to the requested name. Keep a partial
join as `incomplete.mov` inside the run directory and return its path with the
missing sources. When every frame fails, return the list without a movie.
