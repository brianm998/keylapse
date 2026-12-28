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
    data class Failed(val reason: String) : RenderEvent
}
