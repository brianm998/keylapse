# Deflicker measurements in project schema 4

[DESIGN] Save the before and retained after measurements in EV alongside the target, skipped frame numbers, pass count and remaining RMS error. This keeps the graph consistent with the offsets through undo, redo and reopen. A changed smoothing window previews a new target from the saved baseline. Running again commits the controls and measurements together. The desktop slider defaults to 15 frames and covers 1 through 101, extending to accommodate larger saved windows.

New rectangles use fractions of the picture from the top left. Convert them to pixels at decode time, rounding the outer boundaries outwards. Schema 3 has no picture dimensions for its pixel rectangles, so keep their original units until the user draws a replacement or resets to the whole frame. Old projects lack measured curves and need another run to populate them. The schema number changes because older readers reject unknown fields.
