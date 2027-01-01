package io.github.brianm998.keylapse.app.state

import io.github.brianm998.keylapse.app.thumbs.previewJobs
import io.github.brianm998.keylapse.core.DeflickerLayer
import io.github.brianm998.keylapse.core.deflicker.DeflickerAnalysis
import io.github.brianm998.keylapse.core.deflicker.RelativeArea
import io.github.brianm998.keylapse.engine.Detection
import io.github.brianm998.keylapse.engine.RawEngine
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
    val progress: DeflickerEvent.Pass? = null,
    val message: String? = null,
)

private fun DeflickerAnalysis.options() = DeflickerOptions(window, area, reference = reference)

/** Draft controls are independent of history. Only complete measurements and Clear edit the project. */
internal class DeflickerController(private val app: AppState, private val scope: CoroutineScope, private val lock: PublishingLock) {
    private val state = lock.flow(DeflickerControls())
    val controls: StateFlow<DeflickerControls> = state
    private var job: Job? = null

    fun reset(analysis: DeflickerAnalysis?) = lock.locked {
        job?.cancel()
        job = null
        state.value = DeflickerControls(analysis?.options() ?: DeflickerOptions())
    }

    fun window(value: Int) = change { copy(options = options.copy(window = value)) }
    fun area(value: RelativeArea?) = change { copy(options = options.copy(reference = value, area = null)) }
    fun edit(value: Boolean) = change { copy(editing = value) }

    private fun change(block: DeflickerControls.() -> DeflickerControls) = lock.locked {
        if (job == null) state.value = state.value.block()
    }

    fun cancel() = lock.locked { job?.cancel() }

    fun start(open: (Project) -> Pair<RawEngine, PreviewCache>): Job? = lock.locked {
        val sequence = app.sequence.value ?: return null
        if (job != null) return null
        val project = sequence.project
        val options = state.value.options
        state.value = DeflickerControls(options, progress = DeflickerEvent.Pass(0, null))
        var releasedOwnership = false
        val running = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                val (engine, cache) = open(project)
                val version = project.engine.version
                check((engine.detect() as? Detection.Installed)?.version == version) { "Check the project's engine version." }
                val baseline = project.withDeflicker(DeflickerLayer(), project.analysis).previewJobs(engine.controls(version))
                DeflickerRun(engine, version, cache).events(baseline, project.deflicker, options).collect { event ->
                    lock.locked {
                        ensureActive()
                        check(app.sequence.value === sequence) { "The project changed. Run again." }
                        when (event) {
                            is DeflickerEvent.Pass -> state.value = state.value.copy(progress = event)
                            is DeflickerEvent.Finished -> app.execute(EditCommand.ApplyDeflicker(event.result.layer, event.result.analysis))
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
                        is CancellationException -> "Cancelled"
                        else -> cause.message ?: "Deflicker failed."
                    }
                    state.value = state.value.copy(progress = null, message = message)
                }
            }
        }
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
