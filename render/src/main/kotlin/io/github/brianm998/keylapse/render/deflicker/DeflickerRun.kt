package io.github.brianm998.keylapse.render.deflicker

import io.github.brianm998.keylapse.core.DeflickerLayer
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.deflicker.Area
import io.github.brianm998.keylapse.core.deflicker.DeflickerAnalysis
import io.github.brianm998.keylapse.core.deflicker.DeflickerState
import io.github.brianm998.keylapse.core.deflicker.estimateGain
import io.github.brianm998.keylapse.core.deflicker.summarizeFlicker
import io.github.brianm998.keylapse.core.deflicker.Smoothing
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.render.preview.BatchPolicy
import io.github.brianm998.keylapse.render.preview.PreviewCache
import io.github.brianm998.keylapse.render.preview.PreviewDetail
import io.github.brianm998.keylapse.render.preview.ProxyRunFailed
import io.github.brianm998.keylapse.render.preview.RunInputs
import io.github.brianm998.keylapse.render.preview.RunProxies
import io.github.brianm998.keylapse.render.preview.PreviewQueue
import io.github.brianm998.keylapse.core.deflicker.RelativeArea
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt

data class DeflickerOptions(val smoothing: Smoothing = Smoothing.DEFAULT, val area: Area? = null, val tolerance: Double = 0.01, val reference: RelativeArea? = null, val frameLimit: Double = 0.02) {
    init {
        require(area == null || reference == null)
        require(tolerance.isFinite() && tolerance > 0)
        require(frameLimit.isFinite() && frameLimit > 0)
    }
}

sealed interface DeflickerEvent {
    data class Pass(val number: Int, val rms: Double?) : DeflickerEvent

    /**
     * Frames done of the [total] of the current stage, sent when a stage starts (0 done) and after each batch of 12.
     * [pass] is the pass number during [DeflickerStage.PASS] and 0 otherwise. A run that starts again on full raws
     * sends a new [DeflickerStage.MEASURE] with 0 done.
     */
    data class Frames(val stage: DeflickerStage, val pass: Int, val done: Int, val total: Int) : DeflickerEvent

    data class Finished(val result: DeflickerResult) : DeflickerEvent
}

/** Measuring before correction, testing the response to exposure, then the correction passes. */
enum class DeflickerStage { MEASURE, RESPONSE, PASS }

data class DeflickerResult(
    val layer: DeflickerLayer,
    val analysis: DeflickerAnalysis,
    val passes: Int,
    val gain: Double,
    val rms: Double?,
    val skipped: Map<Int, String>,
    val clamped: Set<Int>,
    /** Usable frames still further than [DeflickerOptions.frameLimit] from their target. */
    val overLimit: Set<Int> = emptySet(),
)

