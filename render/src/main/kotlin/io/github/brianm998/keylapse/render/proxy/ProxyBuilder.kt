package io.github.brianm998.keylapse.render.proxy

import io.github.brianm998.keylapse.platform.FileCloner
import io.github.brianm998.keylapse.process.Ending
import io.github.brianm998.keylapse.process.JobLog
import io.github.brianm998.keylapse.process.ProcessRunner
import io.github.brianm998.keylapse.process.ProcessSpec
import io.github.brianm998.keylapse.process.Verdict
import io.github.brianm998.keylapse.render.DiskSpace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlin.math.abs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** How to run Adobe DNG Converter: the command (program and fixed leading arguments), its version, and how to clone raws. */
class ProxyConverter(val command: List<String>, val version: String, val cloner: FileCloner) {
    init { require(command.isNotEmpty()) { "the converter command is empty" } }
}

/** Why the builder holds back. Any of them being on pauses the work and ends the converter run in progress. */
enum class ProxyPause { PLAYBACK, EXPORT, RENDER }

/**
 * What the builder has done for the frames it was given. [ready] frames have every proxy, [failed] frames will not
 * be tried again until their source or the converter changes, [reason] is the one short reason nothing is built
 * (no converter, Linux, an unsupported mosaic, too little disk space), or null.
 */
data class ProxyStatus(
    val total: Int = 0,
    val ready: Int = 0,
    val failed: Int = 0,
    val building: Boolean = false,
    val reason: String? = null,
)

/**
 * Builds the small raw proxies of a sequence in the background (docs/technical-guide.md, "Raw proxies").
 *
 * Raws are cloned into the builder's own [scratch] folder, never touched in place. Adobe DNG Converter turns a
 * chunk of them into uncompressed mosaic DNGs (`-mp -u -p0`), [MosaicDng] shrinks each by 4 and 8, each result
 * is reopened and checked, and then the large DNG is deleted at once, so scratch holds at most one chunk
 * (about [SCRATCH_BYTES_PER_FRAME] per frame).
 *
 * Like every use of the converter here, its exit code is never believed: a frame is good only when its DNG
 * exists, the log has no `Failed to convert` line for it, and the proxies made from it check out. Frames the
 * converter never reported on are retried once on their own, so one bad frame never fails its neighbours.
 *
 * Order: the current frame, then the visible frames, then the rest by distance from the current one. One converter
 * process at a time. While any [ProxyPause] is on, nothing runs. Without a converter, with an unsupported mosaic or
 * with too little free disk space nothing is built, and [status] keeps a short reason; the previews then work
 * exactly as they would without proxies.
 */
