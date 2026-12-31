package io.github.brianm998.keylapse.engine

import io.github.brianm998.keylapse.core.SettingValue
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeBytes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EngineApiTest {
    private val dir: Path = createTempDirectory("keylapse-engine")
    private val engine = FakeEngine(dir)

    @AfterTest fun cleanup() { dir.toFile().deleteRecursively() }

    private fun job(i: Int, ev: Double = 0.0, k: Double = 5500.0) = FrameJob(
        dir.resolve("src$i.raw"), i,
        mapOf(
            FakeEngine.EXPOSURE_KEY to SettingValue.Numeric(ev),
            FakeEngine.TEMPERATURE_KEY to SettingValue.Numeric(k),
        ),
    )

    private fun finals(vararg jobs: FrameJob) = runBlocking { engine.renderFinals(jobs.toList()).toList() }

    private fun mean(path: Path, channel: Int): Double {
        var sum = 0.0; var n = 0L; var i = 0L
        TiffReader.streamSamples16(path, chunkSamples = 100) { buf, count ->
            for (j in 0 until count) { if ((i + j) % 3 == channel.toLong()) { sum += buf[j]; n++ } }
            i += count
        }
        return sum / n
    }

    @Test fun `controls share only exposure temperature and tint`() {
        val shared = engine.controls("1.0").mapNotNull { it.shared }.toSet()
        assertEquals(setOf(SharedControl.EXPOSURE, SharedControl.TEMPERATURE, SharedControl.TINT), shared)
        assertEquals(3, SharedControl.entries.size)
    }

    @Test fun `final is a real 16-bit TIFF the probe reads`() {
        val r = finals(job(1)).single()
        assertIs<FrameResult.Ok>(r)
        val p = OutputProbe.probe(r.file)
        assertIs<ProbeResult.Ok>(p)
        assertEquals(ImageInfo(ImageFormat.TIFF, FakeEngine.FINAL_WIDTH, FakeEngine.FINAL_HEIGHT, 16, 3), p.info)
        var count = 0
        var max = 0
        TiffReader.streamSamples16(r.file, chunkSamples = 7) { b, n -> count += n; for (i in 0 until n) max = maxOf(max, b[i]) }
        assertEquals(FakeEngine.FINAL_WIDTH * FakeEngine.FINAL_HEIGHT * 3, count)
        assertTrue(max % 257 != 0 || max > 255)
    }

    @Test fun `big-endian and single-strip TIFFs stream the same samples`() {
        val data = IntArray(5 * 4 * 3) { it * 1000 + 7 }
        for (be in listOf(false, true)) for (rps in listOf(1, 3, 4)) {
            val f = dir.resolve("t-$be-$rps.tif")
            TiffWriter.write16(f, 5, 4, 3, data, bigEndian = be, rowsPerStrip = rps)
            val got = ArrayList<Int>()
            val info = TiffReader.streamSamples16(f, chunkSamples = 11) { b, n -> for (i in 0 until n) got += b[i] }
            assertEquals(data.toList(), got)
            assertEquals(be, info.bigEndian)
        }
    }

    @Test fun `exposure and temperature change the pixels`() {
        val a = finals(job(1, ev = 0.0)).single() as FrameResult.Ok
        val b = finals(job(2, ev = 1.0)).single() as FrameResult.Ok
        assertTrue(mean(b.file, 1) > mean(a.file, 1) * 1.5)
        val warm = finals(job(3, k = 8000.0)).single() as FrameResult.Ok
        assertTrue(mean(warm.file, 0) > mean(warm.file, 2))
        val cool = finals(job(4, k = 3000.0)).single() as FrameResult.Ok
        assertTrue(mean(cool.file, 0) < mean(cool.file, 2))
    }

    @Test fun `previews are JPEGs within the long edge and respond to exposure`() {
        val r = runBlocking { engine.renderPreviews(listOf(job(1), job(2, ev = 1.5)), 64).toList() }
        val infos = r.map { (OutputProbe.probe((it as FrameResult.Ok).file) as ProbeResult.Ok).info }
        assertEquals(ImageInfo(ImageFormat.JPEG, 64, 48, 8, 3), infos[0])
        assertTrue(Files.size((r[1] as FrameResult.Ok).file) != Files.size((r[0] as FrameResult.Ok).file) ||
            !Files.readAllBytes((r[1] as FrameResult.Ok).file).contentEquals(Files.readAllBytes((r[0] as FrameResult.Ok).file)))
    }

    @Test fun `fail once then succeed`() {
        engine.inject(1, FakeEngine.Fault.FAIL_ONCE)
        val first = finals(job(1)).single()
        assertIs<FrameResult.Failed>(first); assertTrue(first.retryable)
        assertIs<FrameResult.Ok>(finals(job(1)).single())
        assertEquals(2, engine.attemptsFor(1))
    }

    @Test fun `fail always keeps failing`() {
        engine.inject(1, FakeEngine.Fault.FAIL_ALWAYS)
        repeat(3) { assertIs<FrameResult.Failed>(finals(job(1)).single()) }
    }

    @Test fun `claimed success without a file fails the probe`() {
        engine.inject(1, FakeEngine.Fault.NO_FILE)
        val r = finals(job(1)).single() as FrameResult.Ok
        assertIs<ProbeResult.Invalid>(OutputProbe.probe(r.file))
    }

    @Test fun `padded 8-bit data passes the header probe but every sample is a multiple of 257`() {
        engine.inject(1, FakeEngine.Fault.PADDED_8BIT)
        val r = finals(job(1)).single() as FrameResult.Ok
        assertEquals(16, (OutputProbe.probe(r.file) as ProbeResult.Ok).info.bitsPerSample)
        var all = true
        TiffReader.streamSamples16(r.file) { b, n -> for (i in 0 until n) if (b[i] % 257 != 0) all = false }
        assertTrue(all)
    }

    @Test fun `stalled frame never answers`() {
        engine.inject(1, FakeEngine.Fault.STALL)
        val out = runBlocking { withTimeoutOrNull(200) { engine.renderFinals(listOf(job(1))).toList() } }
        assertNull(out)
    }

    @Test fun `probe rejects empty truncated and non-image files`() {
        val empty = dir.resolve("e.tif").also { it.writeBytes(ByteArray(0)) }
        assertIs<ProbeResult.Invalid>(OutputProbe.probe(empty))
        assertIs<ProbeResult.Invalid>(OutputProbe.probe(dir.resolve("missing.tif")))
        val junk = dir.resolve("j.tif").also { it.writeBytes("hello world, not an image".toByteArray()) }
        assertIs<ProbeResult.Invalid>(OutputProbe.probe(junk))

        val tif = (finals(job(1)).single() as FrameResult.Ok).file
        val bytes = Files.readAllBytes(tif)
        for (cut in listOf(4, 100, bytes.size / 2, bytes.size - 20)) {
            val t = dir.resolve("cut$cut.tif").also { it.writeBytes(bytes.copyOf(cut)) }
            assertIs<ProbeResult.Invalid>(OutputProbe.probe(t), "cut at $cut")
        }
        val jpg = (runBlocking { engine.renderPreviews(listOf(job(2)), 32).toList() }.single() as FrameResult.Ok).file
        val jb = Files.readAllBytes(jpg)
        for (cut in listOf(2, 10, jb.size / 2, jb.size - 3)) {
            val t = dir.resolve("cut$cut.jpg").also { it.writeBytes(jb.copyOf(cut)) }
            assertIs<ProbeResult.Invalid>(OutputProbe.probe(t), "jpeg cut at $cut")
        }
        assertFalse(OutputProbe.probe(jpg) is ProbeResult.Invalid)
    }
}

