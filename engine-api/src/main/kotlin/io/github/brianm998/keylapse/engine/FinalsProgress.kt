package io.github.brianm998.keylapse.engine

import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * A callback in the coroutine context of a finals call: "[onFinished] photos of this call look finished". It is
 * optional and for display only. An engine that finds no element changes nothing, and the count never decides
 * whether a photo is good. It travels in the context so that `RawEngine.renderFinals` keeps its signature, which
 * the wrappers written `RawEngine by inner` forward unchanged. [onFinished] may be called from any thread.
 */
class FinalsProgress(val onFinished: (Int) -> Unit) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<FinalsProgress>
}

/**
 * Counts the photos of one finals call that look finished, across all its batches and runs. A photo is counted
 * once, whatever its batch is run again. Without a [FinalsProgress] in the context it does nothing.
 */
class FinalsTally private constructor(private val progress: FinalsProgress?) {
    private val seen = HashSet<Int>()

    /** Marks the photos (by frame index) that look finished; reports the new total only when it grew. */
    fun finished(indices: Collection<Int>) {
        val progress = progress ?: return
        val total = synchronized(seen) { if (seen.addAll(indices)) seen.size else return }
        progress.onFinished(total)
    }

    companion object {
        suspend fun current() = FinalsTally(currentCoroutineContext()[FinalsProgress])

        /**
         * The items of a batch that look finished while the program runs, whatever order it works in: those with
         * output, except the most recently touched one, which may still be being written.
         * [touched] is the file's last-modified time, or null when it does not exist.
         */
        fun <T> behindNewest(batch: List<T>, touched: (T) -> Long?): List<T> {
            val present = batch.mapNotNull { item -> touched(item)?.let { item to it } }
            if (present.size < 2) return emptyList()
            val newest = present.maxBy { it.second }.first
            return present.map { it.first }.filter { it !== newest }
        }
    }
}
