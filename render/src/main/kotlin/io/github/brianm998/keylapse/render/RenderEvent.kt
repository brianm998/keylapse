package io.github.brianm998.keylapse.render

import java.nio.file.Path

data class MissingFrame(val index: Int, val source: Path, val reason: String)

sealed interface RenderEvent {
    data class Started(val directory: Path, val frames: Int, val requiredBytes: Long) : RenderEvent
    data class Retrying(val source: Path, val reason: String) : RenderEvent
    data class Skipped(val frame: MissingFrame) : RenderEvent
    data class SegmentReady(val file: Path, val frames: Int) : RenderEvent
    data class Complete(val file: Path) : RenderEvent

    /** [file] is null when no frames survived. Partial movies stay in the run directory. */
    data class Incomplete(val file: Path?, val missing: List<MissingFrame>) : RenderEvent

    /** The journal of an earlier render was used: [chunks] chunks with [frames] frames are already done. */
    data class Resumed(val chunks: Int, val frames: Int) : RenderEvent

    /** An earlier render's work is not (all) reused, for [reason]. */
    data class Restarting(val reason: String) : RenderEvent

    /** The earlier render was made from other inputs. Nothing was changed; start again to discard it. */
    data class ResumeRefused(val differences: List<String>) : RenderEvent
    data class Failed(val reason: String) : RenderEvent
}
