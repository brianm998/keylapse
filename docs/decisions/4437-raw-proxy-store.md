# Raw proxy format and store

Decided in task 4715.

- A proxy is the converter's uncompressed mosaic DNG averaged down by 4 or 8, written as a DNG again, with `RawImageDigest` and `NewRawImageDigest` removed. Rounded integer mean of same-colour samples; 16 bits all the way. Reason: both engines open it, and the digest makes DNG Converter print `Failed to convert`.
- Anything that is not a classic TIFF mosaic with one 16-bit uncompressed strip ending the file is "not supported" and stops proxy building for the sequence with one logged reason; it is not an error.
- Key: source path, size, modified time, converter version, factor, format version. Raise `ProxyKey.FORMAT_VERSION` when how proxies are made changes.
- Limit 12 GiB per sequence, least recently used first, never a file in use. Built in the background, one converter process at a time, paused by playback, exports and user renders.
- Failed frames are remembered in memory only and retried when the source or converter changes, or at the next start.
