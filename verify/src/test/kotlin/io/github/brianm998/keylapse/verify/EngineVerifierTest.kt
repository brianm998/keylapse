package io.github.brianm998.keylapse.verify

import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.Detection
import io.github.brianm998.keylapse.engine.FakeEngine
import io.github.brianm998.keylapse.engine.FinalsMaker
import io.github.brianm998.keylapse.engine.EngineStoppedException
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.OpenResult
import io.github.brianm998.keylapse.engine.PhotoFormat
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.engine.TiffWriter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Writes 2000x100 gradients. [obeys] false makes it ignore both settings. */
private class GradientEngine(private val dir: Path, private val obeys: Boolean = true, private val flip: Boolean = false, private val previews: Int = 0, private val eightBitOnly: Boolean = false) : RawEngine {
    override val id = "gradient"
    override fun supportedFormats() = if (eightBitOnly) setOf(PhotoFormat.TIFF8, PhotoFormat.JPEG) else setOf(PhotoFormat.TIFF16)
    override suspend fun detect() = Detection.Installed("1", Path.of("x"))
    override fun controls(version: String) = listOf(
        ControlSpec("ev", SharedControl.EXPOSURE, "Exposure", -5.0, 5.0, 0.0, 0.01, InterpolationKind.LINEAR),
        ControlSpec("k", SharedControl.TEMPERATURE, "Temperature", 2000.0, 12000.0, 5500.0, 50.0, InterpolationKind.MIRED),
    )
    override suspend fun canOpen(sample: Path) = OpenResult.Ok
    /** [previews]: 0 none, 1 matching 8-bit PNGs, 2 PNGs that ignore the settings. */
    override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult> {
        if (previews == 0) return flowOf()
        return flowOf(*jobs.map { job ->
            val ev = if (previews == 2) 0.0 else (job.settings["ev"] as SettingValue.Numeric).value
            val gain = Math.pow(2.0, ev)
            val img = java.awt.image.BufferedImage(200, 10, java.awt.image.BufferedImage.TYPE_INT_RGB)
            for (y in 0 until 10) for (x in 0 until 200) {
                // Final pixels (10x + 5, 10y + 5) hold (6000 + 8x' + y') * gain, sRGB-like encoded as is.
                val v = (((6000.0 + (x * 10 + 4.5) * 8.0 + (y * 10 + 4.5)) * gain).coerceIn(1.0, 65534.0) / 257.0).toInt()
                img.setRGB(x, y, (v shl 16) or (v shl 8) or v)
            }
            val f = dir.resolve("p${job.index}.png")
            javax.imageio.ImageIO.write(img, "png", f.toFile())
            FrameResult.Ok(job.index, f, false) as FrameResult
        }.toTypedArray())
    }
    override suspend fun renderFinals(jobs: List<FrameJob>, format: PhotoFormat): Flow<FrameResult> = flowOf(*jobs.map { job ->
        if (format !in supportedFormats()) return@map FrameResult.Failed(job.index, "$format is not offered", false) as FrameResult
        val ev = (job.settings["ev"] as SettingValue.Numeric).value
        val k = (job.settings["k"] as SettingValue.Numeric).value
        val gain = if (!obeys) 1.0 else if (flip) Math.pow(2.0, -ev) else Math.pow(2.0, ev)
        val warm = if (obeys) Math.sqrt(k / 5500.0).let { if (flip) 1 / it else it } else 1.0
        val g = doubleArrayOf(gain * warm, gain, gain / warm)
        val w = 2000; val h = 100
        val s = IntArray(w * h * 3)
        for (y in 0 until h) for (x in 0 until w) for (c in 0..2) {
            s[(y * w + x) * 3 + c] = ((6000.0 + x * 8.0 + y) * g[c]).toInt().coerceIn(1, 65534)
        }
        val f = dir.resolve("f${job.index}.tif")
        if (eightBitOnly) TiffWriter.write8(f, w, h, 3, IntArray(s.size) { s[it] / 257 }, rowsPerStrip = 10)
        else TiffWriter.write16(f, w, h, 3, s, rowsPerStrip = 10)
        FrameResult.Ok(job.index, f, !eightBitOnly) as FrameResult
    }.toTypedArray())
}

