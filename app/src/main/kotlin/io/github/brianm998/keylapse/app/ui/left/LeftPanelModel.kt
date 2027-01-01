package io.github.brianm998.keylapse.app.ui.left

import io.github.brianm998.keylapse.app.state.EngineStatus
import io.github.brianm998.keylapse.app.state.History
import io.github.brianm998.keylapse.app.state.IssueGroup
import io.github.brianm998.keylapse.app.state.IssueText
import io.github.brianm998.keylapse.app.state.OpenSequence
import io.github.brianm998.keylapse.app.state.SequenceDetails
import io.github.brianm998.keylapse.app.state.SourceReport
import io.github.brianm998.keylapse.core.FrameInfo
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.math.roundToLong

data class KeyframeRow(val frame: Int, val controls: String, val isCurrent: Boolean, val unreviewed: Boolean = false)

data class HistoryRow(val index: Int, val label: String, val isCurrent: Boolean, val isUndone: Boolean)

/** Everything the left panel shows, as plain data. [build] makes it from the app's state; the panel only draws it. */
data class LeftPanelModel(
    /** Label and value pairs; empty when no sequence is open. */
    val sequence: List<Pair<String, String>>,
    /** What is wrong with the files, in plain words. */
    val issues: List<IssueGroup>,
    /** What differs from the source folder since the project was saved. */
    val sourceNotes: List<String>,
    val engine: EngineStatus,
    val keyframes: List<KeyframeRow>,
    val history: List<HistoryRow>,
    /** Metadata of the current frame. */
    val metadata: List<Pair<String, String>>,
    val hasSequence: Boolean,
    /** How many of the active engine's keyframe frames are not reviewed yet. */
    val unreviewedCount: Int = 0,
    /** The open project, for the Steps group; null when no sequence is open. */
    val project: io.github.brianm998.keylapse.project.Project? = null,
) {
    /** "9 of 12 to review", or null when nothing is left to review (a project that never switched engine). */
    val reviewSummary: String? get() = if (unreviewedCount > 0) "$unreviewedCount of ${keyframes.size} to review" else null

    companion object {
        private const val NONE = "—"
        private val TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC)

        fun build(
            sequence: OpenSequence?,
            details: SequenceDetails?,
            report: SourceReport?,
            engine: EngineStatus,
            history: History?,
            currentFrame: Int,
        ): LeftPanelModel {
            if (sequence == null) {
                return LeftPanelModel(emptyList(), emptyList(), emptyList(), engine, emptyList(), emptyList(), emptyList(), false)
            }
            val project = sequence.project
            val infos = project.frames.mapNotNull { details?.infos?.get(it.name) }
            val keyframes = project.keyframes.byControl.values
                .flatMap { kf -> kf.frames.map { it.frame to kf.control.id } }
                .groupBy({ it.first }, { it.second })
                .toSortedMap()
                .map { (frame, controls) -> KeyframeRow(frame, controls.sorted().joinToString(", "), frame == currentFrame, frame in project.unreviewed) }
            val rows = history?.let { h ->
                h.labels.mapIndexed { i, label -> HistoryRow(i, label, i == h.position, i > h.position) }
            }.orEmpty()
            val current = project.frames.getOrNull(currentFrame - 1)?.let { details?.infos?.get(it.name) }
            return LeftPanelModel(
                sequence = sequenceRows(sequence, infos, details),
                issues = IssueText.explain(details?.issues.orEmpty()),
                sourceNotes = report?.sentences(project.sourceFolder).orEmpty(),
                engine = engine,
                keyframes = keyframes,
                history = rows,
                metadata = metadataRows(project.frames.getOrNull(currentFrame - 1)?.name, current),
                hasSequence = true,
                unreviewedCount = keyframes.count { it.unreviewed },
                project = project,
            )
        }

        private fun sequenceRows(sequence: OpenSequence, infos: List<FrameInfo>, details: SequenceDetails?): List<Pair<String, String>> {
            val project = sequence.project
            val rows = ArrayList<Pair<String, String>>()
            rows += "Folder" to project.sourceFolder
            rows += "Frames" to sequence.frameCount.toString()
            if (details == null || infos.isEmpty()) return rows
            val cameras = infos.mapNotNull { it.camera }.distinct()
            rows += "Camera" to when {
                cameras.isEmpty() -> NONE
                cameras.size == 1 -> cameras[0]
                else -> "${cameras.size} cameras: " + cameras.joinToString(", ")
            }
            val sizes = infos.mapNotNull { f -> if (f.width != null && f.height != null) "${f.width}x${f.height}" else null }.distinct()
            rows += "Size" to when {
                sizes.isEmpty() -> NONE
                sizes.size == 1 -> sizes[0]
                else -> "${sizes.size} sizes: " + sizes.joinToString(", ")
            }
            val times = infos.mapNotNull { it.captureTime }
            if (times.isNotEmpty()) {
                rows += "First frame" to TIME.format(times.min())
                rows += "Last frame" to TIME.format(times.max())
                interval(times)?.let { rows += "Interval" to it }
            }
            return rows
        }

        /** The middle gap between neighbouring frames, so one long pause does not hide the usual interval. */
        private fun interval(times: List<Instant>): String? {
            if (times.size < 2) return null
            val gaps = times.sorted().zipWithNext { a, b -> b.toEpochMilli() - a.toEpochMilli() }.sorted()
            val middle = gaps[gaps.size / 2] / 1000.0
            return if (middle >= 10) "${middle.roundToLong()} s" else "%.1f s".format(middle)
        }

        private fun metadataRows(name: String?, info: FrameInfo?): List<Pair<String, String>> {
            if (name == null) return emptyList()
            if (info == null) return listOf("File" to name)
            return listOf(
                "File" to name,
                "Captured" to (info.captureTime?.let(TIME::format) ?: NONE),
                "ISO" to (info.iso?.toString() ?: NONE),
                "Shutter" to (info.shutterSeconds?.let(::shutter) ?: NONE),
                "Aperture" to (info.aperture?.let { "f/" + trim(it) } ?: NONE),
            )
        }

        internal fun shutter(seconds: Double): String =
            if (seconds > 0 && seconds < 0.95) "1/${(1 / seconds).roundToLong()} s" else trim(seconds) + " s"

        private fun trim(v: Double) = if (v == Math.rint(v)) v.toLong().toString() else "%.1f".format(v)
    }
}
