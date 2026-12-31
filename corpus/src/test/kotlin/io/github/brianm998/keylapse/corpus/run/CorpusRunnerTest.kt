package io.github.brianm998.keylapse.corpus.run

import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.Keyframe
import io.github.brianm998.keylapse.core.KeyframeLayer
import io.github.brianm998.keylapse.core.Keyframes
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.corpus.CorpusCase
import io.github.brianm998.keylapse.core.corpus.SizeClass
import io.github.brianm998.keylapse.corpus.CorpusSequence
import io.github.brianm998.keylapse.corpus.CorpusStore
import io.github.brianm998.keylapse.corpus.EngineSettings
import io.github.brianm998.keylapse.engine.TiffWriter
import io.github.brianm998.keylapse.platform.CloneMethod
import io.github.brianm998.keylapse.platform.DiskSpace
import io.github.brianm998.keylapse.platform.FileCloner
import io.github.brianm998.keylapse.project.EngineRef
import io.github.brianm998.keylapse.video.StreamInfo
import io.github.brianm998.keylapse.corpus.timing.RunTimes
import io.github.brianm998.keylapse.corpus.timing.TimingHistory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.io.path.writeBytes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Generated files and a fake renderer: no raw engine, no real photo, no network. */
class CorpusRunnerTest {
    private val base = Files.createTempDirectory("kl-run-test").toRealPath()
    private val root = base.resolve("corpus")
    private val out = base.resolve("out")
    private val store = CorpusStore(
        root,
        object : DiskSpace { override fun freeBytes(path: Path): Long? = null },
        object : FileCloner {
            override fun clone(source: Path, target: Path): CloneMethod {
                Files.copy(source, target, StandardCopyOption.COPY_ATTRIBUTES)
                return CloneMethod.COPIED
            }
        },
        margin = 0,
    )
    private val key = ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))

    private fun settings(id: String, version: String = "1.0") = EngineSettings(
        EngineRef(id, version),
        keyframes = KeyframeLayer(listOf(Keyframes(key, listOf(1, 6, 12).map { Keyframe(it, SettingValue.Numeric(0.0)) }))),
    )

    private val sequence: CorpusSequence = run {
        val src = Files.createDirectory(base.resolve("src"))
        val files = (1..12).map { i -> src.resolve("IMG_%04d.raw".format(i)).also { it.writeBytes(ByteArray(200) { b -> (i * 3 + b).toByte() }) } }
        store.add(files, "seq-12mp-01", WIDTH, HEIGHT, listOf(settings("alpha"), settings("beta")), listOf(CorpusCase(1, 6), CorpusCase(6, 12))).sequence
    }
    private val cases get() = sequence.cases.map { sequence to it }

    @AfterTest
    fun cleanup() { base.toFile().deleteRecursively() }

    private enum class Fault { NONE, MISSING_IMAGE, WRONG_SIZE, EIGHT_BIT, EXIT_CODE_ONLY, EMPTY_IMAGE }

    /** Writes the photos a real engine would, as `name_00001.tif`, with the chosen fault. */
    private class FakeRenderer(
        val engines: Map<String, EngineAvailability>,
        val faults: Map<String, Fault> = emptyMap(),
    ) : CaseRenderer {
        val rendered = ArrayList<String>()

        override fun availability(engineId: String) = engines[engineId] ?: EngineAvailability.Missing("not installed")

        override fun render(job: RenderJob): RenderReport {
            val id = job.settings.engine.id
            rendered += id
            val fault = faults[id] ?: Fault.NONE
            Files.createDirectories(job.photosDir)
            for (n in job.case.start..job.case.end) {
                if (fault == Fault.MISSING_IMAGE && n == job.case.start + 1) continue
                val file = job.photosDir.resolve("render_%05d.tif".format(n))
                val w = if (fault == Fault.WRONG_SIZE) WIDTH + 2 else WIDTH
                val data = IntArray(w * HEIGHT * 3) { (it * 7) % 250 }
                when {
                    fault == Fault.EMPTY_IMAGE && n == job.case.start -> Files.write(file, ByteArray(0))
                    fault == Fault.EIGHT_BIT || job.finalBits == 8 -> TiffWriter.write8(file, w, HEIGHT, 3, data)
                    else -> TiffWriter.write16(file, w, HEIGHT, 3, IntArray(w * HEIGHT * 3) { (it * 257) % 65535 })
                }
            }
            job.videoFile?.let { Files.writeString(it, "video") }
            return RenderReport(if (fault == Fault.EXIT_CODE_ONLY) 3 else 0, listOf("rendered ${job.case.start}-${job.case.end}"))
        }
    }

    private fun runner(renderer: CaseRenderer, inspector: VideoInspector? = null, disk: DiskSpace = object : DiskSpace { override fun freeBytes(path: Path): Long? = null }) =
        CorpusRunner(renderer, { store.sequenceDir(it.id).resolve(CorpusStore.FRAMES) }, inspector, disk)

    private fun installed(bits: Int = 16, version: String = "1.0") = EngineAvailability.Installed(version, bits)

    private fun hashTree(dir: Path): String {
        val md = MessageDigest.getInstance("SHA-256")
        Files.walk(dir).use { s ->
            s.sorted().forEach { p ->
                md.update(dir.relativize(p).toString().toByteArray())
                if (Files.isRegularFile(p)) md.update(Files.readAllBytes(p))
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    @Test
    fun `a pass is checked, named neutrally, and its output is deleted`() {
        val renderer = FakeRenderer(mapOf("alpha" to installed()))
        val report = runner(renderer).run(cases, RunOptions(engine = "alpha"), out)
        assertEquals(2, report.passed)
        assertEquals(0, report.failed)
        assertEquals(listOf("case 1-6 [alpha]", "case 6-12 [alpha]"), report.results.map { it.name })
        assertTrue(report.results.all { it.suite == "seq-12mp-01" })
        assertTrue(Files.list(out).use { it.count() } == 0L, "the output of a pass is deleted")
        assertTrue(report.keptFolders.isEmpty())
    }

    @Test
    fun `every engine that has settings is run and an engine that is missing is skipped with its reason`() {
        val renderer = FakeRenderer(mapOf("alpha" to installed()))
        val report = runner(renderer).run(cases.take(1), RunOptions(), out)
        assertEquals(listOf("alpha"), renderer.rendered)
        val skipped = report.results.single { it.status == Status.SKIPPED }
        assertEquals("case 1-6 [beta]", skipped.name)
        assertTrue(skipped.message!!.contains("not installed"))
        assertEquals(1, report.passed)
        assertTrue(report.warnings.isEmpty(), "one engine was left, so no warning")
    }

    @Test
    fun `no engine at all skips the case with a warning and never counts as a pass`() {
        val renderer = FakeRenderer(emptyMap())
        val report = runner(renderer).run(cases, RunOptions(), out)
        assertEquals(0, report.passed)
        assertEquals(0, report.failed)
        assertTrue(renderer.rendered.isEmpty())
        assertEquals(2, report.warnings.size)
        assertTrue(report.warnings.all { it.startsWith("WARNING") && it.contains("seq-12mp-01") })
        assertTrue(report.results.any { it.name == "case 1-6 [no engine]" && it.status == Status.SKIPPED })
    }

    @Test
    fun `a missing image fails`() {
        val report = runner(FakeRenderer(mapOf("alpha" to installed()), mapOf("alpha" to Fault.MISSING_IMAGE)))
            .run(cases.take(1), RunOptions(engine = "alpha"), out)
        val r = report.results.single()
        assertEquals(Status.FAILED, r.status)
        assertTrue(r.message!!.contains("the image for frame 2 is missing"), r.message)
        assertTrue(r.message!!.contains("5 images were written, expected 6"), r.message)
    }

    @Test
    fun `a wrong size fails`() {
        val report = runner(FakeRenderer(mapOf("alpha" to installed()), mapOf("alpha" to Fault.WRONG_SIZE)))
            .run(cases.take(1), RunOptions(engine = "alpha"), out)
        val r = report.results.single()
        assertEquals(Status.FAILED, r.status)
        assertTrue(r.message!!.contains("is ${WIDTH + 2}x$HEIGHT, expected ${WIDTH}x$HEIGHT"), r.message)
    }

    @Test
    fun `an 8-bit image where 16 was expected fails`() {
        val report = runner(FakeRenderer(mapOf("alpha" to installed()), mapOf("alpha" to Fault.EIGHT_BIT)))
            .run(cases.take(1), RunOptions(engine = "alpha"), out)
        val r = report.results.single()
        assertEquals(Status.FAILED, r.status)
        assertTrue(r.message!!.contains("is 8-bit, expected 16-bit"), r.message)
    }

    @Test
    fun `an explicit 8-bit route passes with 8-bit images and says so`() {
        val renderer = FakeRenderer(mapOf("alpha" to EngineAvailability.Installed("1.0", 8, "8-bit final")))
        val r = runner(renderer).run(cases.take(1), RunOptions(engine = "alpha"), out).results.single()
        assertEquals(Status.PASSED, r.status)
        assertTrue(r.notes.any { it.contains("8-bit final") })
    }

    @Test
    fun `an empty image and a bad exit code are both caught and the exit code alone is not believed`() {
        val empty = runner(FakeRenderer(mapOf("alpha" to installed()), mapOf("alpha" to Fault.EMPTY_IMAGE)))
            .run(cases.take(1), RunOptions(engine = "alpha"), out).results.single()
        assertEquals(Status.FAILED, empty.status)
        assertTrue(empty.message!!.contains("does not open"))
        val exit = runner(FakeRenderer(mapOf("alpha" to installed()), mapOf("alpha" to Fault.EXIT_CODE_ONLY)))
            .run(cases.take(1), RunOptions(engine = "alpha"), out).results.single()
        assertEquals(Status.FAILED, exit.status)
        assertTrue(exit.message!!.contains("exit code 3"))
    }

    @Test
    fun `a failure keeps the log, the problems and one image only`() {
        val report = runner(FakeRenderer(mapOf("alpha" to installed()), mapOf("alpha" to Fault.WRONG_SIZE)))
            .run(cases.take(1), RunOptions(engine = "alpha"), out)
        val kept = report.keptFolders.single()
        assertTrue(Files.isRegularFile(kept.resolve("render.log")))
        assertTrue(Files.readString(kept.resolve("problems.txt")).contains("expected"))
        assertEquals(1, Files.list(kept.resolve("photos")).use { it.count() })
        assertFalse(Files.exists(kept.resolve("work")))
    }

    @Test
    fun `a different engine version runs and is noted`() {
        val r = runner(FakeRenderer(mapOf("alpha" to installed(version = "2.0")))).run(cases.take(1), RunOptions(engine = "alpha"), out).results.single()
        assertEquals(Status.PASSED, r.status)
        assertTrue(r.notes.single().contains("2.0 differs from the recorded 1.0"))
    }

    @Test
    fun `the corpus is identical before and after a run, passing or failing`() {
        val before = hashTree(root)
        runner(FakeRenderer(mapOf("alpha" to installed(), "beta" to installed()), mapOf("beta" to Fault.MISSING_IMAGE))).run(cases, RunOptions(), out)
        assertEquals(before, hashTree(root))
    }

    @Test
    fun `no corpus cases is reported as skipped`() {
        val report = runner(FakeRenderer(emptyMap())).run(emptyList(), RunOptions(), out)
        assertEquals(0, report.passed)
        assertEquals(0, report.failed)
        assertEquals(Status.SKIPPED, report.results.single().status)
    }

    @Test
    fun `selection by label, case range, size and engine`() {
        val renderer = FakeRenderer(mapOf("alpha" to installed(), "beta" to installed()))
        val r = runner(renderer)
        assertEquals(1, r.run(cases, RunOptions(listOf(CaseSelector.parse("seq-12mp-01:6-12")), "beta"), out).passed)
        assertEquals(listOf("beta"), renderer.rendered)
        assertEquals(Status.SKIPPED, r.run(cases, RunOptions(listOf(CaseSelector.parse("seq-99mp-01"))), out).results.single().status)
        val none = r.run(cases, RunOptions(size = SizeClass.LONG), out)
        assertEquals(Status.SKIPPED, none.results.single().status)
        assertEquals(2, r.run(cases, RunOptions(size = SizeClass.SMALL, engine = "alpha"), out).passed)
        val missingEngine = r.run(cases.take(1), RunOptions(engine = "gamma"), out)
        assertEquals(Status.SKIPPED, missingEngine.results.single().status)
    }

    @Test
    fun `not enough disk space skips the case`() {
        val tight = object : DiskSpace { override fun freeBytes(path: Path): Long? = 1024 }
        val renderer = FakeRenderer(mapOf("alpha" to installed()))
        val r = runner(renderer, disk = tight).run(cases.take(1), RunOptions(engine = "alpha"), out).results.single()
        assertEquals(Status.SKIPPED, r.status)
        assertTrue(r.message!!.contains("disk space"))
        assertTrue(renderer.rendered.isEmpty())
    }

    @Test
    fun `a video is checked for frame count, size and pixel format`() {
        val good = StreamInfo("prores", "yuv422p10le", WIDTH, HEIGHT, io.github.brianm998.keylapse.video.FrameRate(25), 6, "bt709", "bt709", "bt709", "tv")
        val renderer = FakeRenderer(mapOf("alpha" to installed()))
        val ok = runner(renderer, VideoInspector { good }).run(cases.take(1), RunOptions(engine = "alpha", video = true), out).results.single()
        assertEquals(Status.PASSED, ok.status, ok.message)
        val short = runner(renderer, VideoInspector { good.copy(decodedFrames = 5, pixelFormat = "yuv420p", width = 10) })
            .run(cases.take(1), RunOptions(engine = "alpha", video = true), out).results.single()
        assertEquals(Status.FAILED, short.status)
        assertTrue(short.message!!.contains("decoded frame count is 5, expected 6"))
        assertTrue(short.message!!.contains("pixel format is yuv420p"))
        assertTrue(short.message!!.contains("width is 10"))
        val unreadable = runner(renderer, VideoInspector { null }).run(cases.take(1), RunOptions(engine = "alpha", video = true), out).results.single()
        assertEquals(Status.FAILED, unreadable.status)
    }

    @Test
    fun `junit xml has one named result and a time per case and engine and no path`() {
        val renderer = FakeRenderer(mapOf("alpha" to installed()), mapOf("alpha" to Fault.WRONG_SIZE))
        val report = runner(renderer).run(cases.take(1), RunOptions(), out)
        val xml = JUnitReport.render(report)
        assertTrue(xml.contains("""<testcase classname="seq-12mp-01" name="case 1-6 [alpha]" time="""), xml)
        assertTrue(xml.contains("<failure message="), xml)
        assertTrue(xml.contains("""name="case 1-6 [beta]""""), xml)
        assertTrue(xml.contains("<skipped message="), xml)
        assertTrue(xml.contains("""tests="2" failures="1" errors="0" skipped="1""""), xml)
        assertFalse(xml.contains(base.toString()), "no path in the XML")
        assertFalse(xml.contains("IMG_"), "no photo name in the XML")
        val file = base.resolve("results/r.xml")
        JUnitReport.write(file, report)
        assertEquals(xml, Files.readString(file))
    }

    @Test
    fun `xml special characters are escaped`() {
        val report = RunReport(listOf(CaseResult("s", "a<b&\"c", Status.FAILED, 0.5, "x>y")), emptyList(), emptyList())
        val xml = JUnitReport.render(report)
        assertTrue(xml.contains("a&lt;b&amp;&quot;c") && xml.contains("x&gt;y"), xml)
        assertNull(Regex("<b").find(xml))
    }

    companion object {
        const val WIDTH = 32
        const val HEIGHT = 24
    }

    /** A renderer that makes the clock move by [seconds] on every render. */
    private class SlowRenderer(val inner: CaseRenderer, val clock: LongArray, var seconds: Double) : CaseRenderer {
        override fun availability(engineId: String) = inner.availability(engineId)
        override fun render(job: RenderJob): RenderReport {
            clock[0] += (seconds * 1e9).toLong()
            return inner.render(job)
        }
    }

    private fun timedRunner(renderer: CaseRenderer, clock: LongArray, times: RunTimes) =
        CorpusRunner(renderer, { store.sequenceDir(it.id).resolve(CorpusStore.FRAMES) }, null, object : DiskSpace { override fun freeBytes(path: Path): Long? = null }, { clock[0] }, timing = times)

    @Test
    fun `a slow but correct run passes with a warning and passes are recorded`() {
        val times = RunTimes(TimingHistory(base.resolve("times.json")), "local")
        val clock = longArrayOf(0)
        val slow = SlowRenderer(FakeRenderer(mapOf("alpha" to installed())), clock, 10.0)
        val one = cases.take(1)
        repeat(3) { timedRunner(slow, clock, times).run(one, RunOptions(engine = "alpha"), out) }
        slow.seconds = 100.0
        val report = timedRunner(slow, clock, times).run(one, RunOptions(engine = "alpha"), out)
        val r = report.results.single()
        assertEquals(Status.PASSED, r.status)
        assertTrue(r.notes.any { it.contains("slower") }, r.notes.toString())
        assertEquals(4, times.runs(times.key(sequence.id, 1, 6, "alpha", "1.0")))
    }

    @Test
    fun `failed runs do not count towards the times`() {
        val times = RunTimes(TimingHistory(base.resolve("times.json")), "local")
        val clock = longArrayOf(0)
        val bad = SlowRenderer(FakeRenderer(mapOf("alpha" to installed()), mapOf("alpha" to Fault.MISSING_IMAGE)), clock, 10.0)
        val report = timedRunner(bad, clock, times).run(cases.take(1), RunOptions(engine = "alpha"), out)
        assertEquals(1, report.failed)
        assertEquals(0, times.runs(times.key(sequence.id, 1, 6, "alpha", "1.0")))
    }

    @Test
    fun `a time group runs only its cases, and one long case per night`() {
        val times = RunTimes(TimingHistory(base.resolve("times.json")), "local")
        repeat(3) {
            times.record(times.key(sequence.id, 1, 6, "alpha", "1.0"), 3000.0)
            times.record(times.key(sequence.id, 6, 12, "alpha", "1.0"), 600.0)
        }
        val renderer = FakeRenderer(mapOf("alpha" to installed()))
        fun names(group: TimeGroup, night: java.time.LocalDate? = null) =
            timedRunner(renderer, longArrayOf(0), times).run(cases, RunOptions(engine = "alpha", group = group, night = night), out).results.map { it.name }

        assertEquals(listOf("case 1-6 [alpha]"), names(TimeGroup.LONG))
        assertEquals(listOf("case 6-12 [alpha]"), names(TimeGroup.MEDIUM))
        // Nothing is small: skipped, never a pass.
        val none = timedRunner(renderer, longArrayOf(0), times).run(cases, RunOptions(engine = "alpha", group = TimeGroup.SMALL), out)
        assertEquals(0, none.passed)
        // A second long case, so the nights alternate and both come up within two nights.
        val both = RunTimes(TimingHistory(base.resolve("both.json")), "local")
        repeat(3) {
            both.record(both.key(sequence.id, 1, 6, "alpha", "1.0"), 3000.0)
            both.record(both.key(sequence.id, 6, 12, "alpha", "1.0"), 3000.0)
        }
        val day = java.time.LocalDate.of(2027, 1, 1)
        val seen = (0L..1L).flatMap {
            timedRunner(renderer, longArrayOf(0), both).run(cases, RunOptions(engine = "alpha", group = TimeGroup.LONG, night = day.plusDays(it)), out).results.map { r -> r.name }
        }
        assertEquals(listOf("case 1-6 [alpha]", "case 6-12 [alpha]"), seen.sorted())
    }
}
