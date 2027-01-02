package io.github.brianm998.keylapse.app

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
import io.github.brianm998.keylapse.engine.adobe.lightroom.LightroomFinals
import io.github.brianm998.keylapse.engine.adobe.lightroom.LightroomPlaces
import io.github.brianm998.keylapse.engine.adobe.lightroom.LightroomSession
import io.github.brianm998.keylapse.engine.adobe.lightroom.MacLightroom
import io.github.brianm998.keylapse.engine.rawtherapee.RawTherapeeEngine
import io.github.brianm998.keylapse.metadata.ExifToolReader
import io.github.brianm998.keylapse.metadata.MetadataSource
import io.github.brianm998.keylapse.render.DiskSpace
import io.github.brianm998.keylapse.render.ProResEncoder
import io.github.brianm998.keylapse.render.proxy.ProxyConverter
import io.github.brianm998.keylapse.render.RenderEncoder
import io.github.brianm998.keylapse.video.ExpectedVideo
import io.github.brianm998.keylapse.video.ImageSequence
import io.github.brianm998.keylapse.video.Segment
import io.github.brianm998.keylapse.video.VideoOutcome
import io.github.brianm998.keylapse.platform.OperatingSystem
import io.github.brianm998.keylapse.platform.Platform
import io.github.brianm998.keylapse.platform.Tool
import io.github.brianm998.keylapse.platform.Volumes
import io.github.brianm998.keylapse.platform.discoverTools
import io.github.brianm998.keylapse.platform.ToolResult
import io.github.brianm998.keylapse.verify.EngineFacts
import io.github.brianm998.keylapse.verify.EngineKind
import io.github.brianm998.keylapse.verify.EngineOption
import io.github.brianm998.keylapse.verify.EngineVerifier
import io.github.brianm998.keylapse.verify.FinalsProgram
import io.github.brianm998.keylapse.verify.VerificationStore
import io.github.brianm998.keylapse.verify.isAutomatedRun
import kotlinx.coroutines.flow.Flow
import java.nio.file.Path

/** A program Keylapse needs that is missing or broken, in words for the user. */
data class ToolProblem(val tool: String, val why: String, val whereToGet: String)

/** A needed program is not there. The message is meant for the user. */
class MissingToolException(message: String) : Exception(message)

/**
 * The parts the app is built from: the one place that knows which engines and metadata reader exist, as
 * `keylapse` has its own in the command line. Tests build their own with a fake engine and invented metadata.
 */
class Wiring(
    /** Makes the metadata reader for a working folder. Throws [MissingToolException] when ExifTool is not there. */
    val metadata: (workDir: Path) -> MetadataSource,
    /** What the machine has, given the stored check results. */
    val facts: (VerificationStore) -> EngineFacts,
    /** Makes the engine for an option; its output goes into the given folder. */
    val engineFor: (EngineOption, Path) -> RawEngine,
    /** Where checked engine versions are remembered. */
    val verificationFolder: Path,
    /** Where the working folders of sequences go; always outside the source folders. */
    val workBase: Path,
    /** The list of recently opened projects. */
    val recentFile: Path,
    /** Where project files (the user's edits) go. Not in the cache, which the system or the user may clear. */
    val projectBase: Path,
    val toolProblems: List<ToolProblem> = emptyList(),
    /** Where the card import dialog keeps its options (`import-options.json`). */
    val importOptionsFile: Path = workBase.resolve("import-options.json"),
    val verifier: (VerificationStore) -> EngineVerifier = { EngineVerifier(it) },
    /** Makes the videos. Without FFmpeg it is [NoEncoder], which fails every export with the reason. */
    val encoder: RenderEncoder = NoEncoder("FFmpeg was not found, so no video can be made."),
    val disk: DiskSpace = DiskSpace.SYSTEM,
    val tools: List<ToolResult> = emptyList(),
    /** The mounted volumes, to look for cards. */
    val volumes: Volumes = Volumes.None,
    /** Adobe DNG Converter as the proxy builder runs it; null means no proxies are built (see [proxyReason]). */
    val proxyConverter: ProxyConverter? = null,
    /** The one short reason there is no [proxyConverter], for the log. */
    val proxyReason: String = "Adobe DNG Converter was not found, so no proxies are built",
    /** Opens finished files from the export dialog. Tests pass a recording fake; the default opens nothing. */
    val opener: io.github.brianm998.keylapse.platform.FileOpener = io.github.brianm998.keylapse.platform.NoFileOpener,
    /** Lightroom Classic, when it is installed and can make finals. */
    val lightroom: LightroomHost? = null,
    /** Makes the reader of a camera's colour matrices (logs go into the given folder); null without ExifTool. Used by Re-create. */
    val cameraColourSource: (workDir: Path) -> io.github.brianm998.keylapse.metadata.CameraColourSource? = { null },
)

