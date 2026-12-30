package io.github.brianm998.keylapse.app.ui.frame

import androidx.compose.runtime.*
import io.github.brianm998.keylapse.app.playback.*
import io.github.brianm998.keylapse.app.state.*
import io.github.brianm998.keylapse.render.preview.PreviewStatus
import io.github.brianm998.keylapse.app.thumbs.EngineProgress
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
    var approximation: ApproximatePreview? = null
    var controls: List<ControlSpec> = emptyList()

    private var dragging = false
    private var decoded = false
    private var generation = 0
    private var latest: Map<String, SettingValue> = emptyMap()
    private var startFile: Path? = null
    private var previous: String? = null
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
        if (dragFrame != 0) finish()
    }

    fun beginDrag() {
        val project = app.sequence.value?.project ?: return
        val frame = app.currentFrame.value
        // In Boost the estimate starts from the normal picture and boosts it itself; the real boosted
        // render arrives from the queue when the slider rests.
        val boost = if (boostActive) approximation?.boostModel() else null
        val preview = LivePreview(scope, approximation, boost = boost, render = { error("Real renders come from the preview queue") })
        val settings = PreviewJobs(project, controls).job(frame).settings
        val mine = ++generation
        live = preview
        dragFrame = frame
        dragging = true
        decoded = false
        latest = settings
        val file = (statuses[frame] as? PreviewStatus.Ready)?.file
        startFile = file
        // Without a real picture there is nothing to approximate from; the queue's picture stays.
        if (file == null) return
        scope.launch {
            val real = withContext(Dispatchers.Default) { LiveImages.decode(file) }
            if (mine != generation) return@launch
            preview.setReal(real, settings)
            decoded = true
            preview.drag(latest)
        }
    }

    /** The slider moved; [project] holds the new value. */
    fun dragTo(project: Project) {
        val preview = live ?: return
        if (!dragging) return
        latest = PreviewJobs(project, controls).job(dragFrame).settings
        if (decoded) preview.drag(latest)
    }

    fun endDrag() {
        if (!dragging) return
        dragging = false
        // An approximation stays until the queue's picture for the new settings is ready.
        if (live?.frame?.value?.mark == LiveMark.REAL || !decoded) finish() else settle()
    }

    /** Called when the queue's statuses or the current frame change. */
    fun settle() {
        if (dragFrame == 0) return
        if (app.currentFrame.value != dragFrame) return finish()
        if (dragging) return
        val ready = (statuses[dragFrame] as? PreviewStatus.Ready)?.file
        if (ready != null && ready != startFile) finish()
    }

    private fun finish() {
        generation++
        live?.release()
        dragging = false
        dragFrame = 0
    }

    /** The picture to show for [slot]: the live one while a drag or its pending render is on this frame. */
    @Composable
    fun shown(slot: Int): Picture {
        val preview = live
        val frame = preview?.frame?.collectAsState()?.value
        val approx = frame?.picture
        if (dragFrame != slot || frame == null || approx == null || frame.mark == LiveMark.REAL) return picture(slot)
        val bitmap = remember(approx) { LiveImages.bitmap(approx) }
        return Picture(bitmap, frame.mark.text)
    }

    /** A boosted picture only once it is ready and loaded; until then the normal one stays, with its usual mark. */
    fun picture(slot: Int): Picture {
        failure?.let { return Picture(null, it) }
        val own = engine == wanted
        if (own && boostActive) {
            val status = boostStatuses[slot]
            if (status is PreviewStatus.Ready) {
                val boosted = ring.picture(ringSlot(engine, boostSlot(slot)), status)
                if (boosted.bitmap != null && boosted.mark == null) return Picture(boosted.bitmap, null, BOOST_LABEL)
            }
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

/** How many frames after the current one are read ahead for an engine that is not shown. */
private const val PREREAD_AHEAD = 2

@Composable
internal fun rememberViewer(session: Session, mode: ViewMode, previews: SequencePreviews?): Viewer? {
    val app = session.app
    val sequence by app.sequence.collectAsState()
    val seq = sequence ?: return null
    val p = seq.project
    if (p.frames.isEmpty()) return null
    // Not keyed on the engine: switching engines keeps the viewer, with its frame, zoom, reference and player.
    return key(app, seq.file, p.sourceFolder, p.frames, p.preview) {
        val viewer = rememberCoroutineScope().let { scope -> remember { Viewer(app, seq.frameCount, scope) } }
        val current by app.currentFrame.collectAsState()
        val playback by app.playback.collectAsState()
        val boost by app.boost.collectAsState()
        val boostOn = boostShown(boost, playback)
        val player = viewer.player
        val ref = if (mode != ViewMode.COMPARE) null else if (viewer.before) -current else viewer.reference
        val ahead = (1..6).mapNotNull {
            val n = current + it
            if (n <= viewer.count) n else if (player.loop) (n - 1) % viewer.count + 1 else null
        }
        SideEffect {
            viewer.wanted = p.engine.id
            viewer.boostActive = boostOn
            viewer.boostPaused = boost && !boostOn
            previews?.setViewer(Viewport(current, ref, ahead))
        }
        DisposableEffect(viewer, previews) { onDispose { previews?.setViewer(null) } }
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
                        queues.statuses.collect { viewer.statuses = it; viewer.settle() }
                    }
                }
        }
        LaunchedEffect(viewer) { viewer.ring.run(p.edge) }
        LaunchedEffect(current) { viewer.settle() }
        // The other set-up engines: their pictures near the current frame are read too, so that a switch has them at once.
        val none = remember { kotlinx.coroutines.flow.MutableStateFlow<Map<String, EngineProgress>>(emptyMap()) }
        val progress by (previews?.progress ?: none).collectAsState()
        val others = p.setUpEngines.map { it.id }.filter { it != viewer.engine }
        LaunchedEffect(current, ref, ahead, viewer.engine, viewer.statuses, viewer.boostStatuses, boostOn, progress, others) {
            val window = LinkedHashMap<Int, PreviewStatus?>()
            val mine = viewer.engine
            // Boosted pictures first: the ring keeps the earlier slots when it has to evict.
            if (boostOn) for (slot in listOfNotNull(current, ref)) window[viewer.ringSlot(mine, boostSlot(slot))] = viewer.boostStatuses[slot]
            for (slot in listOfNotNull(current, ref) + ahead) window[viewer.ringSlot(mine, slot)] = viewer.statuses[slot]
            // Last, so they are the first to go when the ring is full or over its memory limit.
            for (id in others) {
                val statuses = previews?.queuesOf(id)?.normal?.statuses?.value ?: continue
                for (slot in ahead.take(PREREAD_AHEAD).let { listOf(current) + it }) window.putIfAbsent(viewer.ringSlot(id, slot), statuses[slot])
            }
            viewer.ring.request(window)
        }
        LaunchedEffect(playback, mode) {
            if (mode != ViewMode.FRAME) player.pause()
            while (app.playback.value == PlaybackState.PLAYING) {
                withFrameNanos { now -> player.tick(now) { viewer.picture(it).mark == null } }
            }
        }
        viewer
    }
}
