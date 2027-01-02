package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.engine.AdobeProgram
import io.github.brianm998.keylapse.engine.Detection
import io.github.brianm998.keylapse.engine.ImageInfo
import io.github.brianm998.keylapse.engine.OutputProbe
import io.github.brianm998.keylapse.engine.PhotoFormat
import io.github.brianm998.keylapse.engine.ProbeResult
import io.github.brianm998.keylapse.engine.adobe.AdobeApps
import io.github.brianm998.keylapse.engine.adobe.AdobeLookupResult
import io.github.brianm998.keylapse.engine.adobe.lightroom.LightroomApp
import io.github.brianm998.keylapse.engine.adobe.lightroom.LightroomPrefs
import io.github.brianm998.keylapse.engine.adobe.lightroom.MacLightroom
import io.github.brianm998.keylapse.engine.adobe.lightroom.QuitAnswer
import io.github.brianm998.keylapse.platform.Platform
import io.github.brianm998.keylapse.platform.Tool
import io.github.brianm998.keylapse.platform.ToolDiscovery
import io.github.brianm998.keylapse.platform.ToolResult
import io.github.brianm998.keylapse.verify.EngineChoice
import io.github.brianm998.keylapse.verify.EngineSelection
import io.github.brianm998.keylapse.verify.FinalsProgram
import io.github.brianm998.keylapse.verify.SettingsVerdict
import io.github.brianm998.keylapse.verify.SliderCheck
import io.github.brianm998.keylapse.verify.VerificationStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.concurrent.thread
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.extension
import kotlin.io.path.fileSize
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

/**
 * Gate A of docs/plans/lightroom-finals.md: Lightroom Classic finals through the real commands, on the owner's Mac and
 * with the owner's own catalog as the model for Keylapse's (`scripts/real-checks.sh --lightroom`). Lightroom opens on
 * the screen about ten times; the owner's catalog is opened again once, at the end. It never runs in an automated run.
 * The raws and the owner's catalog are only read. The report names no folder and no catalog.
 */
@Tag("lightroom-real")
@OptIn(ExperimentalPathApi::class)
class LightroomRealChecks {
    private val platform = Platform.current()
    private val scratch = Files.createTempDirectory("keylapse-lightroom-").toRealPath()
    private val rows = ArrayList<Row>()
    private val hidden = ArrayList<Pair<String, String>>()
    private var usable = true

    private class Row(val check: String, val status: String, val detail: String)

    /** Passes everything on to the real Lightroom and writes down what was asked of it. */
    private class Watched(private val app: LightroomApp, private val beforeOpening: (Path) -> Unit) : LightroomApp {
        val opened = CopyOnWriteArrayList<Path>()
        val answers = CopyOnWriteArrayList<QuitAnswer>()
        override fun isRunning() = app.isRunning()
        override suspend fun open(catalog: Path) {
            beforeOpening(catalog)
            opened.add(catalog)
            app.open(catalog)
        }
        override suspend fun quit() = app.quit().also { answers += it }
    }

    @Test fun gateA() {
        try {
            run()
        } finally {
            runCatching { scratch.deleteRecursively() }
        }
    }

