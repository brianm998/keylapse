# 4369: test corpus format

**Decision [DESIGN].** A sequence is stored once, identified by SHA-256 over its ordered frame hashes. A case is a frame range between two keypoints and renders with the settings of the whole sequence; keyframes are never cut or renumbered.

- Why: the same photos must give the same ID from any folder, and interpolation depends on neighbouring keyframes.
- Real raws stay in the local corpus and a private repository (D16, extends D12).
- Thresholds for size class (100, 500 frames) and resolution class (18, 33 MP) were chosen in task 4700; revisit when real sequences do not fit.
