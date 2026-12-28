# Endurance render · 28 December 2026

**[TESTED] Both movies decoded to exactly 1,000 frames.** The uninterrupted export took 65 min 57 s. The second took 45 min 31 s across two processes, including the deliberate stop and restart. Both produced native 6016 × 4016 ProRes 422 HQ at 24 fps, with 10-bit 4:2:2 pixels. FFprobe counted decoded frames independently after each export.

The coordinator was a Mac17,15 with an Apple M5 Ultra, 256 GB RAM and macOS 27.2 arm64. Keylapse 0.1.0-SNAPSHOT (de8ea1c plus disk-budget logging), Kotlin 2.1.20, JDK 21.0.13.1 with a 2 GiB heap limit, RawTherapee 5.13, ExifTool 13.68, FFmpeg and FFprobe 9.1, Python 3.15.3. The sandbox blocked Gradle's socket and the app launcher, so this run used locally cached compiler jars and the app's rawtherapee-cli-bin via PATH with isolated settings. A two-frame preflight passed the engine bit-depth and settings checks on this machine.

## Workload and recovery

The first 1,000 frames in capture order came from 1,472 distinct ARWs. No frames were duplicated to extend the sequence. Exposure went from 0 EV at frame 1 to +0.5 EV at frame 1,000. Deflicker measured 640 px previews with a 15-frame window. One correction pass reached 0.00356 EV RMS against a 0.01 EV tolerance. No frames were skipped.

The harness removed the first movie after verification and kept the preview cache for the second export. It sent SIGINT after the first verified 25-frame segment. The CLI retained the journal, reported cancellation and printed a cancellation exception. The identical command checked and reused that segment and completed the other 39. The exception prompted a change to how the CLI awaits a cancelled render. These timings precede that change.

| CLI stage, seconds | Continuous | Before SIGINT | After restart |
| --- | ---: | ---: | ---: |
| Startup, import and cached engine check | 45.0 | 24.4 | 49.5 |
| Deflicker and project save | 1510.8 | 119.6 | 81.4 |
| Raw finals, segment encoding and checks | 2245.4 | 54.3 | 2237.4 |
| Join, verification and cleanup | 155.7 | — | 164.5 |
| **Total** | **3956.9** | **198.3** | **2532.7** |

Times are wall seconds from launch through exit, rounded independently. CLI log transitions separate stages. Each chunk alternates raw development and encoding. The additional source hashing and independent FFprobe reads are outside these times.

## Memory and disk

| Sampled peak or final value, bytes | Continuous | Before SIGINT | After restart |
| --- | ---: | ---: | ---: |
| Keylapse peak RSS | 2,072,100,864 | 1,972,436,992 | 1,923,121,152 |
| RawTherapee peak RSS | 4,558,045,184 | 4,163,256,320 | 4,367,302,656 |
| Peak disk | 22,625,482,245 | 4,167,863,299 | 22,625,466,283 |
| Disk at exit | 11,359,676,642 | 369,900,205 | 11,359,676,641 |
| Movie | 11,265,132,101 | — | 11,265,132,100 |

The CLI budgeted **52,324,876,800 bytes** at the start of finals. The higher observed peak, during the join with both movie copies present, left 29,699,394,555 bytes of headroom. No increase to DiskSpace was needed. Disk totals count logical file bytes under the work directory, including the movie, raw staging, previews, settings, logs and segments. They exclude the original photos and the sampler's own logs.

The maximum observed was 25 TIFFs in each process, equal to the planned chunk size. After each successful export the finals and segments directories were empty, no TIFFs remained, and only the cache remained under previews. The source tree matched its original snapshot after each movie, including relative names, modes, sizes, nanosecond modification times and SHA-256 of file contents.

### Peak RSS by 100-frame interval during finals, MiB

| Frames | Continuous JVM | Continuous engine | Restarted JVM | Restarted engine |
| --- | ---: | ---: | ---: | ---: |
| 1–100 | 1968.4 | 3530.8 | 1829.9 | 3651.2 |
| 101–200 | 1968.8 | 3239.4 | 1830.8 | 3646.8 |
| 201–300 | 1968.9 | 3766.9 | 1831.6 | 3514.5 |
| 301–400 | 1969.1 | 4194.7 | 1831.9 | 3748.4 |
| 401–500 | 1969.3 | 3759.9 | 1832.4 | 4165.0 |
| 501–600 | 1969.4 | 3878.4 | 1832.6 | 3640.5 |
| 601–700 | 1969.5 | 4086.3 | 1832.8 | 3568.7 |
| 701–800 | 1969.6 | 3637.7 | 1833.0 | 3677.5 |
| 801–900 | 1975.5 | 4346.9 | 1833.2 | 3618.2 |
| 901–1000 | 1976.0 | 4066.6 | 1833.8 | 3966.0 |

The restarted process reused frames 1–25. Engine peaks fluctuated across batches. JVM RSS grew during preview warmup, then stayed within a 10 MiB range during finals in each process. The interval peaks drifted up by 7.6 and 3.9 MiB respectively, under 0.5% each. This rules out retaining a full TIFF per frame in memory for these runs. **[UNTESTED]** Whether the small upward drift continues on longer sequences.

## Reproduction

Run `./scripts/endurance.sh` on the coordinator with JDK 21, cached Gradle dependencies, Python 3, the tools above and at least 1,000 usable raws. Set `KEYLAPSE_TEST_SEQUENCE` or use the one-line `~/.config/keylapse/test-sequence`. An existing CLI launcher that execs Java can be selected with `KEYLAPSE_CLI`.

The harness waits for each child, samples macOS libproc resident bytes for the JVM and its RawTherapee descendants, and walks the work tree every 0.5 s plus sampling overhead. Peaks are sampled lower bounds. Brief spikes can fall between observations. Private CSVs and CLI logs stay in the printed build directory alongside the last movie. They can contain paths and photo information.
