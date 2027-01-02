package io.github.brianm998.keylapse.app.thumbs

import androidx.compose.runtime.*
import io.github.brianm998.keylapse.app.playback.PreviewJobs
import io.github.brianm998.keylapse.app.playback.Viewport
import io.github.brianm998.keylapse.app.playback.boostFrames
import io.github.brianm998.keylapse.app.state.OpenSequence
import io.github.brianm998.keylapse.app.state.PreviewReadiness
import io.github.brianm998.keylapse.app.state.PlaybackState
import io.github.brianm998.keylapse.app.state.Session
import io.github.brianm998.keylapse.app.state.boostShown
import io.github.brianm998.keylapse.core.*
import io.github.brianm998.keylapse.engine.ApproximatePreview
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.Detection
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.engine.boosted
import io.github.brianm998.keylapse.engine.boostValues
import io.github.brianm998.keylapse.project.EngineRecord
import io.github.brianm998.keylapse.project.EngineRef
import io.github.brianm998.keylapse.project.Project
import io.github.brianm998.keylapse.project.WorkingFolder
import io.github.brianm998.keylapse.project.WorkingFolderException
import io.github.brianm998.keylapse.app.live.Argb
import io.github.brianm998.keylapse.app.live.DragRenders
import io.github.brianm998.keylapse.app.live.LadderKey
import io.github.brianm998.keylapse.app.live.SliderLadder
import io.github.brianm998.keylapse.render.preview.BatchPolicy
import io.github.brianm998.keylapse.render.preview.PreviewDetail
import io.github.brianm998.keylapse.render.preview.PreviewInput
import io.github.brianm998.keylapse.render.preview.PreviewInputProvider
import io.github.brianm998.keylapse.render.preview.PreviewCache
import io.github.brianm998.keylapse.render.preview.PreviewQueue
import io.github.brianm998.keylapse.render.preview.PreviewStatus
import io.github.brianm998.keylapse.render.preview.Reach
import io.github.brianm998.keylapse.render.proxy.ProxyBuilder
import io.github.brianm998.keylapse.render.proxy.ProxyInputProvider
import io.github.brianm998.keylapse.render.proxy.ProxyPause
import io.github.brianm998.keylapse.render.proxy.ProxyStore
import io.github.brianm998.keylapse.verify.EngineChoice
import io.github.brianm998.keylapse.verify.EngineKind
import io.github.brianm998.keylapse.verify.EngineSelection
import io.github.brianm998.keylapse.verify.ProxyCheckStore
import io.github.brianm998.keylapse.verify.VerificationStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** The one preview cache of a sequence: the sum of the two it replaced (the Frame view's 8 GiB and the strip's 4 GiB). */
internal const val PREVIEW_CACHE_BYTES = 12L * 1024 * 1024 * 1024

/** How long the current frame must have rested before its slider ladders start. */
internal const val LADDER_REST_MS = 600L

/** Rungs of one engine call: the three shared controls and the pointed-at one. */
private const val LADDER_BATCH = 4 * SliderLadder.RUNGS

/** The most one sequence's proxies may take on disk; the least recently used go first. */
internal const val PROXY_STORE_BYTES = 12L * 1024 * 1024 * 1024

/** Waiting or rendering, or a draft whose full preview is on its way. */
internal fun PreviewStatus.pending() = this == PreviewStatus.Waiting || this == PreviewStatus.Rendering || (this is PreviewStatus.Ready && fullComing)

/** How many frames of one engine have a preview, are waiting for one, or failed; [unavailable] says why it renders nothing. */
internal data class EngineProgress(val ready: Int, val waiting: Int, val failed: Int, val unavailable: String? = null)

/**
 * The queues of one engine at one locked version: [normal] holds the whole sequence; [boosted] shares its cache and
 * renders only what Boost shows; [before] and [boostedBefore] hold the single "Before" frame of compare mode;
 * [uncorrected] shares the cache and holds the whole sequence without the deflicker correction, but only while the
 * Deflicker switch is off (then it takes [normal]'s place for what is shown, and [normal] stops). Edits replace jobs in
 * these same queues.
 */
