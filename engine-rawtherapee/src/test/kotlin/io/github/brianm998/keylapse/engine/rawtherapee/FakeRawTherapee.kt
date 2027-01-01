package io.github.brianm998.keylapse.engine.rawtherapee

import io.github.brianm998.keylapse.engine.TiffWriter
import java.awt.image.BufferedImage
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

/** Launched on the test JVM, with the CLI arguments following the banner fixture. */
object FakeRawTherapee {
    @JvmStatic
    fun main(args: Array<String>) {
        val cwd = Path.of("").toRealPath()
        for (key in listOf("RT_SETTINGS", "RT_CACHE")) {
            check(Path.of(System.getenv(key)).toRealPath().parent == cwd)
        }
        val flags = args.drop(1)
        // Each version check is one line in the file named by the property, so tests can count them.
        if (flags.isEmpty() || flags == listOf("-v") || flags == listOf("--version")) {
            System.getProperty("keylapse.fake.starts")?.let {
                Files.writeString(Path.of(it), "x\n", java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND)
            }
        }
        if (flags.isEmpty()) {
            println(args.first())
            return
        }
        if (flags == listOf("-v") || flags == listOf("--version")) {
            // The real 5.13 prints the banner but exits with an error for these flags.
            println(args.first())
            kotlin.system.exitProcess(255)
        }
        val preview = "-f" in flags
        val output = Path.of(flags[flags.indexOf("-o") + 1])
        check(output.isAbsolute && output.toRealPath().parent == cwd)
        val kind = when {
            preview -> "preview"
            "-j95" in flags -> "jpeg"
            "-b8" in flags -> "tiff8"
            else -> "tiff16"
        }
        val format = when (kind) {
            "preview" -> listOf("-f", "-j90")
            "jpeg" -> listOf("-j95", "-js3")
            "tiff8" -> listOf("-t", "-b8")
            else -> listOf("-t", "-b16")
        }
        check("-f" in flags == preview)
        check(flags.take(8) == listOf("-q", "-Y") + format + listOf("-s", "-o", output.toString(), "-c"))
        val inputs = flags.drop(8).map { Path.of(it) }
        check(inputs.size in 1..2)
        Files.list(cwd).use { files -> check(files.filter { it.toString().endsWith(".ARW") }.count() == inputs.size.toLong()) }
        for (raw in inputs) {
            check(raw.isAbsolute && raw.toRealPath().parent == cwd)
            val mode = Files.readString(raw)
            val pp3 = Files.readString(raw.resolveSibling("${raw.fileName}.pp3"))
            check("Version=353" in pp3 && ("[Resize]" in pp3) == preview)
            if (mode == "warm") check("Temperature=8000" in pp3) else check("Setting=Camera" in pp3)
            val file = output.resolve(raw.fileName.toString().substringBeforeLast('.') + if (kind == "preview" || kind == "jpeg") ".jpg" else ".tif")
            when (mode) {
                "missing" -> continue
                "garbage" -> Files.writeString(file, "invalid")
                "jpeg" -> ImageIO.write(BufferedImage(32, 24, BufferedImage.TYPE_INT_RGB), "jpg", file.toFile())
                // Writes the other TIFF depth than the one asked for.
                "otherdepth" -> if (kind == "tiff8") TiffWriter.write16(file, 32, 24, 3, IntArray(32 * 24 * 3))
                    else TiffWriter.write8(file, 32, 24, 3, IntArray(32 * 24 * 3))
                // Writes a TIFF when a JPEG was asked for, and a JPEG when a TIFF was.
                "otherformat" -> if (kind == "jpeg") TiffWriter.write8(file, 32, 24, 3, IntArray(32 * 24 * 3))
                    else ImageIO.write(BufferedImage(32, 24, BufferedImage.TYPE_INT_RGB), "jpg", file.toFile())
                else -> if (kind == "preview") {
                    val edge = pp3.substringAfter("Width=").substringBefore('\n').toInt()
                    check("Height=$edge" in pp3 && "DataSpecified=3" in pp3)
                    val height = if (mode == "oversized") edge + 1 else edge
                    ImageIO.write(BufferedImage(edge / 2, height, BufferedImage.TYPE_INT_RGB), "jpg", file.toFile())
                } else if (kind == "jpeg") {
                    // Full size: no edge limit.
                    val width = if (mode == "different") 33 else 32
                    ImageIO.write(BufferedImage(width, 24, BufferedImage.TYPE_INT_RGB), "jpg", file.toFile())
                } else {
                    val width = if (mode == "different") 33 else 32
                    if (kind == "tiff8") TiffWriter.write8(file, width, 24, 3, IntArray(width * 24 * 3))
                    else TiffWriter.write16(file, width, 24, 3, IntArray(width * 24 * 3))
                    if (mode == "short") {
                        // The fixture's last IFD entry is StripByteCounts. Leave the file length intact.
                        val bytes = Files.readAllBytes(file)
                        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(bytes.size - 8, 2)
                        Files.write(file, bytes)
                    }
                }
            }
            // A photo that takes a while: the output stays unfinished-looking until the next one starts.
            if (mode == "slow") Thread.sleep(700)
        }
    }
}
