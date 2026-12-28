# Spike RT-1: RawTherapee on an Apple silicon Mac

Run on December 27, 2026. All results are **[TESTED]** for this combination only; they say nothing about other versions or machines.

| | |
| --- | --- |
| RawTherapee | 5.13, "macOS 26.0 Universal" build from rawtherapee.com, bundle `com.rawtherapee.rawtherapee5`, built 2026-07-26, Developer ID signed and notarized |
| Machine | Mac17,15, Apple M5 Ultra, 24 logical cores (12 performance, 12 efficiency), 256 GB, macOS 27.2 |
| Test input | 12-megapixel compressed Sony ARW frames from the owner's day-to-night sequence (`KEYLAPSE_TEST_SEQUENCE`), copied to a scratch folder outside the repository. 4248x2840 output. |
| Other tools | exiftool 13.68, Python 3.12 with numpy 2.5.5 and tifffile 2026.12.12 (the 8.1 check, run from a throwaway venv) |

No photos, renders or metadata are in the repository. The sequence is large (over 800 frames); only 26 frames were copied.

## Where it lives, architecture, prompts

- The install is the `.app` from the DMG, dragged to `/Applications`. The command line tool is `/Applications/RawTherapee.app/Contents/MacOS/rawtherapee-cli`. Beside it are `rawtherapee`, `rawtherapee-bin` and `rawtherapee-cli-bin` (the real program; `-h` prints that name in its usage text). A second `rawtherapee-cli` sits in the DMG's folder next to the `.app`; use the one inside the app.
- All four are universal Mach-O files (x86_64 and arm64). The 5.13 build requires macOS 26 on arm64 (12 on Intel), so "macOS 14 or later" in the platform table does not hold for this release.
- **A universal binary runs as Intel when its parent process is Intel.** The shell used here ran under Rosetta (`sysctl sysctl.proc_translated` = 1), so a plain call ran the x86_64 slice. `arch -arm64 rawtherapee-cli ...` forces the native slice. The two slices gave **different pixels** for the same input and settings: 97,792 of 36.2 million samples differed (0.27 %), by up to 163 of 65,535. The native run was 3 to 4 times cheaper in CPU time (user 1.4 s against 5.0 s). Keylapse must launch it from a native arm64 JVM, or with `arch -arm64`, and `keylapse doctor` should check the slice that runs (guide section 8 says to store results by engine, version and machine; this adds architecture).
- The app is signed (Developer ID, hardened runtime) and `spctl` reports "accepted, Notarized Developer ID". It runs in the **App Sandbox** with a read-write exception for `/`, so it can read and write anywhere the user can.
- The `.app` carries `com.apple.quarantine` (set by the browser download). The command line produced **no Gatekeeper or permission prompt**. The owner had already opened the app and approved it once, so what a first command-line run on a fresh install does is **[UNTESTED]**.
- Output files (TIFF, JPEG, `.pp3`) get the extended attributes `com.apple.quarantine` and `com.apple.provenance`, and mode 0600. Quarantine on data files did not stop FFmpeg or Python from reading them; ProRes encoding from them was not tried here.

## Command line behaviour

- **Relative paths failed.** `-p base.pp3` gave `Error: "base.pp3" not found` although the file was in the current folder. Pass absolute paths for `-p`, `-o` and `-c`. (Only a relative `-p` was tried.)
- Exit code 253 for that error, 0 on success. As always, check the output file.

## Does it work?

| Check | Result |
| --- | --- |
| 16-bit TIFF final: `-q -Y -t -b16 -p settings.pp3 -o out.tif -c input.ARW` | Works. Log says "Output is 16-bit integer". |
| Preview batch through the fast pipeline: `-q -Y -f -j90 -p settings.pp3 -p resize.pp3 -o dir -c a.ARW ...` (24 frames) | Works. 24 JPEGs. |
| Batch with `-s` and per-frame sidecars `frame.ARW.pp3`: `-q -Y -t -b16 -s -o dir -c inDir` (24 frames, alternating 0 and +1 EV sidecars) | Works. 24 TIFFs; the log says "Merging sidecar procparams"; mean brightness alternated between frames as the sidecars asked. |
| `-f` with `-t -b16` | Gave pixel-identical output to the normal pipeline for one frame and one settings file (other settings not compared). |
| `-O dir` | Also writes the effective `.pp3` next to the output, which is the easy way to read the `Version` of a release. |

Resize: `Width=1920`, `Height=1280` on a 3:2 frame gave **1920x1284**, because the frame is 4248x2840 and the aspect is kept. Read the size from the output.

## PP3 `Version`

RawTherapee 5.13 writes `AppVersion=5.13` and **`Version=353`** (read from a `-O` output). The guide's template had 5.10 and 349. Both numbers were accepted by 5.13 (the +1 EV, temperature and `-s` runs used 349 and 353 respectively and applied their settings), so an older `Version` is read, not rejected. Keep 349 as the template's floor and write 353 for 5.13; re-read it after each release.

