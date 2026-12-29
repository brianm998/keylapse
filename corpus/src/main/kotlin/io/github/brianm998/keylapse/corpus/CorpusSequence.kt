package io.github.brianm998.keylapse.corpus

import io.github.brianm998.keylapse.core.BaseLayer
import io.github.brianm998.keylapse.core.DeflickerLayer
import io.github.brianm998.keylapse.core.KeyframeLayer
import io.github.brianm998.keylapse.core.SettingsLayers
import io.github.brianm998.keylapse.core.corpus.CorpusCase
import io.github.brianm998.keylapse.core.corpus.ResolutionClass
import io.github.brianm998.keylapse.core.corpus.SequenceId
import io.github.brianm998.keylapse.core.corpus.SizeClass
import io.github.brianm998.keylapse.core.corpus.keypoints
import io.github.brianm998.keylapse.core.corpus.requireEndKeypoints
import io.github.brianm998.keylapse.core.corpus.requireNeutralLabel
import io.github.brianm998.keylapse.project.EngineRef
import io.github.brianm998.keylapse.project.ExportSettings

/** One frame of a corpus sequence: file name, size in bytes and SHA-256 of the content (lowercase hex). */
data class CorpusFrame(val name: String, val size: Long, val sha256: String)

/** The settings of the whole sequence for one engine at one version. */
data class EngineSettings(
    val engine: EngineRef,
    val base: BaseLayer = BaseLayer(),
    val keyframes: KeyframeLayer = KeyframeLayer(),
    val deflicker: DeflickerLayer = DeflickerLayer(),
    val export: ExportSettings = ExportSettings(),
) {
    /** The layers a case renders with: always the whole sequence's, never cut. */
    fun layers(): SettingsLayers = SettingsLayers(base = base, keyframes = keyframes, deflicker = deflicker)
}

/** Thrown when a corpus description is refused. The message is meant for the user. */
class CorpusFormatException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * A real test sequence, stored once. The ID comes from the content; the label says nothing about place, date or owner.
 * Construction checks every rule and throws [CorpusFormatException].
 */
class CorpusSequence(
    val id: String,
    val label: String,
    val width: Int,
    val height: Int,
    val frames: List<CorpusFrame>,
    val engines: List<EngineSettings>,
    cases: List<CorpusCase> = emptyList(),
) {
    /** The cases; when none are given, the whole sequence is the one default case. */
    val cases: List<CorpusCase>
    val sizeClass: SizeClass
    val resolutionClass: ResolutionClass

    init {
        try {
            require(frames.size >= 2) { "a sequence needs at least 2 frames, has ${frames.size}" }
            for (f in frames) {
                require(f.name.isNotBlank()) { "a frame has no name" }
                require(f.size >= 0) { "frame '${f.name}' has a negative size" }
            }
            val expected = SequenceId.of(frames.map { it.sha256 })
            require(id == expected) { "sequence ID $id does not match the frame hashes (expected $expected)" }
            sizeClass = SizeClass.of(frames.size)
            resolutionClass = ResolutionClass.of(width, height)
            requireNeutralLabel(label, resolutionClass)
            require(engines.isNotEmpty()) { "a sequence needs settings for at least one engine" }
            require(engines.map { it.engine.id }.toSet().size == engines.size) { "two settings entries for one engine" }
            for (e in engines) {
                requireEndKeypoints(e.keyframes, frames.size, "settings for ${e.engine.id} ${e.engine.version}")
            }
            this.cases = cases.ifEmpty { listOf(CorpusCase.wholeSequence(frames.size)) }
            for (c in this.cases) {
                for (e in engines) c.validate(frames.size, keypoints(e.keyframes, frames.size))
            }
        } catch (e: IllegalArgumentException) {
            throw CorpusFormatException("Refused sequence '$label': ${e.message}", e)
        }
    }

    companion object {
        /** Builds a sequence and derives its ID from [frames]. */
        fun create(
            label: String,
            width: Int,
            height: Int,
            frames: List<CorpusFrame>,
            engines: List<EngineSettings>,
            cases: List<CorpusCase> = emptyList(),
        ): CorpusSequence {
            val id = try {
                SequenceId.of(frames.map { it.sha256 })
            } catch (e: IllegalArgumentException) {
                throw CorpusFormatException("Refused sequence '$label': ${e.message}", e)
            }
            return CorpusSequence(id, label, width, height, frames, engines, cases)
        }
    }
}
