package io.github.brianm998.keylapse.corpus.run

import io.github.brianm998.keylapse.core.corpus.CorpusCase
import io.github.brianm998.keylapse.core.corpus.SizeClass
import io.github.brianm998.keylapse.corpus.CorpusSequence
import io.github.brianm998.keylapse.corpus.EngineSettings
import io.github.brianm998.keylapse.video.StreamInfo
import java.nio.file.Path

/** An engine as this machine has it. */
sealed interface EngineAvailability {
    /** [finalBits] is the depth its finals must have here: 16, or 8 for an explicit 8-bit route. [label] names such a route. */
    data class Installed(val version: String, val finalBits: Int, val label: String? = null) : EngineAvailability

    data class Missing(val reason: String) : EngineAvailability
}

/** One render of one case with one engine, for a [CaseRenderer]. [photosDir] and [videoFile] do not exist yet. */
class RenderJob(
    val sequence: CorpusSequence,
    val case: CorpusCase,
    val settings: EngineSettings,
    /** The folder that holds the sequence's frames. It is only read. */
    val framesDir: Path,
    val photosDir: Path,
    /** Null when no video is made. */
    val videoFile: Path?,
    /** An existing empty folder for the render's own working files. */
    val workDir: Path,
    val finalBits: Int,
    /** A render that runs longer than this is stopped. Null: no limit besides the no-progress timeout. */
    val timeLimitSeconds: Double? = null,
)

/** What a render says about itself. It is never believed: the output is checked. */
class RenderReport(val exitCode: Int, val log: List<String>, val notes: List<String> = emptyList())

/** The real render path (the CLI's) or a fake in tests. */
interface CaseRenderer {
    fun availability(engineId: String): EngineAvailability

    fun render(job: RenderJob): RenderReport
}

/** Reads a video with a counting probe (ffprobe), or null when it cannot. */
fun interface VideoInspector {
    fun inspect(file: Path): StreamInfo?
}

/** `label` or `label:first-last`; the label may be the start of the sequence ID (at least 4 characters). */
class CaseSelector(val sequence: String, val range: Pair<Int, Int>?) {
    fun matches(seq: CorpusSequence, case: CorpusCase): Boolean {
        val named = seq.label == sequence || (sequence.length >= 4 && seq.id.startsWith(sequence.lowercase()))
        return named && (range == null || range == (case.start to case.end))
    }

    companion object {
        private val FORM = Regex("""(.+?)(?::(\d+)-(\d+))?""")

        fun parse(text: String): CaseSelector {
            val m = FORM.matchEntire(text.trim()) ?: throw IllegalArgumentException("'$text' is not a case; use LABEL or LABEL:FIRST-LAST")
            val first = m.groupValues[2].toIntOrNull()
            val last = m.groupValues[3].toIntOrNull()
            return CaseSelector(m.groupValues[1], if (first != null && last != null) first to last else null)
        }
    }
}

class RunOptions(
    val selectors: List<CaseSelector> = emptyList(),
    /** An engine ID such as `rawtherapee`; null runs every engine that has settings. */
    val engine: String? = null,
    val size: SizeClass? = null,
    /** Also make and check a video. */
    val video: Boolean = false,
    /** Only the cases of this time group, from their measured times (the guess until there are enough). */
    val group: TimeGroup? = null,
    /** With group LONG: only the one long case whose night it is. Null: every long case. */
    val night: java.time.LocalDate? = null,
)

enum class Status { PASSED, FAILED, SKIPPED }

/** One result. The names are neutral: a label, a frame range and an engine ID; never a path or a photo name. */
class CaseResult(
    val suite: String,
    val name: String,
    val status: Status,
    val seconds: Double,
    /** Why it failed or was skipped. Own wording only. */
    val message: String? = null,
    /** Things worth knowing about a result that is not a failure, such as a different engine version. */
    val notes: List<String> = emptyList(),
)

class RunReport(val results: List<CaseResult>, val warnings: List<String>, val keptFolders: List<Path>) {
    val passed get() = results.count { it.status == Status.PASSED }
    val failed get() = results.count { it.status == Status.FAILED }
    val skipped get() = results.count { it.status == Status.SKIPPED }
}
