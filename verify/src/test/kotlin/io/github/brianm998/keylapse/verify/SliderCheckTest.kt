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
import io.github.brianm998.keylapse.engine.TiffWriter
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** "works" brightens the picture; "ignored" is accepted and does nothing; "tiny" changes only the noise level; frames carry [noise] jitter. */
private class SliderEngine(private val dir: Path, private val noise: Int = 0, private val eightBit: Boolean = false) : RawEngine {
    override val id = "slider"
    private val all = listOf(
        ControlSpec("ev", SharedControl.EXPOSURE, "Exposure", -5.0, 5.0, 0.0, 0.01, InterpolationKind.LINEAR),
        ControlSpec("works", null, "Works", -100.0, 100.0, 0.0, 1.0, InterpolationKind.LINEAR),
        ControlSpec("ignored", null, "Ignored", -100.0, 100.0, 0.0, 1.0, InterpolationKind.LINEAR),
        ControlSpec("tiny", null, "Tiny", 0.0, 10.0, 0.0, 1.0, InterpolationKind.LINEAR, "tiny-one"),
    )
    override suspend fun detect() = Detection.Installed("1", Path.of("x"))
    override fun controls(version: String) = all.take(1)
    override fun candidateControls(version: String) = all
    override suspend fun canOpen(sample: Path) = OpenResult.Ok
    override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult> = flowOf()
    override suspend fun renderFinals(jobs: List<FrameJob>, format: PhotoFormat): Flow<FrameResult> = flowOf(*jobs.map { job ->
        fun v(k: String) = (job.settings[k] as SettingValue.Numeric).value
        val w = 256; val h = 64
        val s = IntArray(w * h * 3) { i ->
            val base = 10000 + (i / 3 % w) * 40 + v("works").toInt() * 50 + v("tiny").toInt()
            (base + if (i % 7 == job.index % 7) noise else 0).coerceIn(1, 65534)
        }
        val f = dir.resolve("f${job.index}.tif")
        if (eightBit) TiffWriter.write8(f, w, h, 3, IntArray(s.size) { s[it] / 257 }, rowsPerStrip = 8)
        else TiffWriter.write16(f, w, h, 3, s, rowsPerStrip = 8)
        FrameResult.Ok(job.index, f, true) as FrameResult
    }.toTypedArray())
}

class SliderCheckTest {
    private val dir: Path = createTempDirectory("keylapse-slider")
    private val sample: Path = dir.resolve("raw.bin").also { Files.writeString(it, "x") }

    @AfterTest fun clean() { dir.toFile().deleteRecursively() }

    @Test fun passesAWorkingControlAndFailsAnIgnoredOne() = runBlocking {
        val results = SliderCheck.run(SliderEngine(dir), "1", sample).associateBy { it.control.key }
        assertEquals(setOf("works", "ignored", "tiny"), results.keys)
        assertEquals(SettingsVerdict.PASS, results.getValue("works").verdict)
        assertEquals(SettingsVerdict.FAIL, results.getValue("ignored").verdict)
        assertTrue("did not change" in results.getValue("ignored").message)
        // A change of one code value in 65535 is below the floor, whatever the noise.
        assertEquals(SettingsVerdict.FAIL, results.getValue("tiny").verdict)
    }

    @Test fun readsEightBitTiffsFromTheEightBitRoute() = runBlocking {
        val engine = SliderEngine(dir, eightBit = true)
        val results = SliderCheck.run(engine, "1", sample, engine.candidateControls("1")) { engine.renderFinals(it) }.associateBy { it.control.key }
        assertEquals(SettingsVerdict.PASS, results.getValue("works").verdict)
        assertEquals(SettingsVerdict.FAIL, results.getValue("ignored").verdict)
        // The same samples scale to the same range as a 16-bit file of the same picture.
        val eight = dir.resolve("e.tif").also { TiffWriter.write8(it, 4, 2, 3, IntArray(24) { 255 }) }
        assertEquals(65535.0, SliderCheck.blocks(eight).first())
    }

    @Test fun aChangeInsideRepeatNoiseDoesNotPass() {
        assertEquals(SettingsVerdict.FAIL, SliderCheck.judge(difference = 0.002, noise = 0.001))
        assertEquals(SettingsVerdict.PASS, SliderCheck.judge(difference = 0.004, noise = 0.001))
        assertEquals(SettingsVerdict.FAIL, SliderCheck.judge(difference = 0.0001, noise = 0.0))
    }

    @Test fun testValueMovesTowardTheFartherEndOnTheStep() {
        val c = ControlSpec("k", null, "K", 0.0, 100.0, 0.0, 1.0, InterpolationKind.LINEAR)
        assertEquals(50.0, SliderCheck.testValue(c))
        val d = ControlSpec("k", null, "K", -100.0, 100.0, 80.0, 5.0, InterpolationKind.LINEAR)
        assertEquals(-10.0, SliderCheck.testValue(d))
    }

    @Test fun tableListsEngineVersionAndMachine() = runBlocking {
        val results = SliderCheck.run(SliderEngine(dir), "1", sample)
        val table = SliderCheck.table("slider", "1", "test machine", results)
        assertTrue("| slider | 1 | test machine | Works | `works` | 50 |" in table, table)
        assertTrue("PASS" in table && "FAIL" in table)
    }
}
