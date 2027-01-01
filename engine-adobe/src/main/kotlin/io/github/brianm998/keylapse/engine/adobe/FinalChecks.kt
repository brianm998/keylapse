package io.github.brianm998.keylapse.engine.adobe

import io.github.brianm998.keylapse.engine.ImageFormat
import io.github.brianm998.keylapse.engine.OutputProbe
import io.github.brianm998.keylapse.engine.PhotoFormat
import io.github.brianm998.keylapse.engine.ProbeResult
import io.github.brianm998.keylapse.engine.TiffReader
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Opens the finals an Adobe program made. What the program says about them is never enough. */
internal object FinalChecks {
    /**
     * Why [file], made by [program], is not a good final in [format], or null when it is. [sizeMatches] compares its
     * width and height with what the program reported, if it reports any.
     */
    fun problem(file: Path, format: PhotoFormat, program: String, sizeMatches: (Int, Int) -> Boolean = { _, _ -> true }): String? {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return "Missing $program ${format.extension.uppercase()} file"
        return try {
            when (format.imageFormat) {
                ImageFormat.TIFF -> tiff(file, format, program, sizeMatches)
                ImageFormat.JPEG -> jpeg(file, program, sizeMatches)
            }
        } catch (e: IOException) {
            "Invalid $program file: ${e.message}"
        }
    }

    private fun jpeg(file: Path, program: String, sizeMatches: (Int, Int) -> Boolean): String? = when (val probe = OutputProbe.probe(file)) {
        is ProbeResult.Invalid -> "Invalid $program JPEG: ${probe.reason}"
        is ProbeResult.Ok -> with(probe.info) {
            when {
                !sizeMatches(width, height) -> "$program result does not match JPEG dimensions"
                format != ImageFormat.JPEG || bitsPerSample != 8 || channels != 3 -> "Expected an 8-bit RGB JPEG"
                else -> null
            }
        }
    }

    private fun tiff(file: Path, format: PhotoFormat, program: String, sizeMatches: (Int, Int) -> Boolean): String? {
        val info = TiffReader.readInfo(file)
        val bytesPerPixel = 3 * format.bitsPerSample / 8
        return when {
            !sizeMatches(info.width, info.height) -> "$program result does not match TIFF dimensions"
            info.channels != 3 || info.bitsPerSample != format.bitsPerSample || info.planar || info.compression != 1 ->
                "Expected an uncompressed interleaved ${format.bitsPerSample}-bit RGB TIFF"
            info.stripByteCounts.withIndex().any { (i, bytes) ->
                val rows = minOf(info.rowsPerStrip, info.height - i * info.rowsPerStrip)
                bytes / bytesPerPixel / rows < info.width
            } -> "$program TIFF has incomplete rows"
            else -> null
        }
    }
}