/** The encoder when FFmpeg is missing. Exporting says why instead of failing without a word. */
class NoEncoder(private val reason: String) : RenderEncoder {
    override suspend fun encode(images: ImageSequence, expected: ExpectedVideo, target: Path, sourceFormats: Set<String>) = VideoOutcome.Failed(reason)
    override suspend fun join(segments: List<Segment>, expected: ExpectedVideo, target: Path) = VideoOutcome.Failed(reason)
}

internal object ToolHelp {
    fun whereToGet(tool: Tool, os: OperatingSystem): String = when (tool) {
        Tool.RAWTHERAPEE -> when (os) {
            OperatingSystem.MACOS -> "download RawTherapee from https://rawtherapee.com/downloads/ (Apple silicon build)"
            OperatingSystem.LINUX -> "install the rawtherapee package (for example sudo apt install rawtherapee), or see https://rawtherapee.com/downloads/"
            OperatingSystem.WINDOWS -> "download RawTherapee from https://rawtherapee.com/downloads/"
        }
        Tool.EXIFTOOL -> when (os) {
            OperatingSystem.MACOS -> "brew install exiftool, or https://exiftool.org/"
            OperatingSystem.LINUX -> "install libimage-exiftool-perl (sudo apt install libimage-exiftool-perl), or https://exiftool.org/"
            OperatingSystem.WINDOWS -> "download the Windows executable from https://exiftool.org/"
        }
        Tool.FFMPEG, Tool.FFPROBE -> when (os) {
            OperatingSystem.MACOS -> "brew install ffmpeg (includes ffprobe), or https://ffmpeg.org/download.html"
            OperatingSystem.LINUX -> "install the ffmpeg package (sudo apt install ffmpeg), or https://ffmpeg.org/download.html"
            OperatingSystem.WINDOWS -> "download FFmpeg from https://ffmpeg.org/download.html and put ffmpeg.exe and ffprobe.exe on PATH"
        }
    }

    fun why(tool: Tool): String = when (tool) {
        Tool.RAWTHERAPEE -> "It develops the raw photos. Without it, and without Adobe DNG Converter, no engine is available."
        Tool.EXIFTOOL -> "It reads the capture time, camera and size of each photo, so a folder cannot be opened without it."
        Tool.FFMPEG -> "It makes the video, so exporting is not possible without it."
        Tool.FFPROBE -> "It checks the finished video, so exporting is not possible without it."
    }
}

/** The Adobe engine on its explicit 8-bit route: finals are 8-bit TIFFs, labelled "8-bit final". */
private class EightBitFinalEngine(private val adobe: AdobeEngine) : RawEngine by adobe {
    // This route has no 16-bit: a JPEG is made when asked for, anything else gives 8-bit TIFFs.
    override suspend fun renderFinals(jobs: List<FrameJob>, format: PhotoFormat): Flow<FrameResult> =
        adobe.renderFinals(jobs, if (format == PhotoFormat.JPEG) PhotoFormat.JPEG else PhotoFormat.TIFF8)
}

private fun hostOf(os: OperatingSystem) = when (os) {
    OperatingSystem.MACOS -> HostSystem.MACOS
    OperatingSystem.LINUX -> HostSystem.LINUX
    OperatingSystem.WINDOWS -> HostSystem.WINDOWS
}

