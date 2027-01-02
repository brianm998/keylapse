package io.github.brianm998.keylapse.app.state

import io.github.brianm998.keylapse.app.thumbs.previewJobs
import io.github.brianm998.keylapse.core.BaseLayer
import io.github.brianm998.keylapse.core.DeflickerLayer
import io.github.brianm998.keylapse.core.KeyframeLayer
import io.github.brianm998.keylapse.core.deflicker.DeflickerAnalysis
import io.github.brianm998.keylapse.core.deflicker.RelativeArea
import io.github.brianm998.keylapse.core.deflicker.Smoothing
import io.github.brianm998.keylapse.engine.Detection
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.project.EngineRef
import io.github.brianm998.keylapse.project.FrameRecord
import io.github.brianm998.keylapse.project.Project
import io.github.brianm998.keylapse.project.WorkingFolder
import io.github.brianm998.keylapse.render.deflicker.*
import io.github.brianm998.keylapse.render.preview.PreviewCache
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import java.nio.file.Path

internal data class DeflickerControls(
    val options: DeflickerOptions = DeflickerOptions(),
    val editing: Boolean = false,
    val progress: DeflickerProgress? = null,
    val message: String? = null,
)

/** Where a run is: the [pass] (0 before the first), the [stage], frames [done] of [total] in it and the time left in it. */
internal data class DeflickerProgress(
    val pass: Int = 0,
    val rms: Double? = null,
    val stage: DeflickerStage = DeflickerStage.MEASURE,
    val done: Int = 0,
    val total: Int = 0,
    /** Null until there is enough to estimate from. */
    val secondsLeft: Long? = null,
)

internal const val DEFLICKER_MAX_PASSES = 5
internal const val STOPPED_BY_EDIT = "Stopped because the photos' settings changed. Run again."

/**
 * Seconds left in a stage that has done [done] of [total] frames in [elapsedNanos]; null until at least one batch of
 * 12 frames and a few seconds are behind it, and once it is complete.
 */
internal fun stageSecondsLeft(done: Int, total: Int, elapsedNanos: Long): Long? {
    if (done < 12 || done >= total || elapsedNanos < 3_000_000_000L) return null
    return (elapsedNanos / 1e9 / done * (total - done)).toLong()
}

/** What a deflicker run depends on. An edit that leaves this as it was does not stop the run. */
internal data class DeflickerInputs(
    val sourceFolder: String,
    val frames: List<FrameRecord>,
    val engine: EngineRef,
    val base: BaseLayer,
    val keyframes: KeyframeLayer,
    val deflicker: DeflickerLayer,
)

internal fun Project.deflickerInputs() = DeflickerInputs(sourceFolder, frames, engine, base, keyframes, deflicker)

private fun DeflickerAnalysis.options() = DeflickerOptions(smoothing, area, reference = reference)

/** Draft controls are independent of history. Only complete measurements and Clear edit the project. */
internal class DeflickerController(private val app: AppState, private val scope: CoroutineScope, private val lock: PublishingLock) : DeflickerRuns {
    private val state = lock.flow(DeflickerControls())
    val controls: StateFlow<DeflickerControls> = state
    private var job: Job? = null
    private var stopReason: String? = null
    private var applying = false
    private var appliedJob: Job? = null

    fun reset(analysis: DeflickerAnalysis?) = lock.locked {
        job?.cancel()
        job = null
        stopReason = null
        state.value = DeflickerControls(analysis?.options() ?: DeflickerOptions())
    }

    fun window(value: Int) = smoothing(Smoothing.Fixed(value))
    fun auto() = smoothing(Smoothing.Auto)
    fun smoothing(value: Smoothing) = change { copy(options = options.copy(smoothing = value)) }
    fun area(value: RelativeArea?) = change { copy(options = options.copy(reference = value, area = null)) }
    fun edit(value: Boolean) = change { copy(editing = value) }

    private fun change(block: DeflickerControls.() -> DeflickerControls) = lock.locked {
        if (job == null) state.value = state.value.block()
    }

    override fun cancel() { lock.locked { job?.cancel() } }

    /** The run going on now, if any. */
    override fun current(): Job? = lock.locked { job }

    /** True when [run] applied a result to the project (CONVERGED or BEST_EFFORT), whatever happened after. */
    override fun applied(run: Job): Boolean = lock.locked { appliedJob === run }

    override fun message(): String? = lock.locked { state.value.message }

