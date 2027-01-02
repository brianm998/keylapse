# Spike: Lightroom Classic as a 16-bit final engine (Mac)

Can Keylapse use Lightroom Classic instead of Photoshop for 16-bit finals, with no clicks?

## Status: it works on one Mac, with one camera

Lightroom Classic made 28 of 28 real 16-bit finals with no clicks and no dialogs, matching Photoshop. See Results. Lightroom and Photoshop appear on the screen, so only the owner runs this; no pipeline may.

The plan for building it into Keylapse is in [docs/plans/lightroom-finals.md](../plans/lightroom-finals.md).

## What is known

- We found no command-line export in Lightroom Classic. Its SDK lets a plug-in start with the program, answer `lightroom://` links, add photos and export 16-bit TIFFs without the export dialog **[DOCUMENTED: Lightroom Classic SDK 8.0]**.
- The SDK 8.0 reference lists no call that removes a photo from a catalog, so Keylapse would need a catalog of its own **[DESIGN]**. Opening another catalog restarts Lightroom **[DOCUMENTED]**.
- LRTimelapse 8 beta says it controls Lightroom Classic itself. The internal export, without Lightroom, makes 8-bit JPGs **[DOCUMENTED: lrtimelapse.com, read 2026-12-31]**.
- Driving the Camera Raw plug-in directly was rejected **[DESIGN]**: we found no interface Adobe offers for it. The Camera Raw 19.1 plug-in exports two symbols, `EntryFM` and `EntryFI` **[TESTED: nm, macOS 27.2]**.

## How to run

Needs ffmpeg, exiftool, Adobe DNG Converter and about 20 GB free.

1. `python3 scripts/spikes/lightroom/spike.py setup`, then follow its steps to create the throwaway catalog (once).
2. Quit Lightroom Classic.
3. `python3 scripts/spikes/lightroom/spike.py run` (add `--skip-photoshop` to leave Photoshop alone). Do not touch Lightroom while it works. macOS may ask to let the terminal control Photoshop.
4. Answer the question about dialogs, and read the report it prints.

If a run is interrupted, `spike.py remove-plugin` removes the test plug-in.

## What it does

It copies 25 raws from the middle of the test sequence, with a ramp of exposure, temperature and tint, and one raw three times with different settings. DNG Converter, Lightroom and Photoshop each get their own copies and the same sidecars.

| Question | How it is answered |
|---|---|
| Does it run with no clicks? | The link starts the job; if it does not, a trigger file does. The report says which |
| Does adding a photo apply its sidecar? | Settings are read back. If ignored, they are set with a preset and the report says so |
| Is the TIFF really 16-bit? | Guide 8.1: number of levels, and not padded 8-bit |
| Do settings take effect? | +1 EV is brighter, 7000 K is warmer |
| Does it match Photoshop and the previews? | Guide 8.3 limits. Photoshop: full size, every seventh pixel in each direction. Previews: both images shrunk to 1024 pixels wide |
| Is it faster? | Seconds per frame for both programs |

## Safeguards

- It stops if Lightroom is already open, and uses only a catalog inside its own workspace.
- The plug-in refuses any other catalog, and any catalog holding photos from outside the workspace.
- The `lightroom://` link carries no data, so a web page cannot make the plug-in do anything else.
- The source folder is only read, and its names, sizes and times are compared before and after.
- The plug-in is copied into Lightroom's `Modules` folder for the run and removed afterwards. If the preset fallback was needed, Lightroom may keep a few small hidden presets in its settings folder.

## Results

**[TESTED: Lightroom Classic 16.1, Photoshop 27.11.0, DNG Converter 19.1 (2837), Apple M5 Ultra, macOS 27.2, 24-megapixel Sony ILCE-9 ARW, 28 frames, one run, 2026-12-31]**

| Question | Result | Detail |
|---|---|---|
| Lightroom ran the job with no clicks | passed | started by the `lightroom://` link; the owner saw no dialogs |
| Every frame was exported | passed | 28 of 28 |
| Adding a photo applies its XMP sidecar | passed | 28 of 28; the preset fallback was not needed |
| The TIFFs are really 16-bit | passed | 26,757 levels or more per channel in the best control frame's sample; not padded |
| Settings change the picture | passed | +1 EV: green x1.49; 5000 to 7000 K: red-to-blue x1.37 |
| Lightroom matches Photoshop | passed | 99.6% of sampled values within 1 of 65,535; 0.0003% differ by more than 1 of 255, the largest by 11 |
| Lightroom matches DNG Converter previews | passed | worst median 0.64, bias +0.79 of 255 |
| The source folder is unchanged | passed | names, sizes and times |

