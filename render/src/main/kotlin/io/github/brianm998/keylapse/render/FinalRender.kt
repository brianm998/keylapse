package io.github.brianm998.keylapse.render

import io.github.brianm998.keylapse.engine.*
import io.github.brianm998.keylapse.video.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlin.coroutines.CoroutineContext

/**
 * Collect on an IO dispatcher. The factory binds one engine to a fresh output directory
 * for this collection. It must write its finals there, including on individual retries.
 */
class FinalRender(
    private val engineFor: (Path) -> RawEngine,
    private val encoder: RenderEncoder,
    private val disk: DiskSpace = DiskSpace.SYSTEM,
    /** The version of the program that makes the finals ([finalsRef]) when the render started. When set, it is checked before every chunk. */
    private val lockedVersion: String? = null,
    /** The format of the finals: 16-bit TIFF normally; an 8-bit one is labelled as such wherever it is shown. */
    private val format: PhotoFormat = PhotoFormat.TIFF16,
    private val export: ExportSettings = ExportSettings(),
    /** The folder holding proxy DNGs. A source inside it is refused: finals are rendered from original raws only. */
    private val proxyFolder: Path? = null,
    /** What is kept: the video, the photos or both. Photos alone use neither the encoder nor the video settings. */
    private val save: SaveMode = SaveMode.VIDEO,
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
     *
     * [output] is the video, needed when a video is saved. [photosDir] is the new folder for the photos, needed when
     * photos are saved. It is built under a temporary name beside it and renamed when the export is complete.
     */
    fun render(
        plan: ChunkPlan,
        rate: FrameRate,
        output: Path?,
        journalDirectory: Path? = null,
        restart: Boolean = false,
        photosDir: Path? = null,
    ): Flow<RenderEvent> = flow {
        refuseProxies(plan)
        require(!save.video || output != null) { "Choose where to save the video." }
        require(!save.photos || photosDir != null) { "Choose a new folder for the photos." }
        val parent = if (save.video) output!!.toAbsolutePath().parent.toRealPath() else null
        val target = if (save.video) parent!!.resolve(output!!.fileName) else null
        val photoParent = if (save.photos) photosDir!!.toAbsolutePath().parent.toRealPath() else null
        val photoTarget = if (save.photos) photoParent!!.resolve(photosDir!!.fileName) else null
        val photoName = photoTarget?.fileName?.toString()
        val photoPartial = photoTarget?.resolveSibling(photoName + PARTIAL)
        for (source in plan.jobs.map { it.source.toAbsolutePath().parent }.distinct()) {
            val real = source.toRealPath()
            if (parent != null) require(!parent.startsWith(real)) { "Choose an output outside the source folder: $source" }
            if (photoParent != null) require(!photoParent.startsWith(real)) { "Choose a photo folder outside the source folder: $source" }
        }
        if (target != null) require(Files.notExists(target, NOFOLLOW_LINKS)) { "Cannot replace $target" }
        if (photoTarget != null) require(Files.notExists(photoTarget, NOFOLLOW_LINKS)) { "Cannot replace $photoTarget" }
        if (save.video && export.hevc) encoder.hevcUnavailableReason()?.let { error(it) }
        val required = DiskSpace.requiredBytes(plan, export, format, save)
        val photoNeed = if (save.photos) DiskSpace.photoBytes(plan, format) else 0L
        val run = journalDirectory?.also { Files.createDirectories(it) }?.toRealPath()
        val workSpot = run ?: parent ?: photoParent!!
        val free = disk.availableBytes(workSpot)
        val shared = photoParent != null && PhotoFiles.sameVolume(workSpot, photoParent)
        val needHere = if (shared) Math.addExact(required, photoNeed) else required
        require(free >= needHere) {
            "Insufficient disk space in $workSpot: need $needHere bytes for one chunk of finals" +
                (if (save.video) ", segments and movie" else "") + (if (shared) " and for the photos" else "") + ", $free available"
        }
        if (photoParent != null && !shared) {
            val room = disk.availableBytes(photoParent)
            require(room >= photoNeed) { "Insufficient disk space in $photoParent: need $photoNeed bytes for the photos, $room available" }
        }
        if (photoPartial != null && Files.exists(photoPartial, NOFOLLOW_LINKS)) {
            require(run != null && Files.isDirectory(photoPartial, NOFOLLOW_LINKS)) {
                "An unfinished photo folder is in the way and is not replaced: $photoPartial"
            }
        }

        val lock = run?.let { RunLock.tryAcquire(it.resolve(RunLock.FILE)) }
        if (run != null && lock == null) {
            emit(RenderEvent.Failed("Another render of this project is running (it holds $run). Wait for it to finish, then run this again."))
            return@flow
        }
        var used: RawEngine? = null
        try {
            val directory = run ?: Files.createTempDirectory(parent ?: photoParent!!, ".keylapse-")
            val rawOutput = directory.resolve("engine")
            if (Files.exists(rawOutput, NOFOLLOW_LINKS)) deleteTree(rawOutput)
            Files.createDirectory(rawOutput)
            val engine = engineFor(rawOutput)
            used = engine

            val fingerprint = if (run != null) fingerprint(engine, plan, rate, target, photoTarget) else null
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
                        val verified = verifiedPrefix(run, found.journal, photoPartial)
                        if (verified.size < found.journal.chunks.size) {
                            emit(RenderEvent.Restarting("Segment ${verified.size + 1} of the earlier render (or its photos) is missing or changed, so it continues from there."))
                        }
                        if (save.video && export.hevc && verified.size == plan.chunks.size) {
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
                if (photoPartial != null) cleanPhotos(photoPartial, photoName!!, done.flatMap { it.photos }.map { it.name }.toSet())
            }

            emit(RenderEvent.Started(directory, plan.jobs.size, Math.addExact(required, photoNeed)))
            emit(
                RenderEvent.StagesPlanned(
                    listOfNotNull(
                        RenderStage.DEVELOP,
                        RenderStage.ENCODE.takeIf { save.video },
                        RenderStage.SAVE_PHOTOS.takeIf { save.photos },
                        RenderStage.JOIN.takeIf { save.video },
                        RenderStage.COMPRESS.takeIf { save.video && export.hevc },
                    ),
                ),
            )
            val frameTotal = plan.jobs.size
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
                    } else if (!save.video && c.frames > 0) {
                        emit(RenderEvent.PhotosReady(c.frames))
                    }
                }
            }
            var survivors = done.sumOf { it.frames }
            // Each count starts from the finished chunks of an earlier render.
            suspend fun counts(develop: Boolean, encode: Boolean, photos: Boolean) {
                if (develop) emit(RenderEvent.StageProgress(RenderStage.DEVELOP, survivors + missing.size, frameTotal))
                if (encode && save.video) emit(RenderEvent.StageProgress(RenderStage.ENCODE, survivors, frameTotal - missing.size))
                if (photos && save.photos) emit(RenderEvent.StageProgress(RenderStage.SAVE_PHOTOS, survivors, frameTotal - missing.size))
            }
            counts(develop = true, encode = true, photos = true)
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
                // The count is provisional and for display only: it is capped at the chunk, never goes down, and the
                // settled count below replaces it. A single-photo retry installs no element and adds nothing.
                val batch = counting(RenderStage.DEVELOP, survivors + missing.size, frameTotal, jobs.size, false, { FinalsProgress(it) }) {
                    attempt(engine, jobs)
                }
                val numbering = ImageSequence(images, "f%03d.${format.extension}", 0, jobs.size)
                var accepted = 0
                val kept = mutableListOf<Pair<Int, Path>>()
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
                            val numbered = numbering.file(accepted++)
                            Files.move(frame.file, numbered)
                            kept += job.index to numbered
                        }
                    }
                }
                emit(RenderEvent.StageProgress(RenderStage.DEVELOP, survivors + accepted + missing.size, frameTotal))
                if (accepted == 0) {
                    record.add(JournalChunk(number, 0, 0, "", null, chunkMissing))
                    journal()
                    deleteTree(images)
                    counts(develop = false, encode = true, photos = true)
                    continue
                }
                val sequence = numbering.copy(count = accepted)
                var file: Path? = null
                if (save.video) {
                    val videoFile = directory.resolve("$name.mov")
                    val expected = checkNotNull(reference).let { export.master(it.width, it.height, rate, sequence.count) }
                    val outcome = counting(RenderStage.ENCODE, survivors, frameTotal - missing.size, accepted, false) {
                        encoder.encode(sequence, expected, videoFile, sourceFormats)
                    }
                    verify(outcome, videoFile, expected)
                    file = videoFile
                    emit(RenderEvent.StageProgress(RenderStage.ENCODE, survivors + accepted, frameTotal - missing.size))
                }
                currentCoroutineContext().ensureActive()
                val photos = mutableListOf<JournalPhoto>()
                if (photoPartial != null) {
                    // Every frame passed its checks and, with a video, the segment is verified: now the photos are kept.
                    Files.createDirectories(photoPartial)
                    val same = PhotoFiles.sameVolume(images, photoPartial)
                    for ((frameNumber, numbered) in kept) {
                        currentCoroutineContext().ensureActive()
                        photos += PhotoFiles.place(numbered, photoPartial.resolve(PhotoFiles.fileName(photoName!!, frameNumber, format.extension)), same)
                    }
                } else {
                    sequence.all.forEach(Files::delete)
                }
                deleteTree(images)
                if (photoPartial != null) emit(RenderEvent.StageProgress(RenderStage.SAVE_PHOTOS, survivors + accepted, frameTotal - missing.size))
                survivors += sequence.count
                if (file != null) segments.add(Segment(file, sequence.count))
                if (run != null) {
                    record.add(
                        JournalChunk(
                            number, sequence.count, file?.let { Files.size(it) } ?: 0, file?.let { RenderJournal.sha256(it) } ?: "",
                            file?.fileName?.toString(), chunkMissing, photos,
                        ),
                    )
                    journal()
                }
                if (file != null) emit(RenderEvent.SegmentReady(file, sequence.count)) else emit(RenderEvent.PhotosReady(sequence.count))
            }

            finish(engine)
            if (survivors == 0) {
                emit(RenderEvent.Incomplete(null, missing))
                return@flow
            }
            var movie: Path? = null
            if (save.video) {
                val joined = directory.resolve(if (missing.isEmpty()) "joined.mov" else "incomplete.mov")
                val master = if (export.hevc) masterFile else joined
                val frames = segments.sumOf { it.frames }
                val expected = checkNotNull(reference).let { export.master(it.width, it.height, rate, frames) }
                if (masterHash == null) {
                    emit(RenderEvent.StageProgress(RenderStage.JOIN, 0, null))
                    val joinedOutcome = encoder.join(segments, expected, master)
                    emit(RenderEvent.StageChecking(RenderStage.JOIN))
                    verify(joinedOutcome, master, expected)
                    if (export.hevc && run != null) {
                        masterHash = RenderJournal.sha256(master)
                        journal()
                    }
                }
                emit(RenderEvent.StageProgress(RenderStage.JOIN, frames, frames))
                if (export.hevc) {
                    currentCoroutineContext().ensureActive()
                    val delivery = export.output(expected.width, expected.height, rate, frames)
                    emit(RenderEvent.StageProgress(RenderStage.COMPRESS, 0, null))
                    val compressed = counting(RenderStage.COMPRESS, 0, frames, frames, true) {
                        encoder.transcode(master, delivery, joined)
                    }
                    verify(compressed, joined, delivery)
                    Files.delete(master)
                    emit(RenderEvent.StageProgress(RenderStage.COMPRESS, frames, frames))
                }
                movie = joined
            }
            currentCoroutineContext().ensureActive()
            if (missing.isEmpty()) {
                if (photoTarget != null) require(Files.notExists(photoTarget, NOFOLLOW_LINKS)) { "Cannot replace $photoTarget" }
                if (movie != null && target != null) {
                    if (run != null) RenderJournal.moveAtomically(movie, target) else Files.move(movie, target)
                }
                // A plain move never replaces: it fails if the folder appeared meanwhile.
                if (photoTarget != null) Files.move(photoPartial!!, photoTarget)
                if (run != null) Files.deleteIfExists(run.resolve(RenderJournal.FILE))
                emit(RenderEvent.Complete(if (save.video) output else null, photosDir))
            } else {
                emit(RenderEvent.Incomplete(movie, missing, photosDir?.resolveSibling(photoName + PARTIAL)?.takeIf { Files.isDirectory(photoPartial!!, NOFOLLOW_LINKS) }))
            }
        } finally {
            used?.let { finish(it) }
            lock?.close()
        }
    }.catch { error ->
        if (error is CancellationException || error !is Exception) throw error
        emit(RenderEvent.Failed(error.message ?: error.javaClass.simpleName))
    }

    /**
     * Runs [work] in a child coroutine with an [EncodeProgress] in its context and turns the counts it reports (from
     * another thread) into events from this flow's own coroutine. Counts go through a conflated channel, so the
     * newest one wins; at most a few events a second are sent, a count never goes down, and the last one is always
     * sent. [maxCount] is the most frames [work] can have written. With [checkingAtEnd] the row says "checking"
     * when that count is reached (the output is then still being checked) and is never shown as full before
     * the caller's own final count: the reported count stays one below the total.
     */
    private suspend fun <T> FlowCollector<RenderEvent>.counting(
        stage: RenderStage,
        offset: Int,
        total: Int,
        maxCount: Int,
        checkingAtEnd: Boolean,
        element: (onCount: (Int) -> Unit) -> CoroutineContext.Element = { EncodeProgress(it) },
        work: suspend () -> T,
    ): T = coroutineScope {
        val latest = Channel<Int>(Channel.CONFLATED)
        val child = async(element { latest.trySend(it) }, CoroutineStart.UNDISPATCHED) {
            try {
                work()
            } finally {
                latest.close()
            }
        }
        var sent = offset
        var pending = 0
        var sentAt = 0L
        var checking = false
        val ceiling = if (checkingAtEnd) maxCount - 1 else maxCount
        suspend fun send() {
            val count = offset + pending.coerceAtMost(ceiling)
            if (count > sent) {
                sent = count
                sentAt = System.nanoTime()
                emit(RenderEvent.StageProgress(stage, count, total))
            }
        }
        for (n in latest) {
            pending = maxOf(pending, n)
            if (checkingAtEnd && n >= maxCount && !checking) {
                send()
                checking = true
                emit(RenderEvent.StageChecking(stage))
            } else if (System.nanoTime() - sentAt >= MIN_EVENT_GAP) {
                send()
            }
        }
        val result = child.await()
        send()
        result
    }

    private suspend fun fingerprint(engine: RawEngine, plan: ChunkPlan, rate: FrameRate, target: Path?, photoTarget: Path?): RenderFingerprint {
        val maker = engine.finalsMaker()
        val version = lockedVersion ?: when (val d = maker.detection) {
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
        // A video-only render keeps the text it always had, so journals from before photos could be saved still continue.
        val exportText = (if (save.video) "rate=${rate.numerator}/${rate.denominator} " else "") +
            "bits=${if (format == PhotoFormat.JPEG) "jpeg" else format.bitsPerSample} " +
            (if (save.video) "profile=${export.profile} " else "") +
            (if (save.video) export.width?.let { "width=$it " } ?: "" else "") +
            (if (save.video && export.hevc) "master=${VideoProfile.PRORES_4444} " else "") +
            "chunk=${plan.chunkSize}" +
            (if (save.video) " output=$target" else "") +
            (if (save != SaveMode.VIDEO) " save=${save.cliName} photos=$photoTarget" else "") +
            (if (engine.finalsRevision != 1) " pictures=${engine.finalsRevision}" else "")
        fun h(text: CharSequence) = RenderJournal.sha256(text.toString().toByteArray(Charsets.UTF_8))
        return RenderFingerprint(maker.id, version, h(settings), h(sources), h(exportText))
    }

    /**
     * The journal's chunks, in order, up to the first whose segment or photos are missing, changed or not the recorded
     * size. A photo counts only if it is in the unfinished photo folder with the recorded size and checksum.
     */
    private fun verifiedPrefix(run: Path, journal: RenderJournal, photoFolder: Path?): List<JournalChunk> {
        val good = mutableListOf<JournalChunk>()
        for (c in journal.chunks) {
            if (c.file != null) {
                val file = run.resolve(c.file)
                val ok = c.file == file.fileName.toString() && Files.isRegularFile(file, NOFOLLOW_LINKS) &&
                    Files.size(file) == c.bytes && RenderJournal.sha256(file) == c.sha256
                if (!ok) break
            }
            if (photoFolder != null && c.frames > 0) {
                val ok = c.photos.size == c.frames && c.photos.all { p ->
                    val file = photoFolder.resolve(p.name)
                    p.name == file.fileName.toString() && Files.isRegularFile(file, NOFOLLOW_LINKS) &&
                        Files.size(file) == p.bytes && RenderJournal.sha256(file) == p.sha256
                }
                if (!ok) break
            }
            good.add(c)
        }
        return good
    }

    /** Removes the photos this render made that its journal does not vouch for: leftovers of a chunk that was not finished. */
    private fun cleanPhotos(folder: Path, name: String, keep: Set<String>) {
        if (!Files.isDirectory(folder, NOFOLLOW_LINKS)) return
        val ours = PhotoFiles.pattern(name, format.extension)
        Files.newDirectoryStream(folder).use { it.toList() }.forEach {
            val fileName = it.fileName.toString()
            if (fileName !in keep && ours.matches(fileName) && Files.isRegularFile(it, NOFOLLOW_LINKS)) Files.delete(it)
        }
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
        val maker = engine.finalsMaker()
        val now = when (val d = maker.detection) {
            is Detection.Installed -> d.version
            Detection.NotInstalled -> "not installed"
            is Detection.Broken -> "not working (${d.reason})"
        }
        check(now == locked) {
            "The ${maker.id} engine changed from version $locked to $now during the render. " +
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

    /** The finals are made or given up: lets the engine close its program, also when the render was cancelled. */
    private suspend fun finish(engine: RawEngine) = withContext(NonCancellable) {
        try {
            engine.finishFinals()
        } catch (_: Exception) {
            // It should not throw; if it does, the frames are made all the same.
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
        } catch (e: EngineStoppedException) {
            throw e // it would stop again for every frame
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

    private companion object {
        /** The photo folder is built under this name beside its target, and renamed when the export is complete. */
        const val PARTIAL = ".unfinished"

        /** Progress events are sent at most this often (a few a second); the last one is always sent. */
        const val MIN_EVENT_GAP = 250_000_000L
    }
}