/** [baseline] contains engine jobs resolved without deflicker. Only publish the returned layer on success. */
class DeflickerRun(
    private val engine: RawEngine,
    private val version: String,
    private val cache: PreviewCache,
    private val edge: Int = 640,
    /** Measure from proxies when every frame can have one; null (the command line) always uses full raws. */
    private val proxies: RunProxies? = null,
) {
    private val exposure = engine.controls(version).single { it.shared == SharedControl.EXPOSURE }

    fun events(baseline: List<FrameJob>, previous: DeflickerLayer, options: DeflickerOptions): Flow<DeflickerEvent> =
        channelFlow {
            val result = run(baseline, previous, options, { send(it) }, { send(it) })
            send(DeflickerEvent.Finished(result))
        }

    suspend fun run(
        baseline: List<FrameJob>,
        previous: DeflickerLayer = DeflickerLayer(),
        options: DeflickerOptions = DeflickerOptions(),
        progress: suspend (DeflickerEvent.Pass) -> Unit = {},
        frames: suspend (DeflickerEvent.Frames) -> Unit = {},
    ): DeflickerResult {
        require(baseline.isNotEmpty() && baseline.zipWithNext().all { (a, b) -> b.index == a.index + 1 })
        // One run, one kind of source: if proxies fail at any point the whole run starts again on full raws.
        val detail = proxies?.prepare(baseline, edge)
        if (proxies != null && detail != null) {
            try {
                return attempt(baseline, previous, options, progress, frames, RunInputs(proxies.provider, detail))
            } catch (_: ProxyRunFailed) {
            }
        }
        return attempt(baseline, previous, options, progress, frames, null)
    }

    private suspend fun attempt(
        baseline: List<FrameJob>,
        previous: DeflickerLayer,
        options: DeflickerOptions,
        progress: suspend (DeflickerEvent.Pass) -> Unit,
        report: suspend (DeflickerEvent.Frames) -> Unit,
        source: RunInputs?,
    ): DeflickerResult = withContext(Dispatchers.IO) {
        val queue = PreviewQueue(
            this, engine, version, cache, edge, maxParallel = 1, batches = BatchPolicy(userBatch = 12),
            inputs = source, detail = source?.detail ?: PreviewDetail.FULL, fallbackToOriginal = source == null,
        )
        try {
            val measure = PreviewMeasure(queue, edge, options, source)
            fun stage(stage: DeflickerStage, pass: Int = 0): suspend (Int, Int) -> Unit =
                { done, total -> report(DeflickerEvent.Frames(stage, pass, done, total)) }
            val frames = baseline.associateBy { it.index }
            val skipped = mutableMapOf<Int, String>()
            val clamped = mutableSetOf<Int>()
            val firstRows = mutableMapOf<Int, DoubleArray>()
            val first = measure.read(baseline, skipped, stage(DeflickerStage.MEASURE), firstRows)
            val curve = options.smoothing.target(DoubleArray(baseline.size) { first[baseline[it].index] ?: Double.NaN })
            val target = first.keys.associateWith { curve[it - baseline.first().index] }
            val active = first.keys.sorted().toMutableList()
            val best = first.toMutableMap()
            val bestRows = firstRows.toMutableMap()
            val offsets = mutableMapOf<Int, Double>()
            val stalled = mutableSetOf<Int>()
            var gain = 1.0
            var passes = 0
            val probed = probeResponses(active, frames, first, measure, skipped, stage(DeflickerStage.RESPONSE))
            for ((index, response) in probed) {
                if (!(response >= MIN_RESPONSE)) {
                    skipped.putIfAbsent(index, "preview does not respond to exposure (response %.2f per EV at +/-%.1f EV)".format(response, PROBE_STEP))
                }
            }
            active.removeAll(skipped.keys)
            val accepted = probed.filterKeys { it in active }
            if (accepted.isNotEmpty()) {
                val values = accepted.values.toDoubleArray()
                gain = estimateGain(DoubleArray(values.size), DoubleArray(values.size) { values[it] * PROBE_STEP }, PROBE_STEP)
            }
            var rms: Double? = null
            // Each frame's own response (measured EV per EV of exposure): the probe first, then its last two measurements.
            val gains = accepted.mapValues { it.value.coerceIn(GAIN_MIN, GAIN_MAX) }.toMutableMap()
            val fails = mutableMapOf<Int, Int>()
            val finished = mutableSetOf<Int>()
            fun error(index: Int) = target.getValue(index) - best.getValue(index)
            fun rmsOf(frames: List<Int>) = sqrt(frames.sumOf { error(it) * error(it) } / frames.size)
            while (active.isNotEmpty()) {
                ensureActive()
                rms = rmsOf(active)
                // Frames that cannot improve (clamped, unresponsive, given up) do not keep the others going.
                val live = active.filter { it !in finished }
                if (live.isEmpty() || passes == MAX_PASSES) break
                val over = live.filter { abs(error(it)) > options.frameLimit }
                val meetsRms = rmsOf(live) < options.tolerance
                if (meetsRms && over.isEmpty()) break
                // Once the RMS is met, only frames over the per-frame limit are rendered again.
                val selected = (if (meetsRms) over else live).toSet()

                val candidates = mutableMapOf<Int, Double>()
                val atLimit = mutableSetOf<Int>()
                val jobs = active.mapNotNull { index ->
                    if (index !in selected || index in finished) return@mapNotNull null
                    val err = error(index)
                    if (abs(err) < NOISE) return@mapNotNull null
                    val job = frames.getValue(index)
                    val base = exposureOf(job)
                    val current = offsets[index] ?: 0.0
                    // After a failed try, start again from the best value with half the step (a quarter after two).
                    val step = err / (gains[index] ?: gain).coerceIn(GAIN_MIN, GAIN_MAX) * 0.5.pow(fails[index] ?: 0)
                    val requested = base + current + step
                    val used = requested.coerceIn(exposure.min, exposure.max)
                    if (used != requested) {
                        clamped += index
                        atLimit += index
                    }
                    if (abs(used - (base + current)) < 1e-12) {
                        finished += index
                        return@mapNotNull null
                    }
                    candidates[index] = used - base
                    withExposure(job, used)
                }
                if (jobs.isEmpty()) break
                passes++
                progress(DeflickerEvent.Pass(passes, rms))
                val rows = mutableMapOf<Int, DoubleArray>()
                val results = measure.read(jobs, skipped, stage(DeflickerStage.PASS, passes), rows)
                for ((index, value) in results) {
                    val before = abs(error(index))
                    val from = offsets[index] ?: 0.0
                    val moved = candidates.getValue(index) - from
                    if (abs(moved) > 1e-3) {
                        val response = (value - best.getValue(index)) / moved
                        if (response.isFinite() && response > 0) gains[index] = response.coerceIn(GAIN_MIN, GAIN_MAX)
                    }
                    if (abs(target.getValue(index) - value) < before) {
                        best[index] = value
                        rows[index]?.let { bestRows[index] = it }
                        offsets[index] = candidates.getValue(index)
                        fails[index] = 0
                    } else {
                        val n = (fails[index] ?: 0) + 1
                        fails[index] = n
                        if (n >= MAX_FAILS) finished += index
                    }
                    // A frame at the exposure limit cannot go further.
                    if (index in atLimit) finished += index
                }
                active.removeAll(skipped.keys)
                if (active.isEmpty()) rms = null
            }
            val overLimit = active.filter { abs(error(it)) > options.frameLimit }.toSet()
            ensureActive()
            val state = if (rms != null && rms < options.tolerance && overLimit.isEmpty()) DeflickerState.CONVERGED else DeflickerState.BEST_EFFORT
            val kept = previous.offsets.toMutableMap()
            for (index in active) {
                kept.remove(index)
                offsets[index]?.let { kept[index] = it }
            }
            DeflickerResult(
                DeflickerLayer(kept),
                DeflickerAnalysis(
                    target, options.smoothing, options.area, state, options.reference,
                    first, best - skipped.keys, skipped.keys.toSet(), passes, rms,
                    summarizeFlicker(firstRows - skipped.keys, bestRows - skipped.keys, skipped.size),
                ),
                passes, gain, rms, skipped, clamped, overLimit,
            )
        } finally {
            coroutineContext.cancelChildren()
        }
    }

    private fun exposureOf(job: FrameJob) =
        (job.settings[exposure.key] as? SettingValue.Numeric)?.value ?: exposure.default

    private fun withExposure(job: FrameJob, ev: Double) =
        job.copy(settings = job.settings + (exposure.key to SettingValue.Numeric(ev)))

    /** Response per EV of each frame's preview to a [PROBE_STEP] exposure change. NaN when the probe failed. */
    private suspend fun probeResponses(
        active: List<Int>,
        frames: Map<Int, FrameJob>,
        first: Map<Int, Double>,
        measure: PreviewMeasure,
        skipped: MutableMap<Int, String>,
        report: suspend (Int, Int) -> Unit,
    ): Map<Int, Double> {
        val signs = active.associateWith { if (exposureOf(frames.getValue(it)) + PROBE_STEP <= exposure.max) 1 else -1 }
        val probes = active.map {
            val job = frames.getValue(it)
            withExposure(job, exposureOf(job) + signs.getValue(it) * PROBE_STEP)
        }
        val shifted = measure.read(probes, skipped, report)
        return active.filter { it !in skipped }.associateWith {
            ((shifted[it] ?: Double.NaN) - first.getValue(it)) * signs.getValue(it) / PROBE_STEP
        }
    }

    private companion object {
        /** [DESIGN] Probe step in EV; see decision 4177. */
        const val PROBE_STEP = 0.2

        /** [DESIGN] Minimum brightness change per EV for a frame to take part; see decision 4177. */
        const val MIN_RESPONSE = 0.25

        const val MAX_PASSES = 5

        /** [DESIGN] A frame gives up after this many failed tries in a row. */
        const val MAX_FAILS = 2

        /** Gain limits per frame, as in `deflickerStep`. */
        const val GAIN_MIN = 0.5
        const val GAIN_MAX = 2.0

        /** EV: errors below this are measurement noise and not worth a render. */
        const val NOISE = 0.001
    }
}
