package io.github.brianm998.keylapse.app.state

import io.github.brianm998.keylapse.project.EngineRef
import io.github.brianm998.keylapse.project.Project

/**
 * One step: the command's name and the project as it is after the step. [from] is the engine that was active when
 * the step began (null: the same one as in [after]). Undo and redo show the engine the step edited, see [shownOnUndo].
 */
data class HistoryEntry(
    val name: String,
    val after: Project,
    val mergeKey: String?,
    val timeMillis: Long,
    val from: EngineRef? = null,
) {
    /** The step changed the active engine (a re-created set of keyframes or a new version). */
    val switched: Boolean get() = from != null && from != after.engine

    /** The engine shown after undoing this step: the one that was active before it, or else the one it edited. */
    val shownOnUndo: EngineRef get() = if (switched) from!! else after.engine
}

/**
 * The undo history. [position] is the number of entries applied: 0 is the project as opened,
 * [entries].size is the newest. Projects are immutable, so each entry keeps its result and
 * undo, redo and jumping just pick one.
 */
data class History(
    val initial: Project,
    val entries: List<HistoryEntry> = emptyList(),
    val position: Int = 0,
) {
    init {
        require(position in 0..entries.size) { "history position $position is outside 0-${entries.size}" }
    }

    val project: Project get() = if (position == 0) initial else entries[position - 1].after
    val canUndo: Boolean get() = position > 0
    val canRedo: Boolean get() = position < entries.size

    /** Names for the history list, oldest first, starting with the opened state. */
    val labels: List<String> get() = listOf("Open") + entries.map { it.name }

    fun undo(): History = if (canUndo) copy(position = position - 1) else this

    fun redo(): History = if (canRedo) copy(position = position + 1) else this

    /** Moves to [index] in [labels] (0 is the opened state). */
    fun jumpTo(index: Int): History {
        require(index in 0..entries.size) { "no history entry $index" }
        return copy(position = index)
    }

    /**
     * Records [result] of [command]. Redo entries are dropped. If the newest applied entry has
     * the same merge key and is no older than [mergeWindowMillis], it is replaced instead, so a
     * slider drag is one step.
     */
    fun record(
        command: EditCommand,
        result: Project,
        nowMillis: Long,
        mergeWindowMillis: Long,
        from: EngineRef = result.engine,
        name: String = command.name,
    ): History {
        val key = command.mergeKey
        val last = entries.getOrNull(position - 1)
        val kept = entries.subList(0, position)
        // A plain switch of engine between two edits is not a step, but it must not merge them.
        val merge = last != null && key != null && last.mergeKey == key && last.after.engine == from &&
            nowMillis - last.timeMillis <= mergeWindowMillis
        return if (merge) {
            copy(entries = kept.dropLast(1) + HistoryEntry(name, result, key, nowMillis, last!!.from))
        } else {
            copy(entries = kept + HistoryEntry(name, result, key, nowMillis, from), position = position + 1)
        }
    }
}
