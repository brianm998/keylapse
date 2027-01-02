package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.engine.adobe.lightroom.LightroomApp
import io.github.brianm998.keylapse.engine.adobe.lightroom.QuitAnswer
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Passes everything on to [app] and writes down what was asked of it and whether it did it. Being asked to quit is not
 * the same as quitting: Lightroom may show a question and stay open.
 */
class WatchedLightroom(
    private val app: LightroomApp,
    private val time: TimeSource = TimeSource.Monotonic,
    private val beforeOpening: (Path) -> Unit = {},
) : LightroomApp {
    class Quit(val answer: QuitAnswer, internal val asked: TimeMark) {
        /** How long after being asked Lightroom was first seen closed; null when it never was before the next start. */
        @Volatile var closedAfter: Duration? = null
            internal set

        /** Keylapse gives up after 60 s. Later than that, someone had to help. */
        val closedInTime: Boolean get() = closedAfter.let { it != null && it <= LIMIT }
    }

    val opened = CopyOnWriteArrayList<Path>()
    val quits = CopyOnWriteArrayList<Quit>()

    override fun isRunning(): Boolean = app.isRunning().also { open ->
        val last = quits.lastOrNull()
        if (!open && last != null && last.closedAfter == null) last.closedAfter = last.asked.elapsedNow()
    }

    override suspend fun open(catalog: Path) {
        beforeOpening(catalog)
        opened.add(catalog)
        app.open(catalog)
    }

    override suspend fun quit(): QuitAnswer = app.quit().also { quits += Quit(it, time.markNow()) }

    private companion object {
        val LIMIT = 62.seconds
    }
}
