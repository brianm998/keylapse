# Licence check for bundling FFmpeg, ExifTool, Java and libraries

Delivers `REL-*` licence work for STARTUP.md, Milestone 5 ("FFmpeg and ExifTool are bundled, with the licence check done and notices included") and decision D6.

**This is not legal advice.** It is a reading of licence texts and build output by a software tool, written so the owner can decide. A lawyer should confirm it if the decision matters. Labels follow AGENTS.md: **[TESTED]**, **[DOCUMENTED]**, **[DESIGN]**, **[UNTESTED]**.

| Field | Value |
|---|---|
| Owner's decision | **pending** |
| Written | 2026-12-28 |
| Machine used for evidence | Apple silicon Mac, macOS 27.2 (the default machine) |
| Network | The tool that wrote this had no web access. Licence facts about programs come from the licence files and help output on this Mac, or from the programs' well-known licence terms and are marked **[DOCUMENTED]** only when they come from a file read here. Everything else is **[UNTESTED]** until a person opens the cited page. |

## 1. Summary

- Keylapse is GPL-3.0. Everything below is either under GPL-3.0-compatible terms or is run as a separate program.
- FFmpeg may only be bundled as a **GPL, version 3, non-free-free** build (`--enable-gpl --enable-version3`, never `--enable-nonfree`). It must include `libx265` for HEVC, which makes the whole FFmpeg binary GPL.
- Every binary release must be accompanied by the matching source code for FFmpeg and x265, and by a copy of each licence. Section 5 says how.
- Two things need the owner: the patent questions (section 8) and the Perl runtime for ExifTool on macOS (section 3.2).

## 2. What is shipped

