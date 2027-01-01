package io.github.brianm998.keylapse.render

import java.nio.file.Path

data class MissingFrame(val index: Int, val source: Path, val reason: String)

/** The stages of an export, in the order they are announced. A render uses only some of them. */
enum class RenderStage { DEVELOP, ENCODE, SAVE_PHOTOS, JOIN, COMPRESS }

sealed interface RenderEvent {
    data class Started(val directory: Path, val frames: Int, val requiredBytes: Long) : RenderEvent

    /** Sent once, right after [Started]: the stages this render will use, in order. */
    data class StagesPlanned(val stages: List<RenderStage>) : RenderEvent

    /**
     * How far [stage] is. [total] is null when there is no count (joining and compressing while they run).
     * Joining and compressing are announced with done 0 before their work starts and with done = total when finished.
     */
    data class StageProgress(val stage: RenderStage, val done: Int, val total: Int?) : RenderEvent

    /**
     * [stage] has all its frames (or, for joining, its work is done) and its output is now being checked. Sent after the
     * last count of compressing and after the join ran; the stage's final [StageProgress] follows when the check passed.
     */
    data class StageChecking(val stage: RenderStage) : RenderEvent
    data class Retrying(val source: Path, val reason: String) : RenderEvent
    data class Skipped(val frame: MissingFrame) : RenderEvent
    data class SegmentReady(val file: Path, val frames: Int) : RenderEvent
    /** A chunk of photos was saved in a render that makes no video (with a video, [SegmentReady] marks the chunk). */
    data class PhotosReady(val frames: Int) : RenderEvent

    /** [file] is the video, null when only photos are saved; [photos] is the finished photo folder, null without photos. */
    data class Complete(val file: Path?, val photos: Path? = null) : RenderEvent

    /**
     * [file] is null when no frames survived or no video is made. Partial movies stay in the run directory.
     * [photos] is the unfinished photo folder, which keeps its temporary name because the set is incomplete.
     */
    data class Incomplete(val file: Path?, val missing: List<MissingFrame>, val photos: Path? = null) : RenderEvent

    /** The journal of an earlier render was used: [chunks] chunks with [frames] frames are already done. */
    data class Resumed(val chunks: Int, val frames: Int) : RenderEvent

    /** An earlier render's work is not (all) reused, for [reason]. */
    data class Restarting(val reason: String) : RenderEvent

    /** The earlier render was made from other inputs. Nothing was changed; start again to discard it. */
    data class ResumeRefused(val differences: List<String>) : RenderEvent
    data class Failed(val reason: String) : RenderEvent
}
