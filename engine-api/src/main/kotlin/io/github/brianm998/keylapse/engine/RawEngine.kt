package io.github.brianm998.keylapse.engine

import io.github.brianm998.keylapse.core.SettingValue
import kotlinx.coroutines.flow.Flow
import java.nio.file.Path

/** What detection found for an engine on this machine. */
sealed interface Detection {
    data object NotInstalled : Detection
    data class Installed(val version: String, val path: Path) : Detection
    data class Broken(val reason: String) : Detection
}

/** Whether an engine can open a sample raw file. */
sealed interface OpenResult {
    data object Ok : OpenResult
    data class Unsupported(val reason: String) : OpenResult
}

/** One frame to render: the source, its position in the sequence and its resolved settings by engine key. */
data class FrameJob(val source: Path, val index: Int, val settings: Map<String, SettingValue>)

sealed interface FrameResult {
    val index: Int

    /** [bitsVerified] is the engine's own claim; the output checks decide whether to believe it. */
    data class Ok(
        override val index: Int,
        val file: Path,
        val bitsVerified: Boolean,
        /** Shown to the user with the frame, e.g. "8-bit final". Null for the engine's normal output. */
        val label: String? = null,
    ) : FrameResult

    data class Failed(override val index: Int, val reason: String, val retryable: Boolean) : FrameResult
}

/** A fast, rough rendering for live slider feedback, working on linear RGB triples. */
fun interface ApproximatePreview {
    fun adjust(rgb: FloatArray, settings: Map<String, SettingValue>): FloatArray
}

interface RawEngine {
    /** "adobe", "rawtherapee", ... */
    val id: String

    suspend fun detect(): Detection

    /** The controls that are exposed: for an engine version, only those that passed the slider check. */
    fun controls(version: String): List<ControlSpec>

    /** Every control the engine can write, proven or not; used only by the slider check. */
    fun candidateControls(version: String): List<ControlSpec> = controls(version)

    suspend fun canOpen(sample: Path): OpenResult

    /** Renders previews no larger than [longEdge] pixels on the long side; one result per job. */
    suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult>

    /** Renders full-size 16-bit TIFFs; one result per job. */
    suspend fun renderFinals(jobs: List<FrameJob>): Flow<FrameResult>

    /** For live sliders; null when the engine has none. */
    fun approximatePreview(): ApproximatePreview? = null
}
