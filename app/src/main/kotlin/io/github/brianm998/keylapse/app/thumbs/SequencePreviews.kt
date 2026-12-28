package io.github.brianm998.keylapse.app.thumbs

import androidx.compose.runtime.*
import io.github.brianm998.keylapse.app.state.OpenSequence
import io.github.brianm998.keylapse.app.state.Session
import io.github.brianm998.keylapse.core.*
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.project.Project
import io.github.brianm998.keylapse.project.WorkingFolder
import io.github.brianm998.keylapse.project.WorkingFolderException
import io.github.brianm998.keylapse.render.preview.PreviewCache
import io.github.brianm998.keylapse.render.preview.PreviewQueue
import io.github.brianm998.keylapse.verify.EngineOption
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import java.io.IOException
import java.nio.file.Path

/** One queue per open project and locked engine. Edits replace jobs in that same queue. */
@Composable
internal fun rememberPreviews(session: Session, sequence: OpenSequence?): PreviewQueue? {
    val status by session.engines.status.collectAsState()
    val option = status.option ?: return null
    if (sequence == null || status.installed != sequence.project.engine) return null
    return key(session, sequence.file, sequence.project.engine, sequence.project.preview, option) {
        produceState<PreviewQueue?>(null) {
            try {
                session.runPreviews(sequence, option) { value = it }
            } catch (e: WorkingFolderException) {
                System.err.println("Preview folder unavailable: ${e.message}")
            } catch (e: IOException) {
                System.err.println("Preview cache unavailable: ${e.message}")
            }
        }.value
    }
}

internal suspend fun Session.runPreviews(sequence: OpenSequence, option: EngineOption, publish: (PreviewQueue) -> Unit) =
    withContext(Dispatchers.IO) {
        val project = sequence.project
        val source = Path.of(project.sourceFolder)
        val work = WorkingFolder.create(wiring.workBase, Session.workName(source), source)
        val engine = wiring.engineFor(option, work.settings.resolve("preview-engine"))
        val version = project.engine.version
        val controls = engine.controls(version)
        val disk = PreviewCache(work.previews.resolve("cache"), 4L * 1024 * 1024 * 1024)
        val queue = PreviewQueue(this, engine, version, disk, maxOf(project.preview.width, project.preview.height))
        publish(queue)
        app.sequence.filterNotNull().collect { open ->
            if (open.file == sequence.file && open.project.engine == project.engine) {
                queue.setFrames(open.project.previewJobs(controls))
            }
        }
    }

/** The one place the project's layers are combined; the preview jobs and the curves strip both read it. */
internal fun Project.resolvedSettings(controls: List<ControlSpec>): List<ResolvedFrame> {
    val layers = SettingsLayers(base, keyframes, deflicker = deflicker)
    val keys = controls.map { ControlKey(it.cliName, it.interpolation, SettingValue.Numeric(it.default)) }
    val ranges = controls.associate { it.cliName to (it.min..it.max) }
    return (1..frames.size).map { resolveFrame(layers, it, keys, ranges) }
}

internal fun Project.previewJobs(controls: List<ControlSpec>): List<FrameJob> {
    val source = Path.of(sourceFolder)
    val specs = controls.associateBy { it.cliName }
    return resolvedSettings(controls).mapIndexed { index, resolved ->
        FrameJob(source.resolve(frames[index].name), index + 1, resolved.values.mapKeys { specs.getValue(it.key).key })
    }
}
