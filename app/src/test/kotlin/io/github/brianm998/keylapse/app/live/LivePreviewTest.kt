package io.github.brianm998.keylapse.app.live

import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.ColourResponse
import io.github.brianm998.keylapse.engine.LinearGainApproximation
import io.github.brianm998.keylapse.engine.LogSlopes
import kotlinx.coroutines.*
import androidx.compose.ui.graphics.asSkiaBitmap
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class LivePreviewTest {
    private fun n(v: Double) = SettingValue.Numeric(v)
    private val approx = LinearGainApproximation(
        "Compensation", "Temperature", "Green",
        mapOf("Compensation" to 0.0, "Temperature" to 5500.0, "Green" to 1.0), 1.0, tintAxis = { Math.log(it) }, tint = ColourResponse(LogSlopes(0.0, 1.0, 0.0)),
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

    private fun px(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    private fun channel(p: Int, shift: Int) = (p shr shift) and 255
    private val colours = listOf(
        px(200, 100, 50), px(30, 60, 200), px(255, 0, 0), px(250, 250, 10), px(128, 128, 128), px(0, 0, 0),
        px(255, 255, 255), px(90, 100, 95), px(10, 200, 120), px(250, 240, 230),
    )
    private val colourPicture = Argb(colours.size, 1, colours.toIntArray())

    @Test
    fun shaderAgreesWithTheCpuWithinTwoLevels() {
        val gains = floatArrayOf(1.6f, 1.2f, 0.6f)
        val bitmap = LiveImages.bitmap(colourPicture)
        val image = org.jetbrains.skia.Image.makeFromBitmap(bitmap.asSkiaBitmap())
        for (case in listOf(floatArrayOf(1f, 1f, 1f), gains)) {
            val shader = ExposureShader.make(image.makeShader(), case)
            val surface = org.jetbrains.skia.Surface.makeRasterN32Premul(colours.size, 1)
            surface.canvas.drawPaint(org.jetbrains.skia.Paint().also { it.shader = shader })
            val pixels = LiveImages.read(org.jetbrains.skia.Bitmap().also { b -> b.allocN32Pixels(colours.size, 1); surface.readPixels(b, 0, 0) }, colours.size, 1)
            val cpu = CpuApproximation.apply(colourPicture, case)
            for (i in colours.indices) for (shift in intArrayOf(16, 8, 0)) {
                val d = Math.abs(channel(pixels.pixels[i], shift) - channel(cpu.pixels[i], shift))
                assertTrue(d <= 2, "colour $i channel $shift differs by $d")
            }
        }
    }

    @Test
    fun renderedPictureReplacesWaitingForAControlWithoutAnEstimate() {
        val live = LivePreview(CoroutineScope(Job()), approx, render = { picture(0) })
        live.setReal(picture(100), base)
        live.drag(mapOf("Contrast2012" to n(30.0)))
        assertEquals(LiveMark.WAITING, live.frame.value.mark)
        // The first real picture of the drag: the picture changes, and it is "approximate", not "waiting".
        val first = picture(140)
        live.setRendered(first, mapOf("Contrast2012" to n(10.0)), mapOf("Contrast2012" to n(30.0)))
        assertSame(first, live.frame.value.picture)
        assertEquals(LiveMark.APPROXIMATE, live.frame.value.mark)
        // Later steps keep the newest real picture, still approximate, never waiting.
        live.drag(mapOf("Contrast2012" to n(50.0)))
        assertSame(first, live.frame.value.picture)
        assertEquals(LiveMark.APPROXIMATE, live.frame.value.mark)
        val second = picture(160)
        live.setRendered(second, mapOf("Contrast2012" to n(50.0)), mapOf("Contrast2012" to n(50.0)))
        assertSame(second, live.frame.value.picture)
        assertEquals(LiveMark.APPROXIMATE, live.frame.value.mark, "a proxy picture is never marked as the real one")
    }

    @Test
    fun estimateIsMadeFromTheNewestRealPictureAndItsSettings() {
        val live = LivePreview(CoroutineScope(Job()), approx, render = { picture(0) })
        live.setReal(picture(100), base)
        val rendered = picture(100)
        live.setRendered(rendered, mapOf("Compensation" to n(1.0)), mapOf("Compensation" to n(1.0)))
        assertSame(rendered, live.frame.value.picture, "the settings of the picture are the settings shown")
        // Moving exposure on from there is estimated against 1.0 (not against the start of the drag).
        live.drag(mapOf("Compensation" to n(2.0)))
        val up = grey(live.frame.value.picture!!)
        assertTrue(up > 100)
        live.drag(mapOf("Compensation" to n(0.0)))
        assertTrue(grey(live.frame.value.picture!!) < 100)
        assertEquals(LiveMark.APPROXIMATE, live.frame.value.mark)
    }

    @Test
    fun renderedPicturesAreShownAsTheyAre() {
        val live = LivePreview(CoroutineScope(Job()), approx, render = { picture(0) })
        live.setReal(picture(100), base)
        live.drag(mapOf("Contrast2012" to n(30.0)))
        assertEquals(LiveMark.WAITING, live.frame.value.mark)
        val real = picture(100)
        live.setRendered(real, mapOf("Contrast2012" to n(30.0)), mapOf("Contrast2012" to n(30.0)))
        assertSame(real, live.frame.value.picture, "a boosted render is shown as it is")
        live.drag(mapOf("Contrast2012" to n(40.0)))
        assertSame(real, live.frame.value.picture)
    }

    @Test
    fun proxyOnlyShowsNothingEstimatedAndEachRenderedPictureUnchanged() {
        val live = LivePreview(CoroutineScope(Job()), null, render = { picture(0) }, proxyOnly = true)
        live.drag(mapOf("Compensation" to n(1.0)))
        assertNull(live.frame.value.picture)
        val first = picture(100)
        live.setRendered(first, mapOf("Compensation" to n(0.5)), mapOf("Compensation" to n(1.0)))
        assertSame(first, live.frame.value.picture)
        assertEquals(LiveMark.APPROXIMATE, live.frame.value.mark)
        live.drag(mapOf("Compensation" to n(2.0)))
        assertSame(first, live.frame.value.picture, "no gains on a boosted picture")
        val second = picture(150)
        live.setRendered(second, mapOf("Compensation" to n(1.5)), mapOf("Compensation" to n(2.0)))
        assertSame(second, live.frame.value.picture)
    }

    // --- decision 4645: blend on the graphics card, keep the picture sharp ---

    private val fine = 16
    /** Vertical one-pixel lines, mid grey on dark. */
    private fun lines(w: Int = fine, h: Int = fine) = Argb(w, h, IntArray(w * h) { if (it % w % 2 == 0) px(180, 180, 180) else px(60, 60, 60) })
    /** The same picture softened by averaging neighbours, as a small proxy would be. */
    private fun soft(p: Argb, level: Int) = Argb(p.width, p.height, IntArray(p.pixels.size) { px(level, level, level) })

    @Test
    fun differenceEqualsTheSharpPictureAtTheStartingValue() {
        val sharp = lines()
        val proxy = soft(sharp, 120)
        val out = CpuApproximation.difference(sharp, SliderLadder.blend(proxy, picture(200, fine), 0.3), proxy, picture(200, fine), 0.3f)
        assertContentEquals(sharp.pixels, out.pixels)
        val same = CpuApproximation.difference(colourPicture, colourPicture, colourPicture, colourPicture, 0.7f)
        assertContentEquals(colourPicture.pixels, same.pixels, "clipped and dark pixels too")
    }

    @Test
    fun differenceKeepsFineLinesThatTheProxyLacks() {
        val sharp = lines()
        val low = soft(sharp, 120)
        val high = soft(sharp, 150)
        val out = CpuApproximation.difference(sharp, low, low, high, 0.5f)
        // The proxies are flat, so the lines can only come from the sharp picture: contrast stays what it was.
        assertEquals(120, channel(out.pixels[0], 0) - channel(out.pixels[1], 0))
        val plain = SliderLadder.blend(low, high, 0.5)
        assertEquals(0, channel(plain.pixels[0], 0) - channel(plain.pixels[1], 0))
        assertTrue(channel(out.pixels[0], 0) > 180, "and the picture got brighter")
    }

    private fun moved(p: Int, shift: Int, d: Int) = (channel(p, shift) + d).coerceIn(0, 255)

    private fun shaderPicture(draw: LiveDraw, w: Int, h: Int): Argb {
        val surface = org.jetbrains.skia.Surface.makeRasterN32Premul(w, h)
        draw.paint(surface.canvas, w.toFloat(), h.toFloat())
        return LiveImages.read(org.jetbrains.skia.Bitmap().also { b -> b.allocN32Pixels(w, h); surface.readPixels(b, 0, 0) }, w, h)
    }

    @Test
    fun differenceShaderAgreesWithTheCpuWithinTwoLevels() {
        assertTrue(ShaderSupport.available)
        val n = colours.size
        fun shifted(d: Int) = Argb(n, 1, IntArray(n) { i -> px(moved(colours[i], 16, d), moved(colours[i], 8, d), moved(colours[i], 0, d)) })
        val start = shifted(-10)
        val low = shifted(-30)
        val high = shifted(25)
        for (t in listOf(0f, 0.25f, 0.8f, 1f)) {
            val draw = LiveDraw.Difference(colourPicture, start, low, high, t)
            val gpu = shaderPicture(draw, n, 1)
            val cpu = draw.cpu()
            for (i in 0 until n) for (shift in intArrayOf(16, 8, 0)) {
                val d = Math.abs(channel(gpu.pixels[i], shift) - channel(cpu.pixels[i], shift))
                assertTrue(d <= 2, "t $t colour $i channel $shift differs by $d")
            }
        }
        val plain = LiveDraw.Difference(null, null, low, high, 0.5f)
        val gpu = shaderPicture(plain, n, 1)
        for (i in 0 until n) for (shift in intArrayOf(16, 8, 0)) {
            assertTrue(Math.abs(channel(gpu.pixels[i], shift) - channel(plain.cpu().pixels[i], shift)) <= 2)
        }
    }

    @Test
    fun aStepInsideTheLadderDrawsFromTheSamePicturesAndMakesNoPicture() {
        val sharp = lines()
        val low = soft(sharp, 100)
        val high = soft(sharp, 140)
        val live = LivePreview(CoroutineScope(Job()), approx, render = { picture(0) }, shaded = true)
        live.setReal(sharp, base)
        live.sharpAtStart = true
        live.ladderStart = SliderLadder.blend(low, high, 0.5)
        live.ladderRungs = { s -> RungPair(low, high, (s["Compensation"] as SettingValue.Numeric).value) }
        live.drag(mapOf("Compensation" to n(0.5)))
        val first = live.frame.value
        val a = first.draw as LiveDraw.Difference
        assertSame(sharp, a.sharp)
        assertContentEquals(sharp.pixels, first.picture!!.pixels, "at the starting value the sharp picture")
        live.drag(mapOf("Compensation" to n(0.9)))
        val b = live.frame.value.draw as LiveDraw.Difference
        assertSame(a.sharp, b.sharp); assertSame(a.low, b.low); assertSame(a.start, b.start)
        assertEquals(0.9f, b.t, 1e-6f)
        assertSame(sharp, live.frame.value.draw.let { (it as LiveDraw.Difference).sharp })
    }

    @Test
    fun withoutASharpPictureAtTheStartTheRungsAreDrawnPlain() {
        val low = picture(100); val high = picture(140)
        val live = LivePreview(CoroutineScope(Job()), approx, render = { picture(0) }, shaded = true)
        live.setReal(picture(120), base)
        live.ladderStart = SliderLadder.blend(low, high, 0.5)
        live.ladderRungs = { RungPair(low, high, 0.5) }
        live.drag(mapOf("Compensation" to n(0.5)))
        val d = live.frame.value.draw as LiveDraw.Difference
        assertNull(d.sharp)
        assertEquals(120, grey(live.frame.value.picture!!))
    }

    @Test
    fun theEstimateIsDrawnByGainsAndTheCpuPathStillMakesPictures() {
        val shaded = LivePreview(CoroutineScope(Job()), approx, render = { picture(0) }, shaded = true)
        shaded.setReal(picture(100), base)
        shaded.drag(mapOf("Compensation" to n(1.0)))
        assertTrue(shaded.frame.value.draw is LiveDraw.Gains)
        val cpu = LivePreview(CoroutineScope(Job()), approx, render = { picture(0) })
        cpu.setReal(picture(100), base)
        cpu.drag(mapOf("Compensation" to n(1.0)))
        assertNull(cpu.frame.value.draw)
        assertContentEquals(cpu.frame.value.picture!!.pixels, shaded.frame.value.picture!!.pixels)
    }

    @Test
    fun scalingAProxyToTheSharpPictureKeepsASmoothRamp() {
        val ramp = Argb(4, 1, IntArray(4) { px(it * 80, it * 80, it * 80) })
        val up = CpuApproximation.scaled(ramp, 8, 2, ProxyArea.FULL)
        val row = (0 until 8).map { channel(up.pixels[it], 0) }
        assertEquals(row.sorted(), row, "no step or overshoot")
        assertEquals(8 * 2, up.pixels.size)
    }
}
