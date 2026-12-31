package io.github.brianm998.keylapse.app.live

import io.github.brianm998.keylapse.core.SettingValue

/**
 * The debug log of real slider drags (Settings, Debug behaviours, "Log slider drag times"). Off by default. When it is on,
 * one line goes to the log for each slider step (the time from the step to the first picture that shows it, and what the
 * picture is made from) and for each picture drawn (the time since the one before). The lines hold times and the words
 * "estimate" or "render" only: no path, file name or photo detail. Called from the UI thread; the sink may be called from others.
 */
internal object DragTiming {
    /** Off until the Settings window or the stored settings switch it on. */
    @Volatile var enabled = false

    /** Where lines go; the app's log by default. */
    @Volatile var sink: (String) -> Unit = { System.err.println(it) }

    @Volatile var clock: () -> Long = System::nanoTime

    private val lock = Any()
    private var steps = ArrayList<Pair<Map<String, SettingValue>, Long>>()
    private var lastFrame = 0L

    /** A drag begins: forget the steps and the last picture of the one before. */
    fun begin() {
        if (!enabled) return
        synchronized(lock) { steps = ArrayList(); lastFrame = 0L }
    }

    /** The slider moved to [settings] and the estimate for it, if any, was shown; [estimateNanos] is the time that took. */
    fun step(settings: Map<String, SettingValue>, estimateNanos: Long?) {
        if (!enabled) return
        synchronized(lock) {
            steps += settings to clock()
            if (steps.size > MAX_STEPS) steps.removeAt(0)
        }
        if (estimateNanos != null) sink("drag step: estimate shown in ${ms(estimateNanos)} ms")
    }

    /** A render of [made] arrived: the time since the oldest step it answers (the same value or an older one). */
    fun rendered(made: Map<String, SettingValue>) {
        if (!enabled) return
        val now = clock()
        val since = synchronized(lock) {
            val at = steps.indexOfLast { it.first == made }
            if (at < 0) null else steps[at].second.also { for (i in 0..at) steps.removeAt(0) }
        } ?: return
        sink("drag step: render shown in ${ms(now - since)} ms")
    }

    /** A new picture was drawn. */
    fun frame() {
        if (!enabled) return
        val now = clock()
        val gap = synchronized(lock) { (if (lastFrame == 0L) null else now - lastFrame).also { lastFrame = now } }
        if (gap != null) sink("drag frame: ${ms(gap)} ms after the one before")
    }

    private fun ms(nanos: Long) = "%.1f".format(nanos / 1e6)

    private const val MAX_STEPS = 256
}
