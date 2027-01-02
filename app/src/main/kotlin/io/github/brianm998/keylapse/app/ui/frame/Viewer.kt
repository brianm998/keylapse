package io.github.brianm998.keylapse.app.ui.frame

import androidx.compose.runtime.*
import io.github.brianm998.keylapse.app.playback.*
import io.github.brianm998.keylapse.app.state.*
import io.github.brianm998.keylapse.render.preview.PreviewStatus
import io.github.brianm998.keylapse.app.thumbs.EngineProgress
import io.github.brianm998.keylapse.app.thumbs.DragSession
import io.github.brianm998.keylapse.app.thumbs.SequencePreviews
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import io.github.brianm998.keylapse.app.live.*
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.ApproximatePreview
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.project.Project
import java.nio.file.Path

/**
 * The pictures of the open sequence. While a slider is dragged, [live] shows an approximation of the current frame,
 * marked as such. It lives only here: it never reaches the preview cache, deflicker or final renders. The real
 * picture still comes from the preview queue and replaces it once it is ready for the settings after the drag.
 * Call the drag functions from the UI thread.
 */
internal class Viewer(val app: AppState, val count: Int, private val scope: CoroutineScope = CoroutineScope(SupervisorJob())) {
    val player = Player(app, count)
    val zoom = Zoom()
    val ring = ImageRing()
    var reference by mutableIntStateOf(1)
    var before by mutableStateOf(false)
    var statuses by mutableStateOf<Map<Int, PreviewStatus>>(emptyMap())
    var failure by mutableStateOf<String?>(null)
    /** Statuses of the boosted pictures; negative slots are the base versions, as in [statuses]. */
    var boostStatuses by mutableStateOf<Map<Int, PreviewStatus>>(emptyMap())
    /** Statuses of the pictures without the deflicker correction (empty while the switch is on); negative slots as in [statuses]. */
    var plainStatuses by mutableStateOf<Map<Int, PreviewStatus>>(emptyMap())
    /** The Deflicker switch is off (and the engine has offsets): the Frame view and playback show the uncorrected pictures, unless Boost shows. */
    var deflickerOff by mutableStateOf(false)
    /** The uncorrected pictures are what the Frame view shows now: the switch is off and Boost does not show. */
    val plainShown: Boolean get() = deflickerOff && !boostActive
    /** Boost is on and nothing plays: boosted pictures are shown where they are ready. */
    var boostActive by mutableStateOf(false)
    /** Boost is on but playback shows the normal pictures. */
    var boostPaused by mutableStateOf(false)
    /** The live picture of the latest drag; read it only while [dragFrame] is not 0. */
    var live by mutableStateOf<LivePreview?>(null)
        private set
    /** The frame the live picture belongs to while a drag runs or waits for its real render; 0 otherwise. */
    var dragFrame by mutableIntStateOf(0)
        private set
    /** The engine the engine's [statuses] belong to; "" until one is known. Its pictures sit in their own ring slots. */
    var engine by mutableStateOf("")
        private set
    /** The engine the user chose. Differs from [engine] only for the moment between choosing and the queues arriving. */
    var wanted by mutableStateOf("")
    /** The ids of the engines that have a keyframe (are set up). */
    var setUp by mutableStateOf<List<String>>(emptyList())
    /** Compare's Engines mode: the id of the engine shown beside the active one; null in the other modes. */
    var versus by mutableStateOf<String?>(null)
    /** The statuses of [versus]'s normal and boosted pictures. */
    var otherStatuses by mutableStateOf<Map<Int, PreviewStatus>>(emptyMap())
    var otherBoostStatuses by mutableStateOf<Map<Int, PreviewStatus>>(emptyMap())
    /** Why [versus] shows nothing at all (not installed, wrong version, cannot open); null while nothing is wrong. */
    var otherFailure by mutableStateOf<String?>(null)
    /** Whether the active engine and [versus] have Boost values. */
    var hasBoost by mutableStateOf(true)
    var otherHasBoost by mutableStateOf(true)
    var approximation: ApproximatePreview? = null
    var controls: List<ControlSpec> = emptyList()

