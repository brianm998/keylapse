# 4150. Encode HEVC once from a verified master

[DESIGN] Keep ProRes 422 HQ as the default. Offer ProRes 4444 for a
master and libx265 at CRF 16 with the hvc1 MOV tag for sharing. Require
the installed encoder to advertise yuv420p10le before raw processing.
See the [hardware comparison](../results/hardware-encoders.md).

Keep HEVC chunks in native-size ProRes 4444. Join by stream copy, verify
the complete master and feed it to one encoder so prediction can cross
chunk boundaries. Scale at delivery, rounding the height to the nearest
even pixel for 4:2:0. With no width specified, round odd subsampled
widths down by one. Use actual TIFF dimensions for geometry.

Budget six bytes per source pixel for one TIFF chunk, one byte per HQ
pixel or two per 4444 pixel for each of the segments and join, and one
per output pixel for HEVC. This is an estimate. Retain the verified
master across failed attempts and reuse it only when the journal, all
segments and its own checksum match. Delete it after HEVC verification.
