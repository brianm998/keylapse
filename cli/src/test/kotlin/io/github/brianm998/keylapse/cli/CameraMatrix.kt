package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.OpenResult
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.engine.TiffReader
import io.github.brianm998.keylapse.verify.BitDepthVerdict
import io.github.brianm998.keylapse.verify.EngineVerifier
import io.github.brianm998.keylapse.verify.PreviewVerdict
import io.github.brianm998.keylapse.verify.SettingsVerdict
import io.github.brianm998.keylapse.verify.VerificationStore
import kotlinx.coroutines.flow.toList
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

enum class CellVerdict(val text: String) { PASS("pass"), FAIL("fail"), NOT_TESTED("not tested") }

/** One line of docs/results/cameras.md. [camera] is maker and model only: no serial number, place or owner name. */
data class MatrixRow(
    val engine: String,
    val version: String,
    val camera: String,
    val verdict: CellVerdict,
    val reason: String,
)

/** What is known about one sample file. Only maker, model and orientation are ever read from it. */
data class SampleInfo(val path: Path, val maker: String, val model: String, val orientation: Int?) {
    val camera: String get() = if (model.startsWith(maker, ignoreCase = true)) model else "$maker $model".trim()

    /** EXIF orientations 5 to 8 turn a landscape sensor into a portrait picture. */
    val isPortrait: Boolean get() = orientation in 5..8
}

/**
 * The camera matrix of docs/results/cameras.md: for each engine, engine version and camera, the steps open, as-shot
 * white balance, explicit temperature, orientation, bit-depth, settings and preview match. Only the sample's
 * maker, model and orientation enter the report; every message is scrubbed of folder and home paths first.
 */
object CameraMatrix {
    val REQUIRED_MAKERS = listOf("Canon", "Nikon", "Sony", "Fujifilm", "DNG")
    val RAW_EXTENSIONS = setOf("arw", "nef", "nrw", "cr2", "cr3", "crw", "raf", "dng", "rw2", "orf", "pef", "srw", "iiq", "3fr")
    const val EXPLICIT_KELVIN = 5000.0

    /** Which required group a camera belongs to, or null. A .dng file counts as DNG whatever made it. */
    fun groupOf(maker: String, file: Path): String? {
        if (file.fileName.toString().lowercase().endsWith(".dng")) return "DNG"
        val m = maker.lowercase()
        return when {
            "canon" in m -> "Canon"
            "nikon" in m -> "Nikon"
            "sony" in m -> "Sony"
            "fuji" in m -> "Fujifilm"
            else -> null
        }
    }

    /** Required groups no sample covers. A DNG from a Canon body covers DNG; its maker needs a native raw too. */
    fun missingGroups(samples: List<SampleInfo>): List<String> {
        val covered = HashSet<String>()
        for (s in samples) {
            if (s.path.fileName.toString().lowercase().endsWith(".dng")) covered += "DNG"
            else groupOf(s.maker, s.path)?.let { covered += it }
        }
        return REQUIRED_MAKERS.filter { it !in covered }
    }

    /** Takes out every folder name in [secrets] (and the home folder) so no personal path reaches the report. */
    fun scrub(text: String, secrets: List<Path>): String {
        var out = text
        val all = secrets + Path.of(System.getProperty("user.home"))
        for (p in all.map { it.toString() }.filter { it.length > 1 }.sortedByDescending { it.length }) out = out.replace(p, "<folder>")
        return out.replace(Regex("""\s+"""), " ").trim()
    }

    /** Reads maker, model and orientation with ExifTool. The argument list is fixed: no serial, GPS or owner tag is asked for. */
    fun readInfo(exiftool: String, file: Path): SampleInfo {
        val p = ProcessBuilder(listOf(exiftool, "-j", "-n", "-Make", "-Model", "-Orientation", file.toString()))
            .redirectErrorStream(false).start()
        val text = p.inputStream.readBytes().decodeToString()
        p.waitFor()
        fun str(tag: String) = Regex("\"$tag\"\\s*:\\s*\"([^\"]*)\"").find(text)?.groupValues?.get(1)?.trim().orEmpty()
        val orientation = Regex("\"Orientation\"\\s*:\\s*(\\d+)").find(text)?.groupValues?.get(1)?.toInt()
        return SampleInfo(file, str("Make"), str("Model"), orientation)
    }

