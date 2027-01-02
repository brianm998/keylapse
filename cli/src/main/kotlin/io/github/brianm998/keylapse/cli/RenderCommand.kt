package io.github.brianm998.keylapse.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking

/** `keylapse render <folder> --out <file.mov> ...` (or `--save photos --photos-dir <new folder>`): the command line of the whole pipeline. */
class RenderCommand(
    private val wiring: () -> Wiring = ::realWiring,
    private val print: (String) -> Unit = ::println,
    private val printError: (String) -> Unit = { System.err.println(it) },
) : CliktCommand(name = "render") {
    override fun help(context: Context) =
        "Render a folder of raw frames to a ProRes or HEVC video, with keyframed exposure, temperature and tint."

    override fun helpEpilog(context: Context) = """
        Frame numbers start at 1, in the order of capture time, then file name.
        Decimals use a dot. Exit codes: 0 done, 1 failed, 2 bad input, 3 incomplete (some frames missing), 130 cancelled.
    """.trimIndent()

    private val folder by argument(help = "Folder with the raw files. It is only read, never changed.")
    private val out by option("--out", help = "The .mov file to write. It must not exist and must be outside the source folder. Required when a video is saved.")
    private val save by option(
        "--save",
        help = "What to keep: video (default), photos (the developed photos only; needs no FFmpeg) or both. " +
            "Photos are full size, in the --photo-format, in the new folder given by --photos-dir.",
    ).default("video")
    private val photosDir by option(
        "--photos-dir",
        help = "A NEW folder for the developed photos, named <folder>_00001.tif and so on by frame number. It must not exist and must be outside the source folder. " +
            "It is built under a temporary name beside it and renamed when the export is complete. Required with --save photos or both.",
    )
    private val format by option("--format", help = "The VIDEO codec: prores-422-hq (default), prores-4444 or hevc (requires 10-bit libx265). The format of the developed photos is --photo-format.").default("prores-422-hq")
    private val photoFormat by option(
        "--photo-format",
        help = "The format of the developed PHOTOS between the engine and the video: tiff16 (default), tiff8 or jpeg. " +
            "Default tiff8 when the engine cannot make 16-bit (Adobe DNG Converter without Photoshop). 8-bit formats can show banding in skies. The video codec is --format.",
    )
    private val width by option("--width", help = "Even output width, e.g. 1920 or 3840. Height follows the aspect ratio.")
    private val frames by option("--frames", help = "Frames to render, such as 1-100 or 5. Default: all.")
    private val fps by option("--fps", help = "Frame rate, such as 24, 23.976 or 30000/1001.").default("24")
    private val keyframe by option(
        "--keyframe",
        help = "FRAME:control=value[,control=value], for example \"1:exposure=0,temperature=5200\". Controls: exposure, temperature, tint, and the engine's own proven ones (a name of the other engine is refused). Repeatable.",
    ).multiple()
    private val workDir by option("--work-dir", help = "Folder for working files. Default: the cache folder. Must be outside the source folder.")

    private val engine by option("--engine", help = "rawtherapee or adobe. Default: chosen from what is installed and checked on this machine.")

    private val finals by option(
        "--finals",
        help = "The program that makes the Adobe engine's finals: photoshop or lightroom. Lightroom Classic is new and still being tested: quit it first, " +
            "and leave it alone until the render has finished; your own catalog is opened again at the end. Default: chosen from what is installed and checked.",
    )

    private val deflicker by option("--deflicker", help = "Measure engine previews and correct exposure before finals.").flag()
    private val window by option("--deflicker-window", help = "Smoothing: auto (default, adapts to the sequence) or a window in frames.")
    private val area by option("--deflicker-area", help = "x,y,width,height in preview pixels from the top left (640 px long edge).")
    private val tolerance by option("--deflicker-tolerance", help = "Stop below this RMS error in EV (default 0.01).")

    private val restart by option("--restart", help = "Discard an interrupted render of this folder and start again. Default: continue it from the last finished chunk.").flag()

    override fun run() {
        val request = try {
            RenderRequest.parse(
                folder, out, frames, fps, keyframe, workDir, engine, restart,
                deflicker = deflicker, window = window, area = area, tolerance = tolerance,
                format = format, width = width, photoFormat = photoFormat, save = save, photosDir = photosDir, finals = finals,
            )
        } catch (e: InputError) {
            printError("Error: ${e.message}")
            throw ProgramResult(EXIT_USAGE)
        }
        val runner = RenderRunner(wiring, print, printError)
        val code = runStoppable { runner.run(request) }
        if (code != EXIT_OK) throw ProgramResult(code)
    }
}

/** Runs [work] so that Ctrl-C cancels it and waits until it has cleaned up. */
internal fun runStoppable(work: suspend () -> Int): Int = runBlocking {
    val job = async(Dispatchers.Default, start = CoroutineStart.LAZY) { work() }
    // Ctrl-C stops the JVM; the hook cancels the work and waits for it to clean up.
    val hook = Thread {
        job.cancel()
        runBlocking { job.join() }
    }
    Runtime.getRuntime().addShutdownHook(hook)
    try {
        job.start()
        job.awaitRenderExit()
    } finally {
        try {
            Runtime.getRuntime().removeShutdownHook(hook)
        } catch (_: IllegalStateException) {
        }
    }
}

// A cancelled Deferred still throws from await even when RenderRunner handled cancellation and cleaned up.
internal suspend fun Deferred<Int>.awaitRenderExit(): Int = try {
    await()
} catch (_: CancellationException) {
    EXIT_CANCELLED
}
