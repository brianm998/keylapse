package io.github.brianm998.keylapse.engine.adobe

import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.system.exitProcess

/**
 * Stand-in for Adobe DNG Converter, run on the test JVM. The mode is the text of each raw file:
 * `ok`, `fail` (error line, exit 0, no file), `hang` (never ends; works on the second try),
 * `hangalways`, `empty` (a zero-byte DNG), `nopreview` (a DNG with no JPEG inside),
 * `refuse` (the whole run stops before converting anything, as the real program does for an unsupported type).
 * A DNG here is simply the preview JPEG, which [FakeExifTool] extracts.
 */
const val PREVIEW_ONLY_MARK = "PREVIEWONLY:"
private val PREVIEW_ONLY = PREVIEW_ONLY_MARK.toByteArray()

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
                    val out2 = java.io.ByteArrayOutputStream()
                    ImageIO.write(BufferedImage(400, 200, BufferedImage.TYPE_INT_RGB), "jpg", out2)
                    Files.write(dng, PREVIEW_ONLY + out2.toByteArray())
                    println("Converted ${raw.fileName}")
                }
                mode == "nopreview" -> Files.writeString(dng, "no jpeg here")
                else -> {
                    val image = BufferedImage(400, 200, BufferedImage.TYPE_INT_RGB)
                    ImageIO.write(image, "jpg", dng.toFile())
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
            val previewOnly = bytes.size > PREVIEW_ONLY.size && bytes.copyOf(PREVIEW_ONLY.size).contentEquals(PREVIEW_ONLY)
            // A preview-only DNG has just PreviewImage; every other one has just JpgFromRaw.
            val picture = if (previewOnly) { if (tag != "-PreviewImage") continue; bytes.copyOfRange(PREVIEW_ONLY.size, bytes.size) } else { if (tag != "-JpgFromRaw") continue; bytes }
            if (picture.size < 2 || picture[0] != 0xFF.toByte()) continue
            val stem = dng.fileName.toString().substringBeforeLast('.')
            Files.write(Path.of(pattern.replace("%f", stem)), picture)
        }
    }
}