    private fun run() {
        check(!isAutomatedRun()) { "Lightroom appears on screen, so this never runs in an automated run" }
        val folder = System.getenv("KEYLAPSE_TEST_SEQUENCE")?.takeIf { it.isNotBlank() }?.let { Path.of(it).toRealPath() }
            ?: error("KEYLAPSE_TEST_SEQUENCE is not set")
        val raws = Files.list(folder).use { s -> s.filter { Files.isRegularFile(it) && it.extension.lowercase() in RAW }.sorted().toList() }
        check(raws.size >= FRAMES) { "The sequence has ${raws.size} raw files; $FRAMES are needed" }
        val apps = AdobeApps.findAll(platform.apps)
        fun install(p: AdobeProgram) = (apps.firstOrNull { it.program == p } as? AdobeLookupResult.Found)?.selected
        val lightroom = checkNotNull(install(AdobeProgram.LIGHTROOM)) { "Lightroom Classic was not found" }
        val dng = checkNotNull(install(AdobeProgram.DNG_CONVERTER)) { "Adobe DNG Converter was not found" }
        val exiftool = ToolDiscovery(platform.os, platform.tools).findAll(pathVariable = System.getenv("PATH"))
            .firstNotNullOfOrNull { (it as? ToolResult.Found)?.takeIf { f -> f.tool == Tool.EXIFTOOL } } ?: error("ExifTool was not found")
        check(!MacLightroom(lightroom.app, scratch).isRunning()) { "Lightroom Classic is open. Quit it, then run this again." }
        val catalog = LightroomPrefs(LightroomPrefs.macFolder(Path.of(System.getProperty("user.home")))).startCatalog()
        check(catalog != null && Files.isRegularFile(catalog)) { "Lightroom's settings name no catalog of yours. Open Lightroom once, quit it, then run this again." }
        hidden += listOf(
            scratch.toString() to "<scratch>", folder.toString() to "<sequence>", catalog.toString() to "<your catalog>",
            catalog.parent.toString() to "<your catalog's folder>", catalog.fileName.toString().removeSuffix(".lrcat") to "<your catalog>",
        )

        println("Looking at the photos and your catalog before anything starts")
        val photosBefore = snapshot(folder)
        val catalogBefore = sha256(catalog)
        val catalogMegabytes = catalog.fileSize() / 1_000_000
        var catalogAtTheEnd: String? = null
        lateinit var watched: Watched
        val wiring = realWiring { app ->
            Watched(app) { if (it == catalog) catalogAtTheEnd = sha256(it) }.also { watched = it }
        }
        fun starts() = watched.opened.count { it != catalog }

        runBlocking {
            wiring.engines!!.asOneRun {
                gate("The catalog opens when built from yours; stored 16-bit, settings and preview checks") {
                    val (code, log) = cli(wiring, "verify", folder.toString(), "--finals", "lightroom", "--work-dir", "${scratch.resolve("verify")}")
                    usable = "16-bit check:" in log
                    val checks = log.lines().filter { it.startsWith("16-bit check:") || it.startsWith("Settings check:") || it.startsWith("Preview match:") }
                    val matches = checks.any { it.startsWith("Preview match: PASS") }
                    (code == EXIT_OK && matches) to "your catalog has $catalogMegabytes MB. " + checks.joinToString(" ").ifEmpty { last(log) }
                }
                gate("$FRAMES frames in chunks of 25, in one start of Lightroom") {
                    val before = starts()
                    val front = FrontWatch()
                    val movie = scratch.resolve("main.mov")
                    val mark = TimeSource.Monotonic.markNow()
                    val (code, log) = front.use { render(wiring, folder, "main", "1-$FRAMES", "--out", "$movie", "--keyframe", "1:exposure=0", "--keyframe", "$FRAMES:exposure=1") }
                    rows += Row("Lightroom stays in the background", if (front.seen == 0) "PASSED" else "LOOK", "it was in front in ${front.seen} of ${front.looks} looks, one each second")
                    (code == EXIT_OK && "Wrote" in log && starts() - before == 1) to "${starts() - before} start(s), ${mark.elapsedNow().inWholeSeconds} s. ${last(log)}"
                }
                gate("Every Adobe slider changes the picture") { sliders(wiring, raws.first()) }
                var landscape: ImageInfo? = null
                for (format in listOf(PhotoFormat.TIFF8, PhotoFormat.JPEG)) gate("Photos as ${format.cliName}") {
                    val out = scratch.resolve("photos-${format.cliName}")
                    val (code, log) = render(wiring, folder, format.cliName, "1-3", "--save", "photos", "--photos-dir", "$out", "--photo-format", format.cliName)
                    val files = files(out)
                    val infos = files.mapNotNull { (OutputProbe.probe(it) as? ProbeResult.Ok)?.info }
                    landscape = infos.firstOrNull() ?: landscape
                    val good = infos.size == 3 && infos.all { it.bitsPerSample == 8 && it.format == format.imageFormat }
                    val tables = if (format == PhotoFormat.JPEG) files.firstOrNull()?.let { "; first quantisation table adds up to ${quantisation(it)}" }.orEmpty() else ""
                    (code == EXIT_OK && good) to "${files.size} files, ${infos.firstOrNull()?.let { "${it.width}x${it.height}" }}, ${files.map { it.fileSize() }.average().toLong()} bytes each$tables. ${last(log)}"
                }
                gate("A photo in portrait orientation") {
                    val one = Files.createDirectories(scratch.resolve("portrait")).resolve(raws.first().fileName.toString())
                    Files.copy(raws.first(), one)
                    sh(exiftool.path.toString(), "-q", "-overwrite_original", "-n", "-Orientation=6", one.toString())
                    val out = scratch.resolve("photos-portrait")
                    val (code, log) = render(wiring, one.parent, "portrait", "1", "--save", "photos", "--photos-dir", "$out", "--photo-format", "tiff8")
                    val info = files(out).singleOrNull()?.let { (OutputProbe.probe(it) as? ProbeResult.Ok)?.info }
                    val turned = info != null && landscape.let { it != null && it.width == info.height && it.height == info.width }
                    (code == EXIT_OK && turned) to "${info?.let { "${it.width}x${it.height}" }}, upright ${landscape?.let { "${it.width}x${it.height}" }}. ${last(log)}"
                }
                gate("A damaged raw fails alone") {
                    val three = Files.createDirectories(scratch.resolve("damaged"))
                    for ((i, raw) in raws.take(3).withIndex()) {
                        val copy = three.resolve(raw.fileName.toString())
                        Files.copy(raw, copy)
                        if (i == 1) Files.newByteChannel(copy, java.nio.file.StandardOpenOption.WRITE).use { it.truncate(it.size() / 2) }
                    }
                    val out = scratch.resolve("photos-damaged")
                    val mark = TimeSource.Monotonic.markNow()
                    val (code, log) = render(wiring, three, "damaged", "1-3", "--save", "photos", "--photos-dir", "$out", "--photo-format", "tiff8")
                    val reasons = log.lines().filter { "failed:" in it || it.startsWith("  frame ") }.distinct().joinToString(" ")
                    val alone = code == EXIT_INCOMPLETE && "Incomplete: 1 of 3" in log
                    alone to "exit code $code after ${mark.elapsedNow().inWholeSeconds} s. ${reasons.ifEmpty { last(log) }}"
                }
                gate("Cancel, then continue") { cancelAndContinue(wiring, folder) }
                0
            }
        }

        // Lightroom keeps this file beside a catalog for as long as it is open.
        val lock = catalog.resolveSibling("${catalog.fileName}.lock")
        val limit = TimeSource.Monotonic.markNow() + 1.minutes
        while (!Files.exists(lock) && !limit.hasPassedNow()) Thread.sleep(500)
        val again = watched.opened.count { it == catalog }
        // The next start refuses to go on while Lightroom is open, and so does opening the user's catalog.
        row("Lightroom quits when asked", again == 1 && watched.answers.size == starts() && watched.answers.all { it == QuitAnswer.ASKED }, "asked ${watched.answers.size} time(s) for ${starts()} starts, refused by macOS ${watched.answers.count { it == QuitAnswer.REFUSED }} time(s)")
        row("Your catalog is open again at the end", again == 1 && Files.exists(lock) && watched.isRunning(), "opened $again time(s) in all, after ${starts()} starts with Keylapse's catalog")
        row("Your catalog did not change until then", catalogAtTheEnd == catalogBefore, "the whole file compared, before the first start and just before it was opened again")
        row("The photos did not change", snapshot(folder) == photosBefore, "names, sizes and times of every entry")
        report("Lightroom Classic ${lightroom.version}, DNG Converter ${dng.version}, ExifTool ${exiftool.version}, JDK ${System.getProperty("java.version")}")
        check(rows.none { it.status == "FAILED" || it.status == "NOT RUN" }) { "Not every check passed; see the report" }
    }