internal class EngineQueues(
    val ref: EngineRef,
    val normal: PreviewQueue,
    val before: PreviewQueue,
    val boosted: PreviewQueue,
    val boostedBefore: PreviewQueue,
    val uncorrected: PreviewQueue,
    val controls: List<ControlSpec>,
    val boostValues: Map<String, SettingValue>?,
    val approximation: ApproximatePreview?,
    /** Renders the dragged frame from its 8x proxy; null while previews are not allowed to come from proxies. Not part of [all]. */
    val drag: PreviewQueue? = null,
    val dragInputs: PreviewInputProvider? = null,
    /** Renders the slider ladders (decision 4637) of the current frame from its 4x proxy; same inputs as [drag]. Not part of [all]. */
    val ladder: PreviewQueue? = null,
    /** Why this engine cannot render, once a render found out; null while nothing is wrong. */
    val unavailable: StateFlow<String?>,
    private val job: Job,
) {
    internal var appliedRecord: EngineRecord? = null

    /** The record [uncorrected]'s jobs were made from; null while it has none. */
    internal var appliedPlain: EngineRecord? = null

    /** True while [uncorrected] takes [normal]'s place (the Deflicker switch is off for this, the active, engine). */
    internal val plain = MutableStateFlow(false)

    /** The statuses of the pictures without the deflicker correction; empty while the switch is on. */
    val uncorrectedStatuses: Flow<Map<Int, PreviewStatus>> get() = uncorrected.statuses

    /** The queue whose pictures are the ones shown and waited for now. */
    fun shownNormal() = if (plain.value) uncorrected else normal

    /** Whether [queue]'s work counts as this engine's: [normal] does not while [uncorrected] takes its place. */
    internal fun counted(queue: PreviewQueue) = queue !== normal || !plain.value

    /** Emits whenever a queue or the [plain] setting changes; collect it to watch [isBusy]. */
    internal fun busyChanges(): Flow<Unit> {
        val flows: List<Flow<Any?>> = all().map { it.statuses } + plain
        return combine(flows) { }
    }

    /** The statuses of the normal pictures; negative slots are the "Before" versions. */
    val statuses: Flow<Map<Int, PreviewStatus>> = combine(normal.statuses, before.statuses) { a, b ->
        if (b.isEmpty()) a else a + b.mapKeys { -it.key }
    }

    /** The statuses of the boosted pictures; negative slots are the "Before" versions. */
    val boostStatuses: Flow<Map<Int, PreviewStatus>> = combine(boosted.statuses, boostedBefore.statuses) { a, b ->
        if (b.isEmpty()) a else a + b.mapKeys { -it.key }
    }

    /** Something of this engine is waiting or rendering now (read from the queues, not from a copy that may lag). */
    fun isBusy() = all().any { q -> counted(q) && q.statuses.value.values.any { it.pending() } }

    internal fun all() = listOf(normal, before, boosted, boostedBefore, uncorrected)

    /** Stops every render of this engine and lets go of its files. */
    fun close() {
        all().forEach { it.setFrames(emptyList()) }
        drag?.setFrames(emptyList())
        ladder?.setFrames(emptyList())
        job.cancel()
    }
}

/**
 * Everything that makes preview pictures for one open sequence: one [PreviewCache] and, for every engine that is
 * set up (has a keyframe) and for the active one, one [EngineQueues]. The Frame view, the filmstrip, the grid and
 * the curves all read the active engine's queues, and tell this owner what they need through [setViewer] and
 * [setView]; the owner combines those needs: the current frame, then the playback read-ahead, then the visible
 * frames, then the rest.
 *
 * The active engine renders first. The others render only while the active engine has nothing waiting and nothing
 * plays, and stop as soon as it gets new work. Nothing outside the active engine's needs starts during playback.
 * An engine that is not installed, or installed at another version than the one stored for it, renders nothing
 * and says why in [progress]. Switching the active engine reuses the queues and their finished pictures.
 *
 * [close] (or cancelling [parent]) stops every render.
 */