    /** The preview owner, set by [rememberViewer]; its queues render the drag's real pictures. Null without one. */
    var previews: SequencePreviews? = null
    private var session: DragSession? = null
    private var startSettings: Map<String, SettingValue> = emptyMap()
    private var dragging = false
    private var decoded = false
    private var generation = 0
    private var latest: Map<String, SettingValue> = emptyMap()
    private var startFile: Path? = null
    /** The running drag waits for, and shows real pictures of, the boosted slot. */
    private var dragBoost = false
    /** The running drag waits for, and shows real pictures of, the uncorrected slot. */
    private var dragPlain = false
    private var boostSeen = false
    private var previous: String? = null

    /** The decoded rungs of the last ladder used (decision 4637): one control of one frame; dropped when the frame or engine changes. */
    private class Rungs(val key: LadderKey, val control: ControlSpec, val pictures: List<Pair<Double, Argb>>)
    private var rungs: Rungs? = null
    /** The values the running drag's ladder covers (its prepared rungs), whether decoded yet or not; null without a ladder. */
    private var ladderRange: ClosedFloatingPointRange<Double>? = null
    private var ladderControl: ControlSpec? = null
    /** The ladder is prepared and still being decoded; steps inside its range wait for it instead of rendering. */
    private var ladderPending = false
    private var ladderShown = false

    /** The pointer is over the slider of [control]: its ladder is prepared too. */
    fun point(control: ControlSpec?) { previews?.setPointed(control) }

    private fun dropRungs() { rungs = null }
    private val ringIndexes = LinkedHashMap<String, Int>()

    /** The ring index of [id]'s pictures; "" is 0, so a viewer that never meets an engine keeps plain slots. */
    private fun ringIndex(id: String): Int = if (id.isEmpty()) 0 else ringIndexes.getOrPut(id) { ringIndexes.size + 1 }

    fun ringSlot(id: String, slot: Int) = engineSlot(ringIndex(id), slot)

    /**
     * Statuses from now on belong to engine [id]. Nothing else is reset: frame, zoom, reference and playback stay, and
     * the pictures of the engine left stay in the ring, to be shown (marked) until the new ones are loaded.
     */
    fun beginEngine(id: String) {
        if (id == engine) return
        if (engine.isNotEmpty()) previous = engine
        engine = id
        statuses = emptyMap()
        boostStatuses = emptyMap()
        plainStatuses = emptyMap()
        dropRungs()
        if (dragFrame != 0) finish()
    }

    /** What the last drag began with; a drag that starts while it still settles may continue it. */
    private var lastEngine: io.github.brianm998.keylapse.project.EngineRef? = null
    private var lastControl: String? = null
    private var lastBoost = false
    /** Restarts the ladder's decoding for a new generation; set while that decoding is unfinished. */
    private var resumeLadder: ((Int) -> Unit)? = null

