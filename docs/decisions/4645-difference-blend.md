# Decision 4645: slider steps change the sharp picture by a proxy difference

During a drag inside a ladder the picture is `sharp + blend(rungs) - proxy at the starting value`, drawn by a shader from pictures uploaded once; the proxy alone is softer than the preview it replaces. [DESIGN]

- Near clipping (sharp above 0.90 or below 0.06) the result moves towards the plain blend, weighted by `smoothstep(0, 0.03, |change|)`, so zero change returns the sharp picture exactly.
- The plain blend is used when the picture on screen was a draft, with Boost, or when the starting value is outside the ladder.
- The CPU twin is the reference for tests and for machines where the shader cannot be compiled.
- The owner's measurement (2026-12-30, Adobe DNG Converter 19.1, RawTherapee 5.13, Apple M5 Ultra, macOS 27.2): mean error 0.8 to 2.8 with this change, 0.7 to 4.8 with the enlarged proxy alone. [TESTED] by the owner; the thresholds above are [UNTESTED] against real frames.
