package io.github.brianm998.keylapse.verify

import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.Detection
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.OpenResult
import io.github.brianm998.keylapse.engine.PhotoFormat
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.engine.SharedControl
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProxyCheckTest {
    private val dir: Path = createTempDirectory("keylapse-proxycheck")

    @AfterTest fun cleanup() { dir.toFile().deleteRecursively() }

    private val exposure = ControlSpec("exposure", SharedControl.EXPOSURE, "Exposure", -5.0, 5.0, 0.0, 0.1, InterpolationKind.LINEAR)
    private val tint = ControlSpec("tint", SharedControl.TINT, "Tint", -50.0, 50.0, 0.0, 1.0, InterpolationKind.LINEAR)
    private val contrast = ControlSpec("contrast", null, "Contrast", -100.0, 100.0, 0.0, 1.0, InterpolationKind.LINEAR)
    private val controls = listOf(exposure, tint, contrast)

    /**
     * Writes a smooth picture whose brightness follows the exposure control. From a proxy, [proxyGain] changes the
     * colour of every render and [brokenControl] gets a bright cast whenever it is away from its default.
     */
    private inner class Engine(
        private val proxyGain: DoubleArray = doubleArrayOf(1.0, 1.0, 1.0),
        private val brokenControl: String? = null,
        private val base: Double = 0.3,
    ) : RawEngine {
        override val id = "fake"
        var calls = 0
        override suspend fun detect() = Detection.Installed("1", Path.of("fake"))
        override fun controls(version: String) = controls
        override suspend fun canOpen(sample: Path) = OpenResult.Ok
        override suspend fun renderFinals(jobs: List<FrameJob>, format: PhotoFormat): Flow<FrameResult> = error("not used")

        override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult> {
            calls++
            return flowOf(*jobs.map { job ->
                val ev = (job.settings["exposure"] as? SettingValue.Numeric)?.value ?: 0.0
                val gain = DoubleArray(3) { Math.pow(2.0, ev) }
                if (job.fromProxy) for (c in 0..2) gain[c] *= proxyGain[c]
                val broken = brokenControl?.let { k -> (job.settings[k] as? SettingValue.Numeric)?.value?.let { it != 0.0 } } == true
                if (job.fromProxy && broken) { gain[0] *= 1.4; gain[2] *= 0.7 }
                val w = 96
                val h = 64
                val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
                for (y in 0 until h) for (x in 0 until w) {
                    var rgb = 0
                    for (c in 0..2) {
                        val v = ((base + 0.2 * x / w + 0.1 * y / h) * gain[c]).coerceIn(0.0, 1.0)
                        rgb = (rgb shl 8) or Math.round(v * 255).toInt()
                    }
                    img.setRGB(x, y, rgb)
                }
                val file = dir.resolve("out-${calls}-${job.index}.png")
                ImageIO.write(img, "png", file.toFile())
                FrameResult.Ok(job.index, file, bitsVerified = false)
            }.toTypedArray())
        }
    }

    private val raws = listOf(Path.of("a.raw"), Path.of("b.raw"))
    private fun proxies(raw: Path, factor: Int): Path? = dir.resolve("${raw.fileName}.$factor.dng")

    private fun check(engine: RawEngine, candidates: List<Path> = raws, proxyFor: (Path, Int) -> Path? = ::proxies) =
        runBlocking { ProxyCheck.run(engine, "1", candidates, listOf(4, 8), proxyFor, controls) }

    @Test fun matchingProxiesPass() {
        val out = assertIs<ProxyCheckOutcome.Checked>(check(Engine()))
        for (f in listOf(4, 8)) {
            val size = assertNotNull(out.result.forFactor(f))
            assertTrue(size.defaultPassed, size.message)
            assertTrue(size.failedControls.isEmpty(), size.message)
            assertEquals(setOf("exposure", "tint", "contrast"), size.checkedControls)
            assertTrue(out.result.allows(f, mapOf("exposure" to SettingValue.Numeric(1.5), "tint" to SettingValue.Numeric(0.0)), controls))
        }
        // The default plus two sides of every control, for each size.
        assertEquals(2 * (1 + 2 * 3), out.measures.size)
    }

    @Test fun aColourShiftFails() {
        val out = assertIs<ProxyCheckOutcome.Checked>(check(Engine(proxyGain = doubleArrayOf(1.25, 1.0, 0.8))))
        for (f in listOf(4, 8)) {
            assertFalse(out.result.forFactor(f)!!.defaultPassed)
            assertFalse(out.result.allows(f, emptyMap(), controls))
        }
    }

    @Test fun oneFailingControlSendsOnlyFramesThatUseItToTheFullRaw() {
        val out = assertIs<ProxyCheckOutcome.Checked>(check(Engine(brokenControl = "tint")))
        val size = out.result.forFactor(4)!!
        assertTrue(size.defaultPassed)
        assertEquals(setOf("tint"), size.failedControls)
        assertTrue(out.result.allows(4, emptyMap(), controls))
        assertTrue(out.result.allows(4, mapOf("exposure" to SettingValue.Numeric(-1.0)), controls))
        assertTrue(out.result.allows(4, mapOf("tint" to SettingValue.Numeric(0.0)), controls), "a control at its default is not used")
        assertFalse(out.result.allows(4, mapOf("tint" to SettingValue.Numeric(12.0)), controls))
        assertFalse(out.result.allows(4, mapOf("exposure" to SettingValue.Numeric(1.0), "tint" to SettingValue.Numeric(-3.0)), controls))
    }

    @Test fun anUnknownControlOrAMissingSizeIsNotAllowed() {
        val out = assertIs<ProxyCheckOutcome.Checked>(check(Engine()))
        assertFalse(out.result.allows(4, mapOf("sharpness" to SettingValue.Numeric(3.0)), controls))
        assertFalse(out.result.allows(2, emptyMap(), controls))
    }

    @Test fun testValuesAreAThirdOfTheWayOnEachSide() {
        val values = ProxyCheck.testValues(exposure)
        assertEquals(2, values.size)
        assertEquals(-5.0 / 3, values[0], 0.06)
        assertEquals(5.0 / 3, values[1], 0.06)
        // A control at the end of its range has one side only.
        val onlyUp = ControlSpec("x", null, "X", 0.0, 90.0, 0.0, 1.0, InterpolationKind.LINEAR)
        assertEquals(listOf(30.0), ProxyCheck.testValues(onlyUp))
        assertTrue(ProxyCheck.testValues(exposure).all { it in exposure.min..exposure.max && it != exposure.default })
    }

    @Test fun noProxiesMeansNotChecked() {
        val engine = Engine()
        assertIs<ProxyCheckOutcome.NotChecked>(check(engine, proxyFor = { _, f -> if (f == 4) proxies(raws[0], f) else null }))
        assertEquals(0, engine.calls)
    }

    @Test fun aBlackOrClippedFrameIsNotUsed() {
        assertIs<ProxyCheckOutcome.NotChecked>(check(Engine(base = -0.3)))
        assertIs<ProxyCheckOutcome.NotChecked>(check(Engine(base = 1.0)))
    }

    @Test fun anEngineThatStopsIsNotChecked() {
        val failing = object : RawEngine by Engine() {
            override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult> = error("boom")
        }
        val out = assertIs<ProxyCheckOutcome.NotChecked>(check(failing))
        assertTrue(out.reason.contains("boom"))
    }

    @Test fun aProxyThatDoesNotRenderIsNotCheckedAndKeepsTheReason() {
        val failing = object : RawEngine by Engine() {
            val inner = Engine()
            override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult> =
                if (jobs.any { it.fromProxy }) {
                    flowOf(*jobs.map { FrameResult.Failed(it.index, "DNG sources are not supported", false) }.toTypedArray())
                } else {
                    inner.renderPreviews(jobs, longEdge)
                }
        }
        val out = assertIs<ProxyCheckOutcome.NotChecked>(check(failing))
        assertTrue(out.reason.contains("DNG sources are not supported"), out.reason)
    }

    @Test fun aControlWhoseProxyRenderIsMissingIsNotChecked() {
        val inner = Engine()
        val partial = object : RawEngine by inner {
            override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult> {
                val ok = inner.renderPreviews(jobs, longEdge)
                if (jobs.none { it.fromProxy }) return ok
                return flowOf(*jobs.map { j ->
                    if (j.settings.containsKey("tint")) FrameResult.Failed(j.index, "no", false)
                    else FrameResult.Ok(j.index, dir.resolve("p-${j.index}.png").also { f ->
                        Files.copy(dir.resolve("out-1-0.png"), f, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                    }, bitsVerified = false)
                }.toTypedArray())
            }
        }
        // Only the shape of the outcome matters here: tint is never reported as checked or failed.
        val out = check(partial)
        if (out is ProxyCheckOutcome.Checked) {
            for (f in listOf(4, 8)) {
                val size = out.result.forFactor(f)!!
                assertFalse("tint" in size.checkedControls)
                assertFalse("tint" in size.failedControls)
                assertFalse(out.result.allows(f, mapOf("tint" to SettingValue.Numeric(5.0)), controls))
            }
        }
    }

    // The store

    private val key = ProxyCheckKey("fake", "1", "machine", "ILCE-9", "19.1", 1)

    private fun sample() = ProxyCheckResult(
        listOf(
            ProxySizeResult(4, true, setOf("tint"), setOf("exposure", "tint"), "a message\nwith two lines"),
            ProxySizeResult(8, false, emptySet(), emptySet(), ""),
        ),
    )

    @Test fun theStoredResultSurvivesARestart() {
        ProxyCheckStore(dir).save(key, sample())
        assertEquals(sample(), ProxyCheckStore(dir).lookup(key))
    }

    @Test fun aResultIsNotUsedAfterAnythingItDependsOnChanges() {
        val store = ProxyCheckStore(dir)
        store.save(key, sample())
        assertNull(store.lookup(key.copy(engineId = "other")))
        assertNull(store.lookup(key.copy(engineVersion = "2")))
        assertNull(store.lookup(key.copy(machineId = "elsewhere")))
        assertNull(store.lookup(key.copy(camera = "ILCE-7")))
        assertNull(store.lookup(key.copy(converterVersion = "19.2")))
        assertNull(store.lookup(key.copy(formatVersion = 2)))
        assertNotNull(store.lookup(key))
    }

    @Test fun savingOneKeyKeepsTheOthers() {
        val store = ProxyCheckStore(dir)
        store.save(key, sample())
        store.save(key.copy(camera = "ILCE-7"), ProxyCheckResult(listOf(ProxySizeResult(4, true, emptySet(), emptySet()))))
        assertEquals(sample(), store.lookup(key))
        assertNotNull(store.lookup(key.copy(camera = "ILCE-7")))
    }

    @Test fun anUnreadableFileCountsAsNotChecked() {
        Files.writeString(dir.resolve(ProxyCheckStore.FILE), "format=keylapse-proxy-check-2\ncount=3\nr0.engine=x\n")
        assertNull(ProxyCheckStore(dir).lookup(key))
        Files.writeString(dir.resolve(ProxyCheckStore.FILE), "\u0000garbage")
        assertNull(ProxyCheckStore(dir).lookup(key))
    }

    @Test fun aFileSavedByTheOldFormatIsIgnored() {
        ProxyCheckStore(dir).save(key, sample())
        val file = dir.resolve(ProxyCheckStore.FILE)
        Files.writeString(file, Files.readString(file).replace("keylapse-proxy-check-2", "keylapse-proxy-check-1"))
        assertNull(ProxyCheckStore(dir).lookup(key))
    }

    @Test fun theVerificationFileIsNeverTouched() {
        val verification = dir.resolve(VerificationStore.RESULTS)
        Files.writeString(verification, "kept")
        ProxyCheckStore(dir).save(key, sample())
        assertEquals("kept", Files.readString(verification))
    }
}
