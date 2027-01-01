package io.github.brianm998.keylapse.verify

import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.EngineStoppedException
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.PhotoFormat
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.engine.finalsRef
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path

/**
 * Runs the bit-depth check and the settings check for one engine version and keeps the result in a
 * [VerificationStore]. Four finals of [sample] are rendered: 0 EV, +1 EV, a cool and a warm temperature.
 * They are 16-bit TIFFs, or 8-bit ones from an engine that makes no 16-bit: its settings can then still pass, which
 * allows 8-bit renders, while the bit-depth check fails, so it is never called 16-bit.
 */
class EngineVerifier(private val store: VerificationStore, private val bitDepthBorder: Int = BitDepthCheck.BORDER) {

    /** Whether the engine may be described as 16-bit: only a stored pass for this version on this machine counts. */
    suspend fun mayDescribeAs16Bit(engine: RawEngine, version: String): Boolean =
        engine.finalsRef(version).let { store.isVerified16Bit(it.id, it.version) }

    /** [version] is the engine's own; the result is stored for the program that makes its finals. A cancelled check, or an [EngineStoppedException], stores nothing. */
    suspend fun verify(engine: RawEngine, version: String, sample: Path): VerificationRecord {
        val maker = engine.finalsRef(version)
        val (bitDepth, settings, preview) = try {
            run(engine, version, sample)
        } finally {
            withContext(NonCancellable) { engine.finishFinals() }
        }
        currentCoroutineContext().ensureActive()
        return store.save(maker.id, maker.version, bitDepth, settings, preview)
    }

    private suspend fun run(engine: RawEngine, version: String, sample: Path): Triple<BitDepthReport, SettingsReport, PreviewMatchSummary> {
        val controls = engine.controls(version)
        val exposure = controls.firstOrNull { it.shared == SharedControl.EXPOSURE }
        val temperature = controls.firstOrNull { it.shared == SharedControl.TEMPERATURE }
        if (exposure == null || temperature == null) {
            val msg = "The engine has no ${if (exposure == null) "exposure" else "temperature"} control, so its settings cannot be checked."
            return Triple(skipped(msg), SettingsReport(SettingsVerdict.INCONCLUSIVE, msg), notChecked(msg))
        }
        val evZero = 0.0.coerceIn(exposure.min, exposure.max)
        val evUp = (evZero + 1.0).coerceAtMost(exposure.max)
        val cool = COOL_K.coerceIn(temperature.min, temperature.max)
        val warm = WARM_K.coerceIn(temperature.min, temperature.max)
        if (evUp <= evZero || warm <= cool) {
            val msg = "The control ranges are too narrow to test exposure and temperature."
            return Triple(skipped(msg), SettingsReport(SettingsVerdict.INCONCLUSIVE, msg), notChecked(msg))
        }
        val variants = listOf(
            evZero to temperature.default, evUp to temperature.default, evZero to cool, evZero to warm,
        )
        val jobs = variants.mapIndexed { i, (ev, k) ->
            FrameJob(sample, i, defaults(controls) + (exposure.key to num(ev)) + (temperature.key to num(k)))
        }
        val results = try {
            engine.renderFinals(jobs, checkFormat(engine)).toList()
        } catch (e: EngineStoppedException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive() // a cancelled check says nothing about the engine
            return failed("The engine stopped while rendering: ${e.message}")
        }
        val files = ArrayList<Path>()
        for (job in jobs) {
            val r = results.firstOrNull { it.index == job.index }
            when {
                r == null -> return failed("The engine gave no result for test render ${job.index}.")
                r is FrameResult.Failed -> return failed("Test render ${job.index} failed: ${r.reason}", inconclusive = true)
                r is FrameResult.Ok && !Files.isRegularFile(r.file) ->
                    return failed("The engine reported success but wrote no file for test render ${job.index}.")
                r is FrameResult.Ok -> files.add(r.file)
            }
        }
        val bitDepth = BitDepthCheck.check(files[0], bitDepthBorder)
        val settings = SettingsCheck.check(files[0], files[1], files[2], files[3])
        val preview = checkPreviews(engine, sample, controls, exposure, temperature)
        return Triple(bitDepth, settings, preview)
    }

