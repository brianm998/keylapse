package io.github.brianm998.keylapse.app.state

import io.github.brianm998.keylapse.core.deflicker.DeflickerState
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.project.Project
import io.github.brianm998.keylapse.render.preview.PreviewCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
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
    /** The pictures counted are the ones without the deflicker correction (the switch was off when they were read). */
    val uncorrected: Boolean = false,
) {
    /** Every frame is ready or failed; a failed frame counts as finished so that it cannot block the start. */
    val finished: Boolean get() = project.frames.isNotEmpty() && waiting == 0 && ready + failed.size >= project.frames.size
}

/** What [SequencePreview] needs from the deflicker run: the controller in the app, a fake in tests. */
internal interface DeflickerRuns {
    /** Starts a run; null when one is going on or there is no sequence. */
    fun start(open: (Project) -> Pair<RawEngine, PreviewCache>): Job?
    /** The run going on now, if any. */
    fun current(): Job?
    /** True when [job] applied a result to the project. */
    fun applied(job: Job): Boolean
    /** Why the last run ended without a result. */
    fun message(): String?
    fun cancel()
}

/** The notice beside Preview Sequence, or null when the correction is current (or an old project has offsets but no analysis). */
fun deflickerNotice(project: Project): String? = when {
    project.analysis?.state == DeflickerState.STALE -> "Deflicker is out of date"
    project.analysis == null && project.deflicker.offsets.isEmpty() -> "Deflicker not applied"
    else -> null
}

sealed interface SequencePreviewState {
    /** Deflicker runs first (its stage is shown from the controller's progress); then the pictures are awaited. */
    data object UpdatingDeflicker : SequencePreviewState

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
class SequencePreview internal constructor(
    private val project: () -> Project?,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val runs: DeflickerRuns? = null,
    private val scope: CoroutineScope? = null,
    /** True while the Deflicker switch is off: the pictures waited for are the uncorrected ones. */
    private val uncorrected: () -> Boolean = { false },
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

    /** Counts each update, so that the end of an update that was cancelled or replaced is ignored. */
    private var updateToken = 0

    /**
     * Update and preview: runs deflicker (or joins the run going on), and when that run applied a result goes on as
     * [request] does. A cancelled, failed or stopped run ends idle with the controller's message and plays nothing.
     * [open] is the caller's engine opener.
     */
    internal fun updateAndPreview(open: (Project) -> Pair<RawEngine, PreviewCache>) {
        val runs = runs ?: return
        val scope = scope ?: return
        val token: Int
        synchronized(this) {
            val current = project() ?: return
            if (current.frames.isEmpty()) return
            val now = _state.value
            if (now is SequencePreviewState.UpdatingDeflicker || now is SequencePreviewState.Waiting ||
                (now is SequencePreviewState.Playing && started)) return
            engine = current.engine.id
            token = ++updateToken
            _state.value = SequencePreviewState.UpdatingDeflicker
        }
        // Outside the monitor: the controller's lock is never taken while this one is held.
        val own = runs.start(open)
        val job = own ?: runs.current()
        if (job == null) {
            val why = runs.message()
            synchronized(this) {
                if (updateToken == token && _state.value is SequencePreviewState.UpdatingDeflicker) {
                    _state.value = SequencePreviewState.Idle(why)
                }
            }
            return
        }
        val stale = synchronized(this) { updateToken != token }
        if (stale) {
            if (own != null) runs.cancel()
            return
        }
        scope.launch {
            job.join()
            // The controller's lock is taken here, outside the monitor; the monitor only compares and sets.
            val applied = runs.applied(job)
            val why = runs.message()
            synchronized(this@SequencePreview) {
                if (updateToken != token || _state.value !is SequencePreviewState.UpdatingDeflicker) return@synchronized
                val current = project()
                if (applied && current != null && current.engine.id == engine) {
                    estimate = PreviewEstimate()
                    _state.value = SequencePreviewState.Waiting(0, current.frames.size, null, emptyList())
                    evaluate()
                } else {
                    _state.value = SequencePreviewState.Idle(why ?: "Deflicker did not finish.")
                }
            }
        }
    }

    /** Starts at once with the pictures there are; the frames without one count as dropped. */
    @Synchronized
    fun playNow() {
        val s = _state.value as? SequencePreviewState.Waiting ?: return
        begin(s.failed)
    }

    /** Ends the update and the wait; cancelling the update cancels the deflicker run. Playing goes on; only the pause ends it. */
    fun cancel() {
        val updating = synchronized(this) {
            val was = _state.value
            if (was is SequencePreviewState.UpdatingDeflicker) updateToken++
            if (was is SequencePreviewState.Waiting || was is SequencePreviewState.UpdatingDeflicker) _state.value = SequencePreviewState.Idle()
            was is SequencePreviewState.UpdatingDeflicker
        }
        if (updating) runs?.cancel()
    }

    /** The sequence was closed or another opened: everything ends, playing included (the player is stopped there). */
    @Synchronized
    fun reset() {
        latest = null
        updateToken++
        _state.value = SequencePreviewState.Idle()
    }

    @Synchronized
    fun observe(readiness: PreviewReadiness) {
        latest = readiness
        evaluate()
    }

    /** The Deflicker switch changed: a reading taken for the other setting says nothing, so the wait goes on for the right pictures. */
    @Synchronized
    fun settingChanged() = evaluate()

    /** From [AppState.setPlayback]. */
    @Synchronized
    fun playbackChanged(playback: PlaybackState) {
        when (val s = _state.value) {
            // Ordinary Play while updating ends only the wish to play afterwards; the deflicker run goes on.
            is SequencePreviewState.UpdatingDeflicker -> if (playback == PlaybackState.PLAYING) {
                updateToken++
                _state.value = SequencePreviewState.Idle()
            }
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
            if (s is SequencePreviewState.Waiting || s is SequencePreviewState.UpdatingDeflicker) {
                updateToken++
                _state.value = SequencePreviewState.Idle()
            }
            return
        }
        val r = latest?.takeIf { it.project == current && it.uncorrected == uncorrected() }
        when (s) {
            is SequencePreviewState.UpdatingDeflicker -> if (current.engine.id != engine) {
                updateToken++
                _state.value = SequencePreviewState.Idle()
            }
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
