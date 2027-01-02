package io.github.brianm998.keylapse.engine.adobe

import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * How the camera was held: EXIF Orientation, 1 to 8. DNG Converter copies the raw's value into the DNG's first
 * directory but never applies it to the JPEG inside, which has no tag of its own, so that picture comes out as the
 * sensor saw it (docs/technical-guide.md, "DNG Converter previews") [TESTED].
 */
internal object DngOrientation {
    const val UPRIGHT = 1
    private const val TAG_ORIENTATION = 274
    private const val TYPE_SHORT = 3

    /**
     * The orientation in the first directory of [dng]; [UPRIGHT] when it has none or a value EXIF does not define.
     * Throws [IOException] when the file is not a readable TIFF: guessing would bring sideways pictures back silently.
     */
    fun read(dng: Path): Int = FileChannel.open(dng, StandardOpenOption.READ).use { ch ->
        val head = bytes(ch, 0, 8)
        head.order(
            when (head.getShort(0).toInt()) {
                0x4949 -> ByteOrder.LITTLE_ENDIAN
                0x4D4D -> ByteOrder.BIG_ENDIAN
                else -> throw IOException("not a TIFF file")
            },
        )
        if (head.getShort(2).toInt() != 42) throw IOException("not a classic TIFF file")
        val directory = head.getInt(4).toLong() and 0xFFFFFFFFL
        val count = bytes(ch, directory, 2).order(head.order()).getShort(0).toInt() and 0xFFFF
        val entries = bytes(ch, directory + 2, count * 12).order(head.order())
        val at = (0 until count).map { it * 12 }.firstOrNull { entries.getShort(it).toInt() and 0xFFFF == TAG_ORIENTATION }
        if (at == null || entries.getShort(at + 2).toInt() != TYPE_SHORT) return UPRIGHT
        (entries.getShort(at + 8).toInt() and 0xFFFF).takeIf { it in 1..8 } ?: UPRIGHT
    }

    private fun bytes(ch: FileChannel, position: Long, length: Int): ByteBuffer {
        if (position + length > ch.size()) throw IOException("the file ends too early")
        val b = ByteBuffer.allocate(length)
        while (b.hasRemaining()) if (ch.read(b, position + b.position()) < 0) throw IOException("the file ends too early")
        return b.flip()
    }

    /** [image] turned (and mirrored, for 2, 4, 5 and 7) so that it is upright. Pixels are moved, never blended. */
    fun upright(image: BufferedImage, orientation: Int): BufferedImage {
        require(orientation in 1..8) { "orientation must be 1 to 8" }
        require(image.type == BufferedImage.TYPE_INT_RGB) { "an 8-bit RGB picture is needed" }
        if (orientation == UPRIGHT) return image
        val w = image.width
        val h = image.height
        val out = if (orientation >= 5) BufferedImage(h, w, image.type) else BufferedImage(w, h, image.type)
        val from = (image.raster.dataBuffer as DataBufferInt).data
        val to = (out.raster.dataBuffer as DataBufferInt).data
        // Where the source's pixel (0, 0) lands, and how far one step right and one step down move in the result.
        val row = out.width
        val last = to.size - 1
        val (start, right, down) = when (orientation) {
            2 -> Triple(w - 1, -1, row)
            3 -> Triple(last, -1, -row)
            4 -> Triple(last - (w - 1), 1, -row)
            5 -> Triple(0, row, 1)
            6 -> Triple(h - 1, row, -1)
            7 -> Triple(last, -row, -1)
            else -> Triple(last - (h - 1), -row, 1)
        }
        for (y in 0 until h) {
            var target = start + y * down
            for (i in y * w until (y + 1) * w) {
                to[target] = from[i]
                target += right
            }
        }
        return out
    }
}
