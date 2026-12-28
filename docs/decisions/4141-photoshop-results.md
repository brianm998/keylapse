# Photoshop batch results

[DESIGN] Each batch uses a fresh working directory. The JSON manifest contains one pair of ASCII file URIs per line so ExtendScript can read it without a JSON library or evaluating code. Only the JSX and selected app paths cross the AppleScript argument boundary.

The script closes the result log after each zero-based batch position. A single `OK width height` record and a matching uncompressed three-channel 16-bit TIFF are both required. An error, duplicate or absent record fails that frame. A structural pass leaves `bitsVerified` false. The version and machine checks remain the verifier's responsibility.

Batches default to 25 frames. Three minutes without progress ends the waiting osascript process. Photoshop can still be busy after a timeout, so the bridge never quits it or reuses scratch directories. Automation refusal stops the remaining batches.
