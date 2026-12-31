package io.github.brianm998.keylapse.app.live

import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.ApproximatePreview
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** How the shown picture relates to the settings. */
internal enum class LiveMark(val text: String?) {
    /** A real render of the current settings. */
    REAL(null),
    /** The last real render, changed to look like the current settings. */
    APPROXIMATE("approximate"),
    /** The last real render; a control without an approximation is changing, so a render is awaited. */
    WAITING("waiting"),
}

/**
 * What to show. With a [draw] the graphics card makes the picture each time it paints and nothing picture-sized is
 * allocated for a step; [picture] is then made on first use only (tests, machines without a usable GPU). A new frame
 * always counts as a change, even for the same picture, since the numbers behind [draw] may differ.
 */
internal class LiveFrame(picture: Argb?, val mark: LiveMark, val draw: LiveDraw? = null) {
    val picture: Argb? by lazy(LazyThreadSafetyMode.NONE) { picture ?: draw?.cpu() }
}

/** Two neighbouring rungs of the dragged control's ladder and where the value lies between them (0 at [low], 1 at [high]). */
internal class RungPair(val low: Argb, val high: Argb, val t: Double)

/**
 * Live feedback for one frame while a slider is dragged. Always approximates from the last real preview,
 * never from an approximate one. Approximate pictures stay in [frame] only: they are not handed to the cache,
 * to deflicker measurement or to final rendering. Single-threaded: call from one thread (the UI).
 */
internal class LivePreview(
    private val scope: CoroutineScope,
    private val approximation: ApproximatePreview?,
    /** Applies gains to a picture; the GPU shader draws it on screen, the CPU one is the default. */
    private val apply: (Argb, FloatArray) -> Argb = CpuApproximation::apply,
    /** A real render of the given settings; it is cancelled when a newer one is asked for. */
    private val render: suspend (Map<String, SettingValue>) -> Argb,
    /**
     * Boost is on and the pictures are real boosted renders: nothing is estimated. Nothing is shown until the first
     * picture from [setRendered], and each one is shown unchanged (marked approximate) until the next.
     */
    private val proxyOnly: Boolean = false,
    /** Called with each real picture so the caller can cache it. Never called for approximate ones. */
    private val onReal: (Argb, Map<String, SettingValue>) -> Unit = { _, _ -> },
    /** The graphics card draws the estimate and the blend (frames carry a [LiveFrame.draw]); false: the CPU twins make pictures. */
    private val shaded: Boolean = false,
) {
    private val state = MutableStateFlow(LiveFrame(null, LiveMark.REAL))
    val frame: StateFlow<LiveFrame> = state

    private var real: Argb? = null
    private var realSettings: Map<String, SettingValue> = emptyMap()
    private var current: Map<String, SettingValue> = emptyMap()
    private var generation = 0L
    private var pending: Job? = null

    /**
     * A picture blended from a prepared ladder (decision 4637) for the given settings, or null when they are not
     * covered. Tried before the estimate; its picture is marked approximate, never waiting, and needs no real picture.
     */
    var ladder: ((Map<String, SettingValue>) -> Argb?)? = null

    /** The rungs behind [ladder] for the same settings, so that they can be blended on the graphics card. */
    var ladderRungs: ((Map<String, SettingValue>) -> RungPair?)? = null

    /**
     * The proxy picture at the value the drag began at; with it, and [sharpAtStart], a ladder step changes only the sharp
     * picture on screen by `blend - this` (decision 4645), so fine detail stays.
     */
    var ladderStart: Argb? = null

    /** The picture of [setReal] is the full-size one that was on screen when the drag began, made for the starting settings. */
    var sharpAtStart = false

    /** Where the proxies lie on the sharp picture. */
    var proxyArea: ProxyArea = ProxyArea.FULL

    /**
     * True once a real picture of this drag (rendered from the frame's proxy, see [DragRenders]) has arrived through
     * [setRendered]. From then on the shown picture is always marked approximate, never waiting, and it is built
     * from the newest such picture.
     */
    var rendered = false
        private set

    /** A real render arrived from outside (cache or queue) for [settings]. */
    fun setReal(picture: Argb, settings: Map<String, SettingValue>) {
        cancelPending()
        real = picture
        realSettings = settings
        current = settings
        state.value = LiveFrame(picture, LiveMark.REAL)
    }

    /**
     * A real picture made during the drag arrived, rendered from [settings]; [now] are the settings of the slider.
     * It becomes the base of every estimate that follows, and is shown at once (estimated to [now] where it can be).
     */
    fun setRendered(picture: Argb, settings: Map<String, SettingValue>, now: Map<String, SettingValue>) {
        cancelPending()
        real = picture
        realSettings = settings
        rendered = true
        drag(now)
    }

    /** The slider moved: show an approximation of [settings] at once. */
    fun drag(settings: Map<String, SettingValue>) {
        cancelPending()
        current = settings
        if (shaded) ladderRungs?.invoke(settings)?.let { pair ->
            val sharp = real?.takeIf { sharpAtStart && !rendered }
            val start = ladderStart
            val t = pair.t.toFloat()
            val draw = if (sharp != null && start != null) LiveDraw.Difference(sharp, start, pair.low, pair.high, t, proxyArea)
            else LiveDraw.Difference(null, null, pair.low, pair.high, t)
            state.value = LiveFrame(null, LiveMark.APPROXIMATE, draw)
            return
        }
        ladder?.invoke(settings)?.let { state.value = LiveFrame(it, LiveMark.APPROXIMATE); return }
        val base = real ?: return
        if (proxyOnly) {
            if (rendered) state.value = LiveFrame(base, LiveMark.APPROXIMATE)
            return
        }
        val changed = (settings.keys + realSettings.keys).filter { settings[it] != realSettings[it] }
        if (changed.isEmpty()) {
            // A picture from the proxy is never the real thing, even for the settings it was made from.
            state.value = LiveFrame(base, if (rendered) LiveMark.APPROXIMATE else LiveMark.REAL)
        } else if (approximation != null && changed.all(approximation::approximates)) {
            val gains = approximation.gains(realSettings, settings)
            state.value = if (shaded) LiveFrame(null, LiveMark.APPROXIMATE, LiveDraw.Gains(base, gains, apply))
            else LiveFrame(apply(base, gains), LiveMark.APPROXIMATE)
        } else if (rendered) {
            // Waiting only lasts until the first real picture of the drag: after it, the newest one stays.
            state.value = LiveFrame(base, LiveMark.APPROXIMATE)
        } else {
            state.value = LiveFrame(base, LiveMark.WAITING)
        }
    }

    /** The slider rests: ask for a real render, replacing any request still running. */
    fun rest(settings: Map<String, SettingValue> = current) {
        current = settings
        cancelPending()
        val mine = generation
        pending = scope.launch {
            val picture = render(settings)
            // A cancelled render may still return; only the newest request may publish.
            if (mine != generation) return@launch
            real = picture
            realSettings = settings
            state.value = LiveFrame(picture, LiveMark.REAL)
            onReal(picture, settings)
        }
    }

    /** The drag ended and a real picture is shown again: go back to the last real one, without approximation. */
    fun release() {
        cancelPending()
        val base = real
        current = realSettings
        state.value = LiveFrame(base, LiveMark.REAL)
    }

    private fun cancelPending() {
        generation++
        pending?.cancel()
        pending = null
    }
}