class GainFitterTest {
    private fun grid(n: Int, f: (Int) -> Float) = FloatArray(n * 3) { f(it) }

    @Test fun recoversChannelGainsAndIgnoresClippedAndDarkPixels() {
        val before = grid(3000) { 0.1f + 0.2f * ((it / 3) % 100) / 100f }
        val gains = floatArrayOf(1.2f, 1.0f, 0.8f)
        val after = FloatArray(before.size) { before[it] * gains[it % 3] }
        // Poison some pixels: clipped in one picture, near black in the other.
        for (c in 0..2) { before[c] = 0.999f; after[3 + c] = 0.0001f }
        val fitted = GainFitter.toGains(GainFitter.logGains(before, after)!!)
        for (c in 0..2) assertEquals(gains[c], fitted[c], 1e-4f)
    }

    @Test fun tooFewUsablePixelsGiveNoFit() {
        val dark = grid(2000) { 0.001f }
        assertNull(GainFitter.logGains(dark, dark))
    }

    @Test fun slopeAndErrorBehave() {
        assertEquals(2.0, GainFitter.slopeThroughOrigin(doubleArrayOf(1.0, 2.0), doubleArrayOf(2.0, 4.0)), 1e-12)
        val a = grid(10) { 0.2f }
        assertEquals(0.0, GainFitter.meanError(a, a), 1e-9)
        assertEquals(0.0, GainFitter.meanError(a, a, floatArrayOf(1f, 1f, 1f)), 1e-9)
        val b = FloatArray(a.size) { a[it] * 2 }
        assertTrue(GainFitter.meanError(a, b) > 1.0)
        assertEquals(0.0, GainFitter.meanError(a, b, floatArrayOf(2f, 2f, 2f)), 1e-6)
    }