    /**
     * Runs every step for one sample and returns one row. [sixteenBit] is false for an 8-bit route, where the
     * bit-depth check does not apply and is left out of the verdict.
     */
    suspend fun check(
        engine: RawEngine, version: String, sample: SampleInfo, store: VerificationStore, sixteenBit: Boolean, secrets: List<Path>,
    ): MatrixRow {
        fun row(v: CellVerdict, reason: String) = MatrixRow(engine.id, version, sample.camera, v, scrub(reason, secrets))
        try {
            // Open: an unsupported camera must give a message, not a crash or an empty result.
            when (val open = engine.canOpen(sample.path)) {
                is OpenResult.Unsupported -> return row(CellVerdict.FAIL, "Not supported: ${open.reason}")
                OpenResult.Ok -> Unit
            }
            val controls = engine.controls(version)
            val temperature = controls.firstOrNull { it.shared == SharedControl.TEMPERATURE }
                ?: return row(CellVerdict.FAIL, "The engine has no temperature control.")
            val explicit = EXPLICIT_KELVIN.coerceIn(temperature.min, temperature.max)
            val jobs = listOf(
                FrameJob(sample.path, 0, emptyMap()), // as shot: the camera's own white balance
                FrameJob(sample.path, 1, mapOf(temperature.key to SettingValue.Numeric(explicit))),
            )
            val finals = engine.renderFinals(jobs).toList()
            val previews = engine.renderPreviews(jobs.take(1), EngineVerifier.PREVIEW_EDGE).toList()
            val files = ArrayList<Path>()
            for ((label, job) in listOf("as shot" to jobs[0], "explicit temperature" to jobs[1])) {
                val r = finals.firstOrNull { it.index == job.index }
                when {
                    r == null -> return row(CellVerdict.FAIL, "No final for $label.")
                    r is FrameResult.Failed -> return row(CellVerdict.FAIL, "Final with $label failed: ${r.reason}")
                    r is FrameResult.Ok && !Files.isRegularFile(r.file) -> return row(CellVerdict.FAIL, "Final with $label: no file was written.")
                    r is FrameResult.Ok -> files.add(r.file)
                }
            }
            val shot = TiffReader.readInfo(files[0])
            val temp = TiffReader.readInfo(files[1])
            if (shot.width != temp.width || shot.height != temp.height) {
                return row(CellVerdict.FAIL, "As-shot and explicit-temperature finals differ in size.")
            }
            if (shot.width <= 0 || shot.height <= 0) return row(CellVerdict.FAIL, "The final has no pixels.")
            // Orientation: a portrait file must come out taller than wide, in the final and in the preview.
            val portrait = shot.height > shot.width
            if (sample.orientation != null && sample.isPortrait != portrait) {
                return row(CellVerdict.FAIL, "Orientation ${sample.orientation} but the final is ${shot.width}x${shot.height}.")
            }
            val preview = previews.firstOrNull() as? FrameResult.Ok
            if (preview != null && Files.isRegularFile(preview.file)) {
                val img = ImageIO.read(preview.file.toFile())
                if (img != null && (img.height > img.width) != portrait && img.height != img.width) {
                    return row(CellVerdict.FAIL, "The preview is ${img.width}x${img.height} but the final is ${shot.width}x${shot.height}.")
                }
            }
            val record = EngineVerifier(store).verify(engine, version, sample.path)
            val problems = ArrayList<String>()
            if (sixteenBit && record.bitDepth != BitDepthVerdict.PASS) problems += "bit-depth ${record.bitDepth}: ${record.bitDepthMessage}"
            if (record.settings != SettingsVerdict.PASS) problems += "settings ${record.settings}: ${record.settingsMessage}"
            if (record.previewMatch != PreviewVerdict.PASS) problems += "preview match ${record.previewMatch}: ${record.previewMatchMessage}"
            return if (problems.isEmpty()) {
                row(CellVerdict.PASS, "${shot.width}x${shot.height}${if (portrait) " portrait" else ""}" + if (sixteenBit) "" else ", 8-bit route")
            } else {
                row(CellVerdict.FAIL, problems.joinToString("; "))
            }
        } catch (e: Exception) {
            return row(CellVerdict.FAIL, "The engine stopped: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** Rows for each required group no sample covers, for every engine, so the table shows the gap. */
    fun missingRows(engines: List<Pair<String, String>>, missing: List<String>): List<MatrixRow> =
        engines.flatMap { (id, version) ->
            missing.map { MatrixRow(id, version, it, CellVerdict.NOT_TESTED, "No sample supplied.") }
        }

    fun table(rows: List<MatrixRow>, portraitCameras: List<String>, notes: List<String>): String = buildString {
        appendLine("# Camera results (task 4404)")
        appendLine()
        appendLine("Produced by `CameraMatrixTest` when `KEYLAPSE_CAMERA_SAMPLES` names a folder of raws; the test is skipped without it.")
        appendLine("Per engine, engine version and camera it checks: open, final as shot, final with an explicit ${EXPLICIT_KELVIN.toInt()} K,")
        appendLine("orientation, bit-depth, settings and preview match (docs/technical-guide.md 8). Only maker and model are read from the")
        appendLine("files; serial numbers, locations and owner names are neither read nor written.")
        appendLine()
        appendLine("| Engine | Version | Camera | Result | Reason |")
        appendLine("|---|---|---|---|---|")
        for (r in rows) appendLine("| ${r.engine} | ${r.version} | ${r.camera} | ${r.verdict.text} | ${r.reason.replace("|", "/")} |")
        appendLine()
        appendLine(
            if (portraitCameras.isEmpty()) "Portrait orientation: not tested, no sample was shot in portrait."
            else "Portrait orientation: tested with ${portraitCameras.joinToString(", ")}.",
        )
        for (n in notes) { appendLine(); appendLine(n) }
    }
}
