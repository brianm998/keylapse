package io.github.brianm998.keylapse.app.state

import io.github.brianm998.keylapse.project.Project
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * What the previews of one project say: how many frames are ready, how many still wait or render, which failed.
 * [project] is the one the queues were last given, so that a reading from before an edit is not taken for the new one.
 */
data class PreviewReadiness(
    val project: Project,
    val ready: Int,
    val waiting: Int,
    val failed: List<Int>,
    /** Why the engine cannot render at all; null while nothing is wrong. */
    val unavailable: String? = null,
) {
    /** Every frame is ready or failed; a failed frame counts as finished so that it cannot block the start. */
    val finished: Boolean get() = project.frames.isNotEmpty() && waiting == 0 && ready + failed.size >= project.frames.size
}

sealed interface SequencePreviewState {
    /** Nothing runs. [message] says why the last one ended, such as an engine that cannot render. */
    data class Idle(val message: String? = null) : SequencePreviewState

    /** Waiting for [ready] of [total] pictures; [secondsLeft] is null until the rate is known. */
    data class Waiting(val ready: Int, val total: Int, val secondsLeft: Long?, val failed: List<Int>) : SequencePreviewState

    /** Playing from frame 1. [failed] frames have no picture. */
    data class Playing(val failed: List<Int>) : SequencePreviewState

    /** Played to its end or paused, with the frames that failed. */
    data class Finished(val failed: List<Int>) : SequencePreviewState
}

/**
 * Preview Sequence: waits until every picture of the active engine is ready for the current edits and then plays the
 * whole sequence from frame 1. One holder for the bar, the View menu, the Preview step and the Deflicker panel.
 *
 * It is fed by [observe] with what the previews say; a reading for an older project is ignored, so an edit, an undo or
 * a finished deflicker run while waiting keeps waiting for the new pictures. Ordinary Play, an engine switch, closing
 * the sequence, [cancel] and an engine that cannot render end the wait. The start is sent through [starts], which the
 * frame view turns into a call of the player, so that the player's own state changes on the interface thread.
 */
class SequencePreview(
    private val project: () -> Project?,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val _state = MutableStateFlow<SequencePreviewState>(SequencePreviewState.Idle())
    val state: StateFlow<SequencePreviewState> get() = _state

    /** True while waiting for pictures; the previews let their normal queue work then, even with Boost on. */
    val waiting: Flow<Boolean> get() = _state.map { it is SequencePreviewState.Waiting }

    private val startChannel = Channel<Unit>(Channel.CONFLATED)

    /** One item for each time the sequence should start playing from frame 1. */
    val starts: Flow<Unit> get() = startChannel.receiveAsFlow()

    private var latest: PreviewReadiness? = null
    private var estimate = PreviewEstimate()
    private var engine: String? = null
    /** The player has reported playing since the start was sent. */
    private var started = false

    /** Plays at once when every frame is ready, otherwise waits. Ignored while waiting or playing. */
    @Synchronized
    fun request() {
        val current = project() ?: return
        if (current.frames.isEmpty()) return
        val now = _state.value
        if (now is SequencePreviewState.Waiting || (now is SequencePreviewState.Playing && started)) return
        engine = current.engine.id
        estimate = PreviewEstimate()
        _state.value = SequencePreviewState.Waiting(0, current.frames.size, null, emptyList())
        evaluate()
    }

    /** Starts at once with the pictures there are; the frames without one count as dropped. */
    @Synchronized
    fun playNow() {
        val s = _state.value as? SequencePreviewState.Waiting ?: return
        begin(s.failed)
    }

    /** Ends the wait. Playing goes on; only the pause ends it. */
    @Synchronized
    fun cancel() {
        if (_state.value is SequencePreviewState.Waiting) _state.value = SequencePreviewState.Idle()
    }

    /** The sequence was closed or another opened: everything ends, playing included (the player is stopped there). */
    @Synchronized
    fun reset() {
        latest = null
        _state.value = SequencePreviewState.Idle()
    }

    @Synchronized
    fun observe(readiness: PreviewReadiness) {
        latest = readiness
        evaluate()
    }

    /** From [AppState.setPlayback]. */
    @Synchronized
    fun playbackChanged(playback: PlaybackState) {
        when (val s = _state.value) {
            // Ordinary Play while waiting: it plays what is ready, so the wait is over.
            is SequencePreviewState.Waiting -> if (playback == PlaybackState.PLAYING) _state.value = SequencePreviewState.Idle()
            is SequencePreviewState.Playing -> when {
                playback == PlaybackState.PLAYING -> started = true
                started -> _state.value = SequencePreviewState.Finished(s.failed)
            }
            else -> {}
        }
    }

    private fun begin(failed: List<Int>) {
        started = false
        _state.value = SequencePreviewState.Playing(failed)
        startChannel.trySend(Unit)
    }

    private fun evaluate() {
        val current = project()
        val s = _state.value
        if (current == null) {
            if (s is SequencePreviewState.Waiting) _state.value = SequencePreviewState.Idle()
            return
        }
        val r = latest?.takeIf { it.project == current }
        when (s) {
            is SequencePreviewState.Waiting -> {
                if (current.engine.id != engine) {
                    _state.value = SequencePreviewState.Idle()
                    return
                }
                // A reading from before the last edit says nothing about the new pictures.
                if (r == null) return
                r.unavailable?.let { _state.value = SequencePreviewState.Idle(it); return }
                if (r.finished) {
                    begin(r.failed)
                    return
                }
                val total = current.frames.size
                estimate.observe(nowMillis(), r.ready, r.waiting, false)
                val left = estimate.secondsLeft((total - r.ready - r.failed.size).coerceAtLeast(0), false)
                _state.value = SequencePreviewState.Waiting(r.ready, total, left, r.failed)
            }
            is SequencePreviewState.Finished -> if (r != null && r.finished && r.failed != s.failed) _state.value = SequencePreviewState.Finished(r.failed)
            else -> {}
        }
    }

    companion object {
        /** "412 of 832, about 6 min left"; the failed frames are named so the user knows before playing. */
        fun waitingText(s: SequencePreviewState.Waiting): String {
            val left = s.secondsLeft?.let { ", " + SequenceSteps.timeLeft(it) }.orEmpty()
            return "${s.ready} of ${s.total}$left"
        }

        fun failedText(failed: List<Int>): String =
            if (failed.size == 1) "1 frame failed" else "${failed.size} frames failed"
    }
}