| Program or library | Version | Licence | Compatible with GPL-3.0? | Duties |
|---|---|---|---|---|
| Keylapse itself | project version | GPL-3.0 | n/a | Source offered with each release; `LICENSE` in every package. |
| FFmpeg (`ffmpeg`, `ffprobe`) built `--enable-gpl --enable-version3` | pinned in section 4 | GPL-3.0-or-later as built (the LGPL-2.1+ code inside becomes GPL through the GPL parts) | Yes | Licence text, corresponding source, build recipe, notice of changes if patched. |
| x265 (`libx265`, statically inside FFmpeg) | pinned in section 4 | GPL-2.0-or-later (a separate commercial licence also exists, not used) | Yes, through FFmpeg's `--enable-version3` GPL-3 combination | Source for the exact x265 version, licence text. Patents: section 8. |
| Other enabled FFmpeg parts | see 2.1 | per part | Yes if on the allowed list in 2.1 | As above. |
| ExifTool | 13.68 on this Mac [TESTED: `exiftool -ver`]; pin in release | Perl "Artistic License or GPL" dual licence, same as Perl **[DOCUMENTED: stated in ExifTool's README/`lib/Image/ExifTool.pod`; re-read before release]** | Yes, by choosing the GPL option | Ship `Image-ExifTool` as is with its licence notice; offer source (it is Perl source). Do not strip copyright notices. |
| Perl runtime for ExifTool | see 3.2 | Perl: Artistic License 1.0 or GPL-1.0-or-later | Yes, by choosing the GPL option | Licence text; source for Perl if Keylapse ships a Perl binary. |
| Java runtime (OpenJDK 21, trimmed with `jlink`/`jpackage`) | 21.0.x; this Mac has 21.0.9 [TESTED: `java -version`] | GPL-2.0 with the Classpath Exception | Yes. The exception lets Keylapse combine with the runtime without the GPL-2.0-only problem. | Ship the JDK's `legal/` files and licence; offer the JDK source (name the vendor build used, e.g. Eclipse Temurin 21, **[DESIGN]**). |
| Native libraries inside the JDK (freetype, harfbuzz, lcms, libpng, zlib, giflib, and others) | as in the JDK | Various permissive or LGPL licences, listed in the JDK's `legal/` | Yes **[UNTESTED]**: read the JDK's own list when pinning | Keep the JDK `legal/` directory in the package. |
| Compose Multiplatform (`org.jetbrains.compose.*`, androidx parts) | 1.8.2 | Apache-2.0 | Yes (Apache-2.0 is compatible with GPL-3.0) | Notices file; keep NOTICE text if a library has one. |
| Skiko (Kotlin binding for Skia) | 0.9.4.2 | Apache-2.0 | Yes | Notices file. |
| Skia (native code inside Skiko) | the version inside Skiko 0.9.4.2 | BSD-3-Clause | Yes | Copyright notice and licence text in the notices. **[UNTESTED]**: open the Skiko jar's licence files when pinning. |
| Native libraries inside Skiko (freetype, harfbuzz, ICU, and others) | as in Skiko | Permissive licences | Expected yes **[UNTESTED]** | Add each to the notices after opening the Skiko jar. |
| Kotlin standard library and `kotlinx` libraries | Kotlin 2.1.20 (stdlib 2.1.21 through dependencies), coroutines 1.10.2, serialization 1.8.1, datetime 0.6.0, atomicfu 0.23.2 | Apache-2.0 | Yes | Notices file. |
| JetBrains annotations | 13.0 and 23.0.0 | Apache-2.0 | Yes | Notices file. |
| Clikt | 5.0.3 | Apache-2.0 | Yes | Notices file. |
| Mordant, colormath (Clikt's dependencies) | 3.0.1, 3.6.0 | Apache-2.0 (Mordant), MIT (colormath) | Yes | Notices file. |
| JNA | 5.14.0 | LGPL-2.1-or-later or Apache-2.0 (dual) | Yes (Apache-2.0 chosen) | Notices file. |

The Gradle libraries above are not typed in by hand in the shipped notices: `./gradlew generateThirdPartyNotices` lists every runtime dependency with its version and the licence from its own POM (section 6). The list above must agree with its output. The 100 or so rows it produces include the platform variants (`-desktop`, `-jvm`, `-macos-x64`); the native Skiko and Compose pieces differ per operating system, so the notices file must be generated in CI on each of the three platforms.

### 2.1 FFmpeg parts that may be enabled

| Part | Licence | Allowed |
|---|---|---|
| FFmpeg core (`libavcodec` etc.) | LGPL-2.1-or-later; GPL parts when `--enable-gpl` | Yes |
| `libx265` | GPL-2.0-or-later | Yes (required, HEVC) |
| Native `prores_ks` / `prores_aw` encoders, `hevc_videotoolbox`, `prores_videotoolbox` (macOS only) | LGPL part of FFmpeg; VideoToolbox is an Apple system framework used at run time | Yes (VideoToolbox is part of the operating system, not shipped) |
| `libx264` | GPL-2.0-or-later | Optional. Leave out unless the owner wants H.264; it adds a second patent question. |
| `zlib`, `libiconv` / system libraries | permissive / system | Yes |
| `libfdk-aac` | not GPL-compatible, makes the build non-redistributable | **No** |
| OpenSSL 3 or other TLS libraries | Apache-2.0 (OpenSSL 3), compatible with GPL-3 | Not needed: Keylapse never streams. Leave out with `--disable-network`. |
| `--enable-nonfree` anything | non-redistributable | **No** (section 4.1) |

**Evidence [TESTED, Homebrew FFmpeg 9.1 on this Mac]**: `ffmpeg -version` prints `--enable-version3 ... --enable-gpl ... --enable-libx265 ... --enable-videotoolbox`, with no `--enable-nonfree`. This is the shape Keylapse needs. It also enables x264, SVT-AV1, libvpx, Opus, LAME, dav1d, VMAF and OpenSSL, which the Keylapse build leaves out.

## 3. ExifTool and Perl

### 3.1 ExifTool

ExifTool is a Perl program. Its own text says it may be used under the Perl Artistic Licence or the GNU GPL **[DOCUMENTED, to be re-read from the release being bundled]**. Choosing the GPL option makes it compatible. Keylapse runs it as a separate process and passes arguments as a list.

### 3.2 The Perl it needs

| Platform | Perl source | Notes |
|---|---|---|
| macOS arm64 | Option A: use `/usr/bin/perl` that Apple ships. Nothing to bundle. Option B: bundle a Perl. | `/usr/bin/perl` on this Mac is 5.22.1 per `perl -v` found first in PATH from MacPorts; the system one was not checked. Apple has said it may remove scripting languages in future macOS releases **[UNTESTED]**, so option A can break. |
| Linux x86_64 | System `perl`, a dependency of the package | Nothing to bundle. |
| Windows x86_64 | The ExifTool Windows build ships its own Perl runtime inside an `.exe` | Its licences must be copied into the notices; the exe's own `exiftool_files` directory must be kept whole **[UNTESTED]**. |

Open point: which option for macOS. If Perl is bundled, Perl's source must also be offered.

## 4. FFmpeg builds

All three builds use the same recipe. The recipe is the build instruction; no pre-built download is trusted without a checksum **[DESIGN]**.

```
./configure \
  --enable-gpl --enable-version3 --disable-nonfree \
  --enable-libx265 \
  --disable-network --disable-autodetect \
  --disable-doc --disable-ffplay \
  --enable-static --disable-shared
# macOS only, adds Apple's encoders: --enable-videotoolbox --enable-audiotoolbox
```

Release checks, run on the built binary before it is accepted:

1. `ffmpeg -version` shows `--enable-gpl` and `--enable-version3`, and does not contain `nonfree`; its licence line reads "GNU General Public License version 3 or later".
2. `ffmpeg -buildconf` and `ffmpeg -encoders` list `libx265` and a ProRes encoder (`prores_ks`, plus `prores_videotoolbox` on a Mac).
3. A short TIFF (`rgb48le`) to ProRes and HEVC render opens and has the right size (AGENTS.md "never trust an exit code").
4. `otool -L` (macOS), `ldd` (Linux) or `objdump -p` (Windows) shows no library that is not on the allowed list.

| Platform | Build | Source | Checksum | Matching source offer |
|---|---|---|---|---|
| macOS arm64 | Built from the release source tarball with the recipe above on an Apple silicon runner **[DESIGN]**. Example of a build with this shape that was run: Homebrew FFmpeg 9.1 **[TESTED]** | The FFmpeg release tarball from ffmpeg.org, and the x265 release tarball from the VideoLAN/MulticoreWare x265 download page. Pin exact versions in `scripts/ffmpeg/versions.txt`. **[UNTESTED]**: not yet created | SHA-256 of both tarballs, written in that file when pinned and checked by the build script before it compiles. **Pending: no network was available to fetch and hash them here.** SHA-256 of the produced binary is published with each release. | Section 5 |
| Linux x86_64 | Same recipe, built static in a Linux container in CI **[DESIGN]** | Same tarballs | Same | Section 5 |
| Windows x86_64 | Same recipe, cross-compiled with mingw-w64 in CI (`--arch=x86_64 --target-os=mingw32 --cross-prefix=x86_64-w64-mingw32-`), no VideoToolbox **[DESIGN]** | Same tarballs | Same | Section 5 |

A third-party build that already has the right shape may replace the recipe on Linux and Windows to save work (the BtbN FFmpeg-Builds project publishes a "GPL" variant for both). **[UNTESTED]**: nothing from it was downloaded. It qualifies only if its release page gives a SHA-256, its `ffmpeg -version` passes check 1, and the exact source is available from the same project. Prefer the recipe.

### 4.1 Builds that are ruled out

- Any build with `--enable-nonfree` (for example with `libfdk-aac`, or with a proprietary SDK such as Decklink, `libnpp`, CUDA's non-free parts). The result may not be redistributed at all.
- Any build whose `ffmpeg -version` licence line says "nonfree and unredistributable".
- Any build from a source that gives no way to get the exact source and configure line.
- Any build without a checksum that the release process verifies.
- LGPL-only builds (no `--enable-gpl`): they have no `libx265`, so no HEVC.

## 5. How matching source code will be offered

For FFmpeg and x265 (GPL), and for the JDK:

1. Every GitHub release that carries a binary also carries, as release assets, the exact source tarballs of FFmpeg and x265 that were built, the build script and its `configure` line, and a `SOURCES.txt` that names each tarball with its SHA-256 **[DESIGN]**.
2. The release notes say that these assets are the corresponding source for the bundled FFmpeg, x265 and Java runtime.
3. The package contains `THIRD-PARTY-NOTICES.md`, the full GPL-3.0 text, and a `licenses/` directory with the licence of each bundled program.
4. Any patch applied to FFmpeg or x265 is committed in the repository under `scripts/ffmpeg/patches/`. If there is none, the assets are the unmodified upstream tarballs.
5. The assets stay available as long as the binary release does.

This is a plan, not a legal check; the owner or a lawyer should confirm that hosting source next to the binary meets the GPL's source rule for the chosen way of distributing.

## 6. Not bundled

- **RawTherapee** is not bundled. Keylapse runs the user's own installation as an external program (D-decisions in STARTUP.md). It is GPL-3.0, so bundling would be possible later, but it is not done and not planned here.
- **Adobe software** (DNG Converter, Lightroom, Photoshop, Camera Raw, and any Adobe icons or artwork) is not bundled and is never to be. AGENTS.md forbids it, and see [dng-converter.md](dng-converter.md) for the licence reading. Nothing in the docs or packages implies that Adobe endorses Keylapse.
- Raw photos, tokens and personal paths are not in the packages.

## 7. The notices task and the licence check

- `./gradlew generateThirdPartyNotices` writes `build/notices/THIRD-PARTY-NOTICES.md`: every dependency on any module's `runtimeClasspath`, its version and its licence (read from the POM, and from its parent POMs when the POM has none). The release step copies it into every package next to the programs' licences.
- `./gradlew checkLicences` fails when a dependency's licence is unknown or is not on the GPL-3.0 allowed list. `check` (and so `./scripts/test.sh`) runs it. The task needs network or a full dependency cache, because it reads POMs, which a plain compile may not have downloaded.
- Allowed: Apache-2.0, MIT, BSD-2-Clause, BSD-3-Clause, ISC, CC0-1.0, Unlicense, Zlib, LGPL-2.1+/3.0+, GPL-3.0. A dependency with several licences passes if one of them is allowed (for example JNA).
- Refused (incompatible or needing a decision): GPL-2.0-only, EPL-1.0, EPL-2.0, CDDL, MPL-2.0, AGPL-3.0, proprietary, and anything with no licence in its POM.
- If a POM lacks a licence but the licence has been read in the library's source, add `group\:artifact=SPDX-id` to `gradle/licence-overrides.properties` with a comment saying what was read.
- Limit: the task checks Maven libraries only. FFmpeg, x265, ExifTool, Perl and the JDK are covered by this document and the release checks in section 4, not by Gradle.

## 8. Open points for the owner

These are questions, not conclusions. Keylapse's tool has no way to settle them.

1. **HEVC (H.265) patents.** x265's licence covers copyright. This document makes no statement on whether patent licences from the HEVC patent pools are needed to distribute an HEVC encoder, or to use it, in the countries Keylapse is released in. Decision needed: ship `libx265` (needed for the HEVC output in the VID tickets) or ship ProRes only for the first release.
2. **ProRes.** The `prores_ks` encoder is a separate implementation inside FFmpeg, not Apple's code. This document makes no statement on Apple patents or trademark use of "ProRes" for it. `prores_videotoolbox` calls Apple's own encoder and is not shipped. Decision needed: whether and how to name ProRes in packages and docs.
3. **Perl on macOS** (section 3.2): rely on Apple's Perl, or bundle one.
4. **H.264.** Left out. Say if wanted; it brings `libx264` and the H.264 patent question.
5. **Who hosts the source assets** and for how long (section 5).

Owner's decision: **pending**
