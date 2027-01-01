# Spike: Lightroom Classic as a 16-bit final engine (Mac)

Can Keylapse use Lightroom Classic instead of Photoshop for 16-bit finals, with no clicks?

## Status: not yet run in Lightroom

Every Lightroom result is **[UNTESTED]**. The plug-in has only run against a stand-in (`fake_lightroom.lua`). Lightroom and Photoshop appear on the screen, so the owner runs this; no pipeline may.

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
| Does it match Photoshop and the previews? | Guide 8.3 limits, on every seventh pixel in each direction |
| Is it faster? | Seconds per frame for both programs |

## Safeguards

- It stops if Lightroom is already open, and uses only a catalog inside its own workspace.
- The plug-in refuses any other catalog, and any catalog holding photos from outside the workspace.
- The `lightroom://` link carries no data, so a web page cannot make the plug-in do anything else.
- The source folder is only read, and its names, sizes and times are compared before and after.
- The plug-in is copied into Lightroom's `Modules` folder for the run and removed afterwards. If the preset fallback was needed, Lightroom may keep a few small hidden presets in its settings folder.

## Results

None yet. Paste the report here, and change labels only for rows that passed.

## Checking the scripts

`python3 scripts/spikes/lightroom/test_spike.py` uses made-up images and the stand-in; no Adobe program starts.
