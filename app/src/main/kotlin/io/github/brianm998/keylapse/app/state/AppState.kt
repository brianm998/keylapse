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
    private val lock = Any()
    internal val deflicker = DeflickerController(this, scope, lock)

    private val _sequence = MutableStateFlow<OpenSequence?>(null)
    private val _currentFrame = MutableStateFlow(1)
    private val _selection = MutableStateFlow(Selection())
    private val _viewMode = MutableStateFlow(ViewMode.FRAME)
    private val _playback = MutableStateFlow(PlaybackState.STOPPED)
    private val _history = MutableStateFlow<History?>(null)
    private val _frameFilter = MutableStateFlow(FrameFilter.ALL)
    private val _boost = MutableStateFlow(false)
    private val _boostBlocked = MutableStateFlow<String?>(null)

    val sequence: StateFlow<OpenSequence?> = _sequence
    val currentFrame: StateFlow<Int> = _currentFrame
    val selection: StateFlow<Selection> = _selection
    val viewMode: StateFlow<ViewMode> = _viewMode
    val playback: StateFlow<PlaybackState> = _playback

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

    /** Why Boost cannot be used (the engine lacks a control), or null when it can. */
    val boostBlocked: StateFlow<String?> = _boostBlocked

    private val saver = Autosave(scope, clock, { _sequence.value }, autosaveDelayMillis, ioContext, saveFile)
    val saveStatus: StateFlow<SaveStatus> get() = saver.status

    /** Opens [project], saved at [file]. Anything unsaved in the previous sequence is saved first. */
    fun open(file: Path, project: Project) = synchronized(lock) {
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
        _playback.value = PlaybackState.STOPPED
    }

    /** Saves unsaved edits and leaves no sequence open. */
    fun closeSequence() = synchronized(lock) {
        saver.flush()
        saver.reset()
        deflicker.reset(null)
        _history.value = null
        _sequence.value = null
        _currentFrame.value = 1
        _selection.value = Selection()
        _frameFilter.value = FrameFilter.ALL
        _boost.value = false
        _playback.value = PlaybackState.STOPPED
    }

    /** Saves unsaved edits now and leaves the sequence open. */
    fun save() = synchronized(lock) { saver.flush() }

    /** Saves unsaved edits. Call on closing. */
    fun close() = synchronized(lock) { deflicker.cancel(); saver.flush() }

    fun execute(command: EditCommand): EditResult = synchronized(lock) {
        val h = _history.value ?: return EditResult.Rejected("no sequence is open")
        // The open project, not the history's snapshot: a plain engine switch is not a history step.
        val current = _sequence.value!!.project
        var otherRemoved = false
        val result = try {
            command.apply(current).let { applied ->
                if (applied === current || !command.changesKeyframeFrames()) applied
                else syncKeyframeFrames(current, applied, command).also { otherRemoved = it.otherEnginesRemoved }.project
            }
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
        EditResult.Applied
    }

    private var gesture = false
    private var gestureFirst = false

    /** Until [endGesture], every edit with the same merge key (a slider drag) is one undo step, however long it takes. */
    fun beginGesture() = synchronized(lock) { gesture = true; gestureFirst = true }

    fun endGesture() = synchronized(lock) { gesture = false; gestureFirst = false }

    fun undo() = synchronized(lock) { _history.value?.let { if (it.canUndo) restore(it.undo()) } }

    fun redo() = synchronized(lock) { _history.value?.let { if (it.canRedo) restore(it.redo()) } }

    /** Jumps to an entry of [History.labels]; 0 is the opened state. */
    fun jumpToHistory(index: Int) = synchronized(lock) {
        _history.value?.let { if (index != it.position) restore(it.jumpTo(index)) }
    }

    /**
     * Makes [engine] the active one of the open project without a history step: both engines keep what they have,
     * and redo steps stay. Anything running for the old engine (a deflicker run) is stopped. False when nothing changed.
     */
    fun switchEngine(engine: EngineRef): Boolean = synchronized(lock) {
        val seq = _sequence.value ?: return false
        if (engine.id == seq.project.engine.id) return false
        val next = seq.project.withEngine(engine)
        _sequence.value = seq.copy(project = next)
        deflicker.reset(next.analysis)
        pruneSelection()
        saver.markChanged()
        true
    }

    /**
     * Remembers the photo format chosen in the Export dialog in the open project. It is a choice, not an edit: there is
     * no history step, and undo and redo leave it as it is. [name] is a photo format name, or null for the default.
     */
    fun setExportPhotoFormat(name: String?): Boolean = synchronized(lock) {
        val seq = _sequence.value ?: return false
        if (seq.project.exportPhotoFormat == name) return false
        _sequence.value = seq.copy(project = seq.project.copy(exportPhotoFormat = name))
        saver.markChanged()
        true
    }

    private var anchor = 1

    fun chooseFrame(frame: Int) = selectFrame(frame, extend = false, toggle = false)

    /** Shift keeps the last click as anchor, including when a range shrinks or reverses. */
    fun selectFrame(frame: Int, extend: Boolean, toggle: Boolean) = synchronized(lock) {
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
        _currentFrame.value = n
        _selection.value = Selection(frames)
    }

    /** Moves the current frame (playback, scrubbing) without touching the selection. */
    fun setCurrentFrame(frame: Int) = synchronized(lock) { _currentFrame.value = clampFrame(frame) }

    /** Every frame that has a keyframe on any slider of the current engine, ascending. */
    private fun allKeyframeFrames(): List<Int> = _sequence.value?.project?.let { keyframeFrames(it.keyframes) }.orEmpty()

    fun previousKeyframe(): Int? = allKeyframeFrames().lastOrNull { it < _currentFrame.value }

    fun nextKeyframe(): Int? = allKeyframeFrames().firstOrNull { it > _currentFrame.value }

    /** Jumps to the nearest keyframe frame before the current one; false when there is none. */
    fun jumpToPreviousKeyframe(): Boolean = synchronized(lock) { previousKeyframe()?.also { setCurrentFrame(it) } != null }

    fun jumpToNextKeyframe(): Boolean = synchronized(lock) { nextKeyframe()?.also { setCurrentFrame(it) } != null }

    fun setSelection(frames: Set<Int>) = synchronized(lock) {
        val max = _sequence.value?.frameCount ?: 0
        val shown = shownFrames()
        _selection.value = Selection(frames.filter { it in 1..max && (shown == null || it in shown) }.toSet())
    }

    /** Changes what the views show. Hidden frames leave the selection; the current frame stays. */
    fun setFrameFilter(filter: FrameFilter) = synchronized(lock) {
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
    fun setViewMode(mode: ViewMode) { _viewMode.value = mode }

    fun setBoost(on: Boolean) { _boost.value = on && _boostBlocked.value == null }

    fun toggleBoost() = setBoost(!_boost.value)

    /** Set by the interface from the engine in use. A reason turns Boost off and keeps it off. */
    fun setBoostBlocked(reason: String?) {
        _boostBlocked.value = reason
        if (reason != null) _boost.value = false
    }

    fun setPlayback(state: PlaybackState) { _playback.value = state }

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
        val remembered = _sequence.value!!.project.exportPhotoFormat
        val shown = h.project.let { if (it.engine == engine) it else it.copy(engine = engine) }
            .let { if (it.exportPhotoFormat == remembered) it else it.copy(exportPhotoFormat = remembered) }
        publish(h, shown, resetDeflicker = true)
    }

    /** [resetDeflicker]: the deflicker controls follow the project's analysis, which an undo or a jump can change. */
    private fun publish(h: History, shown: Project, resetDeflicker: Boolean = false) {
        val seq = _sequence.value!!
        val before = seq.project
        _history.value = h
        _sequence.value = seq.copy(project = shown)
        if (before.engine.id != shown.engine.id || (resetDeflicker && shown.analysis != before.analysis)) deflicker.reset(shown.analysis)
        pruneSelection()
        saver.markChanged()
    }
}