internal class SequencePreviews(
    parent: CoroutineScope,
    val cache: PreviewCache,
    private val edge: Int,
    /** The engine for a locked engine; throws with the reason in words if it cannot be used at all. */
    private val engineFor: (EngineRef) -> RawEngine,
    projects: Flow<Project>,
    /** True while boosted pictures are wanted (Boost on and nothing playing). */
    boost: Flow<Boolean>,
    playing: Flow<Boolean>,
    /** Builds the raw proxies of the sequence in the background; it follows what the user looks at and gives way to renders, playback and [exporting]. */
    private val proxies: ProxyBuilder? = null,
    exporting: Flow<Boolean> = flowOf(false),
    /**
     * Makes the accuracy check that decides when previews may come from proxies, given the flow that is true while
     * nothing is waiting for the user, playing or exporting. Without it every preview is rendered from the full raw.
     */
    accuracyFor: ((idle: Flow<Boolean>) -> ProxyAccuracy?)? = null,
    /** The proxies of an engine with no accuracy gate (decision 4607); used by the drag renders only, whatever the gate says or whether it has a result. */
    private val dragProxies: ((EngineRef) -> PreviewInputProvider?)? = null,
    /** How long the current frame and its edits must have rested before the slider ladders start rendering (decision 4637). */
    private val ladderRestMs: Long = LADDER_REST_MS,
    /** True while Preview Sequence waits for every picture: the normal queue then works even with Boost on, since playback shows its pictures. */
    sequenceWaiting: Flow<Boolean> = flowOf(false),
    /** True while the Deflicker switch is on. While it is off, the active engine's pictures are made without the offsets. */
    deflickerShown: Flow<Boolean> = flowOf(true),
) {
    private class View(val current: Int?, val visible: Set<Int>)

    private class Inputs(
        val project: Project, val boost: Boolean, val playing: Boolean,
        val viewer: Viewport?, val view: View, val busy: Set<String>,
        /** A slider drag renders the dragged frame itself: the queues keep their jobs and hold all other frames. */
        val frozen: Boolean,
        val exporting: Boolean,
        val sequenceWaiting: Boolean,
        /** The Deflicker switch is off and the active engine has offsets. */
        val plain: Boolean,
        /** The control the pointer is over: its ladder is prepared too. */
        val pointed: ControlSpec?,
    )

    private val job = SupervisorJob(parent.coroutineContext[Job])
    private val scope = CoroutineScope(parent.coroutineContext + job)
    private val viewer = MutableStateFlow<Viewport?>(null)
    private val view = MutableStateFlow(View(null, emptySet()))
    private val busy = MutableStateFlow<Set<String>>(emptySet())
    private val frozen = MutableStateFlow(false)
    private val exportingNow = exporting.let { flow ->
        MutableStateFlow(false).also { state -> scope.launch { flow.collect { state.value = it } } }
    }
    private val playingNow = MutableStateFlow(false).also { state -> scope.launch { playing.collect { state.value = it } } }
    private val sequenceWaitingNow = MutableStateFlow(false).also { state -> scope.launch { sequenceWaiting.collect { state.value = it } } }
    private val shownNow = MutableStateFlow(true).also { state -> scope.launch { deflickerShown.collect { state.value = it } } }
    private val pointed = MutableStateFlow<ControlSpec?>(null)
    /**
     * Bumped when the active engine has nothing left, after [apply] held another engine back for it. [busy] alone can
     * miss that: its collector may only look after a render started and ended, and then nothing changes in it.
     */
    private val released = MutableStateFlow(0)
    private var releaseWatch: Job? = null
    /** Engines that have a picture waiting or rendering which the user needs now or soon. */
    private val userBusy = MutableStateFlow<Set<String>>(emptySet())
    private var proxyFrames: List<Path>? = null
    private val accuracy: ProxyAccuracy? = accuracyFor?.invoke(
        combine(userBusy, playing, exporting, frozen) { busy, play, export, drag -> busy.isEmpty() && !play && !export && !drag }.distinctUntilChanged(),
    )
    private val queues = HashMap<String, EngineQueues>()
    private val cannotOpen = HashMap<String, Pair<EngineRef, String>>()
    private val _active = MutableStateFlow<EngineQueues?>(null)
    private val _progress = MutableStateFlow<Map<String, EngineProgress>>(emptyMap())
    private val _failures = MutableStateFlow<Map<String, String>>(emptyMap())
    /** The project the queues were last given; what [readiness] reports is valid for it. */
    private val _applied = MutableStateFlow<Applied?>(null)

    /** What the queues were last given: the project and whether the pictures are the uncorrected ones. */
    private data class Applied(val project: Project, val plain: Boolean)

    /** Whether the switch is off and [project]'s active engine has offsets to leave out. */
    private fun plainFor(project: Project) = !shownNow.value && project.deflicker.offsets.isNotEmpty()

    /** The queues of the active engine; null until they exist, or when that engine cannot be opened (see [failures]). */
    val active: StateFlow<EngineQueues?> get() = _active

    /** Per engine id: frames ready, waiting and failed; the reason when it renders nothing. */
    val progress: StateFlow<Map<String, EngineProgress>> get() = _progress

    /** True while rendering is held back for playback or a slider drag. */
    val held: Flow<Boolean> get() = combine(playingNow, frozen) { play, drag -> play || drag }.distinctUntilChanged()

    /**
     * What the normal pictures of the active engine say, for the project the queues were last given. Read straight
     * from the queue, so that nothing older than the last edit is reported for the new project.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val readiness: Flow<PreviewReadiness> = _applied.filterNotNull().flatMapLatest { applied ->
        val p = applied.project
        val id = p.engine.id
        val q = queuesOf(id)
        if (q == null) {
            combine(_failures, _progress) { f, pr -> PreviewReadiness(p, 0, 1, emptyList(), f[id] ?: pr[id]?.unavailable, applied.plain) }
        } else {
            combine((if (applied.plain) q.uncorrected else q.normal).statuses, q.unavailable) { s, why ->
                PreviewReadiness(
                    p,
                    s.values.count { it is PreviewStatus.Ready },
                    s.values.count { it == PreviewStatus.Waiting || it == PreviewStatus.Rendering },
                    s.filterValues { it is PreviewStatus.Failed }.keys.sorted(),
                    why,
                    applied.plain,
                )
            }
        }
    }

    /** Per engine id: why it could not be opened at all. */
    val failures: StateFlow<Map<String, String>> get() = _failures

    /** The engine ids that have queues now. */
    val engineIds: Set<String> get() = synchronized(queues) { queues.keys.toSet() }

    /** The queues of engine [id], whether or not it is the active one; null when it has none. */
    fun queuesOf(id: String): EngineQueues? = synchronized(queues) { queues[id] }

    // Everything apply() uses is declared above the init block: its collector can run before the constructor returns.
    private val dragLock = Any()
    private var openDrag: Any? = null
    private val ladderLock = Any()
    private var ladderApplied: Pair<String, LadderPlan>? = null
    private var ladderTimer: Job? = null
    private var ladderTimerFor: Any? = null

    init {
        if (proxies != null) {
            scope.launch { playing.collect { proxies.setPaused(ProxyPause.PLAYBACK, it) } }
            scope.launch { exporting.collect { proxies.setPaused(ProxyPause.EXPORT, it) } }
            scope.launch { combine(userBusy, frozen) { b, f -> b.isNotEmpty() || f }.distinctUntilChanged().collect { proxies.setPaused(ProxyPause.RENDER, it) } }
        }
        scope.launch {
            val inputs = combine(
                combine(projects, boost, playing) { p, b, pl -> Triple(p, b, pl) },
                combine(viewer, view, busy) { v, w, b -> Triple(v, w, b) },
                combine(frozen, exportingNow, pointed, sequenceWaitingNow, shownNow) { f, e, c, sw, sh -> listOf(f, e, c, sw, sh) },
                released,
            ) { (p, b, pl), (v, w, bs), (f, e, c, sw, sh), _ ->
                Inputs(p, b, pl, v, w, bs, f as Boolean, e as Boolean, sw as Boolean, !(sh as Boolean) && p.deflicker.offsets.isNotEmpty(), c as ControlSpec?)
            }
            inputs.conflate().collect { apply(it) }
        }
    }

    /** What the Frame view shows: current frame, the compare reference (negative: the "Before" of that frame) and the read-ahead. */
    fun setViewer(viewport: Viewport?) { viewer.value = viewport }

    /** What the filmstrip and the grid show now (and frames a dialog shows). */
    fun setView(current: Int?, visible: Set<Int>) { view.value = View(current, visible) }

    fun close() { job.cancel() }

    /**
     * A slider drag on [frame] begins. While the returned session is open, the queues of the active engine keep their
     * jobs and hold every frame but the current one (the edits of the drag are not handed to them); no job is
     * recomputed, no frame is keyed again, and the other engines, the proxy builder and the accuracy check wait.
     * This holds whether or not the drag can render. When the frame can use a proxy for [project]'s settings, the
     * dragged frame is also rendered from its 4x proxy through [DragSession.request], one render at a time
     * ([published] gets the pictures on [scope]); otherwise the session only pauses. Null only when the engine has no
     * queues yet. [DragSession.close] ends the pause once and hands the settings of the project over once.
     */
    fun beginDrag(
        scope: CoroutineScope, project: Project, frame: Int, boost: Boolean,
        published: (Argb, Map<String, SettingValue>) -> Unit,
    ): DragSession? {
        val q = queuesOf(project.engine.id) ?: return null
        val queue = q.drag
        val provider = q.dragInputs
        val boostValues = if (boost) q.boostValues else null
        fun jobFor(p: Project): FrameJob {
            val job = PreviewJobs(p, q.controls).job(frame, deflicker = !plainFor(p))
            return if (boostValues != null) job.boosted(boostValues) else job
        }
        var renders: DragRenders? = null
        if (queue != null && provider != null) {
            fun usesProxy(job: FrameJob) = provider.inputFor(job, PreviewDetail.QUARTER) is PreviewInput.Proxy
            if (usesProxy(jobFor(project))) renders = DragRenders(scope, queue, frame, ::usesProxy, published = published)
        }
        // A new drag over an open one: the old one ends first, so every pause has exactly one end.
        val mine = Any()
        synchronized(dragLock) { openDrag = mine; frozen.value = true }
        return DragSession(renders, ::jobFor) {
            synchronized(dragLock) {
                if (openDrag === mine) {
                    openDrag = null
                    frozen.value = false
                    // A short drag may end before its pause was ever seen; its edits must still be handed over.
                    released.update { it + 1 }
                }
            }
        }
    }

    /** The live drag state: the combined [Inputs.frozen] snapshot can lag behind beginDrag. */
    private fun dragOpenNow(): Boolean = synchronized(dragLock) { openDrag != null }

    /** The pointer is over the slider of [control] (null: over none): its ladder is prepared as well. */
    fun setPointed(control: ControlSpec?) { pointed.value = control }

    /** One ladder of a plan: the grid values and the queue slot of each (equal pictures share a slot). */
    private class LadderSet(val key: LadderKey, val control: ControlSpec, val rungs: List<Double>, val slots: List<Int>)

    private class LadderPlan(val sets: List<LadderSet>, val jobs: List<FrameJob>) {
        /** What the plan renders; two plans with the same signature need no new work. */
        val signature: Any = sets.map { it.key to it.rungs }
    }

    /** The ladders that [project] wants on [frame] for the controls [wanted]; sets whose pictures cannot all come from a proxy are left out. */
    private fun planLadders(q: EngineQueues, project: Project, frame: Int, boost: Boolean, wanted: List<ControlSpec>): LadderPlan {
        val provider = q.dragInputs
        val base = PreviewJobs(project, q.controls).job(frame, deflicker = !plainFor(project))
        val boostValues = if (boost) q.boostValues else null
        val jobs = ArrayList<FrameJob>()
        val slots = HashMap<Map<String, SettingValue>, Int>()
        val sets = ArrayList<LadderSet>()
        for (c in wanted) {
            val value = (base.settings[c.key] as? SettingValue.Numeric)?.value ?: continue
            val rungs = SliderLadder.rungs(c, value)
            val made = rungs.map { v ->
                val j = base.copy(settings = base.settings + (c.key to SettingValue.Numeric(v)))
                if (boostValues != null) j.boosted(boostValues) else j
            }
            if (provider == null || made.any { provider.inputFor(it, PreviewDetail.QUARTER) !is PreviewInput.Proxy }) continue
            val mine = made.map { j ->
                slots.getOrPut(j.settings) { jobs.size + 1 }.also { slot -> if (jobs.none { it.index == slot }) jobs += j.copy(index = slot) }
            }
            sets += LadderSet(LadderKey(frame, q.ref.id, q.ref.version, c.key, base.settings - c.key, boostValues != null), c, rungs, mine)
        }
        return LadderPlan(sets, jobs)
    }

    private fun ladderControls(q: EngineQueues, pointed: ControlSpec?): List<ControlSpec> {
        val shared = q.controls.filter { it.shared != null }
        val extra = pointed?.let { p -> q.controls.firstOrNull { it.key == p.key } }
        // The pointed-at control comes first: it gets the lowest slots.
        return if (extra == null) shared else listOf(extra) + shared.filter { it.key != extra.key }
    }

    /**
     * Prepares the slider ladders of the current frame on the active engine (decision 4637). They start once the frame
     * and its edits have rested for [ladderRestMs], with nothing playing, exported, dragged or waited for, and stop
     * the moment any of that changes. Other engines have no ladder work.
     */
    private fun applyLadders(inputs: Inputs, activeId: String, current: Int?) {
        val all = synchronized(queues) { queues.toMap() }
        for ((id, q) in all) if (id != activeId && q.ladder != null) { q.ladder.setReach(Reach.NONE); q.ladder.setFrames(emptyList()) }
        val q = all[activeId]
        val queue = q?.ladder
        if (q == null || queue == null) return
        val quiet = !inputs.playing && !inputs.exporting && !dragOpenNow() && activeId !in inputs.busy
        if (current == null || current !in 1..inputs.project.frames.size) {
            queue.setReach(Reach.NONE); queue.setFrames(emptyList())
            synchronized(ladderLock) { ladderApplied = null; ladderTimer?.cancel(); ladderTimer = null; ladderTimerFor = null }
            return
        }
        val plan = planLadders(q, inputs.project, current, inputs.boost, ladderControls(q, inputs.pointed))
        synchronized(ladderLock) {
            val applied = ladderApplied?.takeIf { it.first == activeId }?.second
            if (applied != null && applied.signature == plan.signature) {
                // The same ladders: carry on (or pause) where they are.
                queue.setReach(if (quiet) Reach.ALL else Reach.NONE)
                return
            }
            // Something the ladders depend on changed: what runs stops now, the new ladders wait for the rest.
            queue.setReach(Reach.NONE)
            if (!quiet) { ladderTimer?.cancel(); ladderTimer = null; ladderTimerFor = null; return }
            if (ladderTimerFor == plan.signature) return
            ladderTimer?.cancel()
            ladderTimerFor = plan.signature
            ladderTimer = scope.launch {
                delay(ladderRestMs)
                synchronized(ladderLock) {
                    if (ladderTimerFor != plan.signature) return@launch
                    ladderTimer = null
                    ladderTimerFor = null
                    ladderApplied = activeId to plan
                    queue.setFrames(plan.jobs)
                    queue.setReach(Reach.ALL)
                }
            }
        }
    }

    /** The rungs of one prepared ladder: [key] says what they belong to, [files] are the pictures by value, ascending. */
    internal class LadderFiles(val key: LadderKey, val control: ControlSpec, val files: List<Pair<Double, Path>>)

    /**
     * The ladder of [control] for [frame] and the settings of [project], when it is prepared (every rung rendered) and
     * was made for exactly these settings, engine, version and Boost state; otherwise null.
     */
    internal fun ladderFiles(project: Project, frame: Int, boost: Boolean, control: ControlSpec): LadderFiles? {
        val q = queuesOf(project.engine.id) ?: return null
        val queue = q.ladder ?: return null
        val plan = synchronized(ladderLock) { ladderApplied?.takeIf { it.first == project.engine.id }?.second } ?: return null
        if (frame !in 1..project.frames.size) return null
        val wanted = planLadders(q, project, frame, boost, listOf(control)).sets.firstOrNull() ?: return null
        val set = plan.sets.firstOrNull { it.key == wanted.key && it.rungs == wanted.rungs } ?: return null
        val statuses = queue.statuses.value
        val files = set.rungs.indices.map { i ->
            val ready = statuses[set.slots[i]] as? PreviewStatus.Ready ?: return null
            set.rungs[i] to ready.file
        }
        return LadderFiles(set.key, set.control, files)
    }

    private fun apply(inputs: Inputs) {
        val project = inputs.project
        val activeId = project.engine.id
        val wanted = LinkedHashMap<String, EngineRef>()
        wanted[activeId] = project.engine
        for (ref in project.setUpEngines) wanted.putIfAbsent(ref.id, ref)
        synchronized(queues) {
            // An engine that is no longer wanted (its keyframes were undone) or whose locked version changed stops now.
            for ((id, q) in queues.toMap()) if (wanted[id] != q.ref) { q.close(); queues.remove(id); dropProgress(id) }
            cannotOpen.keys.retainAll { wanted[it] == cannotOpen.getValue(it).first }
            for ((id, ref) in wanted) if (id !in queues && id !in cannotOpen) open(ref)
            _failures.value = cannotOpen.mapValues { it.value.second }
        }
        if (dragOpenNow()) {
            // A drag: the active engine's queues keep their jobs and render only what already runs and the current frame;
            // nothing else changes (no keys, no other engine, no proxies) until release.
            synchronized(queues) { queues[activeId] }?.all()?.forEach { it.setHold(true) }
            synchronized(queues) { queues.values.toList() }.forEach { it.ladder?.setReach(Reach.NONE) }
            ladderTimer?.cancel(); ladderTimer = null; ladderTimerFor = null
            _active.value = synchronized(queues) { queues[activeId] }
            return
        }
        // The pause of a drag ends for every engine (the active one may have changed during it).
        synchronized(queues) { queues.values.toList() }.forEach { it.before.setHold(false); it.boosted.setHold(false); it.boostedBefore.setHold(false); it.uncorrected.setHold(false) }
        val current = inputs.viewer?.current ?: inputs.view.current
        val soon = inputs.viewer?.let { it.ahead.toSet() + listOfNotNull(it.reference?.takeIf { r -> r > 0 }) }.orEmpty()
        val visible = inputs.view.visible
        proxies?.let { pb ->
            val folder = Path.of(project.sourceFolder)
            val sources = project.frames.map { folder.resolve(it.name) }
            if (sources != proxyFrames) { proxyFrames = sources; pb.setFrames(sources) }
            pb.setView(current, visible + soon)
        }
        // Frames looked at closely get a full preview after the draft, once they have rested; none during playback.
        val closely = if (inputs.viewer == null || inputs.playing) emptySet() else setOfNotNull(inputs.viewer.current, inputs.viewer.reference?.takeIf { it > 0 })
        val beforeFrame = inputs.viewer?.reference?.takeIf { it < 0 }?.let { -it }
        // The active engine goes first, so that its new work is known before the others are let loose.
        val ordered = synchronized(queues) { queues.toMap() }.entries.sortedBy { it.key != activeId }
        var heldBackFor: EngineQueues? = null
        fun activeBusy(): Boolean {
            val active = ordered.first().takeIf { it.key == activeId }?.value
            if (active?.isBusy() != true) return false
            heldBackFor = active
            return true
        }
        for ((id, q) in ordered) {
            val isActive = id == activeId
            val p = if (isActive) project else project.viewedThrough(id) ?: continue
            val record = project.recordOf(id)
            // What may start is said before the frames are given: the queue starts rendering as soon as it has any.
            // The engine beside the active one in Compare shows the current frame: it works on what is needed, first.
            val isVersus = !isActive && id == inputs.viewer?.versus
            // With the Deflicker switch off, the active engine's uncorrected queue takes the normal queue's place here.
            val plain = isActive && inputs.plain
            val shownQueue = if (plain) q.uncorrected else q.normal
            q.plain.value = plain
            shownQueue.setViewport(current, visible, soon, closely)
            val reach = when {
                isActive -> if (inputs.playing) Reach.NEEDED else Reach.ALL
                isVersus && !inputs.playing -> if (activeBusy()) Reach.NEEDED else Reach.ALL
                inputs.playing || activeBusy() -> Reach.NONE
                else -> Reach.ALL
            }
            shownQueue.setReach(reach)
            // The queue that is not shown does not compete: it keeps its jobs (and so its progress) and starts nothing.
            if (plain) q.normal.setReach(Reach.NONE) else q.uncorrected.setReach(Reach.NONE)
            // Boosted visible frames must not wait behind the normal queue's other work.
            // While Preview Sequence waits, the active engine's normal queue is needed whatever Boost shows.
            val values = q.boostValues
            val on = (isActive || isVersus) && inputs.boost && values != null
            val hold = on && !(isActive && inputs.sequenceWaiting)
            // A hold starts before the frames are given and ends after, so that neither a frame Boost holds back nor
            // one with the settings from before a drag can start in between.
            if (hold) shownQueue.setHold(true)
            if (q.appliedRecord != record) {
                val jobs = PreviewJobs(p, q.controls)
                q.normal.setFrames((1..p.frames.size).map { jobs.job(it) })
                q.appliedRecord = record
            }
            if (plain) {
                // Recomputed when the keyframes, base values or frames change, not on every viewport change.
                if (q.appliedPlain != record) {
                    val jobs = PreviewJobs(p, q.controls)
                    q.uncorrected.setFrames((1..p.frames.size).map { jobs.job(it, deflicker = false) })
                    q.appliedPlain = record
                }
            } else if (q.appliedPlain != null) {
                q.uncorrected.setFrames(emptyList())
                q.appliedPlain = null
            }
            val jobs = PreviewJobs(p, q.controls)
            val base = beforeFrame.takeIf { isActive }
            q.before.setViewport(base, emptySet(), emptySet(), if (closely.isEmpty()) emptySet() else setOfNotNull(base))
            q.before.setFrames(if (base == null) emptyList() else listOf(jobs.job(base, true)))
            if (!hold) shownQueue.setHold(false)
            if (plain) q.normal.setHold(false)
            if (!on || values == null) {
                q.boosted.setFrames(emptyList())
                q.boostedBefore.setFrames(emptyList())
                continue
            }
            val shown = visible + listOfNotNull(inputs.viewer?.reference?.takeIf { it > 0 })
            q.boosted.setFrames(boostFrames(p, current, shown).sorted().map { jobs.job(it).boosted(values) })
            q.boosted.setViewport(current, shown, emptySet(), closely)
            q.boostedBefore.setViewport(base, emptySet(), emptySet(), if (closely.isEmpty()) emptySet() else setOfNotNull(base))
            q.boostedBefore.setFrames(if (base == null) emptyList() else listOf(jobs.job(base, true).boosted(values)))
        }
        releaseWatch?.cancel()
        releaseWatch = heldBackFor?.let { active ->
            // Reads the queues as they are when it starts, so an end that has already happened is seen too.
            scope.launch {
                active.busyChanges().map { active.isBusy() }.first { !it }
                released.update { it + 1 }
            }
        }
        applyLadders(inputs, activeId, current)
        _applied.value = Applied(project, inputs.plain)
        _active.value = synchronized(queues) { queues[activeId] }
    }

    private fun dropProgress(id: String) {
        _progress.update { it - id }
        busy.update { it - id }
        userBusy.update { it - id }
    }

    /**
     * Runs [publish] for [q] only while it is still its engine's queues. Cancelling a collector does not stop the
     * value it is handling, which would otherwise bring back what [dropProgress] has just removed.
     */
    private fun whileCurrent(q: EngineQueues, publish: () -> Unit) = synchronized(queues) { if (queues[q.ref.id] === q) publish() }

    private fun open(ref: EngineRef) {
        fun refuse(why: String) {
            cannotOpen[ref.id] = ref to why
            _failures.update { it + (ref.id to why) }
            _progress.update { it + (ref.id to EngineProgress(0, 0, 0, why)) }
        }
        if (ref.version.isBlank()) return refuse("Its version is not recorded yet; choose this engine once to lock it")
        val engine = try {
            engineFor(ref)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return refuse(e.message ?: "The ${ref.id} engine cannot be used")
        }
        val child = SupervisorJob(job)
        val cs = CoroutineScope(scope.coroutineContext + child)
        val unavailable = MutableStateFlow<String?>(null)
        val detection = cs.async(start = CoroutineStart.LAZY) { engine.detect() }
        // The installed version is checked only when a cache miss has to be rendered; never mix versions.
        val locked = object : RawEngine by engine {
            override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult> {
                val why = when (val d = detection.await()) {
                    Detection.NotInstalled -> "${engine.id} is not installed"
                    is Detection.Broken -> d.reason
                    is Detection.Installed -> if (d.version == ref.version) null
                    else "This sequence needs ${engine.id} ${ref.version}, installed ${d.version}"
                }
                if (why != null) {
                    unavailable.value = why
                    error(why)
                }
                return engine.renderPreviews(jobs, longEdge)
            }
        }
        val controls = engine.controls(ref.version)
        // Previews come from proxies only once the accuracy check has passed for this engine version; until then, full raws.
        val gate = accuracy?.gate(cs, ref, locked, controls)
        val normal = PreviewQueue(cs, locked, ref.version, cache, edge, inputs = gate?.provider)
        val before = PreviewQueue(cs, locked, ref.version, cache, edge, maxParallel = 1, inputs = gate?.provider)
        val boosted = PreviewQueue(cs, locked, ref.version, cache, edge, inputs = gate?.provider)
        val boostedBefore = PreviewQueue(cs, locked, ref.version, cache, edge, maxParallel = 1, inputs = gate?.provider)
        val uncorrected = PreviewQueue(cs, locked, ref.version, cache, edge, inputs = gate?.provider)
        // Renders of the dragged frame: always the 4x proxy, never the original, one at a time; no accuracy gate (decision 4607).
        val dragProvider = dragProxies?.invoke(ref)
        val drag = dragProvider?.let { PreviewQueue(cs, locked, ref.version, cache, edge, maxParallel = 1, inputs = it, detail = PreviewDetail.QUARTER, fallbackToOriginal = false) }
        // The ladders of the current frame: the 4x proxy, one engine call for every rung, nothing from the original.
        val ladder = dragProvider?.let {
            PreviewQueue(
                cs, locked, ref.version, cache, edge, maxParallel = 1, batches = BatchPolicy(userBatch = 1, backgroundBatch = LADDER_BATCH),
                inputs = it, detail = PreviewDetail.QUARTER, fallbackToOriginal = false,
            )
        }
        val q = EngineQueues(
            ref, normal, before, boosted, boostedBefore, uncorrected, controls, engine.boostValues(ref.version),
            engine.approximatePreview(), drag, dragProvider, ladder, unavailable, child,
        )
        queues[ref.id] = q
        if (gate != null) cs.launch { gate.detail.collect { d -> q.all().forEach { it.setDetail(d) } } }
        cs.launch {
            combine(normal.statuses, unavailable) { s, why ->
                EngineProgress(
                    s.values.count { it is PreviewStatus.Ready },
                    s.values.count { it == PreviewStatus.Waiting || it == PreviewStatus.Rendering },
                    s.values.count { it is PreviewStatus.Failed },
                    why,
                )
            }.collect { p -> whileCurrent(q) { _progress.update { it + (ref.id to p) } } }
        }
        cs.launch {
            // What the user needs: the current frame, the visible ones and the read-ahead; the rest of the sequence may wait.
            combine(combine((q.all().map { it.statuses } + q.plain).map { it as Flow<Any?> }) { it.toList() }, viewer, view) { all, v, w ->
                val needed = HashSet<Int>()
                (v?.current ?: w.current)?.let { needed += it }
                needed += w.visible
                if (v != null) { needed += v.ahead; v.reference?.let { r -> needed += kotlin.math.abs(r) } }
                val queues = q.all()
                queues.indices.any { i ->
                    @Suppress("UNCHECKED_CAST")
                    q.counted(queues[i]) && (all[i] as Map<Int, PreviewStatus>).any { (k, st) -> kotlin.math.abs(k) in needed && st.pending() }
                }
            }.distinctUntilChanged().collect { on -> whileCurrent(q) { userBusy.update { if (on) it + ref.id else it - ref.id } } }
        }
        cs.launch {
            q.busyChanges().map { q.isBusy() }.distinctUntilChanged().collect { on -> whileCurrent(q) { busy.update { if (on) it + ref.id else it - ref.id } } }
        }
    }
}

