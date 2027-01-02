package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.Keyframe
import io.github.brianm998.keylapse.core.KeyframeLayer
import io.github.brianm998.keylapse.core.Keyframes
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.corpus.CorpusSequence
import io.github.brianm998.keylapse.corpus.CorpusStore
import io.github.brianm998.keylapse.corpus.EngineSettings
import io.github.brianm998.keylapse.corpus.run.EngineAvailability
import io.github.brianm998.keylapse.engine.FakeEngine
import io.github.brianm998.keylapse.metadata.ExifRecord
import io.github.brianm998.keylapse.metadata.MetadataSource
import io.github.brianm998.keylapse.platform.CloneMethod
import io.github.brianm998.keylapse.platform.DiskSpace
import io.github.brianm998.keylapse.platform.FileCloner
import io.github.brianm998.keylapse.project.EngineRef
import io.github.brianm998.keylapse.render.RenderEncoder
import io.github.brianm998.keylapse.verify.BitDepthReport
import io.github.brianm998.keylapse.verify.BitDepthVerdict
import io.github.brianm998.keylapse.verify.EngineFacts
import io.github.brianm998.keylapse.verify.EngineOption
import io.github.brianm998.keylapse.verify.SettingsReport
import io.github.brianm998.keylapse.verify.SettingsVerdict
import io.github.brianm998.keylapse.verify.VerificationStore
import io.github.brianm998.keylapse.engine.HostSystem
import io.github.brianm998.keylapse.verify.isAutomatedRun
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.io.path.writeBytes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `keylapse corpus run` through the real render path with a fake engine and generated files. */
class CorpusRunCommandTest {
    private val base = Files.createTempDirectory("kl-cli-run").toRealPath()
    private val root = base.resolve("corpus")
    private val state = Files.createDirectory(base.resolve("state"))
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
    private val sequence: CorpusSequence = run {
        val src = Files.createDirectory(base.resolve("src"))
        val files = (1..12).map { i -> src.resolve("IMG_%04d.ARW".format(i)).also { it.writeBytes(ByteArray(300) { b -> (i * 5 + b).toByte() }) } }
        val key = ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
        val settings = EngineSettings(
            EngineRef("rawtherapee", "5.9"),
            keyframes = KeyframeLayer(listOf(Keyframes(key, listOf(1, 6, 12).map { Keyframe(it, SettingValue.Numeric(it / 6.0)) }))),
        )
        store.add(files, "seq-12mp-01", 32, 24, listOf(settings)).sequence
    }

    @AfterTest fun cleanup() { base.toFile().deleteRecursively() }

    private val chosen = ArrayList<EngineOption>()
    private val encoder = object : RenderEncoder {
        override suspend fun encode(images: io.github.brianm998.keylapse.video.ImageSequence, expected: io.github.brianm998.keylapse.video.ExpectedVideo, target: Path, sourceFormats: Set<String>) =
            io.github.brianm998.keylapse.video.VideoOutcome.Failed("no video here")
        override suspend fun join(segments: List<io.github.brianm998.keylapse.video.Segment>, expected: io.github.brianm998.keylapse.video.ExpectedVideo, target: Path) =
            io.github.brianm998.keylapse.video.VideoOutcome.Failed("no video here")
    }

    private fun facts(rt: Boolean = false, dng: Boolean = false, photoshop: Boolean = false) =
        EngineFacts(HostSystem.MACOS, rt, dng, photoshop, photoshopWorking = photoshop)

    private fun wiring(facts: EngineFacts) = Wiring(
        engineFor = { FakeEngine(it, "rawtherapee") },
        encoder = encoder,
        metadata = {
            MetadataSource { files -> files.map { ExifRecord(it.fileName.toString(), dateTime = "2024:05:01 20:00:" + it.fileName.toString().substring(6, 8), make = "Sony", model = "FX3", width = 32, height = 24) } }
        },
        verificationFolder = state.resolve("verification"),
        defaultWorkBase = state.resolve("cache"),
        disk = io.github.brianm998.keylapse.render.DiskSpace { Long.MAX_VALUE },
        engines = EngineSet(
            facts = { facts },
            engineFor = { option, dir ->
                chosen += option
                FakeEngine(dir, id = option.engine.id)
            },
        ),
    )

