package io.github.brianm998.keylapse.render.suggest

import io.github.brianm998.keylapse.core.suggest.FrameSignature
import io.github.brianm998.keylapse.core.suggest.KeyframePlanner
import io.github.brianm998.keylapse.core.suggest.PlannedKeyframe
import io.github.brianm998.keylapse.core.suggest.PlannerStep
import io.github.brianm998.keylapse.core.suggest.SuggestOptions
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.render.deflicker.decodePreview
import io.github.brianm998.keylapse.render.preview.BatchPolicy
import io.github.brianm998.keylapse.render.preview.PreviewCache
import io.github.brianm998.keylapse.render.preview.PreviewQueue
import io.github.brianm998.keylapse.render.preview.PreviewDetail
import io.github.brianm998.keylapse.render.preview.PreviewStatus
import io.github.brianm998.keylapse.render.preview.ProxyRunFailed
import io.github.brianm998.keylapse.render.preview.RunInputs
import io.github.brianm998.keylapse.render.preview.RunProxies
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import java.io.IOException

/** Frames measured so far, and keyframes suggested so far (0 until the plan is finished). */
data class SuggestProgress(val measured: Int, val keyframes: Int)

/**
 * A frame that could not be read, and the neighbour measured in its place. [keyframeMoved] is false for the
 * first and last frame: they stay in the plan and only borrow the neighbour's signature.
 */
data class Substitution(val frame: Int, val used: Int, val reason: String, val keyframeMoved: Boolean)

data class SuggestResult(
    val keyframes: List<PlannedKeyframe>,
    /** False when no frame could be measured: [keyframes] is then the plan by length alone. */
    val measured: Boolean,
    val substitutions: List<Substitution>,
    /** Frames with no readable neighbour either; they took part by length only. */
    val unmeasurable: Map<Int, String>,
    /** Frames rendered by this call (not those answered from this object's memory). */
    val rendered: Int,
)

/**
 * Measures only the frames [KeyframePlanner] asks for, from small previews. [jobs] must be consecutive frames
 * resolved from the base layer only (no keyframes, no deflicker, fixed white balance), so a re-run judges the
 * photos and not earlier edits. Signatures are kept for the life of this object: a new maximum or sensitivity
 * renders only frames not measured yet. Uses its own [PreviewQueue]; never touch the app's main one. Nothing
 * is written outside [cache]'s folder and the engine's own output.
 */
