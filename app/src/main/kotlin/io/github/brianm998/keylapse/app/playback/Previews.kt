package io.github.brianm998.keylapse.app.playback

import io.github.brianm998.keylapse.core.*
import io.github.brianm998.keylapse.engine.*
import io.github.brianm998.keylapse.app.Wiring
import io.github.brianm998.keylapse.app.state.Session
import io.github.brianm998.keylapse.verify.*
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

internal fun Wiring.desktopPreviews(project: Project): Pair<RawEngine, PreviewCache> {
    val source = Path.of(project.sourceFolder).toRealPath()
    val work = WorkingFolder.create(workBase, Session.workName(Path.of(project.sourceFolder)), source)
    for (dir in listOf(work.previews, work.settings)) {
        require(!dir.toRealPath().startsWith(source)) { "Preview folder inside source folder" }
    }
    val kind = EngineKind.parse(project.engine.id) ?: error("Unknown engine: ${project.engine.id}")
    val choice = EngineChoice.select(facts(VerificationStore(verificationFolder)), kind)
    val option = when (choice) {
        is EngineSelection.Chosen -> choice.option
        is EngineSelection.Refused -> error(choice.reason)
    }
    return engineFor(option, work.settings) to PreviewCache(work.previews, 8L * 1024 * 1024 * 1024)
}

internal data class Viewport(val current: Int, val reference: Int?, val ahead: List<Int>)

/** Check the installed version only when rendering a cache miss. */
internal suspend fun watchPreviews(
    projects: StateFlow<Project>,
    viewport: StateFlow<Viewport>,
    open: (Project) -> Pair<RawEngine, PreviewCache>,
    onEngine: (ApproximatePreview?, List<ControlSpec>) -> Unit = { _, _ -> },
    /** True while boosted pictures are wanted (Boost on and nothing playing). */
    boost: StateFlow<Boolean> = MutableStateFlow(false),
    onBoost: (Map<Int, PreviewStatus>) -> Unit = {},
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
    // Boost has its own queues, beside the normal ones and sharing their cache. Frames that are not
    // boosted never reach them, so the normal queues keep their statuses and their pictures.
    val boosted = PreviewQueue(this, locked, version, cache, project.edge)
    val boostedBefore = PreviewQueue(this, locked, version, cache, project.edge, maxParallel = 1)
    val boostValues = engine.boostValues(version)
    val controls = engine.controls(version)
    onEngine(engine.approximatePreview(), controls)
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
    launch {
        combine(projects, viewport, boost) { p, v, on -> Triple(p, v, on && boostValues != null) }.collect { (p, v, on) ->
            // Boosted visible frames must not wait behind the normal queue's other work.
            resolved.setHold(on)
            if (!on || boostValues == null) {
                boosted.setFrames(emptyList())
                boostedBefore.setFrames(emptyList())
                return@collect
            }
            val jobs = PreviewJobs(p, controls)
            val visible = listOfNotNull(v.reference?.takeIf { it > 0 }).toSet()
            val frames = boostFrames(p, v.current, visible)
            boosted.setFrames(frames.sorted().map { jobs.job(it).boosted(boostValues) })
            boosted.setViewport(v.current, visible)
            val base = v.reference?.takeIf { it < 0 }?.let { -it }
            boostedBefore.setViewport(base, emptySet())
            boostedBefore.setFrames(if (base == null) emptyList() else listOf(jobs.job(base, true).boosted(boostValues)))
        }
    }
    launch {
        combine(boosted.statuses, boostedBefore.statuses) { a, b -> if (b.isEmpty()) a else a + b.mapKeys { -it.key } }
            .collect { onBoost(it) }
    }
    combine(resolved.statuses, before.statuses) { a, b ->
        if (b.isEmpty()) a else a + b.mapKeys { -it.key }
    }.collect { publish(it) }
}
