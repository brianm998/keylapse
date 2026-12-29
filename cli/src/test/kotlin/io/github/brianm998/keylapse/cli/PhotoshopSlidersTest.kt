package io.github.brianm998.keylapse.cli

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
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Stands in for Photoshop finals: "works" changes the picture, "ignored" is accepted and does nothing, [broken] renders nothing. */
private class FakePhotoshopEngine(private val dir: Path, private val exposed: List<String>, private val broken: Boolean = false) : RawEngine {
    override val id = "adobe"
    var renders = 0
    private val all = listOf(
        ControlSpec("Exposure2012", SharedControl.EXPOSURE, "Exposure", -5.0, 5.0, 0.0, 0.01, InterpolationKind.LINEAR),
        ControlSpec("works", null, "Works", -100.0, 100.0, 0.0, 1.0, InterpolationKind.LINEAR),
        ControlSpec("ignored", null, "Ignored", -100.0, 100.0, 0.0, 1.0, InterpolationKind.LINEAR),
    )
    override suspend fun detect() = Detection.Installed("1", Path.of("x"))
    override fun controls(version: String) = all.filter { it.key in exposed }
    override fun candidateControls(version: String) = all
    override suspend fun canOpen(sample: Path) = OpenResult.Ok
    override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult> = flowOf()
    override suspend fun renderFinals(jobs: List<FrameJob>, format: PhotoFormat): Flow<FrameResult> {
        renders += jobs.size
        if (broken) return flowOf(*jobs.map { FrameResult.Failed(it.index, "Photoshop refused", false) as FrameResult }.toTypedArray())
        return flowOf(*jobs.map { job ->
            val works = (job.settings["works"] as? SettingValue.Numeric)?.value ?: 0.0
            val s = IntArray(256 * 64 * 3) { 10000 + (it / 3 % 256) * 40 + works.toInt() * 50 }
            val f = dir.resolve("f${job.index}.tif")
            TiffWriter.write16(f, 256, 64, 3, s, rowsPerStrip = 8)
            FrameResult.Ok(job.index, f, true) as FrameResult
        }.toTypedArray())
    }
}

class PhotoshopSlidersTest {
    @TempDir lateinit var dir: Path
    private val sample get() = dir.resolve("raw.bin").also { if (!Files.exists(it)) Files.writeString(it, "x") }

    private fun run(engine: RawEngine?, why: String? = null, home: String = "/Users/someone") = runBlocking {
        PhotoshopSliders.run(engine, why, "1", "27.0", sample, "Mac", "2026-01-01") { it.replace(home, "<home>") }
    }

    @Test fun passesWhenEveryExposedControlChangesTheRender() {
        val e = FakePhotoshopEngine(dir, listOf("Exposure2012", "works"))
        val o = run(e)
        assertEquals(CheckStatus.PASSED, o.status)
        assertTrue("Works (works): PASS" in o.detail)
        assertTrue("Photoshop 27.0" in o.table && "`works`" in o.table)
        // The shared control is not one of the controls tested.
        assertFalse("Exposure" in o.detail)
    }

    @Test fun aControlTheFinalsIgnoreIsReportedAsFailed() {
        val o = run(FakePhotoshopEngine(dir, listOf("works", "ignored")))
        assertEquals(CheckStatus.FAILED, o.status)
        assertTrue("Ignored (ignored): FAIL" in o.detail && "Works (works): PASS" in o.detail)
        assertTrue("hide it again" in o.detail)
    }

    @Test fun controlsComeFromTheEngineAndOnlyExposedOnesAreRendered() {
        val e = FakePhotoshopEngine(dir, listOf("works"))
        val o = run(e)
        assertFalse("ignored" in o.detail)
        assertEquals(3, e.renders) // two defaults and one control
        assertEquals(CheckStatus.PASSED, o.status)
    }

    @Test fun missingPhotoshopIsNotRunWithTheReasonAndNothingRenders() {
        val o = run(null, "Adobe Photoshop is not installed")
        assertEquals(CheckStatus.NOT_RUN, o.status)
        assertEquals("Not run: Adobe Photoshop is not installed", o.detail)
        assertEquals("", o.table)
    }

    @Test fun photoshopRefusingTheRendersIsNotRunAndNeverAPass() {
        val o = run(FakePhotoshopEngine(dir, listOf("works"), broken = true))
        assertEquals(CheckStatus.NOT_RUN, o.status)
        assertFalse("PASS" in o.detail)
    }

    @Test fun noExposedControlIsNotRun() {
        assertEquals(CheckStatus.NOT_RUN, run(FakePhotoshopEngine(dir, listOf("Exposure2012"))).status)
    }

    @Test fun outcomeFileSetsTheRowAndHidesPersonalPaths() {
        val o = run(FakePhotoshopEngine(dir, listOf("works", "ignored")))
        val file = dir.resolve("out/outcome.tsv")
        PhotoshopSliders.write(file, o.copy(detail = o.detail + " at /Users/someone/x\nmore")) { it.replace("/Users/someone", "<home>").replace('\n', ' ') }
        val back = PhotoshopSliders.read(file)!!
        assertEquals(CheckStatus.FAILED, back.status)
        assertFalse("/Users/someone" in back.detail)
        assertNull(PhotoshopSliders.read(dir.resolve("none.tsv")))
        assertNull(PhotoshopSliders.read(null))
    }
}
