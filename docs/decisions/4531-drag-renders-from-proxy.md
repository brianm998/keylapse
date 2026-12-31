# Decision 4531: real renders from the 8x proxy during a slider drag

**[DESIGN]** Changes decision 4166, which said a drag has only an approximation. Its rule stays: real renders come only from `PreviewQueue`; there is no second render path.

- While a slider is dragged on a frame that has an 8x proxy usable for the dragged control values, the viewer asks for that frame through `DragRenders`, which feeds one extra `PreviewQueue` per engine (`EngineQueues.drag`: 8x detail, one render at a time, no fall back to the original). A picture that was not rendered from the proxy is dropped.
- One render runs at a time. A request that arrives meanwhile does not cancel it; only the newest waiting one is kept. The running render is shown when it finishes, then the newest value is rendered. Cancelling on every step would mean a fast drag never shows a real picture.
- From drag start to release the queues of the active engine keep their jobs (the edits of the drag are not recomputed) and are held, so only the current frame may render. On release the final settings are handed over once and normal work goes on.
- Between real pictures the estimate (exposure, temperature, tint) is made from the newest real picture of the drag and its settings. Other sliders show the newest real picture. Both are marked "approximate". "waiting" lasts only until the first real picture of the drag.
- On release the last picture stays until the normal draft or full preview for the final settings is ready, as in 4166. A drag that ends on the settings it began with ends at once.
- Boost: the drag renders the boosted settings, so colours do not change on release. A boosted real picture is not boosted again by the estimate.
- Drag pictures stay in the preview cache under their own key (the proxy input is part of the key). They are not in the statuses the viewer, deflicker or finals read.
- A frame that has no 8x proxy for the dragged settings (no proxy yet, accuracy check not passed, a control that failed it) behaves as in 4166. Always at 8x, even when the normal drafts use 4x: speed is what the drag needs.
