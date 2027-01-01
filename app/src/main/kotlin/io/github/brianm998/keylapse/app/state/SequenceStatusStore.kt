package io.github.brianm998.keylapse.app.state

import io.github.brianm998.keylapse.app.thumbs.EngineProgress
import io.github.brianm998.keylapse.core.deflicker.DeflickerState
import io.github.brianm998.keylapse.project.Project
import io.github.brianm998.keylapse.project.RenderEntry
import io.github.brianm998.keylapse.project.RenderFingerprint
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

enum class DeflickerMark { NOT_RUN, DONE, OUT_OF_DATE }

enum class ExportMark { NOT_EXPORTED, EXPORTED, PARTIAL, INCOMPLETE, EDITED }

/**
 * The last known state of one sequence, for the Recent list. It is a copy of the steps of the active engine
 * (see [SequenceSteps]) as they were when the sequence was last open: a run that was going on then is stored as
 * not finished, and the preview count is a count from that time.
 */
@Serializable
data class SequenceSummary(
    val frames: Int,
    val keyframes: Int,
    /** Previews ready when last open; null when not known. */
    val previewsReady: Int? = null,
    val previewsFailed: Int = 0,
    val deflicker: DeflickerMark = DeflickerMark.NOT_RUN,
    val export: ExportMark = ExportMark.NOT_EXPORTED,
    val exportFirst: Int = 0,
    val exportLast: Int = 0,
) {
    /** The short dim line under the name. Finished previews are not mentioned. */
    fun line(): String = listOfNotNull(
        if (frames == 1) "1 frame" else "$frames frames",
        when (keyframes) {
            0 -> "No keyframes"
            1 -> "1 keyframe"
            else -> "$keyframes keyframes"
        },
        previewsReady?.takeIf { it < frames || previewsFailed > 0 }?.let {
            "Previews $it of $frames" + if (previewsFailed > 0) ", $previewsFailed failed" else ""
        },
        when (deflicker) {
            DeflickerMark.NOT_RUN -> "Not deflickered"
            DeflickerMark.DONE -> "Deflickered"
            DeflickerMark.OUT_OF_DATE -> "Deflicker out of date"
        },
        when (export) {
            ExportMark.NOT_EXPORTED -> "Not exported"
            ExportMark.EXPORTED -> "Exported"
            ExportMark.PARTIAL -> "Only frames $exportFirst to $exportLast exported"
            ExportMark.INCOMPLETE -> "Export not finished"
            ExportMark.EDITED -> "Edited since the last export"
        },
    ).joinToString(" · ")

    companion object {
        /**
         * Works the summary out from what is known now. Running deflicker and running exports are not passed on:
         * if the app closes during one, it is stored as not finished. [previous] keeps the preview count while
         * no count is known.
         */
        internal fun of(project: Project, progress: EngineProgress?, record: RenderEntry?, previous: SequenceSummary?): SequenceSummary {
            val frames = project.frames.size
            val keyframes = project.keyframes.byControl.values.flatMap { kf -> kf.frames.map { it.frame } }.toSet().size
            val ready = progress?.ready?.coerceAtMost(frames) ?: previous?.previewsReady?.coerceAtMost(frames)
            val failed = if (progress != null) progress.failed else previous?.previewsFailed ?: 0
            val deflicker = when (project.analysis?.state) {
                null -> DeflickerMark.NOT_RUN
                DeflickerState.CONVERGED, DeflickerState.BEST_EFFORT -> DeflickerMark.DONE
                DeflickerState.STALE -> DeflickerMark.OUT_OF_DATE
            }
            val export = when {
                record == null -> ExportMark.NOT_EXPORTED
                record.fingerprint != RenderFingerprint.of(project, project.engine.id) -> ExportMark.EDITED
                !record.complete -> ExportMark.INCOMPLETE
                record.coversWholeSequence -> ExportMark.EXPORTED
                else -> ExportMark.PARTIAL
            }
            return SequenceSummary(
                frames, keyframes, ready, failed, deflicker, export,
                record?.first ?: 0, record?.last ?: 0,
            )
        }
    }
}

@Serializable
private data class StatusFile(val version: Int = 0, val entries: Map<String, SequenceSummary> = emptyMap())

/**
 * One JSON file, next to the recent list, with a [SequenceSummary] for each project file (keyed by [key]). Written
 * through a temporary file and a rename. A file that cannot be read, or has another version, means no status.
 */
class SequenceStatusStore(private val file: Path) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun load(): Map<String, SequenceSummary> = try {
        val read = json.decodeFromString<StatusFile>(Files.readString(file))
        if (read.version == VERSION) read.entries else emptyMap()
    } catch (_: IOException) {
        emptyMap()
    } catch (_: IllegalArgumentException) {
        emptyMap()
    }

    /** Writes [entries] for the projects in [keep] only. Returns false, leaving the old file, when it fails. */
    fun save(entries: Map<String, SequenceSummary>, keep: Set<String>): Boolean {
        return try {
            val dir = file.toAbsolutePath().parent
            Files.createDirectories(dir)
            val temp = Files.createTempFile(dir, file.fileName.toString(), ".tmp")
            try {
                Files.writeString(temp, json.encodeToString(StatusFile(VERSION, entries.filterKeys { it in keep })))
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(temp)
            }
            true
        } catch (_: IOException) {
            false
        }
    }

    companion object {
        const val VERSION = 1

        fun key(project: Path): String = project.toAbsolutePath().normalize().toString()
    }
}
