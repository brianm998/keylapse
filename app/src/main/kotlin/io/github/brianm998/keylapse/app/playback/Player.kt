package io.github.brianm998.keylapse.app.playback

import androidx.compose.runtime.*
import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.state.PlaybackState
import io.github.brianm998.keylapse.app.state.ViewMode

/** Frame clock timestamps are monotonic. Keep fractional periods across callbacks. */
internal class Player(private val app: AppState, val count: Int) {
    var fps by mutableIntStateOf(24)
        private set
    var loop by mutableStateOf(false)
    var dropped by mutableLongStateOf(0)
        private set
    private var previous: Long? = null
    private var fraction = 0L

    fun play() {
        if (count == 0) return
        if (app.currentFrame.value == count) app.setCurrentFrame(1)
        start()
    }

    /** Plays the whole sequence from frame 1, whatever the current frame is. The main view follows [play]'s rule. */
    fun playFromStart() {
        if (count == 0) return
        app.setCurrentFrame(1)
        start()
    }

    private fun start() {
        // Popped out, the frame window already shows the frame: leave the main view alone and do not raise the window.
        if (!app.frameDetached.value) app.setViewMode(ViewMode.FRAME)
        previous = null
        fraction = 0
        dropped = 0
        app.setPlayback(PlaybackState.PLAYING)
    }

    fun pause() = app.setPlayback(PlaybackState.STOPPED)

    fun step(delta: Int) {
        pause()
        app.setCurrentFrame(app.currentFrame.value + delta)
    }

    fun rate(value: Int) {
        require(value in 1..120)
        fps = value
    }

    fun tick(now: Long, available: (Int) -> Boolean) {
        if (app.playback.value != PlaybackState.PLAYING) return
        val last = previous
        previous = now
        if (last == null) return
        val elapsed = (now - last) * fps + fraction
        fraction = elapsed % 1_000_000_000
        val due = elapsed / 1_000_000_000
        if (due == 0L) return
        val current = app.currentFrame.value
        val steps = if (loop) due else minOf(due, (count - current).toLong())
        val next = ((current - 1 + steps) % count).toInt() + 1
        if (steps > 0) {
            dropped += steps - 1 + if (available(next)) 0 else 1
            app.setCurrentFrame(next)
        }
        if (!loop && next == count) pause()
    }
}
