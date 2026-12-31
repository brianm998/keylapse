# Decision 4607: drag renders use the 4x proxy and skip the accuracy check

**[DESIGN]** Changes decision 4531 (8x proxy, only where the accuracy check allows it). The owner decided that drag pictures are temporary and marked "approximate", so they need not pass the check.

- **[TESTED]** Adobe DNG Converter 19.1 (2837), RawTherapee 5.13, Apple M5 Ultra, macOS 27.2, 12-megapixel Sony ILCE-7SM2 frames: for Adobe 8x fails the check at default settings and is slower than 4x (one frame 1.2 s against 0.8 s).
- `EngineQueues.drag` has its own `ProxyInputProvider` over the sequence's `ProxyStore` that allows every control, and asks for `PreviewDetail.QUARTER`. It exists whenever the sequence has a proxy store and a converter, and does not depend on `ProxyAccuracy` having a result. There is no fall back to the full raw: a frame without a 4x proxy behaves as before (the drag only pauses).
- Drag pictures keep their proxy key (the factor is part of it). The normal, Before and Boost queues still ask the gate before choosing a proxy; their keys name the input they chose, so a picture the drag cached is used by them only when the gate itself would pick that same proxy.
- Drag pictures never reach deflicker, Suggest Keyframes or finals. The "approximate" mark and the replacement by the normal preview after release are unchanged.
