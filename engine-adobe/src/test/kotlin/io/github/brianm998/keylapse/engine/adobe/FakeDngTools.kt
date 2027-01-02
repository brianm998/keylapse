package io.github.brianm998.keylapse.engine.adobe

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.system.exitProcess

/**
 * Stand-in for Adobe DNG Converter, run on the test JVM. The mode is the text of each raw file:
 * `ok`, `fail` (error line, exit 0, no file), `hang` (never ends; works on the second try),
 * `hangalways`, `empty` (a zero-byte DNG), `nopreview` (a DNG with no JPEG inside),
 * `refuse` (the whole run stops before converting anything, as the real program does for an unsupported type).
 * `turned N` is `ok` for a raw with EXIF orientation N, `notag` for one without, `nottiff` a DNG that is only a JPEG.
 * A DNG here is a TIFF first directory holding just the orientation, a mark that says which tag the preview JPEG is in,
 * and the JPEG, which [FakeExifTool] extracts. Like the real program, the fake never turns the picture.
 */
object FakeDng {
    val JPG_FROM_RAW = "|JpgFromRaw|".toByteArray()
    val PREVIEW_IMAGE = "|PreviewImage|".toByteArray()

    /** 400 x 200 as the sensor sees it: red top left, green top right, blue bottom left, white bottom right. */
    fun picture(): BufferedImage = BufferedImage(400, 200, BufferedImage.TYPE_INT_RGB).also {
        for (y in 0 until 200) for (x in 0 until 400) {
            it.setRGB(x, y, if (y < 100) { if (x < 200) 0xFF0000 else 0x00FF00 } else { if (x < 200) 0x0000FF else 0xFFFFFF })
        }
    }

    fun jpeg(): ByteArray = ByteArrayOutputStream().also { ImageIO.write(picture(), "jpg", it) }.toByteArray()

    /** The start of a TIFF whose first directory holds [orientation], or only an image width when it is null. */
    fun directory(orientation: Int?, order: ByteOrder = ByteOrder.LITTLE_ENDIAN): ByteArray = ByteBuffer.allocate(38).order(order).apply {
        put((if (order == ByteOrder.LITTLE_ENDIAN) "II" else "MM").toByteArray())
        putShort(42); putInt(8)
        putShort(2)
        putShort(256); putShort(4); putInt(1); putInt(256)
        putShort(if (orientation == null) 277 else 274); putShort(3); putInt(1); putShort((orientation ?: 3).toShort()); putShort(0)
        putInt(0)
    }.array()
}

object FakeDngConverter {
    @JvmStatic
    fun main(args: Array<String>) {
        check(args.take(3) == listOf("-mp", "-c", "-p2")) { "unexpected flags: $args" }
        check(args[3] == "-d")
        val out = Path.of(args[4])
        Files.createDirectories(out)
        println("GPU3 disabled via cr_config")
        args.drop(5).firstOrNull { Files.readString(Path.of(it)).trim() == "refuse" }?.let {
            println("*** Error: Not a supported source file: \"${it.replace('\\', '/')}\" ***")
            exitProcess(1)
        }
        for (name in args.drop(5)) {
            val raw = Path.of(name)
            val mode = Files.readString(raw).trim()
            val dng = out.resolve(raw.fileName.toString().substringBeforeLast('.') + ".dng")
            val seen = raw.resolveSibling(raw.fileName.toString() + ".seen")
            val second = Files.exists(seen)
            Files.writeString(seen, "x")
            when {
                mode == "fail" -> println("*** Error: Failed to convert '${raw.fileName}' ***")
                mode == "hangalways" || (mode == "hang" && !second) -> Thread.sleep(600_000)
                mode == "empty" -> Files.write(dng, ByteArray(0))
                // Like a proxy DNG from the real converter: no JpgFromRaw, the picture only in PreviewImage.
                mode == "previewonly" -> {
                    Files.write(dng, FakeDng.directory(1) + FakeDng.PREVIEW_IMAGE + FakeDng.jpeg())
                    println("Converted ${raw.fileName}")
                }
                mode == "nopreview" -> Files.writeString(dng, "no jpeg here")
                else -> {
                    val orientation = if (mode == "notag") null else mode.substringAfter("turned ", "1").toInt()
                    val directory = if (mode == "nottiff") ByteArray(0) else FakeDng.directory(orientation)
                    Files.write(dng, directory + FakeDng.JPG_FROM_RAW + FakeDng.jpeg())
                    println("Converted ${raw.fileName}")
                }
            }
            // `slow` is `ok` that takes a while, so a test can see the count move within a batch.
            if (mode == "slow") Thread.sleep(700)
        }
    }
}

/** Stand-in for `exiftool -b -JpgFromRaw -w <dir>/%f.jpg <dng>...`. */
object FakeExifTool {
    @JvmStatic
    fun main(args: Array<String>) {
        // Each start is one line in the file named by the property, so tests can count them.
        System.getProperty("keylapse.fake.starts")?.let {
            Files.writeString(Path.of(it), args.drop(4).size.toString() + "\n", java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND)
        }
        val tag = args[1]
        check(args[0] == "-b" && (tag == "-JpgFromRaw" || tag == "-PreviewImage") && args[2] == "-w")
        val pattern = args[3]
        for (name in args.drop(4)) {
            val dng = Path.of(name)
            val bytes = Files.readAllBytes(dng)
            val mark = if (tag == "-PreviewImage") FakeDng.PREVIEW_IMAGE else FakeDng.JPG_FROM_RAW
            // Latin-1 keeps one character per byte, so the position in the text is the position in the file.
            val at = String(bytes, Charsets.ISO_8859_1).indexOf(String(mark, Charsets.ISO_8859_1))
            if (at < 0) continue
            val picture = bytes.copyOfRange(at + mark.size, bytes.size)
            val stem = dng.fileName.toString().substringBeforeLast('.')
            Files.write(Path.of(pattern.replace("%f", stem)), picture)
        }
    }
}