class SuggestRun(
    private val engine: RawEngine,
    private val version: String,
    private val cache: PreviewCache,
    private val edge: Int = 640,
    private val maxParallel: Int = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 12),
    /** Measure from proxies when every frame can have one; null (the command line) always uses full raws. */
    private val proxies: RunProxies? = null,
) {
    /** The detail every signature in [measured] came from, once chosen; null is full raws. It never changes except to full. */
    private var detail: PreviewDetail? = null
    private var decided = false

    private val measured = HashMap<Int, FrameSignature>()
    private val failed = HashMap<Int, String>()

    /** The signature measured for the job at [position] (0-based in the list given to [run]), or null if it was not measured. */
    fun signatureAt(position: Int): FrameSignature? = measured[position]

    /** [progress] is called after each round. Cancelling stops this run's own render jobs and publishes nothing. */
    suspend fun run(
        jobs: List<FrameJob>,
        options: SuggestOptions = SuggestOptions(),
        /** Camera exposure (EV at ISO 100) per job, NaN where unknown; null when there is no metadata. */
        exposure: DoubleArray? = null,
        progress: suspend (SuggestProgress) -> Unit = {},
    ): SuggestResult {
        require(jobs.isNotEmpty() && jobs.zipWithNext().all { (a, b) -> b.index == a.index + 1 }) { "jobs must be consecutive" }
        // One run, one kind of source: the first run decides, and a proxy that fails sends everything to full raws.
        if (!decided) {
            detail = proxies?.prepare(jobs, edge)
            decided = true
        }
        val chosen = detail
        if (proxies != null && chosen != null) {
            try {
                return attempt(jobs, options, exposure, progress, RunInputs(proxies.provider, chosen))
            } catch (_: ProxyRunFailed) {
                detail = null
                measured.clear()
                failed.clear()
            }
        }
        return attempt(jobs, options, exposure, progress, null)
    }

    private suspend fun attempt(
        jobs: List<FrameJob>,
        options: SuggestOptions,
        exposure: DoubleArray?,
        progress: suspend (SuggestProgress) -> Unit,
        source: RunInputs?,
    ): SuggestResult = withContext(Dispatchers.IO) {
        val offset = jobs.first().index
        val count = jobs.size
        val scopeJob = currentCoroutineContext().job
        val queue = PreviewQueue(
            this, engine, version, cache, edge, maxParallel, BatchPolicy(userBatch = 4),
            inputs = source, detail = source?.detail ?: PreviewDetail.FULL, fallbackToOriginal = source == null,
        )
        var rendered = 0
        try {
            /** Renders and decodes [frames] (positions) not yet known; fills [measured] and [failed]. */
            suspend fun measure(frames: Collection<Int>) {
                val todo = frames.filter { it !in measured && it !in failed }.sorted()
                for (batch in todo.chunked(BATCH)) {
                    currentCoroutineContext().ensureActive()
                    val wanted = batch.map { jobs[it] }
                    // The queue starts rendering at once, so a frame without a proxy must end the attempt before it is queued.
                    source?.checkBefore(wanted)
                    queue.setViewport(null, batch.toSet())
                    try {
                        queue.setFrames(wanted)
                        source?.check()
                        rendered += batch.size
                        val statuses = queue.statuses.first { all ->
                            all.values.all { it is PreviewStatus.Ready || it is PreviewStatus.Failed }
                        }
                        source?.check()
                        for (pos in batch) {
                            currentCoroutineContext().ensureActive()
                            when (val status = statuses[jobs[pos].index]) {
                                is PreviewStatus.Ready -> try {
                                    val p = decodePreview(status.file, edge)
                                    measured[pos] = FrameSignature.measure(p.samples, p.width, p.height)
                                } catch (e: IOException) {
                                    if (source != null) throw ProxyRunFailed("cannot read preview from a proxy: " + e.message)
                                    failed[pos] = "cannot read preview: " + e.message
                                }
                                is PreviewStatus.Failed ->
                                    if (source != null) throw ProxyRunFailed("render from a proxy failed: " + status.reason)
                                    else failed[pos] = status.reason
                                else -> error("unfinished preview")
                            }
                        }
                    } finally {
                        queue.setFrames(emptyList())
                    }
                }
            }

            val signatures = HashMap<Int, FrameSignature?>()
            val used = HashMap<Int, Int>() // frame -> neighbour measured in its place
            val unmeasurable = LinkedHashMap<Int, String>()
            var plan: List<PlannedKeyframe>
            while (true) {
                currentCoroutineContext().ensureActive()
                when (val step = KeyframePlanner.step(count, options, signatures, exposure)) {
                    is PlannerStep.Plan -> { plan = step.keyframes; break }
                    is PlannerStep.NeedMeasurements -> {
                        measure(step.frames)
                        for (f in step.frames) {
                            val own = measured[f]
                            if (own != null) { signatures[f] = own; continue }
                            val reason = failed.getValue(f)
                            val taken = signatures.keys + step.frames + used.values
                            val neighbour = nearestReadable(f, count, taken, ::measure)
                            if (neighbour != null) {
                                signatures[f] = measured.getValue(neighbour)
                                used[f] = neighbour
                            } else {
                                signatures[f] = null
                                unmeasurable[f] = reason
                            }
                        }
                        progress(SuggestProgress(signatures.values.count { it != null }, 0))
                    }
                }
            }
            val substitutions = used.entries.sortedBy { it.key }.map { (f, u) ->
                Substitution(offset + f, offset + u, failed.getValue(f), keyframeMoved = f != 0 && f != count - 1)
            }
            val moved = used.filterKeys { it != 0 && it != count - 1 }
            val seen = HashSet<Int>()
            val final = plan.map { PlannedKeyframe(moved[it.frame] ?: it.frame, it.reason) }
                .sortedBy { it.frame }
                .filter { seen.add(it.frame) }
                .map { PlannedKeyframe(offset + it.frame, it.reason) }
            val result = SuggestResult(
                final,
                measured = signatures.values.any { it != null },
                substitutions = substitutions,
                unmeasurable = unmeasurable.mapKeys { offset + it.key },
                rendered = rendered,
            )
            currentCoroutineContext().ensureActive()
            progress(SuggestProgress(measured.size, final.size))
            result
        } finally {
            withContext(NonCancellable) { scopeJob.children.toList().forEach { it.cancelAndJoin() } }
        }
    }

    /** The closest readable frame within [RANGE] of [frame] that the plan does not already use; before the frame wins a tie. */
    private suspend fun nearestReadable(
        frame: Int,
        count: Int,
        taken: Set<Int>,
        measure: suspend (Collection<Int>) -> Unit,
    ): Int? {
        for (d in 1..RANGE) {
            for (n in listOf(frame - d, frame + d)) {
                if (n !in 0 until count || n in taken) continue
                measure(listOf(n))
                if (n in measured) return n
            }
        }
        return null
    }

    private companion object {
        /** [DESIGN] How far from an unreadable frame to look for a neighbour. */
        const val RANGE = 3
        const val BATCH = 48
    }
}
