package io.github.brianm998.keylapse.engine.adobe.lightroom

import io.github.brianm998.keylapse.engine.TiffWriter
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import java.util.concurrent.CopyOnWriteArrayList
import javax.imageio.ImageIO
import kotlin.concurrent.thread

internal const val SIDE = 16
internal fun tiff16(file: Path) = TiffWriter.write16(file, SIDE, SIDE, 3, IntArray(SIDE * SIDE * 3) { 1000 + it })
internal fun tiff8(file: Path) = TiffWriter.write8(file, SIDE, SIDE, 3, IntArray(SIDE * SIDE * 3) { it % 200 })
internal fun jpeg(file: Path) = ImageIO.write(BufferedImage(SIDE, SIDE, BufferedImage.TYPE_INT_RGB), "jpg", file.toFile())

/** Plays Lightroom and the plug-in in this process, on every system. What a raw file says decides what happens to it. */
internal open class StandInLightroom(private val modules: Path) : LightroomApp {
    val opened = CopyOnWriteArrayList<Path>()
    val plugins = CopyOnWriteArrayList<Boolean>()
    val jobs = CopyOnWriteArrayList<List<String>>()
    @Volatile var quits = 0
    @Volatile var open = false
    @Volatile var answer = QuitAnswer.ASKED
    @Volatile var willQuit = true
    /** READY, REFUSED, or nothing at all. */
    @Volatile var greeting: String? = "READY\tfake"
    @Volatile var folder: Path? = null

    override fun isRunning() = open

    override suspend fun open(catalog: Path) {
        opened.add(catalog)
        open = true
        val plugin = modules.resolve("Keylapse.lrplugin")
        plugins += Files.exists(plugin)
        if (Files.exists(plugin)) start(plugin, catalog)
    }

    override suspend fun quit(): QuitAnswer {
        quits++
        if (answer == QuitAnswer.ASKED && willQuit) end()
        return answer
    }

    open fun end() { open = false }

    fun say(line: String) { Files.writeString(folder!!.resolve("status.txt"), line + "\n", CREATE, APPEND) }

    protected open fun start(plugin: Path, catalog: Path) {
        val session = Files.readAllLines(plugin.resolve("session.txt"))
        check(catalog.toString() in session.drop(1))
        val work = Path.of(session[0])
        folder = work
        check(Files.exists(work.resolve("alive.txt")))
        greeting?.let(::say) ?: return
        thread(isDaemon = true) {
            var number = 1
            while (open && Files.exists(work) && Files.notExists(work.resolve("stop.txt"))) {
                val job = work.resolve("job-$number.txt")
                if (Files.exists(job)) runCatching { play(job, work.resolve("result-${number++}.txt")) }
                Thread.sleep(5)
            }
            if (open) runCatching { say("STOPPED") }
        }
    }

    private fun play(job: Path, result: Path) {
        val lines = Files.readAllLines(job)
        jobs += lines
        fun log(text: String) { Files.writeString(result, text + "\n", CREATE, APPEND) }
        val out = Path.of(lines[0].removePrefix("OUT\t"))
        val format = lines[1].removePrefix("FORMAT\t")
        for (line in lines.drop(2)) {
            if (Files.exists(result.resolveSibling("stop.txt"))) return log("CANCELLED")
            val (_, number, path) = line.split('\t')
            val raw = Path.of(path)
            check(Files.exists(raw.resolveSibling("frame-$number.xmp")))
            val file = out.resolve("frame-$number." + if (format == "JPEG") "jpg" else "tif")
            fun make() { when (format) { "TIFF16" -> tiff16(file); "TIFF8" -> tiff8(file); else -> jpeg(file) } }
            when (Files.readString(raw)) {
                "missing" -> Unit
                "half" -> { make(); Files.write(file, Files.readAllBytes(file).let { it.copyOf(it.size / 2) }) }
                "depth" -> if (format == "TIFF8") tiff16(file) else tiff8(file)
                "ignored" -> { log("RESULT\t$number\tERROR\tLightroom did not use Exposure2012 1.00 (it has 0)"); continue }
                "silent" -> continue
                "closes" -> { end(); return }
                "stalls" -> { while (open && Files.notExists(result.resolveSibling("stop.txt"))) Thread.sleep(5); return }
                "fails" -> return log("FAILED\tsomething broke")
                else -> make()
            }
            log("RESULT\t$number\tOK")
        }
        log("END")
    }
}

/** Runs the real plug-in in the `lua` program, with the made-up SDK of fake_lightroom.lua. */
internal class LuaLightroom(modules: Path, private val scratch: Path, private val foreign: Path? = null) : StandInLightroom(modules) {
    private var process: Process? = null
    val log: Path = scratch.resolve("lua.log")
    /** The path Lightroom reports for the open catalog, when it is not the one it was given. */
    var reports: Path? = null

    override fun isRunning() = process?.isAlive == true || (process == null && open)

    override fun end() {
        open = false
        process?.destroy()
        process?.waitFor()
        process = null
    }

    override fun start(plugin: Path, catalog: Path) {
        folder = Path.of(Files.readAllLines(plugin.resolve("session.txt"))[0])
        process = lua(plugin, reports ?: catalog)
    }

    fun lua(plugin: Path, catalog: Path): Process {
        val templates = Files.createDirectories(scratch.resolve("templates"))
        tiff16(templates.resolve("TIFF16")); tiff8(templates.resolve("TIFF8")); jpeg(templates.resolve("JPEG8"))
        val script = scratch.resolve("fake_lightroom.lua")
        checkNotNull(javaClass.getResourceAsStream("/lightroom/fake_lightroom.lua")).use { Files.write(script, it.readAllBytes()) }
        val command = listOfNotNull("lua", script.toString(), plugin.toString(), catalog.toString(), templates.toString(), foreign?.toString())
        return ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start()
    }

    companion object {
        val available: Boolean by lazy {
            try {
                ProcessBuilder("lua", "-v").redirectErrorStream(true).start().let { it.inputStream.readAllBytes(); it.waitFor() == 0 } && !System.getProperty("os.name").startsWith("Windows")
            } catch (_: java.io.IOException) {
                false
            }
        }
    }
}