    private fun verified() {
        // A stored passing check for the fake engine, so the render path does not run the four test renders.
        VerificationStore(state.resolve("verification")).save(
            "rawtherapee", "1.0",
            BitDepthReport(BitDepthVerdict.PASS, 16, 32, 24, listOf(60000), false, "ok"),
            SettingsReport(SettingsVerdict.PASS, "ok"),
        )
    }

    private fun run(wiring: Wiring?, automated: Boolean = false, vararg args: String): Pair<Int, String> {
        val out = StringBuilder()
        val corpusWiring = CorpusWiring(
            setup = { CorpusSetup(root, store, null, "no token") },
            renderSide = { photoshop -> CorpusRenderSide(RenderRunnerCaseRenderer(wiring!!, photoshop), null) },
            automated = { automated },
            tempDir = { Files.createTempDirectory(base, "run-") },
            disk = { object : DiskSpace { override fun freeBytes(path: Path): Long? = null } },
        )
        val code = runCli(
            listOf("corpus", "run", *args), out = { out.appendLine(it) }, err = { out.appendLine(it) },
            command = buildCli(corpus = CorpusCommand(corpusWiring, { out.appendLine(it) }, { out.appendLine(it) })),
        )
        return code to out.toString()
    }

    private fun hashTree(dir: Path): String {
        val md = MessageDigest.getInstance("SHA-256")
        Files.walk(dir).use { s -> s.sorted().forEach { p -> md.update(dir.relativize(p).toString().toByteArray()); if (Files.isRegularFile(p)) md.update(Files.readAllBytes(p)) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    @Test
    fun aCasePassesThroughTheRealRenderPathAndTheCorpusIsUntouched() {
        verified()
        val before = hashTree(root)
        val xml = base.resolve("results.xml")
        val (code, text) = run(wiring(facts(rt = true)), false, "--junit", xml.toString())
        assertEquals(0, code, text)
        assertTrue(text.contains("passed  seq-12mp-01 case 1-12 [rawtherapee]"), text)
        assertTrue(text.contains("differs from the recorded 5.9"), text)
        assertEquals(before, hashTree(root))
        val report = Files.readString(xml)
        assertTrue(report.contains("""<testcase classname="seq-12mp-01" name="case 1-12 [rawtherapee]""""), report)
        assertFalse(report.contains(base.toString()))
    }

    @Test
    fun noEngineSkipsWithAWarningAndStillExitsZero() {
        val (code, text) = run(wiring(facts()), false)
        assertEquals(0, code, text)
        assertTrue(text.contains("WARNING"), text)
        assertTrue(text.contains("skipped  seq-12mp-01 case 1-12 [no engine]"), text)
        assertFalse(text.contains("passed  "), text)
    }

    @Test
    fun noCorpusIsReportedAsSkipped() {
        val empty = CorpusStore(base.resolve("empty"), object : DiskSpace { override fun freeBytes(path: Path): Long? = null }, object : FileCloner {
            override fun clone(source: Path, target: Path) = CloneMethod.COPIED
        })
        val out = StringBuilder()
        val w = CorpusWiring(
            setup = { CorpusSetup(base.resolve("empty"), empty, null, "no token") },
            renderSide = { error("not needed without cases") },
            tempDir = { Files.createTempDirectory(base, "run-") },
            disk = { object : DiskSpace { override fun freeBytes(path: Path): Long? = null } },
        )
        val code = runCli(listOf("corpus", "run"), out = { out.appendLine(it) }, err = { out.appendLine(it) }, command = buildCli(corpus = CorpusCommand(w, { out.appendLine(it) }, { out.appendLine(it) })))
        assertEquals(0, code, out.toString())
        assertTrue(out.contains("skipped  keylapse.corpus corpus"), out.toString())
    }

    @Test
    fun requirePassMakesNoCorpusAndNoPassExitOne() {
        val empty = CorpusStore(base.resolve("empty"), object : DiskSpace { override fun freeBytes(path: Path): Long? = null }, object : FileCloner {
            override fun clone(source: Path, target: Path) = CloneMethod.COPIED
        })
        fun exit(vararg args: String): Int {
            val out = StringBuilder()
            val w = CorpusWiring(
                setup = { CorpusSetup(base.resolve("empty"), empty, null, "no token") },
                renderSide = { error("not needed without cases") },
                tempDir = { Files.createTempDirectory(base, "run-") },
                disk = { object : DiskSpace { override fun freeBytes(path: Path): Long? = null } },
            )
            return runCli(listOf("corpus", "run", *args), out = { out.appendLine(it) }, err = { out.appendLine(it) }, command = buildCli(corpus = CorpusCommand(w, { out.appendLine(it) }, { out.appendLine(it) })))
        }
        assertEquals(0, exit())
        assertEquals(1, exit("--require-pass"))
        assertEquals(2, exit("--group", "huge"))
        assertEquals(2, exit("--night", "tomorrow"))
        assertEquals(1, exit("--group", "long", "--night", "2027-01-01", "--require-pass"))
    }

    @Test
    fun photoshopIsNeverUsedWithoutTheFlag() {
        val machine = wiring(facts(dng = true, photoshop = true))
        val without = RenderRunnerCaseRenderer(machine, photoshop = false).availability("adobe")
        assertEquals(EngineAvailability.Installed("1.0", 8, "8-bit final"), without)
        assertTrue(chosen.isNotEmpty() && chosen.all { it.isEightBitFinal && it.finals.contains("DNG Converter") }, chosen.toString())

        chosen.clear()
        val with = RenderRunnerCaseRenderer(machine, photoshop = true).availability("adobe")
        assertEquals(EngineAvailability.Installed("1.0", 16, null), with)
        assertTrue(chosen.all { it.finals.contains("Photoshop") }, chosen.toString())
    }

    @Test
    fun photoshopWithoutDngConverterIsNotAnEngineWithoutTheFlag() {
        val machine = wiring(facts(photoshop = true))
        val r = RenderRunnerCaseRenderer(machine, photoshop = false).availability("adobe")
        assertTrue(r is EngineAvailability.Missing, r.toString())
        assertTrue(chosen.isEmpty(), "no Adobe engine was even built")
    }

    @Test
    fun theRunWiringHidesPhotoshopFromTheRenderPath() {
        val masked = corpusWiring(wiring(facts(dng = true, photoshop = true).copy(lightroomInstalled = true)), photoshop = false)
        val f = masked.engines!!.facts(VerificationStore(state.resolve("verification")))
        assertFalse(f.photoshopInstalled || f.photoshopWorking || f.lightroomInstalled)
        val kept = corpusWiring(wiring(facts(dng = true, photoshop = true)), photoshop = true)
        assertTrue(kept.engines!!.facts(VerificationStore(state.resolve("verification"))).photoshopWorking)
    }

    @Test
    fun photoshopFlagIsRefusedInAnAutomatedRun() {
        val (code, text) = run(wiring(facts(dng = true, photoshop = true)), true, "--photoshop")
        assertEquals(2, code, text)
        assertTrue(text.contains("automated run"), text)
        assertTrue(chosen.isEmpty())
    }

    @Test
    fun automatedRunsAreRecognised() {
        assertTrue(isAutomatedRun(mapOf("CI" to "true")))
        assertTrue(isAutomatedRun(mapOf("MASON_TASK" to "1")))
        assertFalse(isAutomatedRun(mapOf("HOME" to "/x")))
    }

    @Test
    fun badOptionsAreRefusedAndAnOutputFolderInsideTheCorpusToo() {
        assertEquals(2, run(wiring(facts()), false, "--size", "huge").first)
        assertEquals(2, run(wiring(facts()), false, "--engine", "nope").first)
        val inside = run(wiring(facts()), false, "--out-dir", root.resolve("x").toString())
        assertEquals(2, inside.first, inside.second)
        assertTrue(inside.second.contains("inside the corpus"), inside.second)
    }
}