    /** Uncompressed samples are needed, so a JPEG is never used. */
    private fun checkFormat(engine: RawEngine): PhotoFormat = engine.supportedFormats().let {
        if (PhotoFormat.TIFF16 !in it && PhotoFormat.TIFF8 in it) PhotoFormat.TIFF8 else PhotoFormat.TIFF16
    }

    private fun defaults(controls: List<ControlSpec>): Map<String, SettingValue> =
        controls.associate { it.key to num(it.default) }

    private fun num(v: Double) = SettingValue.Numeric(v)

    private fun skipped(msg: String) = BitDepthReport(BitDepthVerdict.INCONCLUSIVE, 0, 0, 0, emptyList(), false, msg)

    private fun notChecked(why: String) = PreviewMatchSummary(PreviewVerdict.INCONCLUSIVE, "Preview match not checked: $why")

    /**
     * Renders a preview and a final of [sample] at each of [PREVIEW_EXPOSURES] (those inside the control's range)
     * and compares them. The overall verdict is the worst one; a preview that cannot be rendered is inconclusive.
     */
    private suspend fun checkPreviews(
        engine: RawEngine, sample: Path, controls: List<ControlSpec>, exposure: ControlSpec, temperature: ControlSpec,
    ): PreviewMatchSummary {
        val evs = PREVIEW_EXPOSURES.filter { it >= exposure.min && it <= exposure.max }
        if (evs.isEmpty()) return notChecked("the exposure range is too narrow.")
        val jobs = evs.mapIndexed { i, ev ->
            FrameJob(sample, i, defaults(controls) + (exposure.key to num(ev)) + (temperature.key to num(temperature.default)))
        }
        val (finals, previews) = try {
            engine.renderFinals(jobs, checkFormat(engine)).toList() to engine.renderPreviews(jobs, PREVIEW_EDGE).toList()
        } catch (e: EngineStoppedException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            return notChecked("the engine stopped while rendering: ${e.message}")
        }
        val lines = ArrayList<String>()
        var worst = PreviewVerdict.PASS
        for ((i, ev) in evs.withIndex()) {
            val f = finals.firstOrNull { it.index == i } as? FrameResult.Ok
            val p = previews.firstOrNull { it.index == i } as? FrameResult.Ok
            val report = when {
                f == null || p == null -> null
                !Files.isRegularFile(f.file) || !Files.isRegularFile(p.file) -> null
                else -> PreviewMatch.compare(f.file, p.file)
            }
            val label = "%+.1f EV".format(ev)
            if (report == null) {
                lines += "$label: no final and preview to compare."
                if (worst == PreviewVerdict.PASS) worst = PreviewVerdict.INCONCLUSIVE
            } else {
                lines += "$label: ${report.message}"
                if (report.verdict == PreviewVerdict.FAIL) worst = PreviewVerdict.FAIL
            }
        }
        return PreviewMatchSummary(worst, lines.joinToString(" "))
    }

    private fun failed(msg: String, inconclusive: Boolean = false): Triple<BitDepthReport, SettingsReport, PreviewMatchSummary> {
        val bv = if (inconclusive) BitDepthVerdict.INCONCLUSIVE else BitDepthVerdict.FAIL
        val sv = if (inconclusive) SettingsVerdict.INCONCLUSIVE else SettingsVerdict.FAIL
        return Triple(BitDepthReport(bv, 0, 0, 0, emptyList(), false, msg), SettingsReport(sv, msg), notChecked(msg))
    }

    companion object {
        const val COOL_K = 4000.0
        const val WARM_K = 8000.0

        /** Exposures (EV) for the preview-match check, including +2 EV. */
        val PREVIEW_EXPOSURES = listOf(-1.0, 0.0, 1.0, 2.0)
        const val PREVIEW_EDGE = 1024
    }
}
