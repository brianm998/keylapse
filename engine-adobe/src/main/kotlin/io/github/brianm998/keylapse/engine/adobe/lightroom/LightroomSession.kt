package io.github.brianm998.keylapse.engine.adobe.lightroom

import io.github.brianm998.keylapse.engine.EngineStoppedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption
import java.util.Timer
import kotlin.concurrent.timer
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** The folders a Lightroom export uses. */
class LightroomPlaces(
    /** Keylapse's own cache folder for Lightroom. */
    val work: Path,
    /** Where the user's catalog is written down; not in the cache, which may be emptied. */
    val record: Path,
    /** Lightroom's settings. Only read. */
    val preferences: Path,
    /** Where Lightroom looks for plug-ins. */
    val modules: Path,
) {
    companion object {
        fun mac(home: Path, cache: Path, data: Path): LightroomPlaces {
            val preferences = LightroomPrefs.macFolder(home)
            return LightroomPlaces(cache.resolve("lightroom"), data.resolve("lightroom-catalog.properties"), preferences, preferences.resolveSibling("Modules"))
        }
    }
}

/**
 * One run of Lightroom Classic on an empty catalog of Keylapse's own (docs/plans/lightroom-finals.md, design 3).
 * It starts with the first [run] and ends with [finish], which opens the user's catalog again. Keylapse and its
 * plug-in exchange text files in a private folder; the format is described in `lightroom/Job.lua`.
 */
