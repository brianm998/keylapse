package io.github.brianm998.keylapse.corpus.run

import io.github.brianm998.keylapse.core.corpus.CorpusCase
import io.github.brianm998.keylapse.corpus.CorpusSequence
import io.github.brianm998.keylapse.corpus.EngineSettings
import io.github.brianm998.keylapse.platform.DiskSpace
import io.github.brianm998.keylapse.video.ExpectedVideo
import io.github.brianm998.keylapse.video.FrameRate
import io.github.brianm998.keylapse.video.VideoProfile
import io.github.brianm998.keylapse.corpus.timing.RunTimes
import io.github.brianm998.keylapse.corpus.timing.TimeCheck
import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/**
 * Runs corpus cases through a [CaseRenderer] and checks what comes out. The corpus is only read: every output goes under
 * the `outputRoot` given to [run]. A pass deletes its output; a failure keeps the log, the problems and one image.
 */
class CorpusRunner(
    private val renderer: CaseRenderer,
    private val framesDir: (CorpusSequence) -> Path,
    private val inspector: VideoInspector? = null,
    private val disk: DiskSpace = object : DiskSpace { override fun freeBytes(path: Path): Long? = null },
    private val nanoTime: () -> Long = System::nanoTime,
    /** Kept free besides what a run needs. */
    private val margin: Long = 256L * 1024 * 1024,
    /** Expected run times: a time outside the range is a note and a warning, and a limit stops a run. Null: no timing. */
    private val timing: RunTimes? = null,
) {
    fun run(cases: List<Pair<CorpusSequence, CorpusCase>>, options: RunOptions, outputRoot: Path): RunReport {
        val results = ArrayList<CaseResult>()
        val warnings = ArrayList<String>()
        val kept = ArrayList<Path>()
        if (cases.isEmpty()) {
            warnings += "No corpus cases on this machine, so nothing was run."
            results += CaseResult(SUITE, "corpus", Status.SKIPPED, 0.0, "no corpus cases on this machine")
            return RunReport(results, warnings, kept)
        }
        var chosen = cases.filter { (s, c) ->
            (options.size == null || s.sizeClass == options.size) &&
                (options.selectors.isEmpty() || options.selectors.any { it.matches(s, c) })
        }
        if (options.group != null) {
            chosen = chosen.filter { (s, c) -> groupOf(s, c) == options.group }
            if (options.group == TimeGroup.LONG && options.night != null) {
                val tonight = NightlyRotation.pick(chosen.map { (s, c) -> caseId(s, c) }, options.night)
                chosen = chosen.filter { (s, c) -> caseId(s, c) == tonight }
            }
        }
        if (chosen.isEmpty()) {
            warnings += "No active case matches what was asked for, so nothing was run."
            results += CaseResult(SUITE, "corpus", Status.SKIPPED, 0.0, "no active case matches the selection")
            return RunReport(results, warnings, kept)
        }
        var counter = 0
        for ((sequence, case) in chosen) {
            val caseName = "case ${case.start}-${case.end}"
            val settings = sequence.engines.filter { options.engine == null || it.engine.id == options.engine }
            if (settings.isEmpty()) {
                warnings += "${sequence.label} $caseName was not run: it has no settings for ${options.engine}."
                results += CaseResult(sequence.label, "$caseName [${options.engine}]", Status.SKIPPED, 0.0, "the sequence has no settings for engine ${options.engine}")
                continue
            }
            var ran = 0
            for (s in settings) {
                val name = "$caseName [${s.engine.id}]"
                when (val availability = renderer.availability(s.engine.id)) {
                    is EngineAvailability.Missing ->
                        results += CaseResult(sequence.label, name, Status.SKIPPED, 0.0, "engine ${s.engine.id} is not available: ${availability.reason}")
                    is EngineAvailability.Installed -> {
                        ran++
                        val folder = outputRoot.resolve("run-${++counter}")
                        results += runOne(sequence, case, s, availability, options, folder, kept)
                    }
                }
            }
            if (ran == 0) {
                warnings += "WARNING: ${sequence.label} $caseName was not run: no engine with settings for it is installed here."
                results += CaseResult(sequence.label, "$caseName [no engine]", Status.SKIPPED, 0.0, "no engine with settings for this case is installed here")
            }
        }
        return RunReport(results, warnings, kept)
    }

    private fun caseId(s: CorpusSequence, c: CorpusCase) = "${s.id}:${c.start}-${c.end}"

    private fun groupOf(s: CorpusSequence, c: CorpusCase): TimeGroup {
        val frames = c.end - c.start + 1
        val mp = s.width.toDouble() * s.height / 1e6
        return timing?.caseGroup(s.id, c.start, c.end, frames, mp) ?: TimeGroups.classify(emptyList(), frames, mp)
    }

    private fun runOne(
        sequence: CorpusSequence,
        case: CorpusCase,
        settings: EngineSettings,
        engine: EngineAvailability.Installed,
        options: RunOptions,
        folder: Path,
        kept: MutableList<Path>,
    ): CaseResult {
        val started = nanoTime()
        val suite = sequence.label
        val name = "case ${case.start}-${case.end} [${settings.engine.id}]"
        fun elapsed() = (nanoTime() - started) / 1e9
        val notes = ArrayList<String>()
        engine.label?.let { notes += "engine route: $it" }
        if (engine.version != settings.engine.version) {
            notes += "installed ${settings.engine.id} version ${engine.version} differs from the recorded ${settings.engine.version}; run anyway"
        }

        val frames = case.end - case.start + 1
        val perFrame = sequence.width.toLong() * sequence.height * 3 * (engine.finalBits / 8)
        val needed = perFrame * frames * (if (options.video) 2 else 1) + margin
        val free = try {
            disk.freeBytes(folder.toAbsolutePath().parent ?: folder.toAbsolutePath())
        } catch (_: IOException) {
            null
        }
        if (free != null && free < needed) {
            return CaseResult(suite, name, Status.SKIPPED, elapsed(), "not enough free disk space: needs about ${needed / (1024 * 1024)} MB, has ${free / (1024 * 1024)} MB", notes)
        }

        val key = timing?.key(sequence.id, case.start, case.end, settings.engine.id, engine.version)
        val expectation = key?.let { timing!!.expectation(it, frames, sequence.width.toDouble() * sequence.height / 1e6) }
        val problems = ArrayList<String>()
        val log = ArrayList<String>()
        val photos = folder.resolve("photos")
        val video = folder.resolve("video.mov").takeIf { options.video }
        try {
            Files.createDirectories(folder.resolve("work"))
            val job = RenderJob(sequence, case, settings, framesDir(sequence), photos, video, folder.resolve("work"), engine.finalBits, expectation?.limitSeconds)
            val report = renderWithin(job)
            log += report.log
            notes += report.notes
            if (report.exitCode != 0) problems += "the render ended with exit code ${report.exitCode}"
            // Whatever the exit code said, look at what is there.
            problems += OutputChecker.images(photos, case.start..case.end, sequence.width, sequence.height, engine.finalBits)
            if (options.video) problems += checkVideo(video, sequence, settings, frames)
        } catch (e: Exception) {
            problems += "the render stopped with ${e.javaClass.simpleName}"
            log += "exception: ${e.javaClass.name}: ${e.message}"
        }

        if (problems.isEmpty()) {
            val seconds = elapsed()
            if (key != null && expectation != null) {
                // Slow but correct is a pass with a warning. Only passes are recorded.
                TimeCheck.warning("$suite $name", expectation, seconds)?.let { notes += it }
                timing!!.record(key, seconds)
            }
            deleteTree(folder)
            return CaseResult(suite, name, Status.PASSED, seconds, null, notes)
        }
        keepForInspection(folder, photos, log, problems)
        kept.add(folder)
        return CaseResult(suite, name, Status.FAILED, elapsed(), problems.joinToString("; "), notes)
    }

    /** Renders; with a time limit the render is stopped when it runs past it. */
    private fun renderWithin(job: RenderJob): RenderReport {
        val limit = job.timeLimitSeconds ?: return renderer.render(job)
        val pool = Executors.newSingleThreadExecutor { r -> Thread(r, "corpus-render").also { it.isDaemon = true } }
        val future = pool.submit<RenderReport> { renderer.render(job) }
        try {
            return future.get((limit * 1000).toLong().coerceAtLeast(1), TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            future.cancel(true)
            throw IllegalStateException("the render ran past its time limit of ${TimeCheck.format(limit)}")
        } catch (e: ExecutionException) {
            throw e.cause as? Exception ?: e
        } finally {
            pool.shutdownNow()
        }
    }

    private fun checkVideo(video: Path?, sequence: CorpusSequence, settings: EngineSettings, frames: Int): List<String> {
        val fps = settings.export.fps.coerceAtLeast(1)
        val expected = ExpectedVideo(VideoProfile.PRORES_422_HQ, sequence.width, sequence.height, FrameRate(fps), frames)
        val info = if (video != null && Files.isRegularFile(video, NOFOLLOW_LINKS)) inspector?.inspect(video) else null
        if (inspector == null && video != null && Files.isRegularFile(video, NOFOLLOW_LINKS)) return listOf("no way to read a video was given, so it was not checked")
        return OutputChecker.video(video, info, expected)
    }

    /** Leaves the log, the problems and the first image; the rest of the output is deleted. */
    private fun keepForInspection(folder: Path, photos: Path, log: List<String>, problems: List<String>) {
        try {
            Files.writeString(folder.resolve("render.log"), log.joinToString("\n"))
            Files.writeString(folder.resolve("problems.txt"), problems.joinToString("\n"))
            deleteTree(folder.resolve("work"))
            folder.resolve("video.mov").let { Files.deleteIfExists(it) }
            if (Files.isDirectory(photos, NOFOLLOW_LINKS)) {
                val files = Files.newDirectoryStream(photos).use { s -> s.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.sortedBy { it.fileName.toString() } }
                files.drop(1).forEach { Files.deleteIfExists(it) }
            }
        } catch (_: IOException) {
            // Keeping the evidence is best effort; the failure itself is already in the result.
        }
    }

    @OptIn(ExperimentalPathApi::class)
    private fun deleteTree(dir: Path) {
        try {
            if (Files.exists(dir, NOFOLLOW_LINKS)) dir.deleteRecursively()
        } catch (_: IOException) {
        }
    }

    companion object {
        const val SUITE = "keylapse.corpus"
    }
}