/** An open drag on one frame; see [SequencePreviews.beginDrag]. */
internal class DragSession(
    private val renders: DragRenders?,
    private val jobFor: (Project) -> FrameJob,
    private val onClose: () -> Unit,
) {
    private var open = true

    /** The slider moved; [project] holds the new value. Does nothing when the drag cannot render from a proxy. */
    fun request(project: Project) { if (open) renders?.request(jobFor(project)) }

    /** The drag is over (release, or the frame changed): stops the drag renders and lets the queues take the final settings. */
    fun close() {
        if (!open) return
        open = false
        renders?.close()
        onClose()
    }
}

/** The preview owner of the open sequence, for the Frame view and the strip, grid and curves. Null until it exists. */
@Composable
internal fun rememberPreviews(session: Session, sequence: OpenSequence?): SequencePreviews? {
    if (sequence == null) return null
    val p = sequence.project
    return key(session, sequence.file, p.sourceFolder, p.frames, p.preview) {
        produceState<SequencePreviews?>(null) {
            try {
                session.runPreviews(sequence) { value = it }
            } catch (e: WorkingFolderException) {
                System.err.println("Preview folder unavailable: ${e.message}")
            } catch (e: IOException) {
                System.err.println("Preview cache unavailable: ${e.message}")
            }
        }.value
    }
}