@OptIn(ExperimentalPathApi::class)
class LightroomSession(
    private val places: LightroomPlaces,
    private val app: LightroomApp,
    /** Gets what the user must know, and what is left for them to do. */
    private val notifyUser: (String) -> Unit,
    /** Builds the empty catalog: from the user's, to a file that does not exist yet. */
    private val buildCatalog: suspend (Path, Path) -> Unit = CatalogBuilder()::build,
    private val waits: Waits = Waits(),
) {
    class Waits(
        /** For the plug-in to say that it is ready. It took 4 to 7 s in the spike [TESTED]. */
        val ready: Duration = 90.seconds,
        /** Without any progress. */
        val stall: Duration = 3.minutes,
        /** For the plug-in to stop after the photo being made. */
        val stop: Duration = 30.seconds,
        /** For Lightroom to close. */
        val quit: Duration = 60.seconds,
        internal val poll: Duration = 250.milliseconds,
        /** Between two looks at whether Lightroom is still open. */
        internal val look: Duration = 2.seconds,
        internal val alive: Duration = 5.seconds,
    )

    private class Running(val lock: AutoCloseable) {
        var exchange: Path? = null
        var alive: SignsOfLife? = null
        var userCatalog: Path? = null
        var installed = false
        var started = false
        /** The user is asked to look at Lightroom, so it is not closed under their eyes. */
        var leaveOpen = false
        var toldToStop = false
        var jobs = 0
    }

    private val mutex = Mutex()
    private val prefs = LightroomPrefs(places.preferences)
    private val record = RestoreRecord(places.record, places.work)
    private val plugin = LightroomPlugin(places.modules)
    private var running: Running? = null
    private var stopped: String? = null

    /** How many [openUserCatalogOnce] are running, one inside the other. */
    private var held = 0

    /** The user's catalog, when it still has to be opened again at the end of the outermost [openUserCatalogOnce]. */
    private var owed: Path? = null

    /**
     * Runs [work], in which Lightroom may be started and finished several times, and opens the user's catalog again
     * only after it. Without this the first [finish] would open it, and the next start would find Lightroom open.
     */
    suspend fun <T> openUserCatalogOnce(work: suspend () -> T): T {
        mutex.withLock { held++ }
        try {
            return work()
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                mutex.withLock {
                    val theirs = owed
                    if (--held == 0 && theirs != null) {
                        owed = null
                        if (!app.isRunning()) openAgain(theirs) // otherwise the user was quicker
                    }
                }
            }
        }
    }

    /**
     * Gives the plug-in [job] and returns its result lines. [made] is any number that changes while files grow.
     * After an [EngineStoppedException] it throws the same one again, without starting Lightroom, until [finish].
     */
    suspend fun run(job: List<String>, made: () -> Long, onLine: (String) -> Unit): List<String> = withContext(Dispatchers.IO) {
        mutex.withLock {
            stopped?.let { throw EngineStoppedException(it) }
            try {
                val r = running ?: start()
                exchange(r, job, made, onLine)
            } catch (e: CancellationException) {
                stopped = "The export was cancelled."
                running?.let { withContext(NonCancellable) { letGo(it) } }
                throw e
            } catch (e: EngineStoppedException) {
                throw e.also { stopped = it.message }
            } catch (e: CatalogException) {
                throw EngineStoppedException(e.message!!, e).also { stopped = it.message }
            } catch (e: IOException) {
                throw EngineStoppedException("The export with Lightroom could not go on: ${e.message ?: e}", e).also { stopped = it.message }
            }
        }
    }

    /** Closes Lightroom, removes what was added and opens the user's catalog again. Problems are told to the user, never thrown. */
    suspend fun finish(): Unit = withContext(NonCancellable + Dispatchers.IO) {
        mutex.withLock {
            val r = running
            running = null
            stopped = null
            if (r == null) return@withLock
            try {
                close(r)
            } finally {
                r.alive?.close()
                r.lock.close()
            }
        }
    }

    /**
     * Removes what a crashed Keylapse left in Lightroom. Returns the user's catalog when Lightroom would otherwise
     * open Keylapse's next time, so the user can be offered to open it; null when there is nothing to do.
     */
    suspend fun cleanUpAfterCrash(): Path? = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (running != null || !Files.isDirectory(places.work)) return@withLock null
            val lock = lock() ?: return@withLock null // another Keylapse is exporting
            lock.use {
                tidy("remove its plug-in from Lightroom") { plugin.remove() }
                if (app.isRunning()) return@withLock null
                tidy("delete its working files") {
                    catalogFolder.deleteRecursively()
                    Files.newDirectoryStream(places.work, "$EXCHANGE*").use { it.toList() }.forEach { it.deleteRecursively() }
                }
                val next = prefs.startCatalog()
                val theirs = record.userCatalog(next)
                if (theirs == next) {
                    record.clear()
                    null
                } else {
                    theirs?.takeIf { Files.isRegularFile(it) }
                }
            }
        }
    }

    /** Opens the catalog [cleanUpAfterCrash] returned, unless Lightroom is open by now. */
    suspend fun openUserCatalog(theirs: Path): Unit = withContext(Dispatchers.IO) {
        mutex.withLock { if (running == null && !app.isRunning()) openAgain(theirs) }
    }

    private val catalogFolder get() = places.work.resolve("Keylapse")

    private fun stop(message: String): Nothing = throw EngineStoppedException(message)

    private suspend fun start(): Running {
        Files.createDirectories(places.work)
        val r = Running(lock() ?: stop("Another Keylapse is exporting with Lightroom Classic. Wait until it has finished."))
        running = r
        if (app.isRunning()) stop("Lightroom Classic is open. Quit Lightroom Classic, then start the export.")
        val theirs = record.userCatalog(prefs.startCatalog())
            ?: stop("No Lightroom catalog was found. Open Lightroom Classic once, then quit it and start the export again.")
        // Written down first: from here on a crash must not lose it.
        record.remember(theirs)
        r.userCatalog = theirs
        catalogFolder.deleteRecursively()
        val catalog = Files.createDirectories(catalogFolder).toRealPath().resolve("Keylapse.lrcat")
        buildCatalog(theirs, catalog)
        val exchange = Files.createTempDirectory(places.work, EXCHANGE).toRealPath()
        r.exchange = exchange
        r.alive = SignsOfLife(exchange)
        r.installed = true
        plugin.install(exchange, catalog)
        notifyUser(OPENING)
        r.started = true
        app.open(catalog)
        waitUntilReady(r)
        return r
    }

    private suspend fun waitUntilReady(r: Running) {
        val limit = TimeSource.Monotonic.markNow() + waits.ready
        var seen = false
        var look = TimeSource.Monotonic.markNow()
        while (true) {
            val status = lines(r, STATUS)
            refusal(status)?.let { stop(it) }
            if (status.any { it.startsWith("READY\t") }) return
            if (look.hasPassedNow()) {
                look = TimeSource.Monotonic.markNow() + waits.look
                val open = app.isRunning()
                if (seen && !open) stop("Lightroom Classic closed before it was ready.")
                seen = seen || open
            }
            if (limit.hasPassedNow()) {
                r.leaveOpen = true
                stop(
                    "Lightroom Classic did not get ready in time. Look at its window: it may be showing a message. " +
                        "After an update of Lightroom, open it and quit it once before exporting. If this keeps happening, make the photos with Photoshop if you have it.",
                )
            }
            delay(waits.poll)
        }
    }

    private suspend fun exchange(r: Running, job: List<String>, made: () -> Long, onLine: (String) -> Unit): List<String> {
        val number = ++r.jobs
        val folder = r.exchange!!
        write(folder.resolve("job-$number.txt"), job.joinToString("\n", postfix = "\n"))
        var told = 0
        var last: Any? = null
        var changed = TimeSource.Monotonic.markNow()
        var look = TimeSource.Monotonic.markNow()
        while (true) {
            // Looked at before the lines are read, so that what Lightroom wrote before closing still counts.
            val closed = look.hasPassedNow() && !app.isRunning().also { look = TimeSource.Monotonic.markNow() + waits.look }
            val lines = lines(r, "result-$number.txt")
            lines.drop(told).forEach(onLine)
            told = lines.size
            val end = lines.lastOrNull()
            when {
                end == "END" -> return lines
                end == "CANCELLED" -> stop("Lightroom's part of the export was stopped.")
                end?.startsWith("FAILED\t") == true -> stop("Lightroom Classic could not go on: ${end.substringAfter('\t')}.")
            }
            val status = lines(r, STATUS)
            refusal(status)?.let { stop(it) }
            if ("STOPPED" in status) stop("The Keylapse plug-in in Lightroom Classic stopped.")
            if (closed) stop("Lightroom Classic was closed during the export.")
            val progress = lines.size to made()
            if (progress != last) {
                last = progress
                changed = TimeSource.Monotonic.markNow()
            } else if (changed.elapsedNow() >= waits.stall) {
                stop("Lightroom Classic made no progress for ${waits.stall}. It may be showing a message, or a photo may be damaged.")
            }
            delay(waits.poll)
        }
    }

    private fun refusal(status: List<String>): String? = status.firstOrNull { it.startsWith("REFUSED\t") }?.let {
        "Lightroom Classic is not showing the catalog Keylapse made, so nothing was done in it: ${it.substringAfter('\t')}."
    }

    /** Tells the plug-in to stop and waits for it, because the photos it is reading are about to be deleted. */
    private suspend fun letGo(r: Running) {
        if (!r.started || r.toldToStop) return
        r.toldToStop = true
        tidy("tell Lightroom to stop") { write(r.exchange!!.resolve("stop.txt"), "stop\n") }
        if (lines(r, STATUS).none { it.startsWith("READY\t") }) return
        waitFor(waits.stop) { lines(r, STATUS).any { it == "STOPPED" || it.startsWith("REFUSED\t") } || !app.isRunning() }
    }

    private suspend fun close(r: Running) {
        var denied = false
        letGo(r)
        val elsewhere = r.started && refusal(lines(r, STATUS)) != null
        if (r.started && !r.leaveOpen && !elsewhere && app.isRunning()) {
            denied = try {
                app.quit() == QuitAnswer.REFUSED
            } catch (_: IOException) {
                false // it is still open then, which the user is told below
            }
            if (!denied) waitFor(waits.quit) { !app.isRunning() }
        }
        if (r.installed) tidy("remove its plug-in from Lightroom") { plugin.remove() }
        r.alive?.close()
        r.exchange?.let { tidy("delete its working files") { it.deleteRecursively() } }
        if (!r.started) return
        val theirs = r.userCatalog!!
        owed = null
        if (app.isRunning()) {
            if (elsewhere) return // the user has opened a catalog of their own
            val why = if (!denied) "" else " macOS did not let Keylapse close it: in System Settings > Privacy & Security > Automation, allow Keylapse to control Adobe Lightroom Classic."
            notifyUser("Lightroom Classic is still open with Keylapse's catalog.$why Quit Lightroom Classic, then open your own catalog: $theirs")
            return
        }
        tidy("delete its working files") { catalogFolder.deleteRecursively() }
        if (held > 0) owed = theirs else openAgain(theirs)
    }

    private suspend fun openAgain(theirs: Path) {
        val opened = Files.isRegularFile(theirs) && try {
            app.open(theirs)
            true
        } catch (_: IOException) {
            false
        }
        // The record stays: Lightroom may not save its settings until it quits. A newer choice of the user's wins over it.
        if (!opened) notifyUser("Your own Lightroom catalog could not be opened again. Open it yourself: $theirs")
    }

    private inline fun tidy(what: String, work: () -> Unit) {
        try {
            work()
        } catch (e: IOException) {
            notifyUser("Keylapse could not $what: ${e.message ?: e}")
        }
    }

    private suspend fun waitFor(limit: Duration, done: () -> Boolean) {
        val end = TimeSource.Monotonic.markNow() + limit
        while (!done() && !end.hasPassedNow()) delay(waits.poll)
    }

    /** The lines of a file of the plug-in's that end in a newline; the last one may still be being written. */
    private fun lines(r: Running, name: String): List<String> = try {
        val file = r.exchange!!.resolve(name)
        if (!Files.isRegularFile(file)) emptyList()
        else String(Files.readAllBytes(file), Charsets.UTF_8).substringBeforeLast('\n', "").split('\n').filter { it.isNotEmpty() }
    } catch (_: IOException) {
        emptyList()
    }

    /** Tells the plug-in every few seconds that Keylapse is still there. After [close] nothing more is written, so [folder] can be deleted. */
    private inner class SignsOfLife(private val folder: Path) : AutoCloseable {
        private var on = true
        private val timer: Timer

        init {
            sign()
            val every = waits.alive.inWholeMilliseconds
            timer = timer("keylapse-lightroom-alive", daemon = true, initialDelay = every, period = every) { sign() }
        }

        @Synchronized private fun sign() {
            if (!on) return
            try {
                write(folder.resolve("alive.txt"), "${System.currentTimeMillis() / 1000}\n")
            } catch (_: IOException) {
                // The next one may work; without any, the plug-in stops by itself.
            }
        }

        /** Cancelling the timer alone does not wait for a sign being written; this does. */
        @Synchronized override fun close() {
            on = false
            timer.cancel()
        }
    }

    /** In one step, so the plug-in never reads half a file. */
    private fun write(file: Path, text: String) {
        val tmp = file.resolveSibling("${file.fileName}.tmp")
        Files.writeString(tmp, text)
        Files.move(tmp, file, REPLACE_EXISTING, ATOMIC_MOVE)
    }

    /** Null when this or another Keylapse holds it. */
    private fun lock(): AutoCloseable? {
        val channel = FileChannel.open(places.work.resolve("session.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        val held = try {
            channel.tryLock()
        } catch (_: OverlappingFileLockException) {
            null
        }
        if (held == null) channel.close()
        return held?.let { channel } // closing the channel lets go of the lock
    }

    companion object {
        /** Told to the user each time Lightroom is started. */
        const val OPENING = "Keylapse will open Lightroom Classic to make your photos. Please leave Lightroom alone until the export has finished."
        private const val STATUS = "status.txt"
        private const val EXCHANGE = "session-"
    }
}
