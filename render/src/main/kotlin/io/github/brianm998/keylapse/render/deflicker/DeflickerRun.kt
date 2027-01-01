package io.github.brianm998.keylapse.render.deflicker

import io.github.brianm998.keylapse.core.DeflickerLayer
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.deflicker.Area
import io.github.brianm998.keylapse.core.deflicker.DeflickerAnalysis
import io.github.brianm998.keylapse.core.deflicker.DeflickerState
import io.github.brianm998.keylapse.core.deflicker.deflickerStep
import io.github.brianm998.keylapse.core.deflicker.estimateGain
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

data class DeflickerOptions(val smoothing: Smoothing = Smoothing.DEFAULT, val area: Area? = null, val tolerance: Double = 0.01, val reference: RelativeArea? = null) {
    init {
        require(area == null || reference == null)
        require(tolerance.isFinite() && tolerance > 0)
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
            val first = measure.read(baseline, skipped, stage(DeflickerStage.MEASURE))
            val curve = options.smoothing.target(DoubleArray(baseline.size) { first[baseline[it].index] ?: Double.NaN })
            val target = first.keys.associateWith { curve[it - baseline.first().index] }
            val active = first.keys.sorted().toMutableList()
            val best = first.toMutableMap()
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
            while (active.isNotEmpty()) {
                ensureActive()
                fun samples(values: Map<Int, Double>) = DoubleArray(active.size) { values.getValue(active[it]) }
                val desired = samples(target)
                val measured = samples(best)
                val layer = DoubleArray(active.size) { offsets[active[it]] ?: 0.0 }
                val step = deflickerStep(desired, measured, gain, layer)
                rms = step.rmsError
                if (rms < options.tolerance || passes == 5) break
                progress(DeflickerEvent.Pass(passes + 1, rms))
                val next = if (passes == 0) deflickerStep(desired, measured, gain, layer).layer else step.layer

                val candidates = mutableMapOf<Int, Double>()
                val jobs = active.mapIndexedNotNull { i, index ->
                    if (index in stalled) return@mapIndexedNotNull null
                    val job = frames.getValue(index)
                    val base = exposureOf(job)
                    val requested = base + next[i]
                    val used = requested.coerceIn(exposure.min, exposure.max)
                    if (used != requested) clamped += index
                    if (abs(used - (base + layer[i])) < 1e-12) return@mapIndexedNotNull null
                    candidates[index] = used - base
                    withExposure(job, used)
                }
                if (jobs.isEmpty()) break
                passes++
                val results = measure.read(jobs, skipped, stage(DeflickerStage.PASS, passes))
                for ((index, value) in results) {
                    val goal = target.getValue(index)
                    if (abs(goal - value) < abs(goal - best.getValue(index))) {
                        best[index] = value
                        offsets[index] = candidates.getValue(index)
                    } else stalled += index
                }
                active.removeAll(skipped.keys)
                if (active.isEmpty()) rms = null
            }
            ensureActive()
            val state = if (rms != null && rms < options.tolerance) DeflickerState.CONVERGED else DeflickerState.BEST_EFFORT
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
                ),
                passes, gain, rms, skipped, clamped,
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
    }
}
