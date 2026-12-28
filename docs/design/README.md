# Interface mock-ups

**Owner's approval: pending**

Changes requested by the owner: _none yet_

These are the offscreen mock-ups of the desktop interface, for approval before the interface is built (STARTUP.md, Interface section, decision D14, Milestone 3). Status of everything here: **[DESIGN]**. The data and pictures are invented: the pictures are generated gradients and drawings, not photos.

Each image is 1600x1000 and shows the whole window, laid out as the diagram in STARTUP.md: sequence name, view switch and Export at the top; sequence, engine, keyframes and history on the left; histogram, basic controls and deflicker on the right; playback, curves and the thumbnail strip at the bottom.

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

## Please reply
Approve these mock-ups, or list the changes you want. Nothing in the real interface is built until this field says approved.

## Regenerating
`./gradlew :app:renderMockups` renders the images again into this folder. The code is in `app/src/test/kotlin/.../mockups/` and is not part of the real interface.
