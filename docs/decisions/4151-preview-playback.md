# Keep playback on the frame clock

[DESIGN] Start at 24 fps and accumulate elapsed nanoseconds, carrying fractional frames forward. Skip missed deadlines and count unavailable pictures at their deadline. A slow decode must not stretch the sequence.

[DESIGN] Request the current picture, any comparison reference and six following frames. A single background decoder takes the newest window after each read so scrubbing cannot build up a backlog. Retain at most 12 decoded pictures and 96 MiB of pixel data, evicting lower-priority pictures first. This budget excludes the in-flight decode and the display surface. The per-sequence JPEG cache has an 8 GiB target and follows PreviewCache lease rules.

[DESIGN] Before uses a separate on-demand preview queue sharing the disk cache. Both jobs retain their original frame number. The viewer distinguishes base and resolved pictures by signed slot number so the same frame can be shown twice with different settings.
