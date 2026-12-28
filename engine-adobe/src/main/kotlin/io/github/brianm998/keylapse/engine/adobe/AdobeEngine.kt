package io.github.brianm998.keylapse.engine.adobe

import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.Detection
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.OpenResult
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.platform.Platform
import io.github.brianm998.keylapse.platform.SourceFolderGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.extension

/**
 * The Adobe route that works without Photoshop: previews from DNG Converter, and, only when asked
 * for by name, a full-size 8-bit final. It never produces 16-bit output ([renderFinals] refuses),
 * and [renderEightBitFinals] always renders anew from the raw, never from the preview cache.
 *
 * Raw files are cloned into a scratch folder together with a generated sidecar; the user's files
 * and folder are never written.
 */
@OptIn(ExperimentalPathApi::class)
class AdobeEngine(
    private val install: AdobeInstall?,
    private val workDir: Path,
    private val exiftool: List<String> = listOf("exiftool"),
    private val platform: Platform = Platform.current(),
    private val xmp: XmpWriter = XmpWriter(),
    private val converterFactory: (Path) -> DngConverter = { DngConverter(listOf(it.toString()), exiftool) },
) : RawEngine {
    override val id = "adobe"

    private val executable: Path? get() = install?.app?.resolve("Contents")?.resolve("MacOS")?.resolve("Adobe DNG Converter")

    override suspend fun detect(): Detection = withContext(Dispatchers.IO) {
        val exe = executable
        when {
            install == null || exe == null -> Detection.NotInstalled
            !Files.isRegularFile(exe) -> Detection.Broken("Adobe DNG Converter is missing its program: $exe")
            else -> Detection.Installed(install.version, exe)
        }
    }

    override fun controls(version: String) = listOf(
        ControlSpec("Exposure2012", SharedControl.EXPOSURE, "Exposure", -5.0, 5.0, 0.0, 0.01, InterpolationKind.LINEAR),
        ControlSpec("Temperature", SharedControl.TEMPERATURE, "Temperature", 2000.0, 50000.0, 5500.0, 50.0, InterpolationKind.MIRED),
        ControlSpec("Tint", SharedControl.TINT, "Tint", -150.0, 150.0, 0.0, 1.0, InterpolationKind.LINEAR),
    )

    override suspend fun canOpen(sample: Path): OpenResult =
        when (val r = renderPreviews(listOf(FrameJob(sample, 0, emptyMap())), 512).single()) {
            is FrameResult.Failed -> OpenResult.Unsupported(r.reason)
            is FrameResult.Ok -> {
                Files.deleteIfExists(r.file)
                OpenResult.Ok
            }
        }

    override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult> {
        require(longEdge > 0)
        return render(jobs, DngOutput.Preview(longEdge))
    }

    /** DNG Converter's output is 8-bit at best here; 16-bit finals come from Photoshop only. */
    override suspend fun renderFinals(jobs: List<FrameJob>): Flow<FrameResult> = flow {
        for (job in jobs) emit(FrameResult.Failed(job.index, "16-bit finals need Photoshop; use the 8-bit final route", false))
    }

    /** Full-size 8-bit TIFFs, labelled [DngConverter.EIGHT_BIT_LABEL]. Always rendered anew. */
    fun renderEightBitFinals(jobs: List<FrameJob>): Flow<FrameResult> = render(jobs, DngOutput.EightBitFinal)

    private fun render(jobs: List<FrameJob>, output: DngOutput): Flow<FrameResult> = flow {
        if (jobs.isEmpty()) return@flow
        val exe = executable
        if (install == null || exe == null || !Files.isRegularFile(exe)) {
            for (job in jobs) emit(FrameResult.Failed(job.index, "Adobe DNG Converter is not installed", false))
            return@flow
        }
        var completed = 0
        try {
            val root = Files.createDirectories(workDir.toAbsolutePath().normalize())
            SourceFolderGuard().check(root.resolve("dng"))
            for (job in jobs) {
                val folder = job.source.toAbsolutePath().parent
                if (folder != null && root.toRealPath().startsWith(folder.toRealPath())) {
                    throw IllegalArgumentException("Working directory inside source folder: $root")
                }
            }
            val run = Files.createTempDirectory(root, "dng-")
            try {
                val scratch = Files.createDirectory(run.resolve("scratch"))
                val frames = ArrayList<DngFrame>()
                val staged = HashMap<Int, FrameResult.Failed>()
                for ((position, job) in jobs.withIndex()) {
                    val raw = scratch.resolve("frame-$position.${job.source.extension.ifEmpty { "raw" }}")
                    try {
                        platform.cloner.clone(job.source.toAbsolutePath(), raw)
                        xmp.write(raw.fileName.toString(), scratch, toXmp(job.settings))
                        frames += DngFrame(position, raw)
                    } catch (e: IOException) {
                        staged[position] = FrameResult.Failed(job.index, e.toString(), true)
                    } catch (e: IllegalArgumentException) {
                        staged[position] = FrameResult.Failed(job.index, e.toString(), false)
                    }
                }
                val results = converterFactory(exe).render(frames, output, scratch, run.resolve("out")).associateBy { it.index }
                for ((position, job) in jobs.withIndex()) {
                    val r = staged[position] ?: results.getValue(position)
                    val moved = when (r) {
                        is FrameResult.Ok -> FrameResult.Ok(job.index, Files.move(r.file, run.resolve(r.file.fileName)), r.bitsVerified, r.label)
                        is FrameResult.Failed -> FrameResult.Failed(job.index, r.reason, r.retryable)
                    }
                    emit(moved)
                    completed++
                }
            } finally {
                // Finished outputs were moved up into [run]; only scratch and the converter's folders go.
                for (name in listOf("scratch", "out")) run.resolve(name).deleteRecursively()
            }
        } catch (e: IOException) {
            for (job in jobs.drop(completed)) emit(FrameResult.Failed(job.index, e.toString(), true))
        } catch (e: IllegalArgumentException) {
            for (job in jobs.drop(completed)) emit(FrameResult.Failed(job.index, e.toString(), false))
        }
    }.flowOn(Dispatchers.IO)

    private fun toXmp(settings: Map<String, SettingValue>): XmpFrameSettings {
        fun number(key: String) = (settings[key] as? SettingValue.Numeric)?.value
        return XmpFrameSettings(number("Exposure2012") ?: 0.0, number("Temperature"), number("Tint") ?: 0.0)
    }
}
