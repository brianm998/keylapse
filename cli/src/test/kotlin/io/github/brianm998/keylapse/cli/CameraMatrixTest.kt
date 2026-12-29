package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.engine.Detection
import io.github.brianm998.keylapse.engine.FakeEngine
import io.github.brianm998.keylapse.engine.OpenResult
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.verify.EngineChoice
import io.github.brianm998.keylapse.verify.EngineKind
import io.github.brianm998.keylapse.verify.VerificationStore
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CameraMatrixTest {
    @TempDir lateinit var tmp: Path

    private fun info(maker: String, model: String, file: String, orientation: Int? = 1) =
        SampleInfo(tmp.resolve(file), maker, model, orientation)

    private fun sample(name: String = "a.arw"): Path = tmp.resolve(name).also { Files.writeString(it, "raw") }

    @Test fun groupsAndGaps() {
        val samples = listOf(info("SONY", "ILCE-7M4", "a.arw"), info("Canon", "Canon EOS R5", "b.cr3"), info("NIKON", "Z 6", "c.dng"))
        assertEquals(listOf("Nikon", "Fujifilm"), CameraMatrix.missingGroups(samples))
        assertEquals("Canon EOS R5", samples[1].camera)
        assertEquals("SONY ILCE-7M4", samples[0].camera)
        val rows = CameraMatrix.missingRows(listOf("rawtherapee" to "5.10"), listOf("Nikon"))
        assertEquals(CellVerdict.NOT_TESTED, rows.single().verdict)
    }

    @Test fun portraitOrientations() {
        assertTrue(info("Sony", "X", "a.arw", 6).isPortrait)
        assertTrue(info("Sony", "X", "a.arw", 8).isPortrait)
        assertFalse(info("Sony", "X", "a.arw", 1).isPortrait)
        assertFalse(info("Sony", "X", "a.arw", null).isPortrait)
    }

    @Test fun scrubRemovesFoldersAndHome() {
        val home = System.getProperty("user.home")
        val folder = Path.of("/private/shoots/x")
        val text = CameraMatrix.scrub("cannot read $folder/IMG.CR3 in $home/work\n again", listOf(folder))
        assertFalse("private" in text)
        assertFalse(home in text)
        assertTrue("<folder>/IMG.CR3" in text)
    }

    @Test fun tableMarksGapsAndPortrait() {
        val rows = listOf(
            MatrixRow("rawtherapee", "5.10", "Sony ILCE-7M4", CellVerdict.PASS, "6000x4000"),
            MatrixRow("rawtherapee", "5.10", "Canon", CellVerdict.NOT_TESTED, "No sample supplied."),
        )
        val t = CameraMatrix.table(rows, emptyList(), emptyList())
        assertTrue("| rawtherapee | 5.10 | Sony ILCE-7M4 | pass | 6000x4000 |" in t)
        assertTrue("| not tested |" in t)
        assertTrue("Portrait orientation: not tested" in t)
    }

    @Test fun fakeFinalsReachTheVerifierAndAreTooSmall() = runBlocking {
        val engine = FakeEngine(tmp.resolve("out"))
        val row = CameraMatrix.check(engine, "1.0", info("Sony", "Fake", "a.arw", null).copy(path = sample()), VerificationStore(tmp.resolve("store")), true, listOf(tmp))
        // Open, white balance and orientation pass; the fake's 32x24 finals are too small for the real checks.
        assertEquals(CellVerdict.FAIL, row.verdict)
        assertTrue("bit-depth" in row.reason, row.reason)
        assertFalse("Orientation" in row.reason)
    }

    @Test fun unsupportedCameraGivesMessage() = runBlocking {
        val inner = FakeEngine(tmp.resolve("out"))
        val engine = object : RawEngine by inner {
            override suspend fun canOpen(sample: Path) = OpenResult.Unsupported("camera model not known to the decoder")
        }
        val row = CameraMatrix.check(engine, "1.0", info("Acme", "X1", "a.xyz").copy(path = sample("a.xyz")), VerificationStore(tmp.resolve("store")), true, listOf(tmp))
        assertEquals(CellVerdict.FAIL, row.verdict)
        assertTrue("not known to the decoder" in row.reason)
    }

    @Test fun portraitFileMustComeOutPortrait() = runBlocking {
        // The fake engine always writes a landscape final, so a file marked as rotated must fail.
        val engine = FakeEngine(tmp.resolve("out"))
        val row = CameraMatrix.check(engine, "1.0", info("Sony", "Fake", "a.arw", 6).copy(path = sample()), VerificationStore(tmp.resolve("store")), true, listOf(tmp))
        assertEquals(CellVerdict.FAIL, row.verdict)
        assertTrue("Orientation 6" in row.reason, row.reason)
    }

    /**
     * Opt-in run on the coordinator Mac: every raw in KEYLAPSE_CAMERA_SAMPLES with every engine found there. Writes
     * the table to KEYLAPSE_CAMERA_REPORT (default docs/results/cameras.md). Photoshop, which shows on screen, takes
     * part only when KEYLAPSE_CAMERA_PHOTOSHOP=yes; otherwise the Adobe engine runs on its 8-bit DNG Converter route.
     */
    @Test fun realCameras() = runBlocking {
        val folder = System.getenv("KEYLAPSE_CAMERA_SAMPLES")
        assumeTrue(!folder.isNullOrBlank(), "KEYLAPSE_CAMERA_SAMPLES is not set")
        val samplesDir = Path.of(folder)
        val wiring = realWiring()
        val engines = checkNotNull(wiring.engines) { "no engines on this machine" }
        val exiftool = Path.of(System.getenv("KEYLAPSE_EXIFTOOL") ?: "exiftool").toString()
        val files = Files.list(samplesDir).use { s ->
            s.filter { Files.isRegularFile(it) && it.extension.lowercase() in CameraMatrix.RAW_EXTENSIONS }.sorted().toList()
        }
        val samples = files.map { CameraMatrix.readInfo(exiftool, it) }
        val store = VerificationStore(Files.createDirectories(tmp.resolve("store")))
        val photoshop = System.getenv("KEYLAPSE_CAMERA_PHOTOSHOP") == "yes"
        val options = EngineChoice.decide(engines.facts(store)).options.map {
            if (it.engine == EngineKind.ADOBE && it.finalBits == 16 && !photoshop) {
                it.copy(finals = "DNG Converter, ${EngineChoice.EIGHT_BIT_LABEL}", finalBits = 8, label = EngineChoice.EIGHT_BIT_LABEL)
            } else it
        }
        val rows = ArrayList<MatrixRow>()
        val versions = ArrayList<Pair<String, String>>()
        for (option in options) {
            val engine = engines.engineFor(option, Files.createDirectories(tmp.resolve("work-${option.engine.id}")))
            val version = (engine.detect() as? Detection.Installed)?.version ?: continue
            versions += engine.id to version
            for (s in samples) rows += CameraMatrix.check(engine, version, s, store, option.finalBits == 16, listOf(samplesDir))
        }
        val missing = CameraMatrix.missingGroups(samples)
        rows += CameraMatrix.missingRows(versions, missing)
        val notes = ArrayList<String>()
        if (!photoshop) notes += "Photoshop was not driven in this run; the Adobe rows are the DNG Converter route with 8-bit finals, so bit-depth does not apply to them."
        if (versions.isEmpty()) notes += "No engine was found on this machine."
        val portrait = samples.filter { it.isPortrait }.map { it.camera }.distinct()
        val text = CameraMatrix.table(rows, portrait, notes)
        val report = System.getenv("KEYLAPSE_CAMERA_REPORT")?.let { Path.of(it) } ?: repoRoot().resolve("docs/results/cameras.md")
        Files.writeString(report, text)
        assertFalse(rows.any { samplesDir.toString() in it.reason }, "a folder path reached the report")
    }

    private fun repoRoot(): Path {
        var p: Path? = Path.of(System.getProperty("user.dir")).toAbsolutePath()
        while (p != null && !Files.exists(p.resolve("STARTUP.md"))) p = p.parent
        return checkNotNull(p) { "repository root not found" }
    }
}