    /** Stops the run at once, with [STOPPED_BY_EDIT] as the message, when the open project no longer matches what it started with. */
    private fun stopIfChanged(running: Job, started: DeflickerInputs) = lock.locked {
        if (job === running && !applying && app.sequence.value?.project?.deflickerInputs() != started) {
            stopReason = STOPPED_BY_EDIT
            running.cancel()
        }
    }

    override fun start(open: (Project) -> Pair<RawEngine, PreviewCache>): Job? = lock.locked {
        val sequence = app.sequence.value ?: return null
        if (job != null) return null
        val project = sequence.project
        val started = project.deflickerInputs()
        val options = state.value.options
        stopReason = null
        applying = false
        state.value = DeflickerControls(options, progress = DeflickerProgress())
        var releasedOwnership = false
        val running = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                val (engine, cache) = open(project)
                val version = project.engine.version
                check((engine.detect() as? Detection.Installed)?.version == version) { "Check the project's engine version." }
                val baseline = project.withDeflicker(DeflickerLayer(), project.analysis).previewJobs(engine.controls(version))
                var stageKey: Pair<DeflickerStage, Int>? = null
                var stageStart = System.nanoTime()
                DeflickerRun(engine, version, cache).events(baseline, project.deflicker, options).collect { event ->
                    lock.locked {
                        ensureActive()
                        check(app.sequence.value?.project?.deflickerInputs() == started) { STOPPED_BY_EDIT }
                        val now = state.value.progress ?: DeflickerProgress()
                        when (event) {
                            is DeflickerEvent.Pass -> state.value = state.value.copy(progress = now.copy(pass = event.number, rms = event.rms))
                            is DeflickerEvent.Frames -> {
                                val key = event.stage to event.pass
                                if (key != stageKey || event.done == 0) {
                                    stageKey = key
                                    stageStart = System.nanoTime()
                                }
                                state.value = state.value.copy(progress = now.copy(
                                    pass = event.pass, stage = event.stage, done = event.done, total = event.total,
                                    secondsLeft = stageSecondsLeft(event.done, event.total, System.nanoTime() - stageStart),
                                ))
                            }
                            // Applied to the project as it is now, so edits that did not matter are kept.
                            is DeflickerEvent.Finished -> {
                                applying = true
                                app.execute(EditCommand.ApplyDeflicker(event.result.layer, event.result.analysis))
                                appliedJob = coroutineContext[Job]
                            }
                        }
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                lock.locked {
                    if (isActive) state.value = state.value.copy(message = ex.message ?: "Deflicker failed.")
                }
            } finally {
                // Release the job before anyone joining it can resume, so start() after join() never sees it.
                lock.locked {
                    if (job === coroutineContext[Job]) {
                        job = null
                        releasedOwnership = true
                    }
                }
            }
        }
        job = running
        running.invokeOnCompletion { cause ->
            lock.locked {
                if (releasedOwnership || job === running) {
                    if (job === running) job = null
                    val message = when (cause) {
                        null -> state.value.message
                        is CancellationException -> stopReason ?: "Cancelled"
                        else -> cause.message ?: "Deflicker failed."
                    }
                    stopReason = null
                    state.value = state.value.copy(progress = null, message = message)
                }
            }
        }
        // Watches the project so that a change that matters stops the run now, not at the next event.
        val watcher = scope.launch(Dispatchers.Default) {
            app.sequence.collect { stopIfChanged(running, started) }
        }
        running.invokeOnCompletion { watcher.cancel() }
        running.start()
        running
    }
}

internal fun Session.deflickerEngine(project: Project): Pair<RawEngine, PreviewCache> = workEngine(project, "deflicker-engine", "deflicker")

/** An engine and a preview cache of their own in the project's working folder, for a background job. */
internal fun Session.workEngine(project: Project, settingsName: String, cacheName: String): Pair<RawEngine, PreviewCache> {
    val status = engines.status.value
    check(status.installed == project.engine) { "Check the project's engine version." }
    val source = Path.of(project.sourceFolder)
    val work = WorkingFolder.create(wiring.workBase, Session.workName(source), source.toRealPath())
    val settings = work.settings.resolve(settingsName)
    val cache = work.previews.resolve(cacheName)
    for (folder in listOf(settings, cache)) {
        val existing = if (java.nio.file.Files.exists(folder)) folder else folder.parent
        require(!existing.toRealPath().startsWith(source.toRealPath())) { "Working folder inside source folder" }
    }
    return wiring.engineFor(checkNotNull(status.option), settings) to PreviewCache(cache, 1L shl 30)
}