    @Test fun estimatingFromAValueBackToItselfChangesNothing() {
        val approx = LinearGainApproximation(
            "e", "t", "n", mapOf("e" to 0.0, "t" to 5500.0, "n" to 0.0), 1.1,
            temperature = ColourResponse(LogSlopes(-0.0011, 0.0002, 0.0007), LogSlopes(-0.0026, 0.0, 0.003)),
            tint = ColourResponse(LogSlopes(0.002, -0.002, 0.003), LogSlopes(0.004, -0.004, 0.004)),
            exposureGainDown = 1.4,
        )
        val s = mapOf<String, SettingValue>("e" to SettingValue.Numeric(1.5), "t" to SettingValue.Numeric(3300.0), "n" to SettingValue.Numeric(-40.0))
        for (g in approx.gains(s, s)) assertEquals(1f, g, 0f)
        for (g in approx.gains(emptyMap(), emptyMap())) assertEquals(1f, g, 0f)
    }

    @Test fun gainsComposeAndFollowTheirSide() {
        val approx = LinearGainApproximation(
            "e", "t", "n", mapOf("e" to 0.0, "t" to 5500.0, "n" to 0.0), 1.0,
            tint = ColourResponse(LogSlopes(0.0, -0.01, 0.0), LogSlopes(0.0, -0.02, 0.0)), exposureGainDown = 2.0,
        )
        fun at(ev: Double, tint: Double) = mapOf<String, SettingValue>("e" to SettingValue.Numeric(ev), "n" to SettingValue.Numeric(tint))
        val out = approx.gains(at(0.0, 0.0), at(1.0, 10.0))
        val back = approx.gains(at(1.0, 10.0), at(0.0, 0.0))
        for (c in 0..2) assertEquals(1f, out[c] * back[c], 1e-5f)
        // Exposure: one EV up doubles, one EV down quarters (gain 2 per EV below zero). Tint: 10 units over the default is 0.02 per unit.
        assertEquals(2f * Math.exp(-0.2).toFloat(), approx.gains(at(0.0, 0.0), at(1.0, 10.0))[1], 1e-5f)
        assertEquals(0.25f * Math.exp(0.1).toFloat(), approx.gains(at(0.0, 0.0), at(-1.0, -10.0))[1], 1e-5f)
    }
}