/** Finds the tools on this machine. A missing tool does not stop the app: it is listed in [Wiring.toolProblems]. */
fun realWiring(): Wiring {
    val platform = Platform.current()
    val results = platform.discoverTools()
    val problems = ArrayList<ToolProblem>()

    fun find(tool: Tool): Path? = when (val r = results.firstOrNull { it.tool == tool }) {
        is ToolResult.Found -> r.path
        is ToolResult.Broken -> {
            problems += ToolProblem(tool.id, "${tool.id} at ${r.path} does not work: ${r.reason}. ${ToolHelp.why(tool)}", ToolHelp.whereToGet(tool, platform.os))
            null
        }
        else -> {
            problems += ToolProblem(tool.id, "${tool.id} was not found. ${ToolHelp.why(tool)}", ToolHelp.whereToGet(tool, platform.os))
            null
        }
    }

    val rawTherapee = find(Tool.RAWTHERAPEE)
    val exiftool = find(Tool.EXIFTOOL)
    val ffmpeg = find(Tool.FFMPEG)
    val ffprobe = find(Tool.FFPROBE)
    val adobe = AdobeApps.findAll(platform.apps)
    fun install(program: AdobeProgram) = (adobe.firstOrNull { it.program == program } as? AdobeLookupResult.Found)?.selected
    val dng = install(AdobeProgram.DNG_CONVERTER)
    val photoshop = install(AdobeProgram.PHOTOSHOP)
    // It appears on screen, so it is not even offered in a run nobody is watching.
    val lightroom = install(AdobeProgram.LIGHTROOM)?.takeUnless { isAutomatedRun() }
    val lightroomMessages = ProgramMessages()
    val lightroomSession = lightroom?.let {
        val dirs = platform.appDirs
        val places = LightroomPlaces.mac(Path.of(System.getProperty("user.home")), dirs.cacheDir, dirs.dataDir)
        LightroomSession(places, MacLightroom(it.app, places.work.resolve("logs")), notifyUser = { text -> if (text != LightroomSession.OPENING) lightroomMessages.tell(text) })
    }
    val host = hostOf(platform.os)
    val dngExecutable = dng?.app?.resolve("Contents")?.resolve("MacOS")?.resolve("Adobe DNG Converter")
        ?.takeIf { java.nio.file.Files.isRegularFile(it) }
    val (proxyConverter, proxyReason) = when {
        platform.os == OperatingSystem.LINUX -> null to "Proxies are not built on Linux, where Adobe DNG Converter does not run"
        dng == null || dngExecutable == null -> null to "Adobe DNG Converter was not found, so no proxies are built"
        else -> ProxyConverter(listOf(dngExecutable.toString()), dng.version, platform.cloner) to ""
    }

    return Wiring(
        proxyConverter = proxyConverter,
        proxyReason = proxyReason,
        lightroom = lightroomSession?.let { SessionHost(it, lightroomMessages) },
        tools = results,
        metadata = { dir ->
            ExifToolReader(
                dir,
                (exiftool ?: throw MissingToolException("ExifTool was not found. Get it: ${ToolHelp.whereToGet(Tool.EXIFTOOL, platform.os)}")).toString(),
            )
        },
        cameraColourSource = { dir -> exiftool?.let { io.github.brianm998.keylapse.metadata.CameraColourReader(dir, it.toString()) } },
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
                    // The engine's version comes from Photoshop when it is in use, also while Lightroom makes the finals.
                    val usesPhotoshop = (option.versionFrom ?: option.finalsProgram) == FinalsProgram.PHOTOSHOP
                    val engine = AdobeEngine(
                        install = dng, workDir = dir, exiftool = listOfNotNull(exiftool?.toString()), platform = platform,
                        photoshop = photoshop?.takeIf { usesPhotoshop }?.let { PhotoshopFinals(it, notifyUser = {}) },
                        lightroom = if (option.finalsProgram == FinalsProgram.LIGHTROOM) LightroomFinals(checkNotNull(lightroom), checkNotNull(lightroomSession)) else null,
                    )
                    if (option.isEightBitFinal) EightBitFinalEngine(engine) else engine
                }
            }
        },
        verificationFolder = platform.appDirs.dataDir.resolve("verification"),
        workBase = platform.appDirs.cacheDir,
        recentFile = platform.appDirs.dataDir.resolve("recent-projects.txt"),
        projectBase = platform.appDirs.dataDir.resolve("projects"),
        toolProblems = problems,
        volumes = platform.volumes,
        opener = platform.opener,
        importOptionsFile = platform.appDirs.dataDir.resolve("import-options.json"),
        encoder = if (ffmpeg != null && ffprobe != null) ProResEncoder(ffmpeg.toString(), ffprobe.toString())
        else NoEncoder("FFmpeg was not found, so no video can be made. ${ToolHelp.whereToGet(Tool.FFMPEG, platform.os)}"),
    )
}
