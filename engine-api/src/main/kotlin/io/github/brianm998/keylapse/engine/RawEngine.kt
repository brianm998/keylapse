package io.github.brianm998.keylapse.engine

import io.github.brianm998.keylapse.core.SettingValue
import kotlinx.coroutines.flow.Flow
import java.nio.file.Path

/** What detection found for an engine on this machine. */
sealed interface Detection {
    data object NotInstalled : Detection
    data class Installed(val version: String, val path: Path) : Detection
    data class Broken(val reason: String) : Detection
}

/** Whether an engine can open a sample raw file. */
sealed interface OpenResult {
    data object Ok : OpenResult
    data class Unsupported(val reason: String) : OpenResult
}

/**
 * One frame to render: the source, its position in the sequence and its resolved settings by engine key.
 * [fromProxy] is true only for a preview rendered from a proxy DNG instead of the original raw; finals never are.
 */
data class FrameJob(val source: Path, val index: Int, val settings: Map<String, SettingValue>, val fromProxy: Boolean = false)

sealed interface FrameResult {
    val index: Int

    /** [bitsVerified] is the engine's own claim; the output checks decide whether to believe it. */
    data class Ok(
        override val index: Int,
        val file: Path,
        val bitsVerified: Boolean,
        /** Shown to the user with the frame, e.g. "8-bit final". Null for the engine's normal output. */
        val label: String? = null,
    ) : FrameResult

    data class Failed(override val index: Int, val reason: String, val retryable: Boolean) : FrameResult
}

/**
 * How an engine's Boost (maximum vibrance and saturation) is approximated on a picture, for live sliders only.
 * [saturation] is the extra chroma factor for every colour (0 leaves it as it is, 1 doubles it); [vibrance] is an
 * extra factor that acts more on weakly coloured pixels: a grey-ish pixel gets the full [vibrance], a fully
 * saturated one gets none. Greys stay grey under both. The values are fitted per engine, see docs/results/controls.md.
 */
data class BoostModel(val saturation: Double, val vibrance: Double) {
    init { require(saturation >= 0.0 && vibrance >= 0.0) { "boost strengths cannot be negative" } }
}

/**
 * A fast, rough model of what a change of settings does to a rendered preview, for live sliders.
 * It only describes the change as per-channel gains on linear RGB; the app applies them to the last real preview.
 */
interface ApproximatePreview {
    /** True when a change of the control with engine key [key] can be approximated. */
    fun approximates(key: String): Boolean

    /**
     * How Boost looks on the engine's normal picture; null when the engine has no such model, and the
     * live picture is then made as before. Never used for the cache, deflicker or finals.
     */
    fun boostModel(): BoostModel? = null

    /**
     * Linear RGB gains (red, green, blue) that turn a picture rendered with [rendered] into
     * one rendered with [current]. Settings are by engine key; a missing key means the control's default.
     */
    fun gains(rendered: Map<String, SettingValue>, current: Map<String, SettingValue>): FloatArray

    /** Applies [gains] to linear RGB triples; the input is not changed. */
    fun adjust(rgb: FloatArray, rendered: Map<String, SettingValue>, current: Map<String, SettingValue>): FloatArray {
        val g = gains(rendered, current)
        return FloatArray(rgb.size) { rgb[it] * g[it % 3] }
    }
}

/**
 * Exposure, white balance and tint as gains. Exposure is a power of two of the EV change times [exposureGain]
 * (about 1.0 when the engine's exposure is linear light); temperature moves red against blue in mireds;
 * [tintGain] gives the green gain for a tint change.
 */
class LinearGainApproximation(
    private val exposureKey: String,
    private val temperatureKey: String,
    private val tintKey: String,
    private val defaults: Map<String, Double>,
    private val exposureGain: Double,
    private val tintGain: (rendered: Double, current: Double) -> Double,
    private val boost: BoostModel? = null,
) : ApproximatePreview {
    private val keys = setOf(exposureKey, temperatureKey, tintKey)

    override fun approximates(key: String) = key in keys

    override fun boostModel(): BoostModel? = boost

    private fun value(settings: Map<String, SettingValue>, key: String): Double =
        (settings[key] as? SettingValue.Numeric)?.value ?: defaults.getValue(key)

    override fun gains(rendered: Map<String, SettingValue>, current: Map<String, SettingValue>): FloatArray {
        val exposure = Math.pow(2.0, exposureGain * (value(current, exposureKey) - value(rendered, exposureKey)))
        // A higher temperature setting makes the picture warmer: more red, less blue.
        val mired = 1_000_000.0 / value(rendered, temperatureKey) - 1_000_000.0 / value(current, temperatureKey)
        val warm = Math.exp(MIRED_LOG_GAIN * mired)
        val green = tintGain(value(rendered, tintKey), value(current, tintKey))
        return floatArrayOf((exposure * warm).toFloat(), (exposure * green).toFloat(), (exposure / warm).toFloat())
    }

    private companion object {
        /** Natural-log channel gain per mired of white-balance shift; a rough fit, replaced by the real render at rest. */
        const val MIRED_LOG_GAIN = 0.0008
    }
}
/** The engine keys of the two controls that Boost pushes to their maximum: vibrance and saturation. */
data class BoostControls(val vibrance: String, val saturation: String)

interface RawEngine {
    /** "adobe", "rawtherapee", ... */
    val id: String

    suspend fun detect(): Detection

    /** The controls that are exposed: for an engine version, only those that passed the slider check. */
    fun controls(version: String): List<ControlSpec>

    /** Every control the engine can write, proven or not; used only by the slider check. */
    fun candidateControls(version: String): List<ControlSpec> = controls(version)

    suspend fun canOpen(sample: Path): OpenResult

    /** Renders previews no larger than [longEdge] pixels on the long side; one result per job. */
    suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult>

    /** Renders full-size finals in [format]; one result per job. */
    suspend fun renderFinals(jobs: List<FrameJob>, format: PhotoFormat = PhotoFormat.TIFF16): Flow<FrameResult>

    /** The formats [renderFinals] can produce. */
    fun supportedFormats(): Set<PhotoFormat> = setOf(PhotoFormat.TIFF16)

    /** The controls Boost raises, by engine key; null when the engine has none. Not part of [SharedControl]. */
    fun boostControls(): BoostControls? = null

    /** For live sliders; null when the engine has none. */
    fun approximatePreview(): ApproximatePreview? = null
}

/**
 * What Boost sets, by engine key: the exposed maximum of both controls. Null when the engine
 * does not name them or does not expose both for [version], so Boost is unavailable.
 */
fun RawEngine.boostValues(version: String): Map<String, SettingValue>? {
    val keys = boostControls() ?: return null
    val exposed = controls(version).associateBy { it.key }
    val vibrance = exposed[keys.vibrance] ?: return null
    val saturation = exposed[keys.saturation] ?: return null
    return mapOf(keys.vibrance to SettingValue.Numeric(vibrance.max), keys.saturation to SettingValue.Numeric(saturation.max))
}

/** A copy of [job] with the boost values replacing the frame's own; everything else is as edited. Only for viewing. */
fun FrameJob.boosted(values: Map<String, SettingValue>): FrameJob = copy(settings = settings + values)
