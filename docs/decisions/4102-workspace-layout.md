# Workspace layout preferences [DESIGN]

Keep window preferences independent of projects in `layout.json` under the platform data directory. On normal quit save the last floating bounds, maximized flag, view, preferred sizes in dp, hidden areas and collapsed groups. A missing or invalid file or bounds outside any single connected display restores the centred default, up to 1280 × 840.

The minimum window is 640 × 480. Reserve 320 × 180 dp for the central view after the top and playback bars. Shrink neighbouring areas proportionally to their available slack, then hide areas temporarily if even their minima cannot fit. Growing the window restores the preferred sizes. This keeps a small window from permanently changing the user's arrangement.