    fun beginDrag(control: ControlSpec? = null) {
        val project = app.sequence.value?.project ?: return
        session?.close()
        session = null
        val frame = app.currentFrame.value
        // With Boost on nothing is estimated: the held boosted picture stays until a real boosted render
        // (a proxy picture of the drag, or the queue's) arrives.
        val boosting = boostActive && hasBoost
        val plain = plainShown && !boosting
        val settings = PreviewJobs(project, controls).job(frame, deflicker = !plain).settings
        val held = live
        val keep = held != null && dragFrame != 0 && dragFrame == frame && !dragging &&
            lastEngine == project.engine && engine == project.engine.id && lastControl == control?.key &&
            lastBoost == boosting && dragBoost == boosting && dragPlain == plain && settings == latest &&
            ((if (boosting) boostStatuses else if (plain) plainStatuses else statuses)[frame] as? PreviewStatus.Ready)?.file == startFile
        val preview: LivePreview
        val file: Path?
        val mine = ++generation
        if (keep) {
            // The last drag still waits for its real render: go on with its picture, base, rungs and start settings.
            preview = held!!
            file = startFile
            dragging = true
            resumeLadder?.invoke(mine)
        } else {
            preview = LivePreview(scope, if (boosting) null else approximation, render = { error("Real renders come from the preview queue") }, proxyOnly = boosting, shaded = ShaderSupport.available)
            live = preview
            dragFrame = frame
            dragging = true
            dragBoost = boosting
            dragPlain = plain
            decoded = boosting
            latest = settings
            file = ((if (boosting) boostStatuses else if (plain) plainStatuses else statuses)[frame] as? PreviewStatus.Ready)?.file
            startFile = file
            // The picture on screen is a sharp stand-in for the proxy only when it is a full one (not a draft from a proxy).
            preview.sharpAtStart = !boosting && file != null && (((if (plain) plainStatuses else statuses)[frame] as? PreviewStatus.Ready)?.draft == false)
            startSettings = settings
            ladderControl = control
            ladderRange = null
            ladderPending = false
            ladderShown = false
            resumeLadder = null
            lastEngine = project.engine
            lastControl = control?.key
            lastBoost = boosting
            if (control != null) prepareLadder(project, frame, control, preview, mine)
        }
        // Every drag pauses the other preview work; real pictures from the 4x proxy come too where the frame has one.
        DragTiming.begin()
        session = previews?.beginDrag(scope, project, frame, boostActive) { picture, made ->
            if (mine != generation) return@beginDrag
            DragTiming.rendered(made)
            preview.setRendered(picture, made, latest)
            decoded = true
        }
        // Without a real picture there is nothing to approximate from; the queue's picture stays.
        if (boosting || file == null) return
        // A kept drag whose picture is already decoded has nothing to decode again.
        if (keep && decoded) return
        scope.launch {
            val real = withContext(Dispatchers.Default) { LiveImages.decode(file) }
            if (mine != generation) return@launch
            // A real picture of the drag that is already here is newer than the one the drag began with.
            if (!preview.rendered) preview.setReal(real, startSettings)
            decoded = true
            preview.drag(latest)
        }
    }

    /**
     * Uses the prepared ladder of [control] for this drag when there is one for exactly these settings: decoded here
     * (off the UI thread) unless the last drag already did, then blended by [LivePreview] with no engine call.
     */
    private fun prepareLadder(project: Project, frame: Int, control: ControlSpec, preview: LivePreview, mine: Int) {
        val found = previews?.ladderFiles(project, frame, boostActive, control) ?: return
        ladderRange = found.files.first().first..found.files.last().first
        val held = rungs?.takeIf { it.key == found.key }
        if (held != null) return attach(held, preview)
        ladderPending = true
        val decode = { gen: Int -> decodeLadder(found, preview, gen) }
        resumeLadder = decode
        decode(mine)
    }

