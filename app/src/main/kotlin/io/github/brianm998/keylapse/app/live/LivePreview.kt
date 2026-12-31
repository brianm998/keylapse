package io.github.brianm998.keylapse.app.live

import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.ApproximatePreview
import io.github.brianm998.keylapse.engine.BoostModel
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

internal data class LiveFrame(val picture: Argb?, val mark: LiveMark)

/**
 * Live feedback for one frame while a slider is dragged. Always approximates from the last real preview,
 * never from an approximate one. Approximate pictures stay in [frame] only: they are not handed to the cache,
 * to deflicker measurement or to final rendering. Single-threaded: call from one thread (the UI).
 */
internal class LivePreview(
    private val scope: CoroutineScope,
    private val approximation: ApproximatePreview?,
    /** Applies gains to a picture; the GPU shader draws it on screen, the CPU one is the default. */
    private val apply: (Argb, FloatArray, BoostModel?) -> Argb = CpuApproximation::apply,
    /** A real render of the given settings; it is cancelled when a newer one is asked for. */
    private val render: suspend (Map<String, SettingValue>) -> Argb,
    /**
     * Set while Boost is on: the real pictures given to [setReal] are the normal ones, and every approximation is
     * boosted from them (gains first, then the boost), so no unboosted picture is shown during the drag.
     */
    private val boost: BoostModel? = null,
    /**
     * Boost is on and the pictures are real boosted renders: nothing is estimated. Nothing is shown until the first
     * picture from [setRendered], and each one is shown unchanged (marked approximate) until the next.
     */
    private val proxyOnly: Boolean = false,
    /** Called with each real picture so the caller can cache it. Never called for approximate ones. */
    private val onReal: (Argb, Map<String, SettingValue>) -> Unit = { _, _ -> },
) {
    private val state = MutableStateFlow(LiveFrame(null, LiveMark.REAL))
    val frame: StateFlow<LiveFrame> = state

    private var real: Argb? = null
    private var realSettings: Map<String, SettingValue> = emptyMap()
    private var current: Map<String, SettingValue> = emptyMap()
    private var generation = 0L
    private var pending: Job? = null

    /**
     * True once a real picture of this drag (rendered from the frame's proxy, see [DragRenders]) has arrived through
     * [setRendered]. From then on the shown picture is always marked approximate, never waiting, and it is built
     * from the newest such picture. Under Boost that picture is already boosted, so no boost is applied to it again.
     */
    var rendered = false
        private set

    private fun boostNow(): BoostModel? = if (rendered) null else boost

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
            state.value = LiveFrame(apply(base, approximation.gains(realSettings, settings), boostNow()), LiveMark.APPROXIMATE)
        } else if (rendered) {
            // Waiting only lasts until the first real picture of the drag: after it, the newest one stays.
            state.value = LiveFrame(base, LiveMark.APPROXIMATE)
        } else {
            // A control without an approximation: still boosted, with no gains, so the boost stays on screen.
            val shown = if (boost != null) apply(base, UNIT_GAINS, boost) else base
            state.value = LiveFrame(shown, LiveMark.WAITING)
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

    private companion object {
        val UNIT_GAINS = floatArrayOf(1f, 1f, 1f)
    }
}
