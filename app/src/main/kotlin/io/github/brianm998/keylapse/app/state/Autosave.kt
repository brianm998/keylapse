package io.github.brianm998.keylapse.app.state

import io.github.brianm998.keylapse.project.Project
import io.github.brianm998.keylapse.project.ProjectFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import kotlin.coroutines.CoroutineContext

sealed interface SaveStatus {
    /** Nothing open, or nothing edited yet. */
    data object Clean : SaveStatus

    /** Edits wait for the next save. */
    data object Unsaved : SaveStatus

    data class Saved(val at: Instant) : SaveStatus

    /** The last save failed. The edits are still in memory and the next edit or close tries again. */
    data class Failed(val message: String) : SaveStatus
}

/**
 * Saves the open project atomically a short time after an edit, and on [flush]. The delay runs
 * from the first unsaved edit, so steady editing cannot postpone saving forever. A failed save
 * changes [status] and nothing else; [source] still returns the edited project.
 */
internal class Autosave(
    private val scope: CoroutineScope,
    private val guard: PublishingLock,
    private val clock: Clock,
    private val source: () -> OpenSequence?,
    private val delayMillis: Long = 1_000,
    private val ioContext: CoroutineContext = Dispatchers.IO,
    private val saver: (Path, Project) -> Unit = { file, project -> ProjectFile.save(file, project) },
) {
    private val lock = Any()
    private val saveLock = Any()
    private var pending: Job? = null
    private val _status = guard.flow<SaveStatus>(SaveStatus.Clean)
    val status: StateFlow<SaveStatus> = _status

    /** Call after every change to the project. */
    fun markChanged() {
        synchronized(lock) {
            _status.value = SaveStatus.Unsaved
            if (pending?.isActive == true) return@synchronized
            pending = scope.launch {
                delay(delayMillis)
                synchronized(lock) { pending = null }
                withContext(NonCancellable + ioContext) { saveNow() }
            }
        }
        guard.publish()
    }

    /** Forgets pending work, for when a different project is opened. */
    fun reset() {
        synchronized(lock) {
            pending?.cancel()
            pending = null
            _status.value = SaveStatus.Clean
        }
        guard.publish()
    }

    /** Saves now if there is anything unsaved. For closing. */
    fun flush() {
        synchronized(lock) {
            pending?.cancel()
            pending = null
        }
        if (_status.value is SaveStatus.Unsaved || _status.value is SaveStatus.Failed) saveNow()
    }

    private fun saveNow() {
        synchronized(saveLock) {
            val seq = source() ?: return@synchronized
            try {
                saver(seq.file, seq.project)
                val changedSince = source()?.project !== seq.project
                _status.value = if (changedSince) SaveStatus.Unsaved else SaveStatus.Saved(clock.instant())
            } catch (e: Exception) {
                _status.value = SaveStatus.Failed(e.message ?: e::class.simpleName ?: "save failed")
            }
        }
        // Not under [saveLock] either: [flush] takes it while holding the state's lock.
        guard.publish()
    }
}
