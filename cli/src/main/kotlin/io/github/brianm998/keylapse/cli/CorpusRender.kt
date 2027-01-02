package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.corpus.run.CaseRenderer
import io.github.brianm998.keylapse.corpus.run.EngineAvailability
import io.github.brianm998.keylapse.corpus.run.RenderJob
import io.github.brianm998.keylapse.corpus.run.RenderReport
import io.github.brianm998.keylapse.corpus.run.VideoInspector
import io.github.brianm998.keylapse.engine.Detection
import io.github.brianm998.keylapse.engine.PhotoFormat
import io.github.brianm998.keylapse.process.JobLog
import io.github.brianm998.keylapse.render.SaveMode
import io.github.brianm998.keylapse.verify.EngineChoice
import io.github.brianm998.keylapse.verify.EngineKind
import io.github.brianm998.keylapse.verify.EngineSelection
import io.github.brianm998.keylapse.verify.VerificationStore
import io.github.brianm998.keylapse.video.FrameRate
import io.github.brianm998.keylapse.video.Prober
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/** What `corpus run` needs to render and to look at a video. */
class CorpusRenderSide(val renderer: CaseRenderer, val inspector: VideoInspector?)

/**
 * The wiring a corpus run uses. Without [photoshop] Photoshop is hidden from the engine choice, so the Adobe engine
 * is DNG Converter's 8-bit route and Photoshop is never started: neither the availability check nor the render can reach it.
 */
internal fun corpusWiring(wiring: Wiring, photoshop: Boolean): Wiring {
    val set = wiring.engines ?: return wiring
    if (photoshop) return wiring
    val masked = EngineSet(
        facts = { store -> set.facts(store).let { it.copy(photoshopInstalled = false, photoshopWorking = false, lightroomInstalled = false) } },
        engineFor = set.engineFor,
    )
    return Wiring(
        engineFor = wiring.engineFor, encoder = wiring.encoder, metadata = wiring.metadata,
        verificationFolder = wiring.verificationFolder, defaultWorkBase = wiring.defaultWorkBase, disk = wiring.disk,
        verifier = wiring.verifier, engines = masked, ffprobe = wiring.ffprobe, environment = wiring.environment,
    )
}

/** Renders a corpus case with the real [RenderRunner], the same code `keylapse render` runs. */
class RenderRunnerCaseRenderer(wiring: Wiring, photoshop: Boolean = false) : CaseRenderer {
    private val wiring = corpusWiring(wiring, photoshop)

    override fun availability(engineId: String): EngineAvailability {
        val scratch = Files.createTempDirectory("keylapse-corpus-engine-")
        try {
            val set = wiring.engines
            val (engine, bits, label) = if (set == null) {
                Triple(wiring.engineFor(scratch), 16, null)
            } else {
                val kind = EngineKind.parse(engineId) ?: return EngineAvailability.Missing("it is not an engine this build knows")
                val store = VerificationStore(wiring.verificationFolder)
                when (val s = EngineChoice.select(set.facts(store), kind)) {
                    is EngineSelection.Refused -> return EngineAvailability.Missing(s.reason)
                    is EngineSelection.Chosen -> Triple(set.engineFor(s.option, scratch), s.option.finalBits, s.option.label)
                }
            }
            if (set == null && engine.id != engineId) return EngineAvailability.Missing("this build has only the ${engine.id} engine")
            val version = when (val d = runBlocking { engine.detect() }) {
                is Detection.Installed -> d.version
                Detection.NotInstalled -> return EngineAvailability.Missing("it is not installed")
                is Detection.Broken -> return EngineAvailability.Missing("it does not work: ${d.reason}")
            }
            val finalBits = if (bits == 8 || PhotoFormat.TIFF16 !in engine.supportedFormats()) 8 else 16
            return EngineAvailability.Installed(version, finalBits, label)
        } catch (e: WiringException) {
            return EngineAvailability.Missing(e.message.orEmpty())
        } finally {
            removeTree(scratch)
        }
    }

    override fun render(job: RenderJob): RenderReport {
        val log = ArrayList<String>()
        val notes = ArrayList<String>()
        val settings = job.settings
        if (settings.deflicker.offsets.isEmpty()) notes += "no deflicker correction is recorded for this engine"
        val request = RenderRequest(
            folder = job.framesDir,
            out = job.videoFile,
            frames = FrameRangeText(job.case.start, job.case.end),
            rate = FrameRate(settings.export.fps.coerceAtLeast(1)),
            keyframes = keyframeArguments(job, notes),
            workBase = job.workDir,
            engine = EngineKind.parse(settings.engine.id),
            restart = true,
            recordedDeflicker = settings.deflicker,
            save =if (job.videoFile != null) SaveMode.BOTH else SaveMode.PHOTOS,
            photosDir = job.photosDir,
        )
        val exit = runBlocking { RenderRunner({ wiring }, { log += it }, { log += it }).run(request) }
        return RenderReport(exit, log, notes)
    }

    /**
     * The settings of the whole sequence as `--keyframe` values, by control name. A base value that no keyframe overrides becomes a
     * constant at the first and last frame of the sequence, which resolves to the same value at every frame.
     */
    private fun keyframeArguments(job: RenderJob, notes: MutableList<String>): List<KeyframeArgument> {
        val perFrame = sortedMapOf<Int, MutableMap<String, Double>>()
        fun put(frame: Int, control: String, value: SettingValue) {
            if (value is SettingValue.Numeric) perFrame.getOrPut(frame) { linkedMapOf() }[control] = value.value
            else notes += "the text setting $control is not passed to the render"
        }
        val settings = job.settings
        for ((id, list) in settings.keyframes.byControl) for (k in list.frames) put(k.frame, id, k.value)
        for ((id, value) in settings.base.values) {
            if (id !in settings.keyframes.byControl) {
                put(1, id, value)
                put(job.sequence.frames.size, id, value)
            }
        }
        return perFrame.map { (frame, values) -> KeyframeArgument(frame, values) }
    }

    @OptIn(ExperimentalPathApi::class)
    private fun removeTree(dir: java.nio.file.Path) {
        try {
            dir.deleteRecursively()
        } catch (_: java.io.IOException) {
        }
    }
}

/** The real engines, ffmpeg and ffprobe. [photoshop] only when the owner asked for it. */
fun realCorpusRenderSide(photoshop: Boolean): CorpusRenderSide {
    val wiring = realWiring()
    val inspector = wiring.ffprobe?.let { ffprobe ->
        VideoInspector { file ->
            val log = Files.createTempFile("keylapse-corpus-probe-", ".log")
            try {
                JobLog(log).use { runBlocking { Prober(ffprobe).probe(file, countFrames = true, log = it) } }
            } finally {
                Files.deleteIfExists(log)
            }
        }
    }
    return CorpusRenderSide(RenderRunnerCaseRenderer(wiring, photoshop), inspector)
}

/** True when this looks like a run nobody is watching: CI, or a MASON pipeline. Photoshop is never started then. */
fun isAutomatedRun(env: Map<String, String> = System.getenv()): Boolean =
    env["CI"]?.isNotBlank() == true || env.keys.any { it.startsWith("MASON") }