class EngineVerifierTest {
    private val dir: Path = createTempDirectory("keylapse-verifier")
    private val sample: Path = dir.resolve("raw.bin").also { Files.writeString(it, "x") }
    private val storage = dir.resolve("store")
    private val clock = Clock.fixed(Instant.parse("2026-01-02T03:04:05Z"), ZoneOffset.UTC)
    private fun store() = VerificationStore(storage, clock)
    private fun out(name: String) = dir.resolve(name).also { Files.createDirectories(it) }

    @AfterTest fun cleanup() { dir.toFile().deleteRecursively() }

    @Test fun obedientEngineIsStoredAndFound() = runBlocking {
        val v = EngineVerifier(store())
        val r = v.verify(GradientEngine(out("a")), "1", sample)
        assertTrue(r.passed, "${r.bitDepthMessage} / ${r.settingsMessage}")
        assertEquals(clock.instant(), r.date)
        assertEquals(r, store().lookup("gradient", "1"))
        assertTrue(EngineVerifier(store()).mayDescribeAs16Bit(GradientEngine(out("a")), "1"))
    }

    @Test fun previewMatchIsStoredWithTheResult() = runBlocking {
        val r = EngineVerifier(store()).verify(GradientEngine(out("a"), previews = 1), "1", sample)
        assertEquals(PreviewVerdict.PASS, r.previewMatch, r.previewMatchMessage)
        assertTrue(r.previewMatchMessage.contains("+2.0 EV"), r.previewMatchMessage)
        assertEquals(r, store().lookup("gradient", "1"))
    }

    @Test fun previewThatIgnoredSettingsIsRecordedAsFailure() = runBlocking {
        val r = EngineVerifier(store()).verify(GradientEngine(out("a"), previews = 2), "1", sample)
        assertEquals(PreviewVerdict.FAIL, r.previewMatch, r.previewMatchMessage)
        assertTrue(r.passed, "the 16-bit claim does not depend on previews")
        assertEquals(PreviewVerdict.FAIL, store().lookup("gradient", "1")?.previewMatch)
    }

    @Test fun anEngineWithoutSixteenBitIsCheckedInEightBit() = runBlocking {
        val r = EngineVerifier(store()).verify(GradientEngine(out("a"), previews = 1, eightBitOnly = true), "1", sample)
        assertEquals(SettingsVerdict.PASS, r.settings, r.settingsMessage)
        assertEquals(PreviewVerdict.PASS, r.previewMatch, r.previewMatchMessage)
        assertEquals(BitDepthVerdict.FAIL, r.bitDepth, "it must never be called 16-bit")
        assertFalse(store().isVerified16Bit("gradient", "1"))
        assertTrue(r.allows(PhotoFormat.TIFF8) && r.allows(PhotoFormat.JPEG))
        assertFalse(r.allows(PhotoFormat.TIFF16))
    }

    @Test fun anEightBitEngineIgnoringSettingsStillFails() = runBlocking {
        val r = EngineVerifier(store()).verify(GradientEngine(out("a"), obeys = false, eightBitOnly = true), "1", sample)
        assertEquals(SettingsVerdict.FAIL, r.settings)
        assertFalse(r.allows(PhotoFormat.TIFF8))
    }

    @Test fun missingPreviewsAreInconclusive() = runBlocking {
        val r = EngineVerifier(store()).verify(GradientEngine(out("a")), "1", sample)
        assertEquals(PreviewVerdict.INCONCLUSIVE, r.previewMatch)
    }

    @Test fun changedVersionInvalidatesOldResult() = runBlocking {
        EngineVerifier(store()).verify(GradientEngine(out("a")), "1", sample)
        assertNull(store().lookup("gradient", "2"))
        assertFalse(store().isVerified16Bit("gradient", "2"))
    }