## Bit depth and settings

Frame chosen for a smooth gradient (dusk sky) and measured on the central area, 40 pixels trimmed (guide 8.1):

| Render | Type | Size (bytes) | Distinct levels R / G / B | Padded | Mean R / G / B |
| --- | --- | --- | --- | --- | --- |
| 0 EV, camera white balance | uint16 | 72,394,284 | 65,457 / 63,408 / 59,658 | No | 11,069 / 25,854 / 43,582 |
| +1 EV | uint16 | 72,394,284 | 65,535 / 61,242 / 55,824 | No | 17,536 / 33,632 / 53,889 |
| 3000 K custom | uint16 | 72,394,284 | 64,499 / 64,662 / 57,480 | No | 1,347 / 19,017 / 50,069 |
| 8000 K custom | uint16 | 72,394,284 | 63,972 / 62,796 / 61,104 | No | 20,247 / 28,938 / 38,063 |

- 4248x2840, 3 channels of 16 bits (`BitsPerSample` 16 16 16), no alpha, uncompressed, embedded profile `RTv4_sRGB`, software `RawTherapee 5.13`. Size is exactly width x height x 6 plus an 8,364-byte header. All four pass the 8.1 check (well over 1,024 levels, no multiples of 257 only).
- **8.2 passes.** +1 EV raised every channel's mean (about +58 % red, +30 % green, +24 % blue, as a lift in linear light followed by the curve would give). 3000 K is bluer than 0 EV (red down, blue up) and 8000 K is warmer (red up, blue down). RawTherapee's temperature is the scene's light, so a lower number corrects towards blue; this is the direction the guide's `Temperature` template expects.
- The first frames of the test sequence are overexposed daylight (30 s, f/2.8, ISO 100) and render **fully white** (every sample 65,535 in a default render, one distinct level), and so does the camera's own embedded preview. That is the data, not RawTherapee. A bit-depth test must not use clipped frames: the check counts one level and fails, which is correct.

## Speed

Final 16-bit TIFFs, one frame per process, 24 frames, `-q`, native arm64, with `xargs -P`. Runs repeated; the first row is noisy because the disk was cold.

| Parallel processes | Total (s), two runs | Per frame (s) |
| --- | --- | --- |
| 1 | 36.6, 19.6, 23.2 | 0.8 to 1.5 |
| 2 | 9.1, 11.3 | 0.38 to 0.47 |
| 4 | 5.8, 6.7 | 0.24 to 0.28 |
| 8 | 5.3 | 0.22 |
| 12 | 4.4, 4.5 | 0.18 to 0.19 |
| 24 | 3.9, 4.8, 5.4 | 0.16 to 0.23 |

- One process alone already uses several cores (user time about 1.5x real time for a single frame, 0.8 s), so scaling stops being linear early. **Best is about 12 processes (the number of performance cores); 24 is no better.** Start with the performance core count and let the scheduler tune it; four is within 30 %.
- One `-c inDir` process over a folder with `-s`: 24.6 s for 24 frames (1.0 s per frame), so a single batch process is no faster than separate single-frame ones, and parallel processes are needed.
- Fast-pipeline preview JPEGs (1920 wide, one process, 24 frames): 4.7 s, 0.2 s per frame, about 0.5 MB each.
- This is a very fast machine and a 12-megapixel file; scale expectations for 24 to 61 megapixels.

## What RawTherapee writes, and settings isolation

- With `-o`, nothing was written beside the input: the input folder held only the ARW files (and the sidecars the test itself created). Without `-o`, the output is written beside the input (`name.jpg`), as `-h` says, so always pass `-o`.
- The source folder was never touched: a recursive SHA-256 listing of every file (and a long listing) was identical before and after the whole session. RawTherapee only ever read copies, and the real folder was only read by `cp`, `ls`, ExifTool and `shasum`.
- `-s` reads `frame.ARW.pp3` beside the input; it never wrote one. Only `-O` writes a `.pp3`, into the output folder.
- Settings and cache: by default the sandboxed app keeps them in its container, `~/Library/Containers/com.rawtherapee.rawtherapee5` (its `Data` folder cannot be listed without Full Disk Access, so the contents are **[UNTESTED]**). No `~/.config/RawTherapee` or `~/.cache/RawTherapee` appeared.
- **`RT_SETTINGS=<dir>` works**: a run without `-q` created `options` and `profiles` in that folder. `RT_CACHE=<dir>` is accepted but nothing was written there by command-line runs. Keylapse should set both to its own folders for every call, so it reads none of the user's GUI preferences (default processing profile, output profile folders) and `-d` is not relied on. `-q` (quick start) avoids loading cached files.

## Not done

- A fresh-install first run (prompts), 24 to 61 megapixel files, and Intel Macs.
- Comparing against Adobe output, and tagging the colour space for video (Milestone 2).
- Whether sidecars from a newer RawTherapee are read by an older one.
