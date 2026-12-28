package io.github.brianm998.keylapse.engine

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

enum class ImageFormat { TIFF, JPEG }

data class ImageInfo(
    val format: ImageFormat,
    val width: Int,
    val height: Int,
    val bitsPerSample: Int,
    val channels: Int,
)

sealed interface ProbeResult {
    data class Ok(val info: ImageInfo) : ProbeResult
    data class Invalid(val reason: String) : ProbeResult
}

/** Reads image headers to check what an engine really wrote, whatever its exit code or result said. */
object OutputProbe {
    fun probe(path: Path): ProbeResult {
        return try {
            if (!Files.isRegularFile(path)) return ProbeResult.Invalid("no such file: ${path.fileName}")
            val size = Files.size(path)
            if (size == 0L) return ProbeResult.Invalid("file is empty")
            val magic = ByteArray(4)
            Files.newInputStream(path, StandardOpenOption.READ).use { it.readNBytes(magic, 0, 4) }
            val m = magic.map { it.toInt() and 0xFF }
            when {
                m[0] == 0xFF && m[1] == 0xD8 -> ProbeResult.Ok(probeJpeg(path, size))
                m[0] == 'I'.code && m[1] == 'I'.code || m[0] == 'M'.code && m[1] == 'M'.code ->
                    TiffReader.readInfo(path).let {
                        ProbeResult.Ok(ImageInfo(ImageFormat.TIFF, it.width, it.height, it.bitsPerSample, it.channels))
                    }
                else -> ProbeResult.Invalid("not a TIFF or JPEG file")
            }
        } catch (e: ImageFormatException) {
            ProbeResult.Invalid(e.message ?: "invalid image")
        } catch (e: IOException) {
            ProbeResult.Invalid("cannot read file: ${e.message}")
        }
    }

    /** Walks the JPEG segments up to the frame header, and requires the end-of-image marker to be present. */
    private fun probeJpeg(path: Path, size: Long): ImageInfo {
        val bytes = Files.readAllBytes(path)
        fun u(i: Int): Int = bytes[i].toInt() and 0xFF
        var pos = 2
        var info: ImageInfo? = null
        while (info == null) {
            if (pos + 4 > bytes.size) throw ImageFormatException("truncated JPEG: no frame header")
            if (u(pos) != 0xFF) throw ImageFormatException("bad JPEG marker at $pos")
            val marker = u(pos + 1)
            if (marker == 0xFF) { pos++; continue }
            if (marker == 0xD9 || marker == 0xDA) throw ImageFormatException("JPEG has no frame header")
            val len = (u(pos + 2) shl 8) or u(pos + 3)
            if (len < 2 || pos + 2 + len > bytes.size) throw ImageFormatException("truncated JPEG segment")
            if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                if (len < 8) throw ImageFormatException("bad JPEG frame header")
                val h = (u(pos + 5) shl 8) or u(pos + 6)
                val w = (u(pos + 7) shl 8) or u(pos + 8)
                if (w == 0 || h == 0) throw ImageFormatException("bad JPEG size ${w}x$h")
                info = ImageInfo(ImageFormat.JPEG, w, h, u(pos + 4), u(pos + 9))
            }
            pos += 2 + len
        }
        var end = bytes.size
        while (end > 0 && bytes[end - 1].toInt() == 0) end--
        if (end < 2 || u(end - 2) != 0xFF || u(end - 1) != 0xD9) throw ImageFormatException("truncated JPEG: no end-of-image marker")
        return info
    }
}
