package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.engine.AdobeProgram
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.HostSystem
import io.github.brianm998.keylapse.engine.PhotoFormat
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.engine.adobe.AdobeApps
import io.github.brianm998.keylapse.engine.adobe.AdobeEngine
import io.github.brianm998.keylapse.engine.adobe.AdobeLookupResult
import io.github.brianm998.keylapse.engine.adobe.PhotoshopFinals
import io.github.brianm998.keylapse.engine.adobe.lightroom.LightroomApp
import io.github.brianm998.keylapse.engine.adobe.lightroom.LightroomFinals
import io.github.brianm998.keylapse.engine.adobe.lightroom.LightroomPlaces
import io.github.brianm998.keylapse.engine.adobe.lightroom.LightroomSession
import io.github.brianm998.keylapse.engine.adobe.lightroom.MacLightroom
import kotlinx.coroutines.flow.Flow
import io.github.brianm998.keylapse.platform.OperatingSystem
import io.github.brianm998.keylapse.verify.EngineFacts
import io.github.brianm998.keylapse.verify.EngineKind
import io.github.brianm998.keylapse.verify.EngineOption
import io.github.brianm998.keylapse.verify.FinalsProgram
import io.github.brianm998.keylapse.engine.rawtherapee.RawTherapeeEngine
import io.github.brianm998.keylapse.metadata.ExifToolReader
import io.github.brianm998.keylapse.metadata.MetadataSource
import io.github.brianm998.keylapse.platform.Platform
import io.github.brianm998.keylapse.platform.Tool
import io.github.brianm998.keylapse.platform.discoverTools
import io.github.brianm998.keylapse.platform.ToolResult
import io.github.brianm998.keylapse.render.DiskSpace
import io.github.brianm998.keylapse.render.ProResEncoder
import io.github.brianm998.keylapse.render.RenderEncoder
import io.github.brianm998.keylapse.verify.EngineVerifier
import io.github.brianm998.keylapse.verify.VerificationStore
import io.github.brianm998.keylapse.video.ExpectedVideo
import io.github.brianm998.keylapse.video.ImageSequence
import io.github.brianm998.keylapse.video.Segment
import io.github.brianm998.keylapse.video.VideoOutcome
import java.nio.file.Path

/** A tool or setting the render needs is not available. Shown as it is, with exit code 1. */
class WiringException(message: String) : Exception(message)

/**
 * The parts a render is built from. This is the only place that knows which engine, encoder and
 * metadata reader are used; tests build their own with a fake engine and encoder. There is no
 * dependency-injection library: it is a plain class and [realWiring] fills it in by hand.
 */
class Wiring(
    /** Makes an engine that writes its finals into the given new folder. */
    val engineFor: (Path) -> RawEngine,
    val encoder: RenderEncoder,
    val metadata: (workDir: Path) -> MetadataSource,
    /** Where checked engine versions are remembered. */
    val verificationFolder: Path,
    /** Where the working folder goes unless the user chose one. */
    val defaultWorkBase: Path,
    val disk: DiskSpace = DiskSpace.SYSTEM,
    val verifier: (VerificationStore) -> EngineVerifier = { EngineVerifier(it) },
    /** The engines to choose between. Null means [engineFor] is the only engine and no choice is made. */
    val engines: EngineSet? = null,
    /** The ffprobe to read a finished video with, when there is one. */
    val ffprobe: String? = null,
    /** Tells an automated run, in which Lightroom is never started. */
    val environment: Map<String, String> = System.getenv(),
)

/** What the machine has, and how to build the engine a chosen option stands for. */
class EngineSet(
    /** Detection and stored results, as facts for [io.github.brianm998.keylapse.verify.EngineChoice]. */
    val facts: (VerificationStore) -> EngineFacts,
    /** Makes the engine for [option] writing its finals into the given new folder. */
    val engineFor: (EngineOption, Path) -> RawEngine,
    /** Runs a whole command, in which engines may be finished several times, and puts other programs back after it. */
    val asOneRun: suspend (suspend () -> Int) -> Int = { it() },
)

/** Stands in for the encoder when FFmpeg is not installed: photos can still be saved, a video cannot. */
class MissingEncoder(val reason: String) : RenderEncoder {
    override suspend fun encode(images: ImageSequence, expected: ExpectedVideo, target: Path, sourceFormats: Set<String>) = VideoOutcome.Failed(reason)
    override suspend fun join(segments: List<Segment>, expected: ExpectedVideo, target: Path) = VideoOutcome.Failed(reason)
}

/** The Adobe engine on its explicit 8-bit route: finals are 8-bit TIFFs, labelled "8-bit final". */
internal class EightBitFinalEngine(private val adobe: AdobeEngine) : RawEngine by adobe {
    // Callers that ask for the default (16-bit) get 8-bit TIFFs; this route never produces 16-bit.
    override suspend fun renderFinals(jobs: List<FrameJob>, format: PhotoFormat): Flow<FrameResult> =
        adobe.renderFinals(jobs, if (format.bitsPerSample == 16) PhotoFormat.TIFF8 else format)
}