    private fun decodeLadder(found: SequencePreviews.LadderFiles, preview: LivePreview, mine: Int) {
        scope.launch {
            val pictures = try {
                withContext(Dispatchers.Default) { SliderLadder.unify(found.files.map { (v, f) -> v to LiveImages.decode(f) }) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (mine != generation) return@launch
            ladderPending = false
            resumeLadder = null
            if (pictures == null) { ladderRange = null; return@launch }
            val decodedRungs = Rungs(found.key, found.control, pictures)
            rungs = decodedRungs
            attach(decodedRungs, preview)
            preview.drag(latest)
        }
    }

    private fun attach(held: Rungs, preview: LivePreview) {
        ladderShown = true
        val values = held.pictures.map { it.first }
        preview.ladder = { settings ->
            (settings[held.control.key] as? SettingValue.Numeric)?.let { SliderLadder.pictureAt(held.control, held.pictures, it.value) }
        }
        preview.ladderRungs = { settings ->
            (settings[held.control.key] as? SettingValue.Numeric)?.let { v ->
                SliderLadder.bracket(held.control, values, v.value)?.let { b ->
                    RungPair(held.pictures.first { it.first == b.low }.second, held.pictures.first { it.first == b.high }.second, b.t)
                }
            }
        }
        // The proxy at the value the drag began at: the sharp picture is changed by the difference from it. Made once.
        preview.ladderStart = (startSettings[held.control.key] as? SettingValue.Numeric)?.let { v ->
            SliderLadder.pictureAt(held.control, held.pictures, v.value)
        }
    }

    /** True when the running drag's ladder covers the slider's value, so that no render is asked for. */
    private fun covered(settings: Map<String, SettingValue>): Boolean {
        val control = ladderControl ?: return false
        val range = ladderRange ?: return false
        if (!ladderPending && !ladderShown) return false
        val value = (settings[control.key] as? SettingValue.Numeric)?.value ?: return false
        return value in range
    }

    /** The slider moved; [project] holds the new value. */
    fun dragTo(project: Project) {
        val preview = live ?: return
        if (!dragging) return
        latest = PreviewJobs(project, controls).job(dragFrame, deflicker = !dragPlain).settings
        val covers = covered(latest)
        val show = decoded || (covers && ladderShown)
        if (DragTiming.enabled) {
            val t = System.nanoTime()
            if (show) preview.drag(latest)
            DragTiming.step(latest, if (show) System.nanoTime() - t else null)
        } else if (show) preview.drag(latest)
        // Inside a prepared ladder nothing is rendered: the picture is blended from its rungs.
        if (!covers) session?.request(project)
    }

    fun endDrag() {
        if (!dragging) return
        dragging = false
        // The final settings go to the queues once, now; the last picture stays until the queue's one is ready.
        session?.close()
        session = null
        // An approximation stays until the queue's picture for the new settings is ready.
        if (latest == startSettings || (!dragBoost && (live?.frame?.value?.mark == LiveMark.REAL || !decoded))) finish() else settle()
    }

    /** Called when the queue's statuses, the loaded pictures or the current frame change. */
    fun settle() {
        rungs?.let { if (it.key.frame != app.currentFrame.value) dropRungs() }
        if (dragFrame == 0) return
        if (app.currentFrame.value != dragFrame) return finish()
        if (dragging) return
        if (waitOver()) finish()
    }

    /** The drag has ended and the picture it waits for is loaded (or cannot be: it failed or cannot be read). Reads only state. */
    fun waitOver(): Boolean {
        // Everything is read before [dragging] is looked at, so that snapshotFlow watches it all while a drag still runs.
        val frame = dragFrame
        val status = (if (dragBoost) boostStatuses else if (dragPlain) plainStatuses else statuses)[frame]
        val slot = if (dragBoost) boostSlot(frame) else if (dragPlain) plainSlot(frame) else frame
        val mark = (status as? PreviewStatus.Ready)?.let { ring.picture(ringSlot(engine, slot), it).mark }
        if (frame == 0 || dragging) return false
        if (status is PreviewStatus.Failed) return true
        if (status !is PreviewStatus.Ready) return false
        if (status.file == startFile) {
            // Undone back to the settings the drag began with: the start picture is the right one, once it is loaded.
            val project = app.sequence.value?.project
            val current = project?.let { PreviewJobs(it, controls).job(frame, deflicker = !dragPlain).settings }
            return current != null && current == startSettings && mark == null
        }
        return mark == null || mark.startsWith("Cannot read")
    }

    /** Boost was switched on or off by the user (not paused for playback). Turning it off forgets every boosted picture. */
    fun boostSwitched(on: Boolean) {
        if (on) boostSeen = true
        else if (boostSeen) {
            boostSeen = false
            ring.drop(::isBoostSlot)
        }
    }

    /** The viewer goes away (sequence closed): a drag still open ends, so the queues are not left paused. */
    fun abandon() {
        session?.close()
        session = null
        dropRungs()
    }

    private fun finish() {
        session?.close()
        session = null
        generation++
        live?.release()
        dragging = false
        dragFrame = 0
    }

    /** The picture to show for [slot]: the live one while a drag or its pending render is on this frame. */
    @Composable
    fun shown(slot: Int, plain: Boolean = false): Picture {
        val preview = live
        val frame = preview?.frame?.collectAsState()?.value
        if (dragFrame != slot || frame == null || frame.mark == LiveMark.REAL) return picture(slot, plain)
        val approx = if (frame.draw != null) null else frame.picture
        if (frame.draw == null && approx == null) return picture(slot, plain)
        // The graphics card draws the step from pictures it already holds; only the numbers change.
        frame.draw?.let { draw ->
            DragTiming.frame()
            return Picture(null, frame.mark.text, if (dragBoost) BOOST_LABEL else if (dragPlain) WITHOUT_DEFLICKER_LABEL else null, aspect = draw.width.toFloat() / draw.height, live = draw)
        }
        val bitmap = remember(approx) { DragTiming.frame(); LiveImages.bitmap(checkNotNull(approx)) }
        return Picture(bitmap, frame.mark.text, if (dragBoost) BOOST_LABEL else if (dragPlain) WITHOUT_DEFLICKER_LABEL else null)
    }

    /** Leaves the Engines mode when fewer than two engines are set up, or the one beside the active engine is gone. */
    fun syncEngines() {
        val current = versus ?: return
        val others = setUp.filter { it != wanted }
        versus = when {
            wanted !in setUp || others.isEmpty() -> null
            current in others -> current
            else -> others.first()
        }
    }

    /** The active engine's picture for the Engines mode: [shown], and says so when Boost is on but this engine has none. */
    @Composable
    fun activePane(slot: Int): Picture {
        val picture = shown(slot)
        return if (boostActive && !hasBoost && picture.boost == null) picture.copy(boost = NO_BOOST_LABEL) else picture
    }

    /** The picture of [versus] for [slot]; its failure, missing preview or lack of Boost show on its own pane only. */
    fun otherPicture(slot: Int): Picture {
        val id = versus ?: return Picture(null, null)
        otherFailure?.let { return Picture(null, it) }
        if (boostActive) {
            if (!otherHasBoost) return ring.picture(ringSlot(id, slot), otherStatuses[slot]).copy(boost = NO_BOOST_LABEL)
            heldBoost(id, slot, otherBoostStatuses[slot])?.let { return it }
        }
        val normal = ring.picture(ringSlot(id, slot), otherStatuses[slot])
        return if (boostPaused) normal.copy(boost = BOOST_PAUSED_LABEL) else normal
    }

    /**
     * The boosted picture the ring holds for [slot], whatever it was made for, with the mark of its status (queued,
     * rendering, loading or the failure); null when the boosted slot has no image, so the normal one shows.
     */
    private fun heldBoost(id: String, slot: Int, status: PreviewStatus?): Picture? {
        val held = ring.picture(ringSlot(id, boostSlot(slot)), status)
        return held.bitmap?.let { Picture(it, held.mark, BOOST_LABEL, held.draft, held.aspect) }
    }

    /** The uncorrected picture of [slot], marked as such; its queue renders only while the switch is off. */
    private fun withoutDeflicker(slot: Int): Picture =
        ring.picture(ringSlot(engine, plainSlot(slot)), plainStatuses[slot]).copy(boost = WITHOUT_DEFLICKER_LABEL)

    /** The picture playback shows for [slot]: without the correction while the switch is off. */
    fun playbackPicture(slot: Int): Picture = picture(slot, deflickerOff)

    /** With Boost on, the boosted picture stays (marked while a newer one is pending); the normal one shows only where there is none. */
    fun picture(slot: Int, plain: Boolean = false): Picture {
        failure?.let { return Picture(null, it) }
        val own = engine == wanted
        // The Frame view and playback without the correction; Boost (paused view) shows the boosted corrected picture as before.
        if (plain && own && !boostActive) return withoutDeflicker(slot)
        if (own && boostActive) {
            heldBoost(engine, slot, boostStatuses[slot])?.let { return it }
        }
        val normal = if (own) ring.picture(ringSlot(engine, slot), statuses[slot]) else Picture(null, "Loading…")
        if (normal.bitmap != null || statuses[slot] is PreviewStatus.Failed || (own && normal.mark?.startsWith("Cannot read") == true)) {
            return if (boostPaused) normal.copy(boost = BOOST_PAUSED_LABEL) else normal
        }
        // Until the chosen engine's picture is loaded, the last one of another engine stays, and says whose it is.
        val from = (listOfNotNull(engine.takeIf { it != wanted }, previous) + ringIndexes.keys.toList()).firstOrNull {
            it != wanted && ring.peek(ringSlot(it, slot)) != null
        } ?: return normal
        val stale = ring.peek(ringSlot(from, slot))
        return Picture(stale, "Showing ${engineLabel(from)} until ${engineLabel(wanted)} is ready")
    }
}

internal const val NO_BOOST_LABEL = "No Boost for this engine"

/** How many frames after the current one are read ahead for an engine that is not shown. */
private const val PREREAD_AHEAD = 2

/** What a viewer depends on; equal for projects that differ only in their settings. */
private class ViewerShape(val file: Any?, val frameCount: Int, val project: io.github.brianm998.keylapse.project.Project) {
    private val key = listOf(file, frameCount, project.sourceFolder, project.frames, project.preview, project.engine,
        project.setUpEngines, project.edge)
    override fun equals(other: Any?) = other is ViewerShape && other.key == key
    override fun hashCode() = key.hashCode()
}

/** True when no frame view is visible: the main view is not Frame and the frame is not popped out. Playback pauses then. */
internal fun frameHidden(mode: ViewMode, detached: Boolean) = mode != ViewMode.FRAME && !detached

@Composable
internal fun rememberViewer(session: Session, mode: ViewMode, previews: SequencePreviews?): Viewer? {
    val app = session.app
    // Only what the viewer is built from is read here, so a slider step (a new project with other settings) does not recompose.
    val open = app.sequence.collectAsState()
    val shape by remember(app) {
        derivedStateOf(structuralEqualityPolicy()) {
            open.value?.let { ViewerShape(it.file, it.frameCount, it.project) }
        }
    }
    val seq = shape ?: return null
    val p = seq.project
    if (p.frames.isEmpty()) return null
    // Not keyed on the engine: switching engines keeps the viewer, with its frame, zoom, reference and player.
    return key(app, seq.file, p.sourceFolder, p.frames, p.preview) {
        val viewer = rememberCoroutineScope().let { scope -> remember { Viewer(app, seq.frameCount, scope) } }
        val current by app.currentFrame.collectAsState()
        val playback by app.playback.collectAsState()
        val boost by app.boost.collectAsState()
        val boostOn = boostShown(boost, playback)
        val deflickerShown by app.deflickerShown.collectAsState()
        val player = viewer.player
        val versus = viewer.versus
        val ref = if (mode != ViewMode.COMPARE || versus != null) null else if (viewer.before) -current else viewer.reference
        val ahead = (1..6).mapNotNull {
            val n = current + it
            if (n <= viewer.count) n else if (player.loop) (n - 1) % viewer.count + 1 else null
        }
        SideEffect {
            viewer.wanted = p.engine.id
            viewer.previews = previews
            viewer.boostActive = boostOn
            viewer.boostPaused = boost && !boostOn
            viewer.boostSwitched(boost)
            viewer.deflickerOff = !deflickerShown
            viewer.setUp = p.setUpEngines.map { it.id }
            viewer.syncEngines()
            previews?.setViewer(Viewport(current, ref, ahead, versus.takeIf { mode == ViewMode.COMPARE }))
        }
        DisposableEffect(viewer, previews) { onDispose { viewer.abandon(); previews?.setViewer(null) } }
        // The queues belong to the sequence's one preview owner and outlive this viewer: only reading starts here.
        LaunchedEffect(viewer, previews, p.engine) {
            if (previews == null) return@LaunchedEffect
            combine(previews.active, previews.failures) { queues, failures -> queues?.takeIf { it.ref == p.engine } to failures[p.engine.id] }
                .collectLatest { (queues, failure) ->
                    viewer.failure = if (queues == null) failure else null
                    if (queues == null) return@collectLatest
                    viewer.beginEngine(p.engine.id)
                    viewer.approximation = queues.approximation
                    viewer.controls = queues.controls
                    coroutineScope {
                        launch { queues.boostStatuses.collect { viewer.boostStatuses = it } }
                        launch { queues.uncorrectedStatuses.collect { viewer.plainStatuses = it } }
                        queues.statuses.collect { viewer.statuses = it; viewer.settle() }
                    }
                }
        }
        // The second engine of the Engines mode: its statuses, and why it shows nothing when it cannot.
        val allFailures by (previews?.failures ?: remember { kotlinx.coroutines.flow.MutableStateFlow<Map<String, String>>(emptyMap()) }).collectAsState()
        val allProgress by (previews?.progress ?: remember { kotlinx.coroutines.flow.MutableStateFlow<Map<String, EngineProgress>>(emptyMap()) }).collectAsState()
        LaunchedEffect(viewer, previews, versus, versus?.let { allProgress.containsKey(it) }) {
            viewer.otherStatuses = emptyMap()
            viewer.otherBoostStatuses = emptyMap()
            if (versus == null || previews == null) return@LaunchedEffect
            val q = previews.queuesOf(versus) ?: return@LaunchedEffect
            viewer.otherHasBoost = q.boostValues != null
            coroutineScope {
                launch { q.boostStatuses.collect { viewer.otherBoostStatuses = it } }
                q.statuses.collect { viewer.otherStatuses = it }
            }
        }
        SideEffect {
            val active = previews?.queuesOf(p.engine.id)
            viewer.hasBoost = active == null || active.boostValues != null
            viewer.otherFailure = versus?.let { allFailures[it] ?: allProgress[it]?.unavailable }
        }
        LaunchedEffect(viewer) { viewer.ring.run(p.edge) }
        // Preview Sequence starts here, on the interface thread, once every picture is ready (or Play now was pressed).
        LaunchedEffect(viewer, app) { app.sequencePreview.starts.collect { viewer.player.playFromStart() } }
        LaunchedEffect(current) { viewer.settle() }
        // A picture that finishes loading ends a drag that waits for it.
        LaunchedEffect(viewer) { snapshotFlow { viewer.waitOver() }.collect { if (it) viewer.settle() } }
        // The other set-up engines: their pictures near the current frame are read too, so that a switch has them at once.
        val none = remember { kotlinx.coroutines.flow.MutableStateFlow<Map<String, EngineProgress>>(emptyMap()) }
        val progress by (previews?.progress ?: none).collectAsState()
        val others = p.setUpEngines.map { it.id }.filter { it != viewer.engine }
        LaunchedEffect(current, ref, ahead, viewer.engine, viewer.statuses, viewer.boostStatuses, viewer.plainStatuses, viewer.deflickerOff, boostOn, progress, others, versus, viewer.otherStatuses, viewer.otherBoostStatuses) {
            val window = LinkedHashMap<Int, PreviewStatus?>()
            val mine = viewer.engine
            // Boosted pictures first: the ring keeps the earlier slots when it has to evict.
            if (boostOn) for (slot in listOfNotNull(current, ref)) window[viewer.ringSlot(mine, boostSlot(slot))] = viewer.boostStatuses[slot]
            // The uncorrected pictures of the frame shown, while the switch is off and Boost does not show.
            if (viewer.plainShown) for (slot in listOfNotNull(current, ref)) window[viewer.ringSlot(mine, plainSlot(slot))] = viewer.plainStatuses[slot]
            for (slot in listOfNotNull(current, ref)) window[viewer.ringSlot(mine, slot)] = viewer.statuses[slot]
            // The second engine's current frame comes right after the active engine's own.
            if (versus != null) {
                if (boostOn) window[viewer.ringSlot(versus, boostSlot(current))] = viewer.otherBoostStatuses[current]
                window[viewer.ringSlot(versus, current)] = viewer.otherStatuses[current]
            }
            if (viewer.plainShown) for (slot in ahead) window[viewer.ringSlot(mine, plainSlot(slot))] = viewer.plainStatuses[slot]
            for (slot in ahead) window[viewer.ringSlot(mine, slot)] = viewer.statuses[slot]
            // Last, so they are the first to go when the ring is full or over its memory limit.
            for (id in others) {
                val statuses = previews?.queuesOf(id)?.normal?.statuses?.value ?: continue
                for (slot in ahead.take(PREREAD_AHEAD).let { listOf(current) + it }) window.putIfAbsent(viewer.ringSlot(id, slot), statuses[slot])
            }
            viewer.ring.request(window)
        }
        val detached by app.frameDetached.collectAsState()
        LaunchedEffect(playback, mode, detached) {
            if (frameHidden(mode, detached)) player.pause()
            while (app.playback.value == PlaybackState.PLAYING) {
                withFrameNanos { now -> player.tick(now) { viewer.playbackPicture(it).mark == null } }
            }
        }
        viewer
    }
}