class ProxyBuilder(
    scope: CoroutineScope,
    private val converter: ProxyConverter?,
    private val store: ProxyStore,
    private val scratch: Path,
    /** The reason given when [converter] is null. */
    unavailable: String = "Adobe DNG Converter was not found, so no proxies are built",
    private val disk: DiskSpace = DiskSpace.SYSTEM,
    private val runner: ProcessRunner = ProcessRunner(),
    private val factors: List<Int> = DEFAULT_FACTORS,
    private val chunkSize: Int = 12,
    /** Chunk size while the current or a visible frame is waiting, so the user's frames come first and soon. */
    private val userChunkSize: Int = 4,
    private val stallTimeout: Duration = 3.minutes,
    private val totalTimeout: Duration = 60.minutes,
    private val reserveBytes: Long = RESERVE_BYTES,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    init {
        require(factors.isNotEmpty() && factors.all { it > 0 }) { "factors must be positive" }
        require(chunkSize > 0 && userChunkSize > 0) { "chunk sizes must be positive" }
    }

    private class Demand(val sources: List<Path> = emptyList(), val current: Int? = null, val visible: Set<Int> = emptySet())

    /** A frame to build: its place (1-based), file and what the file was like when it was chosen. */
    private class Candidate(val frame: Int, val source: Path, val size: Long, val modified: Long, val rank: Int)

    private class Staged(val frame: Candidate, val raw: Path, val dng: Path)

    private sealed interface Outcome {
        data object Converted : Outcome
        data class Failed(val reason: String, val retryable: Boolean) : Outcome
    }

    private val demand = MutableStateFlow(Demand())
    private val pauses = MutableStateFlow<Set<ProxyPause>>(emptySet())
    private val ticks = MutableStateFlow(0L)
    private val failed = HashMap<String, String>()
    private val _status = MutableStateFlow(ProxyStatus(reason = if (converter == null) unavailable else null))
    @Volatile private var halted: String? = if (converter == null) unavailable else null
    @Volatile private var diskReason: String? = null
    private val failures = MutableStateFlow<Map<Int, String>>(emptyMap())

    /** What is done and why nothing is. */
    val status: StateFlow<ProxyStatus> get() = _status

    /** Why single frames failed, by frame number (1-based), for the log. */
    val frameFailures: StateFlow<Map<Int, String>> get() = failures

    private val job: Job = scope.launch(dispatcher) { loop() }

    /** The frames of the sequence in order: frame 1 is the first. */
    fun setFrames(sources: List<Path>) {
        demand.update { Demand(sources.toList(), it.current, it.visible) }
        tick()
    }

    /** The current frame and the visible ones (1-based). */
    fun setView(current: Int?, visible: Set<Int>) {
        demand.update { Demand(it.sources, current, visible.toSet()) }
        tick()
    }

    /** Turns one reason for holding back on or off. */
    fun setPaused(reason: ProxyPause, on: Boolean) {
        pauses.update { if (on) it + reason else it - reason }
        tick()
    }

    /** Stops the work, ends the converter if it runs, and removes the scratch files. */
    fun close() { job.cancel() }

    /** Waits until the builder has stopped. */
    suspend fun join() = job.join()

    private fun tick() { ticks.update { it + 1 } }

    private suspend fun loop() {
        try {
            if (converter == null) return
            deleteTree(scratch)
            while (true) {
                currentCoroutineContext().ensureActive()
                val tick = ticks.value
                val chunk = plan()
                if (halted != null || pauses.value.isNotEmpty() || chunk.isEmpty() || !enoughDisk(chunk)) {
                    ticks.first { it != tick }
                    continue
                }
                _status.update { it.copy(building = true) }
                coroutineScope {
                    val work = launch { buildChunk(chunk) }
                    val watcher = launch { pauses.first { it.isNotEmpty() }; work.cancel() }
                    work.join()
                    watcher.cancel()
                }
                _status.update { it.copy(building = false) }
            }
        } finally {
            withContext(NonCancellable) { deleteTree(scratch); _status.update { it.copy(building = false) } }
        }
    }

    /**
     * Looks at every frame in priority order, updates [status], and returns the next chunk to build: at most
     * [userChunkSize] frames when the current or a visible frame is among the first, else [chunkSize].
     */
    private fun plan(): List<Candidate> {
        val d = demand.value
        val order = d.sources.indices.sortedWith(
            compareBy<Int>({ rank(d, it + 1) }, { abs(it + 1 - (d.current ?: 1)) }, { it }),
        )
        val pending = ArrayList<Candidate>()
        var ready = 0
        var failedCount = 0
        val reasons = HashMap<Int, String>()
        val version = converter?.version.orEmpty()
        for (i in order) {
            val source = d.sources[i]
            val size: Long
            val modified: Long
            try {
                size = Files.size(source)
                modified = Files.getLastModifiedTime(source).toMillis()
            } catch (e: IOException) {
                failedCount++
                reasons[i + 1] = "The source cannot be read"
                continue
            }
            val known = failed[failKey(source, size, modified, version)]
            if (known != null) { failedCount++; reasons[i + 1] = known; continue }
            val keys = factors.map { ProxyKey(source.toAbsolutePath().normalize().toString(), size, modified, version, it) }
            if (keys.all { store.has(it) }) { ready++; continue }
            pending += Candidate(i + 1, source, size, modified, rank(d, i + 1))
        }
        failures.value = reasons
        _status.update { ProxyStatus(d.sources.size, ready, failedCount, it.building, halted ?: diskReason) }
        if (pending.isEmpty()) return emptyList()
        return pending.take(if (pending.first().rank <= 1) userChunkSize else chunkSize)
    }

    private fun rank(d: Demand, frame: Int): Int = when {
        frame == d.current -> 0
        frame in d.visible -> 1
        else -> 2
    }

    private fun failKey(source: Path, size: Long, modified: Long, version: String) =
        "${source.toAbsolutePath().normalize()}|$size|$modified|$version"

    private fun enoughDisk(chunk: List<Candidate>): Boolean {
        val need = chunk.size * SCRATCH_BYTES_PER_FRAME + reserveBytes
        val free = try {
            Files.createDirectories(scratch)
            disk.availableBytes(scratch)
        } catch (_: IOException) {
            0L
        }
        val ok = free >= need
        diskReason = if (ok) null else "Proxies wait for disk space: ${free / MIB} MiB free, ${need / MIB} MiB needed"
        _status.update { it.copy(reason = halted ?: diskReason) }
        return ok
    }

    private fun fail(c: Candidate, reason: String) {
        failed[failKey(c.source, c.size, c.modified, converter?.version.orEmpty())] = reason
    }

    private suspend fun buildChunk(chunk: List<Candidate>) {
        val conv = checkNotNull(converter)
        val run = scratch.resolve("run")
        try {
            deleteTree(run)
            val rawDir = Files.createDirectories(run.resolve("raw"))
            val dngDir = Files.createDirectories(run.resolve("dng"))
            val outDir = Files.createDirectories(run.resolve("out"))
            val staged = ArrayList<Staged>()
            for ((position, c) in chunk.withIndex()) {
                currentCoroutineContext().ensureActive()
                val raw = rawDir.resolve("f$position.${c.source.fileName.toString().substringAfterLast('.', "raw")}")
                try {
                    conv.cloner.clone(c.source.toAbsolutePath(), raw)
                    staged += Staged(c, raw, dngDir.resolve("f$position.dng"))
                } catch (e: IOException) {
                    fail(c, "The raw could not be copied: $e")
                }
            }
            val outcomes = convert(conv, staged, run)
            for (s in staged) {
                currentCoroutineContext().ensureActive()
                when (val o = outcomes.getValue(s)) {
                    is Outcome.Failed -> fail(s.frame, o.reason)
                    Outcome.Converted -> if (!makeProxies(conv, s, outDir)) {
                        if (halted != null) return
                    }
                }
                // The large DNG goes at once, so scratch space stays at one chunk.
                try { Files.deleteIfExists(s.dng) } catch (_: IOException) { }
                try { Files.deleteIfExists(s.raw) } catch (_: IOException) { }
            }
        } finally {
            withContext(NonCancellable) { deleteTree(run) }
            plan()
        }
    }

    /** Runs the converter on [staged] and then once more, alone, on each frame it never reported on. */
    private suspend fun convert(conv: ProxyConverter, staged: List<Staged>, run: Path): Map<Staged, Outcome> {
        val results = LinkedHashMap<Staged, Outcome>()
        if (staged.isEmpty()) return results
        var counter = 0
        val first = runBatch(conv, staged, run, "convert-${counter++}")
        results += first.results
        var stallsInARow = 0
        for (s in staged) {
            val r = results[s]
            if (r !is Outcome.Failed || !r.retryable) continue
            if (stallsInARow == MAX_STALLS_IN_A_ROW) break
            val again = runBatch(conv, listOf(s), run, "convert-${counter++}")
            results += again.results
            stallsInARow = if (again.stalled) stallsInARow + 1 else 0
        }
        return results
    }

    private class Batch(val results: Map<Staged, Outcome>, val stalled: Boolean)

    /** Runs [batch], and again without each source the converter refuses, because one refusal stops the whole run. */
    private suspend fun runBatch(conv: ProxyConverter, batch: List<Staged>, run: Path, name: String): Batch {
        val refused = LinkedHashMap<Staged, Outcome>()
        while (true) {
            currentCoroutineContext().ensureActive()
            val rest = batch - refused.keys
            if (rest.isEmpty()) return Batch(refused, false)
            val log = if (refused.isEmpty()) name else "$name-without${refused.size}"
            val once = runOnce(conv, rest, run, log)
            val names = refusedNames(run.resolve("$log.log"))
            val bad = rest.filter { it.raw.fileName.toString() in names && once.results[it] !is Outcome.Converted }
            if (bad.isEmpty()) return Batch(refused + once.results, once.stalled)
            for (s in bad) refused[s] = Outcome.Failed("DNG Converter does not accept the file", false)
        }
    }

    private suspend fun runOnce(conv: ProxyConverter, batch: List<Staged>, run: Path, name: String): Batch {
        for (s in batch) Files.deleteIfExists(s.dng)
        val dngDir = batch.first().dng.parent
        val spec = ProcessSpec(
            conv.command + CONVERTER_FLAGS + listOf("-d", dngDir.toString()) + batch.map { it.raw.toString() },
            run, totalTimeout = totalTimeout, stallTimeout = stallTimeout,
            progressProbe = { batch.map { sizeOf(it.dng) } },
        )
        val log = run.resolve("$name.log")
        val result = JobLog(log).use { l -> runner.run(spec, l) { Verdict.Accepted }.also { l.flush() } }
        val errors = failedNames(log)
        result.startError?.let { why ->
            return Batch(batch.associateWith { Outcome.Failed("Could not start DNG Converter: $why", false) }, false)
        }
        val out = LinkedHashMap<Staged, Outcome>()
        for (s in batch) {
            val raw = s.raw.fileName.toString()
            out[s] = when {
                raw in errors -> Outcome.Failed("DNG Converter reported: Failed to convert '$raw'", false)
                !Files.isRegularFile(s.dng, NOFOLLOW_LINKS) || Files.size(s.dng) == 0L ->
                    Outcome.Failed("No DNG was made" + if (result.ending != Ending.EXITED) " (${result.ending})" else "", true)
                else -> Outcome.Converted
            }
        }
        return Batch(out, result.ending == Ending.STALLED)
    }

    /**
     * Makes and checks every missing proxy of [s]. Returns false when the frame failed or the mosaic is not supported
     * (which sets [halted]).
     */
    private suspend fun makeProxies(conv: ProxyConverter, s: Staged, outDir: Path): Boolean {
        val c = s.frame
        try {
            val mosaic = try {
                MosaicDng.open(s.dng)
            } catch (e: MosaicRefused) {
                if (e.damaged) { fail(c, "The converted DNG is damaged: ${e.message}"); return false }
                halted = "Proxies are not built: ${e.message}"
                return false
            }
            val source = c.source.toAbsolutePath().normalize().toString()
            for (f in factors) {
                currentCoroutineContext().ensureActive()
                val key = ProxyKey(source, c.size, c.modified, conv.version, f)
                if (store.has(key)) continue
                val file = outDir.resolve("${s.dng.fileName.toString().removeSuffix(".dng")}-x$f.dng")
                try {
                    Files.write(file, mosaic.shrink(f))
                    check(mosaic, file, f)?.let { why -> fail(c, "The ${f}x proxy failed its check: $why"); return false }
                    store.put(key, file)
                } finally {
                    Files.deleteIfExists(file)
                }
            }
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: MosaicRefused) {
            fail(c, "The proxy could not be made: ${e.message}")
            return false
        } catch (e: IOException) {
            fail(c, "The proxy could not be written: $e")
            return false
        }
    }

    /** Reopens [file] and compares it with what it must be. Returns the first difference, or null. */
    private fun check(source: MosaicDng, file: Path, factor: Int): String? {
        val info = try { MosaicDng.inspect(file) } catch (e: MosaicRefused) { return "it does not open: ${e.message}" }
        val s = source.info
        val w = s.width / (2 * factor) * 2
        val h = s.height / (2 * factor) * 2
        return when {
            info.width != w || info.height != h -> "size ${info.width}x${info.height}, expected ${w}x$h"
            info.stripBytes != w.toLong() * h * 2 -> "the pixels have the wrong size"
            info.stripOffset + info.stripBytes != info.fileBytes -> "the file is not cut off after the pixels"
            info.pattern != s.pattern -> "the pattern changed"
            info.littleEndian != s.littleEndian -> "the byte order changed"
            info.hasDigests -> "a digest is still in the file"
            else -> null
        }
    }

    private fun sizeOf(path: Path): Long = try { Files.size(path) } catch (_: IOException) { -1L }

    private fun deleteTree(dir: Path) {
        if (!Files.exists(dir, NOFOLLOW_LINKS)) return
        try {
            Files.walk(dir).use { s -> s.sorted(Comparator.reverseOrder()).forEach { try { Files.deleteIfExists(it) } catch (_: IOException) { } } }
        } catch (_: IOException) { }
    }

    companion object {
        /** Proxies are 4 and 8 times smaller on each side. */
        val DEFAULT_FACTORS = listOf(4, 8)

        /** A raw clone and its converted DNG, with room to spare ("about 50 MB per frame"). */
        const val SCRATCH_BYTES_PER_FRAME = 64L * 1024 * 1024
        const val RESERVE_BYTES = 1L * 1024 * 1024 * 1024
        private const val MIB = 1024L * 1024
        private const val MAX_STALLS_IN_A_ROW = 3

        /** Uncompressed, no preview, several files at once. `-u` and `-p0` give a mosaic DNG that [MosaicDng] can read. */
        private val CONVERTER_FLAGS = listOf("-mp", "-u", "-p0")
        private val FAILURE = Regex("""\*\*\* Error: Failed to convert '([^']*)'""")
        private val REFUSAL = Regex("""\*\*\* Error: (?:Not a supported|Invalid) source file: "(.*)" \*\*\*""")

        /** Names the converter said it failed on. */
        fun failedNames(log: Path): Set<String> =
            Files.readAllLines(log).mapNotNull { FAILURE.find(it)?.groupValues?.get(1) }.toSet()

        /** File names of the sources the converter refused before converting anything. */
        fun refusedNames(log: Path): Set<String> =
            Files.readAllLines(log).mapNotNull { REFUSAL.find(it)?.groupValues?.get(1)?.substringAfterLast('/') }.toSet()
    }
}