internal fun hostOf(os: OperatingSystem) = when (os) {
    OperatingSystem.MACOS -> HostSystem.MACOS
    OperatingSystem.LINUX -> HostSystem.LINUX
    OperatingSystem.WINDOWS -> HostSystem.WINDOWS
}

/**
 * Finds ExifTool, which every render needs, FFmpeg, which only a video needs, and RawTherapee and the Adobe programs, of which at least one is
 * needed. Throws [WiringException] naming what is missing. [lightroomApp] may wrap Lightroom, to watch it.
 */
fun realWiring(lightroomApp: (LightroomApp) -> LightroomApp = { it }): Wiring {
    val platform = Platform.current()
    val results = platform.discoverTools(cliResources())

    fun find(tool: Tool): Path? = when (val r = results.firstOrNull { it.tool == tool }) {
        is ToolResult.Found -> r.path
        is ToolResult.Broken -> throw WiringException("${tool.id} at ${r.path} does not work: ${r.reason}. Run 'keylapse doctor'.")
        else -> null
    }

    fun path(tool: Tool): Path = find(tool) ?: throw WiringException("${tool.id} was not found. Run 'keylapse doctor' for what to install.")

    val rawTherapee = find(Tool.RAWTHERAPEE)
    val exiftool = path(Tool.EXIFTOOL)
    // Only a video needs FFmpeg: saving just the photos works without it, so a missing one is reported when a video is asked for.
    val ffmpeg = find(Tool.FFMPEG)
    val ffprobe = find(Tool.FFPROBE)
    val adobe = AdobeApps.findAll(platform.apps)
    fun install(program: AdobeProgram) = (adobe.firstOrNull { it.program == program } as? AdobeLookupResult.Found)?.selected
    val dng = install(AdobeProgram.DNG_CONVERTER)
    val photoshop = install(AdobeProgram.PHOTOSHOP)
    val lightroom = install(AdobeProgram.LIGHTROOM)
    // One for the whole command, so that the check and the render open the user's catalog again only once.
    val lightroomSession = lightroom?.let {
        val dirs = platform.appDirs
        val places = LightroomPlaces.mac(Path.of(System.getProperty("user.home")), dirs.cacheDir, dirs.dataDir)
        LightroomSession(places, lightroomApp(MacLightroom(it.app, places.work.resolve("logs"))), notifyUser = ::println)
    }
    val host = hostOf(platform.os)

    val engines = EngineSet(
        facts = { store ->
            EngineFacts(
                host = host,
                rawTherapeeInstalled = rawTherapee != null,
                dngConverterInstalled = dng != null,
                photoshopInstalled = photoshop != null,
                // Working means a stored check passed for this Photoshop version on this machine.
                photoshopWorking = photoshop != null && store.lookup("adobe", photoshop.version)?.passed == true,
                lightroomInstalled = lightroom != null,
            )
        },
        engineFor = { option, dir ->
            when (option.engine) {
                EngineKind.RAWTHERAPEE -> RawTherapeeEngine(workDir = dir, executable = checkNotNull(rawTherapee))
                EngineKind.ADOBE -> {
                    val engine = AdobeEngine(
                        install = dng, workDir = dir, exiftool = listOf(exiftool.toString()), platform = platform,
                        photoshop = if (option.isEightBitFinal || option.finalsProgram != FinalsProgram.PHOTOSHOP) null else photoshop?.let { PhotoshopFinals(it, notifyUser = ::println) },
                        lightroom = if (option.finalsProgram == FinalsProgram.LIGHTROOM) LightroomFinals(checkNotNull(lightroom), checkNotNull(lightroomSession)) else null,
                    )
                    if (option.isEightBitFinal) EightBitFinalEngine(engine) else engine
                }
            }
        },
        asOneRun = { work -> lightroomSession?.openUserCatalogOnce(work) ?: work() },
    )
    return Wiring(
        engineFor = { dir ->
            RawTherapeeEngine(workDir = dir, executable = rawTherapee ?: throw WiringException("rawtherapee was not found. Run 'keylapse doctor' for what to install."))
        },
        encoder = if (ffmpeg != null && ffprobe != null) ProResEncoder(ffmpeg.toString(), ffprobe.toString())
        else MissingEncoder("ffmpeg and ffprobe were not found, so no video can be made. Run 'keylapse doctor' for what to install, or save only the photos with --save photos."),
        metadata = { dir -> ExifToolReader(dir, exiftool.toString()) },
        verificationFolder = platform.appDirs.dataDir.resolve("verification"),
        defaultWorkBase = platform.appDirs.cacheDir,
        engines = engines,
        ffprobe = ffprobe?.toString(),
    )
}
