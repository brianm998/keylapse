package io.github.brianm998.keylapse.engine.adobe

import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.ApproximatePreview
import io.github.brianm998.keylapse.engine.BoostControls
import io.github.brianm998.keylapse.engine.Detection
import io.github.brianm998.keylapse.engine.ColourResponse
import io.github.brianm998.keylapse.engine.LinearGainApproximation
import io.github.brianm998.keylapse.engine.LogSlopes
import io.github.brianm998.keylapse.engine.FinalsMaker
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.OpenResult
import io.github.brianm998.keylapse.engine.PhotoFormat
import io.github.brianm998.keylapse.engine.RawEngine
<<<<<<< HEAD
import io.github.brianm998.keylapse.engine.WhiteBalanceScale
=======
import io.github.brianm998.keylapse.engine.adobe.lightroom.LightroomFinals
>>>>>>> origin/develop
import io.github.brianm998.keylapse.engine.forVersion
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

/** DNG Converter supplies fast previews and explicit 8-bit exports. Photoshop can run independently. */
@OptIn(ExperimentalPathApi::class)
class AdobeEngine(
    private val install: AdobeInstall?,
    private val workDir: Path,
    private val exiftool: List<String> = listOf("exiftool"),
    private val platform: Platform = Platform.current(),
    private val xmp: XmpWriter = XmpWriter(),
    private val converterFactory: (Path) -> DngConverter = { DngConverter(listOf(it.toString()), exiftool) },
    private val photoshop: PhotoshopFinals? = null,
    /** When set, it makes the finals. [detect] does not change, so choosing it never looks like an engine update. */
    private val lightroom: LightroomFinals? = null,
) : RawEngine {
    override val id = "adobe"

    /** 2: previews are turned upright by the camera's orientation. */
    override val previewRevision = 2

    /** The same change, in the finals DNG Converter makes. Photoshop's and Lightroom's did not change. */
    override val finalsRevision get() = if (photoshop == null && lightroom == null) 2 else 1

    private val executable: Path? get() = install?.app?.resolve("Contents")?.resolve("MacOS")?.resolve("Adobe DNG Converter")

    val hasFastPreviews: Boolean get() = executable?.let { Files.isRegularFile(it) } == true

    override suspend fun detect(): Detection = withContext(Dispatchers.IO) {
        val exe = executable
        when {
            photoshop != null && Files.isDirectory(photoshop.install.app) ->
                Detection.Installed(photoshop.install.version, photoshop.install.app)
            install == null || exe == null -> Detection.NotInstalled
            !Files.isRegularFile(exe) -> Detection.Broken("Adobe DNG Converter is missing its program: $exe")
            else -> Detection.Installed(install.version, exe)
        }
    }

    override suspend fun separateFinalsMaker(): FinalsMaker? = lightroom?.let {
        val app = it.install.app
        FinalsMaker(LightroomFinals.MAKER_ID, if (Files.isDirectory(app)) Detection.Installed(it.install.version, app) else Detection.NotInstalled)
    }

    override suspend fun finishFinals() {
        lightroom?.finish()
    }

    override fun controls(version: String) = AdobeControls.entries.forVersion(version)

    /** Adobe's exposure is not linear light: it reads stronger than its EV, so the gain is higher. Tint is magenta-positive. */
    override fun boostControls() = BoostControls("Vibrance", "Saturation")

    /** Fitted against real renders by `scripts/real-checks.sh --gain-fit`; the numbers and their spread are in docs/results/controls.md. */
    override fun approximatePreview(): ApproximatePreview = LinearGainApproximation(
        "Exposure2012", "Temperature", "Tint",
        mapOf("Exposure2012" to 0.0, "Temperature" to 5500.0, "Tint" to 0.0),
        exposureGain = 1.30,
        exposureGainDown = 1.40,
        temperature = ColourResponse(LogSlopes(-0.0056, -0.0016, 0.0049), LogSlopes(-0.0067, -0.0008, 0.0049)),
        tint = ColourResponse(LogSlopes(0.0043, -0.0022, 0.0053), LogSlopes(0.0043, -0.0043, 0.0051)),
    )

    override fun whiteBalanceScale(): WhiteBalanceScale = AdobeWhiteBalance()

    override fun candidateControls(version: String) = AdobeControls.entries.forVersion(version, includeUntested = true)

    override suspend fun canOpen(sample: Path): OpenResult {
        // Lightroom is never started only to look at a photo.
        if (lightroom != null && !hasFastPreviews) return OpenResult.Unsupported("Lightroom finals also need Adobe DNG Converter")
        return listOf(FrameJob(sample, 0, emptyMap())).let { jobs ->
            val probe = if (hasFastPreviews) renderPreviews(jobs, 512) else renderFinals(jobs)
            when (val r = probe.single()) {
                is FrameResult.Failed -> OpenResult.Unsupported(r.reason)
                is FrameResult.Ok -> {
                    Files.deleteIfExists(r.file)
                    OpenResult.Ok
                }
            }
        }
    }

    override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult> {
        require(longEdge > 0)
        return render(jobs, DngOutput.Preview(longEdge))
    }

    /** With Photoshop or Lightroom every format comes from that program; without them DNG Converter makes the two 8-bit formats. */
    override fun supportedFormats(): Set<PhotoFormat> =
        if (photoshop != null || lightroom != null) PhotoFormat.entries.toSet() else setOf(PhotoFormat.TIFF8, PhotoFormat.JPEG)

    override suspend fun renderFinals(jobs: List<FrameJob>, format: PhotoFormat): Flow<FrameResult> {
        if (format !in supportedFormats()) return flow {
            for (job in jobs) emit(FrameResult.Failed(job.index, "16-bit finals need Photoshop; use the 8-bit final route", false))
        }
        lightroom?.let { finals ->
            return staged(jobs, finals.batchSize) { frames, _, out -> finals.render(frames, out, format) }
        }
        val bridge = photoshop ?: return render(jobs, if (format == PhotoFormat.JPEG) DngOutput.JpegFinal else DngOutput.EightBitFinal)
        return flow {
            var announced = false
            staged(jobs, bridge.batchSize) { frames, scratch, out ->
                if (!announced && frames.isNotEmpty()) {
                    bridge.announce()
                    announced = true
                }
                bridge.render(frames, scratch, out, format)
            }.collect { emit(it) }
        }
    }

    private fun render(jobs: List<FrameJob>, output: DngOutput): Flow<FrameResult> {
        val exe = executable
        if (exe == null || !Files.isRegularFile(exe)) return flow {
            for (job in jobs) emit(FrameResult.Failed(job.index, "No fast previews: Adobe DNG Converter is not installed", false))
        }
        return staged(jobs, jobs.size.coerceAtLeast(1)) { frames, scratch, out ->
            converterFactory(exe).render(frames, output, scratch, out)
        }
    }

    private fun staged(
        jobs: List<FrameJob>,
        batchSize: Int,
        renderBatch: suspend (List<DngFrame>, Path, Path) -> List<FrameResult>,
    ): Flow<FrameResult> = flow {
        if (jobs.isEmpty()) return@flow
        var completed = 0
        try {
            val root = workDir.toAbsolutePath().normalize()
            SourceFolderGuard().check(root.resolve("scratch"))
            // Resolve existing ancestors before creating even the first working directory.
            val ancestor = generateSequence(root) { it.parent }.first { Files.exists(it) }.toRealPath()
            for (folder in jobs.mapNotNull { it.source.toAbsolutePath().parent }.distinct()) {
                require(!ancestor.startsWith(folder.toRealPath())) { "Working directory inside source folder: $root" }
            }
            Files.createDirectories(root)
            for (batch in jobs.chunked(batchSize)) {
                val run = Files.createTempDirectory(root, "adobe-")
                try {
                    val scratch = Files.createDirectory(run.resolve("scratch"))
                    val frames = ArrayList<DngFrame>()
                    val staged = HashMap<Int, FrameResult.Failed>()
                    for ((position, job) in batch.withIndex()) {
                        val raw = scratch.resolve("frame-$position.${job.source.extension.ifEmpty { "raw" }}")
                        try {
                            platform.cloner.clone(job.source.toAbsolutePath(), raw)
                            xmp.write(raw.fileName.toString(), scratch, toXmp(job.settings), isProxy = job.fromProxy)
                            frames += DngFrame(position, raw, job.fromProxy)
                        } catch (e: IOException) {
                            staged[position] = FrameResult.Failed(job.index, e.toString(), true)
                        } catch (e: IllegalArgumentException) {
                            staged[position] = FrameResult.Failed(job.index, e.toString(), false)
                        }
                    }
                    val results = renderBatch(frames, scratch, run.resolve("out")).associateBy { it.index }
                    for ((position, job) in batch.withIndex()) {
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
            }
        } catch (e: IOException) {
            for (job in jobs.drop(completed)) emit(FrameResult.Failed(job.index, e.toString(), true))
        } catch (e: IllegalArgumentException) {
            for (job in jobs.drop(completed)) emit(FrameResult.Failed(job.index, e.toString(), false))
        }
    }.flowOn(Dispatchers.IO)

    private fun toXmp(settings: Map<String, SettingValue>): XmpFrameSettings {
        fun number(key: String) = (settings[key] as? SettingValue.Numeric)?.value
        val extra = AdobeControls.scalarKeys.mapNotNull { key -> number(key)?.let { key to it } }.toMap()
        return XmpFrameSettings(number("Exposure2012") ?: 0.0, number("Temperature"), number("Tint") ?: 0.0, extra)
    }
}