    @Test fun differentMachineIdFindsNothing() = runBlocking {
        EngineVerifier(store()).verify(GradientEngine(out("a")), "1", sample)
        Files.writeString(storage.resolve(VerificationStore.MACHINE), "11111111-1111-1111-1111-111111111111\n")
        assertNull(store().lookup("gradient", "1"))
    }

    @Test fun engineIgnoringSettingsFails() = runBlocking {
        val r = EngineVerifier(store()).verify(GradientEngine(out("a"), obeys = false), "1", sample)
        assertEquals(SettingsVerdict.FAIL, r.settings)
        assertTrue(r.settingsMessage.contains("ignored the settings"), r.settingsMessage)
        assertFalse(r.passed)
        assertFalse(store().isVerified16Bit("gradient", "1"))
    }

    @Test fun wrongDirectionFails() = runBlocking {
        val r = EngineVerifier(store()).verify(GradientEngine(out("a"), flip = true), "1", sample)
        assertEquals(SettingsVerdict.FAIL, r.settings)
        assertTrue(r.settingsMessage.contains("backwards"), r.settingsMessage)
    }

    @Test fun paddedEightBitFailsBitDepth() = runBlocking {
        val fake = FakeEngine(out("f"))
        fake.inject(0, FakeEngine.Fault.PADDED_8BIT)
        val r = EngineVerifier(store(), bitDepthBorder = 2).verify(fake, "1.0", sample)
        assertNotEquals(BitDepthVerdict.PASS, r.bitDepth)
        assertFalse(r.passed)
    }

    @Test fun fakeEngineSettingsPass() = runBlocking {
        val r = EngineVerifier(store(), bitDepthBorder = 2).verify(FakeEngine(out("f")), "1.0", sample)
        assertEquals(SettingsVerdict.PASS, r.settings, r.settingsMessage)
    }

    @Test fun missingOutputIsNotVerified() = runBlocking {
        val fake = FakeEngine(out("f"))
        fake.inject(1, FakeEngine.Fault.NO_FILE)
        val r = EngineVerifier(store()).verify(fake, "1.0", sample)
        assertFalse(r.passed)
        assertEquals(BitDepthVerdict.FAIL, r.bitDepth)
    }

    @Test fun damagedResultsFileIsNotVerified() = runBlocking {
        EngineVerifier(store()).verify(GradientEngine(out("a")), "1", sample)
        val file = storage.resolve(VerificationStore.RESULTS)
        val text = Files.readString(file)
        for (bad in listOf("", "garbage \u0000\u0001", text.replace("PASS", "MAYBE"), text.lines().filterNot { it.contains("settings=") }.joinToString("\n"))) {
            Files.writeString(file, bad)
            assertNull(store().lookup("gradient", "1"), bad)
            assertFalse(store().isVerified16Bit("gradient", "1"))
        }
        Files.delete(file)
        assertNull(store().lookup("gradient", "1"))
        // A damaged file does not stop a new result being saved.
        Files.writeString(file, "garbage")
        assertTrue(EngineVerifier(store()).verify(GradientEngine(out("a")), "1", sample).passed)
        assertTrue(store().isVerified16Bit("gradient", "1"))
    }

    @Test fun machineIdIsRandomAndStable() {
        val a = store().machineId
        assertEquals(a, store().machineId)
        Files.writeString(storage.resolve(VerificationStore.MACHINE), "not an id")
        assertNotEquals(a, store().machineId)
    }

    @Test fun savingKeepsOtherEngines() = runBlocking {
        EngineVerifier(store()).verify(GradientEngine(out("a")), "1", sample)
        EngineVerifier(store()).verify(GradientEngine(out("a")), "2", sample)
        assertTrue(store().isVerified16Bit("gradient", "1"))
        assertTrue(store().isVerified16Bit("gradient", "2"))
    }

    private val separate = FinalsMaker("gradient-finals", Detection.Installed("16.1", Path.of("y")))

    private fun withMaker(maker: FinalsMaker): RawEngine = object : RawEngine by GradientEngine(out("a")) {
        override suspend fun separateFinalsMaker() = maker
    }

