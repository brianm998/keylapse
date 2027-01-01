package io.github.brianm998.keylapse.app.state

import io.github.brianm998.keylapse.app.thumbs.EngineProgress
import io.github.brianm998.keylapse.core.deflicker.DeflickerState
import io.github.brianm998.keylapse.project.Project
import io.github.brianm998.keylapse.project.RenderEntry
import io.github.brianm998.keylapse.project.RenderFingerprint
import io.github.brianm998.keylapse.render.deflicker.DeflickerStage

enum class StepKind(val title: String) { Keyframes("Keyframes"), Preview("Preview"), Deflicker("Deflicker"), Export("Export") }

/** [symbol] goes with the colour, so the state never rests on colour alone; [word] is for screen readers. */
enum class StepState(val symbol: String, val word: String) {
    NotStarted("○", "not started"),
    Working("◐", "in progress"),
    Done("✓", "done"),
    NeedsAttention("!", "needs attention"),
}

data class Step(val kind: StepKind, val state: StepState, val text: String) {
    /** What a screen reader says for the row. */
    val description: String get() = "${kind.title}, ${state.word}: $text"
}

/**
 * The four steps of the active engine, derived from the project and what runs now. Nothing here is stored: an edit,
 * an undo or an engine switch changes the steps because the inputs change.
 */
internal object SequenceSteps {
    fun derive(
        project: Project,
        progress: EngineProgress?,
        deflicker: DeflickerControls,
        record: RenderEntry?,
        export: ExportRun,
        secondsLeft: Long? = null,
    ): List<Step> = listOf(
        keyframes(project),
        preview(project, progress, secondsLeft),
        deflicker(project, deflicker),
        export(project, record, export),
    )

    internal fun keyframes(project: Project): Step {
        val frames = project.keyframes.byControl.values.flatMap { kf -> kf.frames.map { it.frame } }.toSet()
        if (frames.isEmpty()) return Step(StepKind.Keyframes, StepState.NotStarted, "None set")
        val review = frames.count { it in project.unreviewed }
        return Step(StepKind.Keyframes, StepState.Done, "${frames.size} set" + if (review > 0) ", $review to review" else "")
    }

    internal fun preview(project: Project, progress: EngineProgress?, secondsLeft: Long?): Step {
        val total = project.frames.size
        if (progress == null) return Step(StepKind.Preview, StepState.Working, "Starting")
        progress.unavailable?.let { return Step(StepKind.Preview, StepState.NeedsAttention, "Engine unavailable: $it") }
        if (progress.failed > 0) {
            val failed = if (progress.failed == 1) "1 frame failed" else "${progress.failed} frames failed"
            return Step(StepKind.Preview, StepState.NeedsAttention, "$failed, ${progress.ready} of $total ready")
        }
        if (total > 0 && progress.ready >= total) return Step(StepKind.Preview, StepState.Done, "All $total ready")
        val left = secondsLeft?.let { ", " + timeLeft(it) }.orEmpty()
        return Step(StepKind.Preview, StepState.Working, "${progress.ready} of $total$left")
    }

    internal fun deflicker(project: Project, controls: DeflickerControls): Step {
        controls.progress?.let {
            return Step(StepKind.Deflicker, StepState.Working, when (it.stage) {
                DeflickerStage.MEASURE -> "Measuring"
                DeflickerStage.RESPONSE -> "Testing the response"
                DeflickerStage.PASS -> "Pass ${it.pass} of at most $DEFLICKER_MAX_PASSES"
            })
        }
        val result = project.analysis ?: return Step(StepKind.Deflicker, StepState.NotStarted, "Not run")
        return when (result.state) {
            DeflickerState.CONVERGED -> Step(StepKind.Deflicker, StepState.Done, "Converged")
            DeflickerState.BEST_EFFORT -> Step(StepKind.Deflicker, StepState.Done, "Best correction kept")
            DeflickerState.STALE -> Step(StepKind.Deflicker, StepState.NeedsAttention, "Out of date")
        }
    }

    internal fun export(project: Project, record: RenderEntry?, run: ExportRun): Step {
        val id = project.engine.id
        when (run) {
            is ExportRun.Checking -> return Step(StepKind.Export, StepState.Working, "Checking")
            is ExportRun.Running -> if (run.engine == null || run.engine == id) {
                return Step(StepKind.Export, StepState.Working, "${run.done} of ${run.total} frames")
            }
            else -> {}
        }
        if (record == null) return Step(StepKind.Export, StepState.NotStarted, "Not exported")
        if (record.fingerprint != RenderFingerprint.of(project, id)) {
            return Step(StepKind.Export, StepState.NeedsAttention, "Edited since the last export")
        }
        val range = "frames ${record.first} to ${record.last}"
        return when {
            !record.complete -> Step(StepKind.Export, StepState.NeedsAttention, "Incomplete, $range")
            record.coversWholeSequence -> Step(StepKind.Export, StepState.Done, "Exported")
            else -> Step(StepKind.Export, StepState.Done, "Only $range exported")
        }
    }

    internal fun timeLeft(seconds: Long): String = when {
        seconds < 45 -> "less than a minute left"
        else -> "about ${(seconds + 30) / 60} min left"
    }
}

/**
 * How long the Preview step still needs, from the recent rate of finished frames. The time is an argument so that
 * tests control it. Frames that finish much faster than an engine can render (cache hits) are not counted.
 */
class PreviewEstimate(
    private val windowMs: Long = 60_000,
    private val minFrames: Int = 5,
    private val minSpanMs: Long = 3_000,
    /** Above this many frames a second a step is a burst of cache hits. */
    private val maxRate: Double = 20.0,
) {
    private val points = ArrayDeque<Pair<Long, Int>>()
    private var lastTime = -1L
    private var lastReady = 0

    /**
     * Call on every change of the counts. [waiting] is what is still to do; a pause in work ([waiting] of 0) or
     * [held] rendering (playback, a slider drag) restarts the baseline so that idle time does not slow the rate.
     */
    @Synchronized
    fun observe(nowMs: Long, ready: Int, waiting: Int, held: Boolean) {
        if (ready < lastReady) points.clear()
        if (held || waiting <= 0 || lastTime < 0) {
            if (held || waiting <= 0) points.clear()
            lastTime = nowMs
            lastReady = ready
            return
        }
        val delta = ready - lastReady
        val elapsed = nowMs - lastTime
        if (delta > 0) {
            val real = elapsed > 0 && delta * 1000.0 / elapsed <= maxRate
            if (real) points.addLast(nowMs to delta)
        }
        lastTime = nowMs
        lastReady = ready
        while (points.isNotEmpty() && nowMs - points.first().first > windowMs) points.removeFirst()
    }

    /** Seconds until [remaining] frames are done, or null until enough real renders were seen, or while [held]. */
    @Synchronized
    fun secondsLeft(remaining: Int, held: Boolean): Long? {
        if (held || remaining <= 0 || points.size < 2) return null
        val span = points.last().first - points.first().first
        // The first point only marks where the counting starts.
        val frames = points.drop(1).sumOf { it.second }
        if (frames < minFrames || span < minSpanMs) return null
        return Math.round(remaining * span / 1000.0 / frames)
    }
}
