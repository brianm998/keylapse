package io.github.brianm998.keylapse.app.live

import io.github.brianm998.keylapse.app.state.Settings
import io.github.brianm998.keylapse.core.SettingValue
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DragTimingTest {
    private val lines = ArrayList<String>()
    private var now = 0L

    @AfterTest fun reset() {
        DragTiming.enabled = false
        DragTiming.sink = { System.err.println(it) }
        DragTiming.clock = System::nanoTime
    }

    private fun on() {
        DragTiming.sink = { lines += it }
        DragTiming.clock = { now }
        DragTiming.enabled = true
        DragTiming.begin()
    }

    private fun s(v: Double) = mapOf("exposure" to SettingValue.Numeric(v))

    @Test fun `is off by default and logs nothing`() {
        assertFalse(DragTiming.enabled)
        assertFalse(Settings().logDragTimes)
        assertFalse(Settings().dragTimesLogged)
        DragTiming.sink = { lines += it }
        DragTiming.step(s(1.0), 5_000_000)
        DragTiming.rendered(s(1.0))
        DragTiming.frame()
        assertTrue(lines.isEmpty())
    }

    @Test fun `the switch only counts while debug behaviours is on`() {
        assertFalse(Settings(logDragTimes = true).dragTimesLogged)
        assertTrue(Settings(debugBehaviours = true, logDragTimes = true).dragTimesLogged)
    }

    @Test fun `logs step render and frame times and nothing else`() {
        on()
        now = 1_000_000
        DragTiming.step(s(1.0), 2_500_000)
        DragTiming.step(s(2.0), null)
        now = 21_000_000
        DragTiming.rendered(s(1.0))
        DragTiming.frame()
        now = 37_000_000
        DragTiming.frame()
        assertEquals(
            listOf(
                "drag step: estimate shown in 2.5 ms",
                "drag step: render shown in 20.0 ms",
                "drag frame: 16.0 ms after the one before",
            ),
            lines,
        )
    }
}
