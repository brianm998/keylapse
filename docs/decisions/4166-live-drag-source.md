# Decision 4166: where the live drag picture comes from

**[DESIGN]** While a slider is dragged, the viewer shows an approximation made from the real preview that was on screen when the drag began.

- Real renders come only from `PreviewQueue`. `LivePreview.rest` and its `render` parameter are not used by the app, so no second render path or cache write exists.
- The approximation is the CPU one (`CpuApproximation`). The GPU `ExposureShader` is not drawn yet.
- The real preview is decoded from the queue's cache file at drag start, off the UI thread. If the frame has no ready preview, the queue's picture stays and no approximation is shown.
- On release the approximation stays, still marked, until the queue reports a ready preview for the frame that is a different file from the one at drag start. Then the viewer shows the queue's picture. A frame change ends the drag at once.
- Approximate pictures are held in `Viewer.live` only. They never reach the cache, deflicker or final renders.
