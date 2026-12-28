package io.github.brianm998.keylapse.app.playback

import io.github.brianm998.keylapse.core.*
import io.github.brianm998.keylapse.engine.*
import io.github.brianm998.keylapse.engine.adobe.*
import io.github.brianm998.keylapse.engine.rawtherapee.RawTherapeeEngine
import io.github.brianm998.keylapse.platform.*
import io.github.brianm998.keylapse.project.Project
import io.github.brianm998.keylapse.project.WorkingFolder
import io.github.brianm998.keylapse.render.preview.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.nio.file.Path

internal class PreviewJobs(private val project: Project, controls: List<ControlSpec>) {
    private val specs = controls.associateBy { it.cliName }
    private val keys = controls.map { ControlKey(it.cliName, it.interpolation, SettingValue.Numeric(it.default)) }
    private val ranges = specs.mapValues { (_, c) -> c.min..c.max }
    private val base = SettingsLayers(project.base)
    private val edits = SettingsLayers(project.base, project.keyframes, deflicker = project.deflicker)

    fun job(frame: Int, before: Boolean = false): FrameJob {
        val values = resolveFrame(if (before) base else edits, frame, keys, ranges).values
        val source = Path.of(project.sourceFolder).resolve(project.frames[frame - 1].name)
        return FrameJob(source, frame, values.mapKeys { specs.getValue(it.key).key })
    }
}

internal val Project.edge get() = maxOf(preview.width, preview.height)

internal fun desktopPreviews(project: Project): Pair<RawEngine, PreviewCache> {
    val platform = Platform.current()
    val work = WorkingFolder.create(platform.appDirs.cacheDir, "viewer", Path.of(project.sourceFolder))
    val source = Path.of(project.sourceFolder).toRealPath()
    for (dir in listOf(work.previews, work.settings)) {
        require(!dir.toRealPath().startsWith(source)) { "Preview folder inside source folder" }
    }
    val engine = when (project.engine.id) {
        "rawtherapee" -> RawTherapeeEngine(work.settings)
        "adobe" -> {
            val converter = AdobeApps.findAll(platform.apps).first { it.program == AdobeProgram.DNG_CONVERTER }
            val tool = ToolDiscovery(platform.os, platform.tools).find(Tool.EXIFTOOL, pathVariable = System.getenv("PATH"))
            val exif = (tool as? ToolResult.Found)?.path?.toString() ?: "exiftool"
            AdobeEngine((converter as? AdobeLookupResult.Found)?.selected, work.settings, listOf(exif))
        }
        else -> error("Unknown preview engine: ${project.engine.id}")
    }
    return engine to PreviewCache(work.previews, 8L * 1024 * 1024 * 1024)
}

internal data class Viewport(val current: Int, val reference: Int?, val ahead: List<Int>)

/** Cache hits remain usable without the locked engine installed. Check its version before any misses. */
internal suspend fun watchPreviews(
    projects: StateFlow<Project>,
    viewport: StateFlow<Viewport>,
    open: (Project) -> Pair<RawEngine, PreviewCache>,
    publish: (Map<Int, PreviewStatus>) -> Unit,
) = coroutineScope {
    val project = projects.value
    val (engine, cache) = open(project)
    val version = project.engine.version
    val detection = async(start = CoroutineStart.LAZY) { engine.detect() }
    val locked = object : RawEngine by engine {
        override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult> {
            when (val d = detection.await()) {
                Detection.NotInstalled -> error("${engine.id} is not installed")
                is Detection.Broken -> error(d.reason)
                is Detection.Installed -> check(d.version == version) {
                    "Project requires ${engine.id} $version, installed ${d.version}"
                }
            }
            return engine.renderPreviews(jobs, longEdge)
        }
    }
    val resolved = PreviewQueue(this, locked, version, cache, project.edge)
    val before = PreviewQueue(this, locked, version, cache, project.edge, maxParallel = 1)
    val controls = engine.controls(version)
    launch {
        projects.collect { p ->
            val jobs = PreviewJobs(p, controls)
            resolved.setFrames((1..p.frames.size).map { jobs.job(it) })
        }
    }
    launch {
        viewport.collect { v ->
            resolved.setViewport(v.current, v.ahead.toSet() + listOfNotNull(v.reference?.takeIf { it > 0 }))
        }
    }
    launch {
        combine(projects, viewport) { p, v -> p.base to v.reference?.takeIf { it < 0 }?.let { -it } }
            .distinctUntilChanged().collect { (_, frame) ->
                before.setViewport(frame, emptySet())
                before.setFrames(if (frame == null) emptyList() else listOf(PreviewJobs(projects.value, controls).job(frame, true)))
            }
    }
    combine(resolved.statuses, before.statuses) { a, b ->
        if (b.isEmpty()) a else a + b.mapKeys { -it.key }
    }.collect { publish(it) }
}
