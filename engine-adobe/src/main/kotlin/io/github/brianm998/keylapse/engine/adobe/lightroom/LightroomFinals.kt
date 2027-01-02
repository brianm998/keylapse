package io.github.brianm998.keylapse.engine.adobe.lightroom

import io.github.brianm998.keylapse.engine.AdobeProgram
import io.github.brianm998.keylapse.engine.EngineStoppedException
import io.github.brianm998.keylapse.engine.FinalsTally
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.PhotoFormat
import io.github.brianm998.keylapse.engine.adobe.AdobeControls
import io.github.brianm998.keylapse.engine.adobe.AdobeInstall
import io.github.brianm998.keylapse.engine.adobe.DngFrame
import io.github.brianm998.keylapse.engine.adobe.FinalChecks
import io.github.brianm998.keylapse.engine.adobe.XmpDocument
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Makes finals with Lightroom Classic. One [session] stays open from the first batch until [finish]. */
class LightroomFinals(val install: AdobeInstall, private val session: LightroomSession, internal val batchSize: Int = 25) {
    init {
        require(install.program == AdobeProgram.LIGHTROOM)
        require(batchSize > 0)
    }

    suspend fun finish() = session.finish()

    /** [frames] are staged copies with their sidecars beside them. Throws [EngineStoppedException] when Lightroom cannot go on. */
    internal suspend fun render(frames: List<DngFrame>, out: Path, format: PhotoFormat): List<FrameResult> {
        if (frames.isEmpty()) return emptyList()
        val folder = Files.createDirectory(out).toRealPath()
        // The plug-in reads lines split at tabs.
        if (folder.toString().any { it.isISOControl() }) {
            throw EngineStoppedException("The path of the working folder has a character in it that Lightroom finals cannot use: $folder")
        }
        val job = listOf("OUT\t$folder", "FORMAT\t${format.name}") + frames.map { frame ->
            (listOf("PHOTO", "${frame.index}", "${frame.raw.toRealPath()}") + expected(frame.raw)).joinToString("\t")
        }
        val tally = FinalsTally.current()
        val lines = session.run(job, { sizeOf(folder) }) { line ->
            line.split('\t').let { if (it[0] == "RESULT") it.getOrNull(1)?.toIntOrNull()?.let { n -> tally.finished(listOf(n)) } }
        }
        val results = lines.map { it.split('\t') }.filter { it[0] == "RESULT" && it.size >= 3 }.groupBy { it[1] }
        return frames.map { frame ->
            val result = results["${frame.index}"]?.singleOrNull()
            // With renaming off, Lightroom keeps the name of the raw.
            val file = folder.resolve("${frame.raw.fileName.toString().substringBeforeLast('.')}.${format.extension}")
            val failure = when {
                result == null -> "No unique Lightroom result"
                result[2] != "OK" -> result.drop(3).joinToString(" ").ifBlank { "Lightroom could not export the photo" }
                else -> FinalChecks.problem(file, format, "Lightroom")
            }
            if (failure == null) FrameResult.Ok(frame.index, file, bitsVerified = false) else FrameResult.Failed(frame.index, failure, retryable = true)
        }
    }

    /** What the sidecar asks for, read back from the file itself, so Lightroom is held to what was really written. */
    private fun expected(raw: Path): List<String> {
        val sidecar = raw.resolveSibling("${raw.fileName.toString().substringBeforeLast('.')}.xmp")
        val xmp = XmpDocument.parse(Files.readAllBytes(sidecar))
        val numbers = CHECKED.mapNotNull { key -> xmp.get(XmpDocument.CRS, key)?.let { "$key=${it.removePrefix("+")}" } }
        val asShot = xmp.get(XmpDocument.CRS, "WhiteBalance") == "As Shot"
        return if (asShot) numbers + "WhiteBalance=As Shot" else numbers
    }

    private fun sizeOf(folder: Path): Long = try {
        Files.newDirectoryStream(folder).use { files -> files.sumOf { Files.size(it) } }
    } catch (_: IOException) {
        0 // a file was renamed meanwhile; the next look counts it
    }

    companion object {
        /** Stored checks and export journals go by this, so they never mix with Photoshop's. */
        const val MAKER_ID = "adobe-lightroom"

        /** Every number [io.github.brianm998.keylapse.engine.adobe.XmpWriter] writes. */
        internal val CHECKED = AdobeControls.entries.map { it.spec.key } + listOf("Sharpness", "LuminanceSmoothing", "ColorNoiseReduction")
    }
}