| Program | Seconds per frame |
|---|---|
| Lightroom, export only | 0.66 |
| Lightroom, with adding the photos | 1.81 |
| Photoshop, already open | 5.83 |

Lightroom took 4.1 s to start. Adding the 28 photos took 32 s, more than exporting them (19 s).

- The first report failed both preview rows (worst median 2.10 against a limit of 2), for Photoshop as well as Lightroom. The script had compared full-size images, while guide 8.3 says to shrink them first. It was corrected and the same files were measured again.
- Photoshop was much slower than the 1 s per frame in guide section 1, which came from a 12-megapixel camera. Lightroom was still open during the Photoshop part. Repeat the timing before promising a speed gain.

**[UNTESTED]**: other cameras; long sequences; a catalog that already holds many photos; Windows. The other sliders, and cancelling and continuing, were tried later: see Gate A in [the plan](../plans/lightroom-finals.md).

## Gate A: the built feature

The owner ran Keylapse's own command line with Lightroom on 2027-01-01, with a real 43 MB catalog. All 13 checks passed in the second run, with no dialogs **[TESTED, once: Lightroom Classic 16.1, DNG Converter 19.1, Mac17,15, macOS 27.2]**.

| Question | Result |
|---|---|
| Stored 16-bit and settings checks; previews match | passed |
| 100 frames in chunks of 25, in one start | passed; 203 s with starting, closing and joining the video |
| All nine sliders other than exposure, temperature and tint | passed |
| 8-bit TIFF, JPEG and a portrait photo | passed |
| A damaged raw | failed alone, with no dialog |
| Cancel, then continue | passed |
| Lightroom closes when asked | passed in 9 of 9 starts, the slowest after 9 s |
| The user's catalog | unchanged, and opened again once, at the end |

The first run failed: Lightroom asked about a catalog backup and stayed open. What was wrong, and what is still open, is under Gate A in [the plan](../plans/lightroom-finals.md).

## A catalog without the owner

How can Keylapse get its own empty catalog with no clicks? Lightroom 16.1 contains no blank catalog, and the SDK 8.0 reference lists no call that makes one.

| Way | Judgement |
|---|---|
| Start Lightroom on an empty file named `.lrcat` | Rejected: Lightroom calls it corrupt and shows an error **[TESTED]** |
| Build one from the structure of the catalog the user already has | **Chosen.** Five newly built catalogs all opened; the plug-in started after 5.6 to 6.6 s, and each run exported 4 of 4 frames **[TESTED, 5 of 5]**. Four of the runs finished with no dialogs. The other exported its frames in 15 s, but its report was never written: the script asks which dialogs appeared before it quits Lightroom, and was most likely still waiting for that answer. Always the right version, and nothing made by Adobe is shipped. Building takes 0.05 s |
| The same, with every setting that is not personal | Rejected: the catalog opened but the plug-in never started, and no message was seen **[TESTED, once]**. The cause is not known |
| Ship a blank catalog with Keylapse | Rejected **[DESIGN]**: one per Lightroom version, and a catalog holds personal data, some of it encoded (the owner's name in the identity plate, a sync account id, paths, a hardware address) |
| Click File > New Catalog by script | Rejected **[DESIGN]**: needs the Accessibility permission and breaks with menu changes or other languages |
| Use the user's own catalog | Rejected **[DESIGN]**: the added photos could not be removed by a plug-in |

Building opens the user's catalog read-only and copies table definitions, version numbers and two built-in rows. It copies no photos, keywords, collections or personal settings.

Lightroom's start-up settings name the catalog it loads next, and after the first run that was the test catalog **[TESTED: Lightroom Classic 16.1]**. Keylapse must therefore note the user's catalog before an export and open it again afterwards.

Tested with Lightroom Classic 16.1, catalog version 1504001, Apple M5 Ultra, macOS 27.2, 2027-01-01. The source of the structure was the throwaway catalog, which Lightroom itself had made.

**[UNTESTED]**: building from a catalog of several gigabytes or an old one, or after a Lightroom update that the user's catalog has not had yet; a user who has no catalog. Building from a real 43 MB catalog and opening it again afterwards passed later, in Gate A of [the plan](../plans/lightroom-finals.md). Because the plug-in failed to start once (with the rejected build that copied more settings), Keylapse must treat "not ready in time" as a normal error with clear guidance.

To repeat it, quit Lightroom and run `python3 scripts/spikes/lightroom/spike.py catalog`. It builds a new catalog and starts Lightroom three times (`--tries N`), and asks which dialogs appeared. Photoshop is not used. It reads only the throwaway catalog, never a real one.

## Checking the scripts

`python3 scripts/spikes/lightroom/test_spike.py` uses made-up images and the stand-in; no Adobe program starts.
