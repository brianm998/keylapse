package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.engine.adobe.lightroom.LightroomApp
import io.github.brianm998.keylapse.engine.adobe.lightroom.QuitAnswer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class WatchedLightroomTest {
    private class StandIn : LightroomApp {
        var running = false
        var closes = true
        override fun isRunning() = running
        override suspend fun open(catalog: Path) { running = true }
        override suspend fun quit(): QuitAnswer {
            if (closes) running = false
            return QuitAnswer.ASKED
        }
    }

    private val standIn = StandIn()
    private val time = TestTimeSource()
    private val watched = WatchedLightroom(standIn, time)

    private fun startAndQuit() = runBlocking {
        watched.open(Path.of("a.lrcat"))
        watched.isRunning()
        watched.quit()
    }

    @Test fun closingIsSeen() {
        startAndQuit()
        time += 5.seconds
        watched.isRunning()
        time += 500.seconds
        watched.isRunning()
        assertEquals(listOf(true), watched.quits.map { it.closedInTime })
        assertEquals(5.seconds, watched.quits.single().closedAfter)
    }

    @Test fun beingAskedIsNotEnough() {
        standIn.closes = false
        startAndQuit()
        time += 60.seconds
        watched.isRunning()
        assertEquals(listOf(false), watched.quits.map { it.closedInTime })
    }

    @Test fun closingOnlyAfterSomeoneAnsweredAQuestionDoesNotCount() {
        standIn.closes = false
        startAndQuit()
        time += 70.seconds
        standIn.running = false
        watched.isRunning()
        standIn.closes = true
        startAndQuit()
        watched.isRunning()
        assertEquals(listOf(false, true), watched.quits.map { it.closedInTime })
    }
}
