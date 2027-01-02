package io.github.brianm998.keylapse.app.state

import io.github.brianm998.keylapse.core.KeyframeLayer
import io.github.brianm998.keylapse.project.EngineRef
import io.github.brianm998.keylapse.project.Project
import io.github.brianm998.keylapse.project.ProjectFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.nio.file.Path
import java.time.Clock
import kotlin.coroutines.CoroutineContext

/** How long a frame must stay the current one, with playback stopped, to count as reviewed. */
const val REVIEW_DWELL_MILLIS = 1_000L

enum class ViewMode { FRAME, GRID, COMPARE }

enum class PlaybackState { STOPPED, PLAYING }

/** Which frames the filmstrip, the grid and the curves show. Only a view setting: never saved. */
enum class FrameFilter { ALL, KEYFRAMES }

/** Sorted frame numbers that have a keyframe on at least one control. This is the rule behind the ◆ mark. */
fun keyframeFrames(layer: KeyframeLayer): List<Int> =
    layer.byControl.values.flatMap { track -> track.frames.map { it.frame } }.distinct().sorted()

/** Boost shows pictures only while nothing plays: boosting every frame of a playing sequence would stall it. */
fun boostShown(boost: Boolean, playback: PlaybackState): Boolean = boost && playback == PlaybackState.STOPPED

/** The sequence that is open: the project file and its current content. */
data class OpenSequence(val file: Path, val project: Project) {
    val frameCount: Int get() = project.frames.size
}

/** Frames chosen by the user, 1-based. Shared by every view, the strip, the curves and the keyframe list. */
data class Selection(val frames: Set<Int> = emptySet())

sealed interface EditResult {
    data object Applied : EditResult

    /** The command left the project as it was; nothing was recorded. */
    data object NoChange : EditResult

    data class Rejected(val reason: String) : EditResult
}

/**
 * The one holder of app state. Everything is exposed as [StateFlow]; the views read these and
 * call the methods. Plain Kotlin: the scope and clock are injected and no Compose is involved.
 */
