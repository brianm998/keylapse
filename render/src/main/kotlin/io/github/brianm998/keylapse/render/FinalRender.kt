package io.github.brianm998.keylapse.render

import io.github.brianm998.keylapse.engine.*
import io.github.brianm998.keylapse.video.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/**
 * Collect on an IO dispatcher. The factory binds one engine to a fresh output directory
 * for this collection. It must write its finals there, including on individual retries.
 */
class FinalRender(
    private val engineFor: (Path) -> RawEngine,
    private val encoder: RenderEncoder,
    private val disk: DiskSpace = DiskSpace.SYSTEM,
    /** The engine version the render started with. When set, it is checked before every chunk. */
    private val lockedVersion: String? = null,
    /** The format of the finals: 16-bit TIFF normally; an 8-bit one is labelled as such wherever it is shown. */
    private val format: PhotoFormat = PhotoFormat.TIFF16,
    private val export: ExportSettings = ExportSettings(),
    /** The folder holding proxy DNGs. A source inside it is refused: finals are rendered from original raws only. */
    private val proxyFolder: Path? = null,
) {
    /** No final, 8-bit ones included, is ever rendered from a proxy. */
    private fun refuseProxies(plan: ChunkPlan) {
        val folder = proxyFolder?.toAbsolutePath()?.normalize()
        for (job in plan.jobs) {
            require(!job.fromProxy) { "A final cannot be rendered from a proxy: ${job.source}" }
            if (folder != null) {
                require(!job.source.toAbsolutePath().normalize().startsWith(folder)) {
                    "A final cannot be rendered from a proxy: ${job.source}"
                }
            }
        }
    }

    private val sourceFormats = when (format) {
        PhotoFormat.TIFF16 -> SourceFormats.TIFF16
        PhotoFormat.TIFF8 -> SourceFormats.TIFF8
        PhotoFormat.JPEG -> SourceFormats.JPEG
    }

    /**
     * With a [journalDirectory] the render keeps a journal and a lock there and, started again with the same inputs,
     * verifies the finished segments and continues after them. [restart] discards what is there first.
     * Without one, the run directory is a fresh temporary one and nothing is resumable.
     */
    fun render(
        plan: ChunkPlan,
        rate: FrameRate,
        output: Path,
        journalDirectory: Path? = null,
        restart: Boolean = false,
    ): Flow<RenderEvent> = flow {
        refuseProxies(plan)
        val parent = output.toAbsolutePath().parent.toRealPath()
        val target = parent.resolve(output.fileName)
        for (source in plan.jobs.map { it.source.toAbsolutePath().parent }.distinct()) {
            require(!parent.startsWith(source.toRealPath())) { "Choose an output outside the source folder: $source" }
        }
        require(Files.notExists(target, NOFOLLOW_LINKS)) { "Cannot replace $target" }
        if (export.hevc) encoder.hevcUnavailableReason()?.let { error(it) }
        val required = DiskSpace.requiredBytes(plan, export, format)
        val run = journalDirectory?.also { Files.createDirectories(it) }?.toRealPath()
        val free = disk.availableBytes(run ?: parent)
        require(free >= required) {
            "Insufficient disk space in ${run ?: parent}: need $required bytes for one chunk of finals, segments and movie, $free available"
        }

        val lock = run?.let { RunLock.tryAcquire(it.resolve(RunLock.FILE)) }
        if (run != null && lock == null) {
            emit(RenderEvent.Failed("Another render of this project is running (it holds $run). Wait for it to finish, then run this again."))
            return@flow
        }
        try {
            val directory = run ?: Files.createTempDirectory(parent, ".keylapse-")
            val rawOutput = directory.resolve("engine")
            if (Files.exists(rawOutput, NOFOLLOW_LINKS)) deleteTree(rawOutput)
            Files.createDirectory(rawOutput)
            val engine = engineFor(rawOutput)

            val fingerprint = if (run != null) fingerprint(engine, plan, rate, target) else null
            val masterFile = directory.resolve("master.mov")
            var masterHash: String? = null
            var done = emptyList<JournalChunk>()
            var reference: ImageInfo? = null
            if (run != null && fingerprint != null) {
                val found = if (restart) RenderJournal.Read.Absent else RenderJournal.read(run)
                when (found) {
                    RenderJournal.Read.Absent -> {}
                    is RenderJournal.Read.Damaged ->
                        emit(RenderEvent.Restarting("The journal of the earlier render is damaged (${found.reason}), so it is started again from the beginning."))
                    is RenderJournal.Read.Found -> {
                        val differences = fingerprint.differencesFrom(found.journal.fingerprint) +
                            if (found.journal.chunkCount != plan.chunks.size || found.journal.chunkSize != plan.chunkSize) listOf("the chunk plan is different") else emptyList()
                        if (differences.isNotEmpty() && found.journal.chunks.isNotEmpty()) {
                            emit(RenderEvent.ResumeRefused(differences))
                            return@flow
                        }
                        val verified = verifiedPrefix(run, found.journal)
                        if (verified.size < found.journal.chunks.size) {
                            emit(RenderEvent.Restarting("Segment ${verified.size + 1} of the earlier render is missing or changed, so it continues from there."))
                        }
                        if (export.hevc && verified.size == plan.chunks.size) {
                            masterHash = found.journal.masterHash?.takeIf {
                                Files.isRegularFile(masterFile, NOFOLLOW_LINKS) && RenderJournal.sha256(masterFile) == it
                            }
                        }
                        done = verified
                        // The journal does not record the image format (the fingerprint does, and it matched): it is this one.
                        reference = found.journal.reference?.copy(format = format.imageFormat).takeIf { done.isNotEmpty() }
                    }
                }
                val keep = done.mapNotNull { it.file }.toMutableSet()
                if (masterHash != null) keep += masterFile.fileName.toString()
                clean(run, keep)
            }

            emit(RenderEvent.Started(directory, plan.jobs.size, required))
            val missing = mutableListOf<MissingFrame>()
            val segments = mutableListOf<Segment>()
            if (done.isNotEmpty()) {
                emit(RenderEvent.Resumed(done.size, done.sumOf { it.frames + it.missing.size }))
                for (c in done) {
                    missing += c.missing
                    c.missing.forEach { emit(RenderEvent.Skipped(it)) }
                    if (c.file != null) {
                        segments.add(Segment(directory.resolve(c.file), c.frames))
                        emit(RenderEvent.SegmentReady(directory.resolve(c.file), c.frames))
                    }
                }
            }
            val record = done.toMutableList()
            fun journal() {
                if (run != null && fingerprint != null) {
                    RenderJournal(fingerprint, plan.chunks.size, plan.chunkSize, reference, record, masterHash).write(run)
                }
            }
            // Replaces an older journal at once, so what is on disk always matches this run's inputs.
            journal()

            for ((number, jobs) in plan.chunks.withIndex()) {
                if (number < done.size) continue
                lockedVersion?.let { checkVersion(engine, it) }
                val name = "segment" + number.toString().padStart(4, '0')
                val images = Files.createDirectory(directory.resolve(name))
                val batch = attempt(engine, jobs)
                val numbering = ImageSequence(images, "f%03d.${format.extension}", 0, jobs.size)
                var accepted = 0
                val chunkMissing = mutableListOf<MissingFrame>()
                for (job in jobs) {
                    currentCoroutineContext().ensureActive()
                    var frame = inspect(batch.getValue(job.index), rawOutput, reference)
                    if (frame is Rejected) {
                        emit(RenderEvent.Retrying(job.source, frame.reason))
                        val retry = attempt(engine, listOf(job))
                        frame = inspect(retry.getValue(job.index), rawOutput, reference)
                    }
                    when (frame) {
                        is Rejected -> {
                            val problem = MissingFrame(job.index, job.source, frame.reason)
                            missing.add(problem)
                            chunkMissing.add(problem)
                            emit(RenderEvent.Skipped(problem))
                        }
                        is Valid -> {
                            if (reference == null) reference = frame.info
                            Files.move(frame.file, numbering.file(accepted++))
                        }
                    }
                }
                if (accepted == 0) {
                    record.add(JournalChunk(number, 0, 0, "", null, chunkMissing))
                    journal()
                    deleteTree(images)
                    continue
                }
                val sequence = numbering.copy(count = accepted)
                val file = directory.resolve("$name.mov")
                val expected = checkNotNull(reference).let { export.master(it.width, it.height, rate, sequence.count) }
                verify(encoder.encode(sequence, expected, file, sourceFormats), file, expected)
                currentCoroutineContext().ensureActive()
                sequence.all.forEach(Files::delete)
                deleteTree(images)
                segments.add(Segment(file, sequence.count))
                if (run != null) {
                    record.add(JournalChunk(number, sequence.count, Files.size(file), RenderJournal.sha256(file), file.fileName.toString(), chunkMissing))
                    journal()
                }
                emit(RenderEvent.SegmentReady(file, sequence.count))
            }

            if (segments.isEmpty()) {
                emit(RenderEvent.Incomplete(null, missing))
                return@flow
            }
            val movie = directory.resolve(if (missing.isEmpty()) "joined.mov" else "incomplete.mov")
            val master = if (export.hevc) masterFile else movie
            val frames = segments.sumOf { it.frames }
            val expected = checkNotNull(reference).let { export.master(it.width, it.height, rate, frames) }
            if (masterHash == null) {
                verify(encoder.join(segments, expected, master), master, expected)
                if (export.hevc && run != null) {
                    masterHash = RenderJournal.sha256(master)
                    journal()
                }
            }
            if (export.hevc) {
                currentCoroutineContext().ensureActive()
                val delivery = export.output(expected.width, expected.height, rate, frames)
                verify(encoder.transcode(master, delivery, movie), movie, delivery)
                Files.delete(master)
            }
            currentCoroutineContext().ensureActive()
            if (missing.isEmpty()) {
                if (run != null) RenderJournal.moveAtomically(movie, target) else Files.move(movie, target)
                if (run != null) Files.deleteIfExists(run.resolve(RenderJournal.FILE))
                emit(RenderEvent.Complete(output))
            } else {
                emit(RenderEvent.Incomplete(movie, missing))
            }
        } finally {
            lock?.close()
        }
    }.catch { error ->
        if (error is CancellationException || error !is Exception) throw error
        emit(RenderEvent.Failed(error.message ?: error.javaClass.simpleName))
    }

    private suspend fun fingerprint(engine: RawEngine, plan: ChunkPlan, rate: FrameRate, target: Path): RenderFingerprint {
        val version = lockedVersion ?: when (val d = engine.detect()) {
            is Detection.Installed -> d.version
            Detection.NotInstalled -> "not installed"
            is Detection.Broken -> "not working"
        }
        val settings = StringBuilder()
        val sources = StringBuilder()
        for (job in plan.jobs) {
            settings.append(job.index).append('\n')
            for ((key, value) in job.settings.toSortedMap()) settings.append(key).append('=').append(value).append('\n')
            val source = job.source.toAbsolutePath()
            sources.append(job.index).append('\t').append(source).append('\t')
            if (Files.isRegularFile(source)) {
                sources.append(Files.size(source)).append('\t').append(Files.getLastModifiedTime(source).toMillis())
            } else {
                sources.append("absent")
            }
            sources.append('\n')
        }
        val exportText = "rate=${rate.numerator}/${rate.denominator} bits=${if (format == PhotoFormat.JPEG) "jpeg" else format.bitsPerSample} profile=${export.profile} " +
            (export.width?.let { "width=$it " } ?: "") +
            (if (export.hevc) "master=${VideoProfile.PRORES_4444} " else "") +
            "chunk=${plan.chunkSize} output=$target"
        fun h(text: CharSequence) = RenderJournal.sha256(text.toString().toByteArray(Charsets.UTF_8))
        return RenderFingerprint(engine.id, version, h(settings), h(sources), h(exportText))
    }

    /** The journal's chunks, in order, up to the first whose segment is missing, changed or not the recorded size. */
    private fun verifiedPrefix(run: Path, journal: RenderJournal): List<JournalChunk> {
        val good = mutableListOf<JournalChunk>()
        for (c in journal.chunks) {
            if (c.file != null) {
                val file = run.resolve(c.file)
                val ok = c.file == file.fileName.toString() && Files.isRegularFile(file, NOFOLLOW_LINKS) &&
                    Files.size(file) == c.bytes && RenderJournal.sha256(file) == c.sha256
                if (!ok) break
            }
            good.add(c)
        }
        return good
    }

    /** Removes everything in the run directory except the lock, the journal and verified videos. */
    private fun clean(run: Path, keep: Set<String>) {
        Files.newDirectoryStream(run).use { entries ->
            for (entry in entries.toList()) {
                val name = entry.fileName.toString()
                if (name == RunLock.FILE || name == RenderJournal.FILE || name in keep) continue
                if (name == "engine") continue
                deleteTree(entry)
            }
        }
    }

    private fun deleteTree(path: Path) {
        if (Files.isDirectory(path, NOFOLLOW_LINKS)) {
            Files.newDirectoryStream(path).use { it.toList() }.forEach(::deleteTree)
        }
        Files.deleteIfExists(path)
    }

    /** Stops the render when the installed engine is no longer the version it started with. */
    private suspend fun checkVersion(engine: RawEngine, locked: String) {
        val now = when (val d = engine.detect()) {
            is Detection.Installed -> d.version
            Detection.NotInstalled -> "not installed"
            is Detection.Broken -> "not working (${d.reason})"
        }
        check(now == locked) {
            "The ${engine.id} engine changed from version $locked to $now during the render. " +
                "Frames from two versions are never mixed, so the render was stopped. Render again from the start."
        }
    }

    private fun verify(outcome: VideoOutcome, file: Path, expected: ExpectedVideo) {
        when (outcome) {
            is VideoOutcome.Failed -> throw IOException(outcome.reason)
            is VideoOutcome.Done -> {
                check(outcome.file == file && Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) > 0) {
                    "Missing or empty video: $file"
                }
                val errors = ProbeParser.mismatches(outcome.info, expected)
                check(errors.isEmpty()) { "$file failed verification: ${errors.joinToString()}" }
            }
        }
    }

    /** Preserve results already received if the engine stops partway through a batch. */
    private suspend fun attempt(engine: RawEngine, jobs: List<FrameJob>): Map<Int, FrameResult> {
        val results = mutableMapOf<Int, FrameResult>()
        val reason = try {
            currentCoroutineContext().ensureActive()
            engine.renderFinals(jobs, format).collect { results[it.index] = it }
            "Engine returned no result"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.message ?: e.javaClass.simpleName
        }
        return results.withDefault { FrameResult.Failed(it, reason, retryable = true) }
    }

    private sealed interface Inspection
    private data class Rejected(val reason: String) : Inspection
    private data class Valid(val file: Path, val info: ImageInfo) : Inspection

    private fun inspect(result: FrameResult, directory: Path, reference: ImageInfo?): Inspection {
        if (result is FrameResult.Failed) return Rejected(result.reason)
        val file = (result as FrameResult.Ok).file
        val kind = if (format == PhotoFormat.JPEG) "JPEG" else "TIFF"
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return Rejected("Missing $kind: ${file.fileName}")
        val real = try {
            file.toRealPath()
        } catch (e: IOException) {
            return Rejected("Cannot open $kind: ${e.message}")
        }
        if (!real.startsWith(directory)) return Rejected("$kind outside engine directory")
        val probe = OutputProbe.probe(real)
        if (probe is ProbeResult.Invalid) return Rejected(probe.reason)
        val info = (probe as ProbeResult.Ok).info
        if (info.format != format.imageFormat || info.channels != 3 || info.bitsPerSample != format.bitsPerSample) {
            return Rejected("Expected a ${format.bitsPerSample}-bit RGB $kind, got $info")
        }
        if (reference != null && info != reference) {
            return Rejected("Size ${info.width}x${info.height}, expected ${reference.width}x${reference.height}")
        }
        return Valid(real, info)
    }
}
