package io.github.brianm998.keylapse.app.live

import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.LinearGainApproximation
import kotlinx.coroutines.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class LivePreviewTest {
    private fun n(v: Double) = SettingValue.Numeric(v)
    private val approx = LinearGainApproximation(
        "Compensation", "Temperature", "Green",
        mapOf("Compensation" to 0.0, "Temperature" to 5500.0, "Green" to 1.0), 1.0, { r, c -> c / r },
    )
    private fun picture(value: Int, size: Int = 4) = Argb(size, size, IntArray(size * size) { (0xFF shl 24) or (value shl 16) or (value shl 8) or value })
    private fun grey(p: Argb) = p.pixels[0] and 255
    private val base = mapOf("Compensation" to n(0.0))

    @Test
    fun exposureGainDoublesLinearLight() {
        val g = approx.gains(base, mapOf("Compensation" to n(1.0)))
        assertEquals(2f, g[1], 1e-5f)
        assertEquals(g[0], g[2], 1e-5f)
        val brighter = CpuApproximation.apply(picture(100), g)
        assertTrue(grey(brighter) > 100)
        assertEquals(100, grey(picture(100)), "source untouched")
    }

    @Test
    fun warmerTemperatureMovesRedUpAndBlueDown() {
        val g = approx.gains(base, mapOf("Temperature" to n(8000.0)))
        assertTrue(g[0] > 1f && g[2] < 1f)
    }

    @Test
    fun dragIsMarkedApproximateAndRestReplacesIt() = runBlocking {
        val live = LivePreview(this, approx, render = { picture(200) })
        live.setReal(picture(100), base)
        live.drag(mapOf("Compensation" to n(1.0)))
        assertEquals(LiveMark.APPROXIMATE, live.frame.value.mark)
        assertTrue(grey(live.frame.value.picture!!) > 100)
        live.rest()
        yield()
        assertEquals(LiveMark.REAL, live.frame.value.mark)
        assertEquals(200, grey(live.frame.value.picture!!))
    }

    @Test
    fun approximationAlwaysStartsFromLastRealPicture() {
        val live = LivePreview(CoroutineScope(Job()), approx, render = { picture(0) })
        live.setReal(picture(100), base)
        live.drag(mapOf("Compensation" to n(1.0)))
        val once = grey(live.frame.value.picture!!)
        live.drag(mapOf("Compensation" to n(1.0)))
        assertEquals(once, grey(live.frame.value.picture!!))
        live.drag(base)
        assertEquals(100, grey(live.frame.value.picture!!))
        assertEquals(LiveMark.REAL, live.frame.value.mark)
    }

    @Test
    fun controlWithoutApproximationWaitsOnLastRealPicture() {
        val live = LivePreview(CoroutineScope(Job()), approx, render = { picture(0) })
        val real = picture(100)
        live.setReal(real, base)
        live.drag(mapOf("Contrast2012" to n(30.0)))
        assertEquals(LiveMark.WAITING, live.frame.value.mark)
        assertSame(real, live.frame.value.picture)
        val none = LivePreview(CoroutineScope(Job()), null, render = { picture(0) })
        none.setReal(real, base)
        none.drag(mapOf("Compensation" to n(1.0)))
        assertEquals(LiveMark.WAITING, none.frame.value.mark)
    }

    @Test
    fun lateResultNeverReplacesNewerOne() = runBlocking {
        val first = CompletableDeferred<Argb>()
        val saved = mutableListOf<Argb>()
        // The first render ignores cancellation so it can return late.
        val live = LivePreview(this, approx, onReal = { p, _ -> saved += p }, render = { s ->
            if (s["Compensation"] == n(1.0)) withContext(NonCancellable) { first.await() } else picture(150)
        })
        live.setReal(picture(100), base)
        live.rest(mapOf("Compensation" to n(1.0)))
        yield()
        live.rest(mapOf("Compensation" to n(2.0)))
        yield()
        first.complete(picture(50))
        delay(50)
        assertEquals(150, grey(live.frame.value.picture!!))
        assertEquals(listOf(150), saved.map(::grey), "only real, newest pictures reach the cache")
    }

    @Test
    fun approximationUpdateTimeIsRecorded() {
        val w = 1920
        val h = 1280
        val source = Argb(w, h, IntArray(w * h) { 0xFF000000.toInt() or (it * 2654435761L).toInt() })
        val gains = approx.gains(base, mapOf("Compensation" to n(0.7), "Temperature" to n(6500.0)))
        repeat(5) { CpuApproximation.apply(source, gains) }
        val times = (1..20).map { val t = System.nanoTime(); CpuApproximation.apply(source, gains); (System.nanoTime() - t) / 1e6 }
        val median = times.sorted()[times.size / 2]
        val dir = System.getProperty("keylapse.test.outputDir")
        if (dir != null) {
            Files.createDirectories(Path.of(dir))
            Files.writeString(Path.of(dir).resolve("live-approximation-ms.txt"), "1920x1280 CPU median %.2f ms (target < 33)\n".format(median))
        }
        assertTrue(median < 250, "approximation took $median ms")
    }

    @Test
    fun shaderCompiles() {
        assertNotNull(ExposureShader.SKSL)
        val effect = org.jetbrains.skia.RuntimeEffect.makeForShader(ExposureShader.SKSL)
        assertNotNull(effect)
    }
}