class AppState(
    scope: CoroutineScope,
    private val clock: Clock = Clock.systemUTC(),
    private val mergeWindowMillis: Long = 1_000,
    autosaveDelayMillis: Long = 1_000,
    ioContext: CoroutineContext = Dispatchers.IO,
    saveFile: (Path, Project) -> Unit = { file, project -> ProjectFile.save(file, project) },
) {
    // Held for every change, so the views are told only after it is released; see [PublishingLock].
    private val lock = PublishingLock()
    internal val deflicker = DeflickerController(this, scope, lock)

    private val _sequence = lock.flow<OpenSequence?>(null)

    /** Preview Sequence: waits for every picture, then plays from frame 1. */
    val sequencePreview = SequencePreview({ _sequence.value?.project }, runs = deflicker, scope = scope, uncorrected = { deflickerOff && hasDeflickerOffsets() })
    private val _currentFrame = lock.flow(1)
    private val _selection = lock.flow(Selection())
    private val _viewMode = MutableStateFlow(ViewMode.FRAME)
    private val _frameDetached = MutableStateFlow(false)
    private val _frameRaise = MutableStateFlow(0)
    private val _playback = lock.flow(PlaybackState.STOPPED)
    private val _history = lock.flow<History?>(null)
    private val _frameFilter = lock.flow(FrameFilter.ALL)
    private val _boost = lock.flow(false)
    private val _boostBlocked = MutableStateFlow<String?>(null)
    private val _deflickerShown = lock.flow(true)

    val sequence: StateFlow<OpenSequence?> = _sequence
    val currentFrame: StateFlow<Int> = _currentFrame
    val selection: StateFlow<Selection> = _selection
    val viewMode: StateFlow<ViewMode> = _viewMode
    val playback: StateFlow<PlaybackState> = _playback

    /** True while the frame view is in its own window. Never true with no sequence open, and never saved. */
    val frameDetached: StateFlow<Boolean> = _frameDetached

    /** Counts requests to bring the frame window forward; a change means "raise it". */
    val frameRaise: StateFlow<Int> = _frameRaise

    private val _exporting = MutableStateFlow(false)

    /** True while an export is checking or rendering; background work such as proxy building gives way to it. */
    val exporting: StateFlow<Boolean> = _exporting

    fun setExporting(on: Boolean) { _exporting.value = on }
    val history: StateFlow<History?> = _history
    val frameFilter: StateFlow<FrameFilter> = _frameFilter

    /**
     * Boost: view photos at the engine's maximum vibrance and saturation. A view setting only: it is outside
     * [History] and [Project], is never saved, and is off whenever a project is opened or closed.
     */
    val boost: StateFlow<Boolean> = _boost

    /**
     * Deflicker: whether the pictures of the Frame view and of playback carry the deflicker correction. A view setting
     * only, like [boost]: outside [History] and [Project], never saved. It is on whenever a sequence opens or closes,
     * a deflicker run is applied, the offsets are cleared, or the active engine has no offsets.
     */
    val deflickerShown: StateFlow<Boolean> = _deflickerShown

    /** True when the Frame view and playback show the pictures without the correction. */
    val deflickerOff: Boolean get() = !_deflickerShown.value

    /** Why Boost cannot be used (the engine lacks a control), or null when it can. */
    val boostBlocked: StateFlow<String?> = _boostBlocked

    private val saver = Autosave(scope, lock, clock, { _sequence.value }, autosaveDelayMillis, ioContext, saveFile)
    val saveStatus: StateFlow<SaveStatus> get() = saver.status

    /** Opens [project], saved at [file]. Anything unsaved in the previous sequence is saved first. */
    fun open(file: Path, project: Project) {
        lock.locked { openLocked(file, project) }
        // After the release, so the filter and the view are never seen apart. Nothing else reads them in between.
        if (shownKeyframes().isNotEmpty()) _viewMode.value = ViewMode.GRID
    }

    private fun openLocked(file: Path, project: Project) {
        saver.flush()
        saver.reset()
        deflicker.reset(project.analysis)
        _history.value = History(project)
        _sequence.value = OpenSequence(file, project)
        anchor = 1
        _currentFrame.value = 1
        _selection.value = Selection()
        _frameFilter.value = FrameFilter.ALL
        _boost.value = false
        _deflickerShown.value = true
        _playback.value = PlaybackState.STOPPED
        sequencePreview.reset()
        restartDwell()
        val keyed = shownKeyframes()
        if (keyed.isNotEmpty()) {
            // The keypoint view: the Keyframes filter, with a current frame the filter shows.
            _frameFilter.value = FrameFilter.KEYFRAMES
            if (1 !in keyed) {
                anchor = keyed.first()
                _currentFrame.value = keyed.first()
            }
            pruneSelection()
        }
    }

    /** The keypoint view: Grid with the Keyframes filter. The selection keeps only the frames it shows. */
    fun showKeyframes() {
        setFrameFilter(FrameFilter.KEYFRAMES)
        _viewMode.value = ViewMode.GRID
    }

    /** The keyframe frames of the active engine that lie within the open sequence. */
    private fun shownKeyframes(): List<Int> {
        val seq = _sequence.value ?: return emptyList()
        return keyframeFrames(seq.project.keyframes).filter { it in 1..seq.frameCount }
    }

    /** Saves unsaved edits and leaves no sequence open. */
    fun closeSequence() = lock.locked {
        saver.flush()
        saver.reset()
        deflicker.reset(null)
        _history.value = null
        _sequence.value = null
        _currentFrame.value = 1
        _selection.value = Selection()
        _frameFilter.value = FrameFilter.ALL
        _boost.value = false
        _deflickerShown.value = true
        _playback.value = PlaybackState.STOPPED
        sequencePreview.reset()
        restartDwell()
        closeFrameWindow()
    }

    /** Moves the frame view into its own window; the main view becomes Grid. Does nothing with no sequence open. */
    fun openFrameWindow() {
        if (_sequence.value == null || _frameDetached.value) return
        // Detached first, so no observer sees "not Frame and not detached".
        _frameDetached.value = true
        _viewMode.value = ViewMode.GRID
    }

    /** Puts the frame view back as the main view. */
    fun closeFrameWindow() {
        if (!_frameDetached.value) return
        _viewMode.value = ViewMode.FRAME
        _frameDetached.value = false
    }

    /** Saves unsaved edits now and leaves the sequence open. */
    fun save() = lock.locked { saver.flush() }

    /** Saves unsaved edits. Call on closing. */
    fun close() = lock.locked { deflicker.cancel(); saver.flush() }

    fun execute(command: EditCommand): EditResult = lock.locked {
        val h = _history.value ?: return EditResult.Rejected("no sequence is open")
        // The open project, not the history's snapshot: a plain engine switch is not a history step.
        val current = _sequence.value!!.project
        var otherRemoved = false
        val result = try {
            command.apply(current).let { applied ->
                if (applied === current || !command.changesKeyframeFrames()) applied
                else syncKeyframeFrames(current, applied, command).also { otherRemoved = it.otherEnginesRemoved }.project
            }.let { synced -> if (synced === current) synced else trackReviews(current, synced, command) }
        } catch (e: IllegalArgumentException) {
            return EditResult.Rejected(e.message ?: "invalid edit")
        } catch (e: IllegalStateException) {
            return EditResult.Rejected(e.message ?: "invalid edit")
        }
        if (result === current) return EditResult.NoChange
        val window = when {
            !gesture -> mergeWindowMillis
            gestureFirst -> Long.MIN_VALUE
            else -> Long.MAX_VALUE
        }
        if (gesture) gestureFirst = false
        val name = if (otherRemoved) "${command.name} (also in other engines)" else command.name
        publish(h.record(command, result, clock.millis(), window, from = current.engine, name = name), result)
        if (command is EditCommand.ApplyDeflicker || command is EditCommand.ClearDeflicker) _deflickerShown.value = true
        EditResult.Applied
    }

    private var gesture = false
    private var gestureFirst = false

    /** Until [endGesture], every edit with the same merge key (a slider drag) is one undo step, however long it takes. */
    fun beginGesture() = lock.locked { gesture = true; gestureFirst = true }

    fun endGesture() = lock.locked { gesture = false; gestureFirst = false }

    fun undo() = lock.locked { _history.value?.let { if (it.canUndo) restore(it.undo()) } }

    fun redo() = lock.locked { _history.value?.let { if (it.canRedo) restore(it.redo()) } }

    /** Jumps to an entry of [History.labels]; 0 is the opened state. */
    fun jumpToHistory(index: Int) = lock.locked {
        _history.value?.let { if (index != it.position) restore(it.jumpTo(index)) }
    }

    /**
     * Makes [engine] the active one of the open project without a history step: both engines keep what they have,
     * and redo steps stay. Anything running for the old engine (a deflicker run) is stopped. False when nothing changed.
     */
    fun switchEngine(engine: EngineRef): Boolean = lock.locked {
        val seq = _sequence.value ?: return false
        if (engine.id == seq.project.engine.id) return false
        val next = seq.project.withEngine(engine)
        _sequence.value = seq.copy(project = next)
        deflicker.reset(next.analysis)
        if (next.deflicker.offsets.isEmpty()) _deflickerShown.value = true
        pruneSelection()
        restartDwell()
        saver.markChanged()
        true
    }

    // ---- reviewing: which keyframe frames of the active engine the user has looked at ----

    private var dwellSince: Long? = null

    private fun restartDwell() { dwellSince = if (_playback.value == PlaybackState.STOPPED) clock.millis() else null }

    /**
     * Counts the current frame as reviewed once it has been the current frame for [REVIEW_DWELL_MILLIS] with playback
     * stopped. Call it regularly (a quarter of a second is enough); the time comes from the injected clock. Playing or
     * scrubbing past a frame restarts the wait. Returns true when a frame was marked reviewed.
     */
    fun reviewTick(): Boolean = lock.locked {
        val since = dwellSince ?: return false
        val seq = _sequence.value ?: return false
        val frame = _currentFrame.value
        if (frame !in seq.project.unreviewed || clock.millis() - since < REVIEW_DWELL_MILLIS) return false
        markReviewed(setOf(frame))
    }

    /**
     * Marks [frames] of the active engine as reviewed. Reviewing is saved but is not an edit: there is no history step,
     * and it never blocks an export. False when nothing was marked.
     */
    fun markReviewed(frames: Set<Int>): Boolean = lock.locked {
        val seq = _sequence.value ?: return false
        val marks = seq.project.unreviewed
        val next = marks - frames
        if (next == marks) return false
        _sequence.value = seq.copy(project = seq.project.withUnreviewed(next))
        saver.markChanged()
        true
    }

    /** The Mark all reviewed action: clears the active engine's marks only. */
    fun markAllReviewed(): Boolean = markReviewed(_sequence.value?.project?.unreviewed.orEmpty())

    /**
     * Remembers the photo format chosen in the Export dialog in the open project. It is a choice, not an edit: there is
     * no history step, and undo and redo leave it as it is. [name] is a photo format name, or null for the default.
     */
    fun setExportPhotoFormat(name: String?): Boolean = lock.locked {
        val seq = _sequence.value ?: return false
        if (seq.project.exportPhotoFormat == name) return false
        _sequence.value = seq.copy(project = seq.project.copy(exportPhotoFormat = name))
        saver.markChanged()
        true
    }

    /** Remembers the program that makes the Adobe engine's finals, in the same way; null is the engine's own. */
    fun setExportFinals(id: String?): Boolean = lock.locked {
        val seq = _sequence.value ?: return false
        if (seq.project.exportFinals == id) return false
        _sequence.value = seq.copy(project = seq.project.copy(exportFinals = id))
        saver.markChanged()
        true
    }

    private var anchor = 1

    fun chooseFrame(frame: Int) = selectFrame(frame, extend = false, toggle = false)

    /** Shift keeps the last click as anchor, including when a range shrinks or reverses. */
    fun selectFrame(frame: Int, extend: Boolean, toggle: Boolean) = lock.locked {
        val n = clampFrame(frame)
        val old = _selection.value.frames
        val range = minOf(anchor, n)..maxOf(anchor, n)
        val shown = shownFrames()
        val frames = when {
            extend && toggle -> old + range.filter { shown == null || it in shown }
            extend -> range.filter { shown == null || it in shown }.toSet()
            toggle && n in old -> old - n
            toggle -> old + n
            else -> setOf(n)
        }.let { if (shown == null) it else it.filter { f -> f in shown }.toSet() }
        if (!extend) anchor = n
        if (_currentFrame.value != n) restartDwell()
        _currentFrame.value = n
        _selection.value = Selection(frames)
    }

    /** Moves the current frame (playback, scrubbing) without touching the selection. */
    fun setCurrentFrame(frame: Int) = lock.locked {
        val n = clampFrame(frame)
        if (_currentFrame.value != n) restartDwell()
        _currentFrame.value = n
    }

    /** Every frame that has a keyframe on any slider of the current engine, ascending. */
    private fun allKeyframeFrames(): List<Int> = _sequence.value?.project?.let { keyframeFrames(it.keyframes) }.orEmpty()

    fun previousKeyframe(): Int? = allKeyframeFrames().lastOrNull { it < _currentFrame.value }

    fun nextKeyframe(): Int? = allKeyframeFrames().firstOrNull { it > _currentFrame.value }

    /** Jumps to the nearest keyframe frame before the current one; false when there is none. */
    fun jumpToPreviousKeyframe(): Boolean = lock.locked { previousKeyframe()?.also { setCurrentFrame(it) } != null }

    fun jumpToNextKeyframe(): Boolean = lock.locked { nextKeyframe()?.also { setCurrentFrame(it) } != null }

    /**
     * Copies the current frame's slider values onto the next keyframe and jumps there. False when there is no
     * open sequence or later keyframe, or the edit was rejected.
     */
    fun copySettingsToNextKeyframe(): Boolean = lock.locked {
        if (_sequence.value == null) return@locked false
        val target = nextKeyframe() ?: return@locked false
        if (execute(EditCommand.CopySettings(_currentFrame.value, target)) is EditResult.Rejected) return@locked false
        setCurrentFrame(target)
        true
    }

    fun setSelection(frames: Set<Int>) = lock.locked {
        val max = _sequence.value?.frameCount ?: 0
        val shown = shownFrames()
        _selection.value = Selection(frames.filter { it in 1..max && (shown == null || it in shown) }.toSet())
    }

    /** Changes what the views show. Hidden frames leave the selection; the current frame stays. */
    fun setFrameFilter(filter: FrameFilter) = lock.locked {
        _frameFilter.value = filter
        pruneSelection()
    }

    /** The frames the filter shows, or null when it shows every frame. */
    private fun shownFrames(): Set<Int>? {
        if (_frameFilter.value == FrameFilter.ALL) return null
        val seq = _sequence.value ?: return emptySet()
        return keyframeFrames(seq.project.keyframes).filter { it in 1..seq.frameCount }.toSet()
    }

    private fun pruneSelection() {
        val shown = shownFrames() ?: return
        val old = _selection.value.frames
        if (old.any { it !in shown }) _selection.value = Selection(old.filter { it in shown }.toSet())
    }

    /** Changing the view never changes the current frame or the selection. */
    fun setViewMode(mode: ViewMode) {
        if (mode == ViewMode.FRAME && _frameDetached.value) _frameRaise.value += 1 else _viewMode.value = mode
    }

    fun setBoost(on: Boolean) {
        _boost.value = on && _boostBlocked.value == null
        lock.publish()
    }

    fun toggleBoost() = setBoost(!_boost.value)

    /** Whether the active engine has deflicker offsets to show or hide. */
    fun hasDeflickerOffsets(): Boolean = _sequence.value?.project?.deflicker?.offsets?.isNotEmpty() == true

    /** Shows or hides the deflicker correction in the Frame view and playback; always on when there are no offsets. */
    fun setDeflickerShown(on: Boolean) {
        lock.locked {
            _deflickerShown.value = on || !hasDeflickerOffsets()
            sequencePreview.settingChanged()
        }
    }

    fun toggleDeflicker() = setDeflickerShown(!_deflickerShown.value)

    /** Set by the interface from the engine in use. A reason turns Boost off and keeps it off. */
    fun setBoostBlocked(reason: String?) {
        _boostBlocked.value = reason
        if (reason != null) _boost.value = false
        lock.publish()
    }

    fun setPlayback(state: PlaybackState) = lock.locked {
        if (_playback.value == state) return@locked
        _playback.value = state
        sequencePreview.playbackChanged(state)
        restartDwell()
    }

    private fun clampFrame(frame: Int): Int = frame.coerceIn(1, maxOf(1, _sequence.value?.frameCount ?: 1))

    /**
     * Shows the project at the history's new position with the engine the moved-over step edited: going back
     * over a step shows the engine it began with (or the one it edited), going forward the one it ended with.
     */
    private fun restore(h: History) {
        val old = _history.value!!
        val engine = when {
            h.position < old.position -> old.entries[h.position].shownOnUndo
            else -> old.entries.getOrNull(h.position - 1)?.after?.engine ?: h.project.engine
        }
        val now = _sequence.value!!.project
        val shown = h.project.let { if (it.engine == engine) it else it.copy(engine = engine) }
            .let {
                if (it.exportPhotoFormat == now.exportPhotoFormat && it.exportFinals == now.exportFinals) it
                else it.copy(exportPhotoFormat = now.exportPhotoFormat, exportFinals = now.exportFinals)
            }
            .let { carryReviews(it, _sequence.value!!.project) }
        publish(h, shown, resetDeflicker = true)
    }

    /**
     * Reviewing is not an undo step, so a frame the user has reviewed since stays reviewed when undo, redo or a jump
     * shows a snapshot that still marked it. A restored project that has no record of an engine has no marks for it.
     */
    private fun carryReviews(shown: Project, current: Project): Project {
        val engines = shown.engines.mapValues { (id, record) ->
            if (record.unreviewed.isEmpty()) record
            else {
                val now = current.recordOf(id)
                record.copy(unreviewed = record.unreviewed - (keyframeFrames(now.keyframes).toSet() - now.unreviewed))
            }
        }
        return if (engines == shown.engines) shown else shown.copy(engines = engines)
    }

    /** [resetDeflicker]: the deflicker controls follow the project's analysis, which an undo or a jump can change. */
    private fun publish(h: History, shown: Project, resetDeflicker: Boolean = false) {
        val seq = _sequence.value!!
        val before = seq.project
        _history.value = h
        _sequence.value = seq.copy(project = shown)
        if (before.engine.id != shown.engine.id) restartDwell()
        if (before.engine.id != shown.engine.id || (resetDeflicker && shown.analysis != before.analysis)) deflicker.reset(shown.analysis)
        pruneSelection()
        if (shown.deflicker.offsets.isEmpty()) _deflickerShown.value = true
        saver.markChanged()
    }
}