    @Test fun theResultOfASeparateFinalsProgramIsStoredUnderItsOwnNameAndVersion() = runBlocking {
        val engine = withMaker(separate)
        val r = EngineVerifier(store()).verify(engine, "1", sample)
        assertTrue(r.passed, "${r.bitDepthMessage} / ${r.settingsMessage}")
        assertEquals(r, store().lookup("gradient-finals", "16.1"))
        assertNull(store().lookup("gradient", "1"), "the engine's own finals were not checked")
        assertTrue(EngineVerifier(store()).mayDescribeAs16Bit(engine, "1"))
        assertFalse(EngineVerifier(store()).mayDescribeAs16Bit(GradientEngine(out("a")), "1"))
    }

    @Test fun aSeparateFinalsProgramThatIsNotThereStoresNothing() = runBlocking {
        for (d in listOf(Detection.NotInstalled, Detection.Broken("no program"))) {
            assertFailsWith<IllegalStateException> { EngineVerifier(store()).verify(withMaker(FinalsMaker("gradient-finals", d)), "1", sample) }
        }
        assertFalse(Files.exists(storage.resolve(VerificationStore.RESULTS)))
    }

    /** Cancels while the finals, or the previews after them, are being rendered. */
    private fun cancelledDuring(previews: Boolean) = runBlocking {
        val reached = CompletableDeferred<Unit>()
        val inner = GradientEngine(out("a"))
        val engine = object : RawEngine by inner {
            private val hang = flow<FrameResult> { reached.complete(Unit); awaitCancellation() }
            override suspend fun renderFinals(jobs: List<FrameJob>, format: PhotoFormat) = if (previews) inner.renderFinals(jobs, format) else hang
            override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int) = hang
        }
        val check = launch(Dispatchers.Default) { EngineVerifier(store()).verify(engine, "1", sample) }
        reached.await()
        check.cancelAndJoin()
        assertNull(store().lookup("gradient", "1"))
    }

    @Test fun aCheckCancelledDuringTheFinalsIsNotStoredAsAFailure() = cancelledDuring(previews = false)

    @Test fun aCheckCancelledDuringThePreviewsIsNotStored() = cancelledDuring(previews = true)

    @Test fun anEngineThatBreaksIsStillStoredAsAFailure() = runBlocking {
        val engine = object : RawEngine by GradientEngine(out("a")) {
            override suspend fun renderFinals(jobs: List<FrameJob>, format: PhotoFormat): Flow<FrameResult> = throw java.io.IOException("broke")
        }
        assertEquals(BitDepthVerdict.FAIL, EngineVerifier(store()).verify(engine, "1", sample).bitDepth)
        assertEquals(BitDepthVerdict.FAIL, store().lookup("gradient", "1")?.bitDepth)
    }

    /** An engine whose program stops at call [stopsAt] of its finals, and counts how often it is told to finish. */
    private inner class Stopping(private val stopsAt: Int?, private val inner: RawEngine = GradientEngine(out("a"))) : RawEngine by inner {
        var finished = 0
        private var calls = 0
        override suspend fun renderFinals(jobs: List<FrameJob>, format: PhotoFormat): Flow<FrameResult> {
            if (calls++ == stopsAt) throw EngineStoppedException("Quit Lightroom Classic.")
            return inner.renderFinals(jobs, format)
        }
        override suspend fun finishFinals() { finished++ }
    }

    @Test fun anEngineThatStopsStoresNothingAndIsFinished() = runBlocking {
        // The second call makes the finals that are compared with the previews.
        for (stopsAt in 0..1) {
            val engine = Stopping(stopsAt)
            assertEquals("Quit Lightroom Classic.", assertFailsWith<EngineStoppedException> { EngineVerifier(store()).verify(engine, "1", sample) }.message)
            assertEquals(1, engine.finished)
            assertNull(store().lookup("gradient", "1"))
        }
        val good = Stopping(null)
        assertTrue(EngineVerifier(store()).verify(good, "1", sample).passed)
        assertEquals(1, good.finished)
    }
}
