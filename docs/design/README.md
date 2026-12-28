# Interface mock-ups

**Owner's approval: approved as shown**

Changes requested by the owner: _none_

These are the offscreen mock-ups of the desktop interface, for approval before the interface is built (STARTUP.md, Interface section, decision D14, Milestone 3). Status of everything here: **[DESIGN]**. The data and pictures are invented: the pictures are generated gradients and drawings, not photos.

Each image is 1600x1000 and shows the whole window, laid out as the diagram in STARTUP.md: sequence name, view switch and Export at the top; sequence, engine, keyframes and history on the left; histogram, basic controls and deflicker on the right; playback, curves and the thumbnail strip at the bottom.

## Desktop captures

[TESTED] The right column shows the Compose workspace on the arm64 coordinator Mac, macOS 27.2, JDK 21.0.13.1 and Compose Desktop 1.8.2. The approval above applies only to the mock-ups. The fake engine generated all gradients and the test invented the metadata and engine versions. Frame 3 is current and frames 1–3 are selected. See the [acceptance run](../results/milestone-3.md) for reproduction steps.

| View | Approved mock-up [DESIGN] | Desktop [TESTED] |
| --- | --- | --- |
| Frame | ![Frame design](mockup-frame.png) | ![Frame workspace](desktop-frame.png) |
| Grid | ![Grid design](mockup-grid.png) | ![Grid workspace](desktop-grid.png) |
| Compare | ![Compare design](mockup-compare.png) | ![Compare workspace](desktop-compare.png) |

## Frame
![Frame view](mockup-frame.png)

## Grid
Three frames are selected (blue outline).

![Grid view](mockup-grid.png)

## Compare
![Compare view](mockup-compare.png)

## Panels, curves and strip hidden
The photo gets the whole window apart from the top bar and the playback bar.

![Frame view with panels hidden](mockup-frame-hidden.png)

## Marks on the strip

| Mark | Meaning |
|---|---|
| Yellow diamond | Keyframe |
| Green bar | Exposure step |
| Blue bar | Frames still rendering |
| Red cross | Failed frame |
| White line | Current frame (also drawn on the curves) |

The curves sit in their own strip above the thumbnails and never cover the photo.

## Regenerating
`./gradlew :app:renderMockups` renders the images again into this folder. The code is in `app/src/test/kotlin/.../mockups/` and is not part of the real interface.