    private suspend fun sliders(wiring: Wiring, sample: Path): Pair<Boolean, String> {
        val set = wiring.engines!!
        val chosen = EngineChoice.select(set.facts(VerificationStore(wiring.verificationFolder)), null, FinalsProgram.LIGHTROOM) as EngineSelection.Chosen
        val engine = set.engineFor(chosen.option, scratch.resolve("sliders"))
        try {
            val version = (engine.detect() as Detection.Installed).version
            val results = SliderCheck.run(engine, version, sample, engine.controls(version).filter { it.shared == null })
            val detail = results.joinToString("; ") { "${it.control.label} ${it.verdict}" + if (it.verdict == SettingsVerdict.PASS) "" else " (${it.message})" }
            return (results.isNotEmpty() && results.all { it.verdict == SettingsVerdict.PASS }) to detail
        } finally {
            engine.finishFinals()
        }
    }

    private suspend fun cancelAndContinue(wiring: Wiring, folder: Path): Pair<Boolean, String> {
        val movie = scratch.resolve("cancel.mov")
        val request = RenderRequest.parse(
            folder.toString(), movie.toString(), "1-50", "24", emptyList(), scratch.resolve("cancel").toString(), finals = "lightroom",
        )
        val log = StringBuffer()
        val firstChunk = CompletableDeferred<Unit>()
        fun tell(line: String) {
            println(line)
            log.append(line).append('\n')
            if (line.startsWith("Frames 25 of 50")) firstChunk.complete(Unit)
        }
        val code = kotlinx.coroutines.coroutineScope {
            val job = async(Dispatchers.Default) { RenderRunner({ wiring }, ::tell, ::tell).run(request) }
            job.invokeOnCompletion { firstChunk.complete(Unit) }
            withTimeoutOrNull(20.minutes) { firstChunk.await() }
            job.cancel()
            job.awaitRenderExit()
        }
        val cancelled = "Cancelled." in log && "Finished chunks are kept" in log
        log.setLength(0)
        val second = RenderRunner({ wiring }, ::tell, ::tell).run(request)
        val continued = "Continuing an earlier render" in log
        return (cancelled && continued && second == EXIT_OK && Files.isRegularFile(movie)) to
            "cancelled: $cancelled (exit code $code); continued: $continued (exit code $second). ${last(log.toString())}"
    }