/** Runs the previews of [sequence] until cancelled; everything stops when it is. */
internal suspend fun Session.runPreviews(sequence: OpenSequence, publish: (SequencePreviews) -> Unit): Unit =
    withContext(Dispatchers.IO) {
        val project = sequence.project
        val source = Path.of(project.sourceFolder)
        val work = WorkingFolder.create(wiring.workBase, Session.workName(source), source)
        removeOldPreviewFiles(work)
        val cache = PreviewCache(work.previews.resolve("cache"), PREVIEW_CACHE_BYTES)
        // One store for the builder and the previews: two would each keep their own index of the same folder.
        val proxyStore = try {
            ProxyStore(work.proxies, PROXY_STORE_BYTES)
        } catch (e: IOException) {
            System.err.println("Proxy folder unavailable: ${e.message}")
            null
        }
        val proxies = proxyStore?.let {
            ProxyBuilder(this, wiring.proxyConverter, it, work.proxies.resolve("scratch"), wiring.proxyReason, wiring.disk)
        }
        proxies?.let { pb ->
            launch { pb.status.map { it.reason }.distinctUntilChanged().filterNotNull().collect { System.err.println(it) } }
        }
        val previews = SequencePreviews(
            this, cache, maxOf(project.preview.width, project.preview.height),
            engineFor = { ref ->
                val kind = EngineKind.parse(ref.id) ?: error("Unknown engine: ${ref.id}")
                val option = when (val choice = EngineChoice.select(wiring.facts(VerificationStore(wiring.verificationFolder)), kind)) {
                    is EngineSelection.Chosen -> choice.option
                    is EngineSelection.Refused -> error(choice.reason)
                }
                val out = work.settings.resolve("preview-engine").resolve(ref.id)
                Files.createDirectories(out)
                wiring.engineFor(option, out)
            },
            projects = app.sequence.filterNotNull().filter { it.file == sequence.file }.map { it.project },
            boost = combine(app.boost, app.playback) { b, pl -> boostShown(b, pl) },
            playing = app.playback.map { it == PlaybackState.PLAYING },
            proxies = proxies,
            exporting = app.exporting,
            sequenceWaiting = app.sequencePreview.waiting,
            deflickerShown = app.deflickerShown,
            dragProxies = if (proxyStore == null || wiring.proxyConverter == null) null else { _ -> ProxyInputProvider(proxyStore, wiring.proxyConverter.version) { _, _ -> true } },
            accuracyFor = if (proxies == null || proxyStore == null || wiring.proxyConverter == null) null else fun(idle: Flow<Boolean>): ProxyAccuracy? {
                val machine = try {
                    VerificationStore(wiring.verificationFolder).machineId
                } catch (e: IOException) {
                    System.err.println("Proxy accuracy results unavailable: ${e.message}")
                    null
                }
                if (machine == null) return null
                return ProxyAccuracy(
                    proxyStore, wiring.proxyConverter.version,
                    ProxyCheckStore(wiring.verificationFolder), machine,
                    project.frames.map { source.resolve(it.name) },
                    details.map { d -> proxyFacts(d?.infos?.values.orEmpty(), project.frames.size) }.distinctUntilChanged(),
                    proxies.status.map { it.ready }.distinctUntilChanged(), idle, maxOf(project.preview.width, project.preview.height),
                )
            },
        )
        publish(previews)
        launch { previews.readiness.collect { app.sequencePreview.observe(it) } }
        try {
            awaitCancellation()
        } finally {
            previews.close()
            proxies?.close()
        }
    }

/**
 * Deletes the JPEGs the Frame view kept directly in the previews folder before there was one cache (now in its
 * `cache` folder). Only plain files directly inside the app's own working folder; never anything else.
 */
internal fun removeOldPreviewFiles(work: WorkingFolder) {
    val root = work.root.toRealPath()
    val folder = work.previews.toRealPath()
    if (!folder.startsWith(root) || folder == root) return
    try {
        Files.newDirectoryStream(folder).use { stream ->
            for (p in stream) {
                val name = p.fileName.toString()
                if ((name.endsWith(".jpg") || name.endsWith(".tmp")) && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    try { Files.deleteIfExists(p) } catch (_: IOException) { }
                }
            }
        }
    } catch (_: IOException) { }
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