    /** Runs one check; one that throws has failed. When Lightroom did not even get ready the first time, the rest is left out. */
    private suspend fun gate(name: String, work: suspend () -> Pair<Boolean, String>) {
        if (!usable) {
            rows += Row(name, "NOT RUN", "Lightroom could not be used")
            return
        }
        println("\n== $name")
        val (good, detail) = try {
            work()
        } catch (e: Exception) {
            false to (e.message ?: e.javaClass.simpleName)
        }
        row(name, good, detail)
    }

    private fun row(name: String, good: Boolean, detail: String) {
        rows += Row(name, if (good) "PASSED" else "FAILED", detail)
        println(clean("== ${if (good) "PASSED" else "FAILED"}: $name: $detail"))
    }

    private fun render(wiring: Wiring, folder: Path, name: String, frames: String, vararg more: String) = cli(
        wiring, "render", folder.toString(), "--finals", "lightroom", "--frames", frames, "--work-dir", "${scratch.resolve("work-$name")}", *more,
    )

    private fun cli(wiring: Wiring, vararg args: String): Pair<Int, String> {
        val log = StringBuffer()
        fun tell(line: String) { println(line); log.append(line).append('\n') }
        val code = runCli(
            args.toList(), ::tell, ::tell,
            buildCli(render = RenderCommand({ wiring }, ::tell, ::tell), verify = VerifyCommand({ wiring }, ::tell, ::tell)),
        )
        return code to log.toString()
    }

    /** Looks once a second at which program is in front. */
    private inner class FrontWatch : AutoCloseable {
        @Volatile var looks = 0
        @Volatile var seen = 0
        @Volatile private var on = true
        private val watcher = thread(isDaemon = true) {
            while (on) {
                val front = sh("/usr/bin/lsappinfo", "front")
                if (front.startsWith("ASN:")) {
                    looks++
                    if (AdobeApps.LIGHTROOM_BUNDLE_ID in sh("/usr/bin/lsappinfo", "info", "-only", "bundleid", front)) seen++
                }
                Thread.sleep(1000)
            }
        }
        override fun close() { on = false; watcher.join(5000) }
    }

    private fun report(versions: String) {
        val text = buildString {
            appendLine("# Gate A: finals with Lightroom Classic")
            appendLine()
            appendLine("[TESTED] ${LocalDate.now()}, ${sh("/usr/sbin/sysctl", "-n", "hw.model")}, macOS ${sh("/usr/bin/sw_vers", "-productVersion")}, ${System.getProperty("os.arch")}. Versions: $versions.")
            appendLine()
            appendLine("| Check | Result | What was seen |")
            appendLine("|---|---|---|")
            for (r in rows) appendLine("| ${r.check} | ${r.status} | ${r.detail.replace('\n', ' ').replace('|', '/').take(1500)} |")
        }.let(::clean)
        println(text)
        System.getProperty("keylapse.real.lightroom")?.let {
            val target = Path.of(it)
            Files.createDirectories(target.toAbsolutePath().parent)
            Files.writeString(target, text)
        }
    }

    private fun clean(text: String): String = hidden.sortedByDescending { it.first.length }.fold(text) { t, (path, name) -> t.replace(path, name) }
        .replace(System.getProperty("user.home"), "<home>")
        .replace(Regex("""/(Users|home|Volumes)/[^/\s'"|]+"""), "<home>")

    private fun last(log: String) = log.trim().lines().takeLast(2).joinToString(" ")

    private fun files(folder: Path): List<Path> =
        if (!Files.isDirectory(folder)) emptyList() else Files.list(folder).use { s -> s.filter { Files.isRegularFile(it) }.sorted().toList() }

    /** Lower is better quality. Photoshop's quality 12 is the one to match. */
    private fun quantisation(jpeg: Path): Int? = runCatching {
        val reader = ImageIO.getImageReadersByFormatName("jpeg").next()
        ImageIO.createImageInputStream(jpeg.toFile()).use { input ->
            reader.input = input
            val root = reader.getImageMetadata(0).getAsTree("javax_imageio_jpeg_image_1.0") as javax.imageio.metadata.IIOMetadataNode
            val table = root.getElementsByTagName("dqtable").item(0) as javax.imageio.metadata.IIOMetadataNode
            (table.userObject as javax.imageio.plugins.jpeg.JPEGQTable).table.sum()
        }
    }.getOrNull()

    private fun sha256(file: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun snapshot(folder: Path): Map<String, String> = Files.walk(folder).use { s ->
        s.toList().associate { p -> folder.relativize(p).joinToString("/") to "${Files.size(p)}/${Files.getLastModifiedTime(p).toMillis()}" }
    }

    private fun sh(vararg command: String): String = try {
        val p = ProcessBuilder(command.toList()).redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().readText()
        p.waitFor(30, TimeUnit.SECONDS)
        text.trim()
    } catch (e: java.io.IOException) {
        "unknown"
    }

    private companion object {
        const val FRAMES = 100
        val RAW = setOf("arw", "cr2", "cr3", "nef", "raf", "orf", "rw2", "dng")
    }
}
