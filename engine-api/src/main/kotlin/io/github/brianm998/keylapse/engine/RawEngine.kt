package io.github.brianm998.keylapse.engine

import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.whitebalance.CameraColour
import io.github.brianm998.keylapse.core.whitebalance.CameraNeutral
import io.github.brianm998.keylapse.core.whitebalance.WhiteBalanceSetting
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
 * A fast, rough model of what a change of settings does to a rendered preview, for live sliders.
 * It only describes the change as per-channel gains on linear RGB; the app applies them to the last real preview.
 */
interface ApproximatePreview {
    /** True when a change of the control with engine key [key] can be approximated. */
    fun approximates(key: String): Boolean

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

/** Natural-log gains of red, green and blue per unit of a control's change axis. */
data class LogSlopes(val red: Double, val green: Double, val blue: Double) {
    companion object { val NONE = LogSlopes(0.0, 0.0, 0.0) }
}

/**
 * How a colour control moves the three channels: [below] for settings under the default, [above] for settings over it.
 * Engines are not symmetric around the default, so the two sides are fitted apart.
 */
data class ColourResponse(val below: LogSlopes, val above: LogSlopes = below) {
    /** The log gain of every channel at [axis] units from the default. */
    fun logGain(axis: Double, channel: Int): Double {
        val s = if (axis < 0) below else above
        return axis * when (channel) { 0 -> s.red; 1 -> s.green; else -> s.blue }
    }
}

/**
 * Exposure, white balance and tint as gains, each a function of where the setting is from its default, so that going from a
 * value to itself, or out and back, changes nothing. Exposure is a power of two of the EV times [exposureGain] (by
 * [exposureGainDown] below zero). Temperature is measured in mireds above the default's mired (cooler is positive) and tint
 * on [tintAxis] (the setting's distance from its default on the engine's own scale: a difference for a signed tint, a log for a
 * multiplier); [temperature] and [tint] give the log gains per unit on each side.
 */
class LinearGainApproximation(
    private val exposureKey: String,
    private val temperatureKey: String,
    private val tintKey: String,
    private val defaults: Map<String, Double>,
    private val exposureGain: Double,
    private val tintAxis: (Double) -> Double = { it },
    private val temperature: ColourResponse = ColourResponse(LogSlopes(-MIRED_LOG_GAIN, 0.0, MIRED_LOG_GAIN)),
    private val tint: ColourResponse = ColourResponse(LogSlopes.NONE),
    private val exposureGainDown: Double = exposureGain,
) : ApproximatePreview {
    private val keys = setOf(exposureKey, temperatureKey, tintKey)

    override fun approximates(key: String) = key in keys

    private fun value(settings: Map<String, SettingValue>, key: String): Double =
        (settings[key] as? SettingValue.Numeric)?.value ?: defaults.getValue(key)

    private fun exposureLog2(ev: Double) = ev * if (ev < 0) exposureGainDown else exposureGain
    private fun mired(settings: Map<String, SettingValue>): Double =
        1_000_000.0 / value(settings, temperatureKey) - 1_000_000.0 / defaults.getValue(temperatureKey)
    private fun tintAt(settings: Map<String, SettingValue>): Double = tintAxis(value(settings, tintKey)) - tintAxis(defaults.getValue(tintKey))

    override fun gains(rendered: Map<String, SettingValue>, current: Map<String, SettingValue>): FloatArray {
        val exposure = exposureLog2(value(current, exposureKey)) - exposureLog2(value(rendered, exposureKey))
        val exposureGain = Math.pow(2.0, exposure)
        val mr = mired(rendered)
        val mc = mired(current)
        val tr = tintAt(rendered)
        val tc = tintAt(current)
        return FloatArray(3) { c ->
            val log = temperature.logGain(mc, c) - temperature.logGain(mr, c) + tint.logGain(tc, c) - tint.logGain(tr, c)
            (exposureGain * Math.exp(log)).toFloat()
        }
    }

    companion object {
        /** Natural-log channel gain per mired of white-balance shift when an engine has no fitted numbers. */
        const val MIRED_LOG_GAIN = 0.0008
    }
}

/**
 * An engine's white balance in raw terms: its temperature and tint to the camera neutral (raw R/G and B/G) and back,
 * so that one engine's settings can be expressed in another's without either knowing about the other.
 */
interface WhiteBalanceScale {
    fun toNeutral(temperature: Double, tint: Double, camera: CameraColour): CameraNeutral

    /**
     * The setting, within the engine's control ranges, whose neutral is [neutral]. When none reaches it, the setting
     * nearest it (by the larger of the R and B log errors). Always finite.
     */
    fun fromNeutral(neutral: CameraNeutral, camera: CameraColour): WhiteBalanceSetting
}

/** The engine keys of the two controls that Boost pushes to their maximum: vibrance and saturation. */
data class BoostControls(val vibrance: String, val saturation: String)

interface RawEngine {
    /** "adobe", "rawtherapee", ... */
    val id: String

    /**
     * Raised when Keylapse itself changes what a preview of the same source, settings and engine version looks like,
     * so that cached previews made before the change are not used again. 1 leaves the cache key as it always was.
     */
    val previewRevision: Int get() = 1

    /** The same for finals: an export stopped before the change cannot be continued after it. */
    val finalsRevision: Int get() = 1

    suspend fun detect(): Detection

    /**
     * The program that makes the finals when it is not the one [detect] reports, so that choosing it does not look
     * like an engine update. Null, the default, means the engine itself. Read it through [finalsMaker].
     */
    suspend fun separateFinalsMaker(): FinalsMaker? = null

    /** The controls that are exposed: for an engine version, only those that passed the slider check. */
    fun controls(version: String): List<ControlSpec>

    /** Every control the engine can write, proven or not; used only by the slider check. */
    fun candidateControls(version: String): List<ControlSpec> = controls(version)

    suspend fun canOpen(sample: Path): OpenResult

    /** Renders previews no larger than [longEdge] pixels on the long side; one result per job. */
    suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult>

    /** Renders full-size finals in [format]; one result per job. */
    suspend fun renderFinals(jobs: List<FrameJob>, format: PhotoFormat = PhotoFormat.TIFF16): Flow<FrameResult>

    /**
     * No more finals are needed for now, so a program kept open between calls of [renderFinals] can be closed.
     * Call it on every way out, cancellation included, and more than once if that is easier. It reports its own
     * problems and never throws, because the finals are already made. [renderFinals] may be called again afterwards.
     */
    suspend fun finishFinals() {}

    /** The formats [renderFinals] can produce. */
    fun supportedFormats(): Set<PhotoFormat> = setOf(PhotoFormat.TIFF16)

    /** The controls Boost raises, by engine key; null when the engine has none. Not part of [SharedControl]. */
    fun boostControls(): BoostControls? = null

    /** For live sliders; null when the engine has none. */
    fun approximatePreview(): ApproximatePreview? = null

    /** Temperature and tint as raw channel gains; null when the engine has no such model. */
    fun whiteBalanceScale(): WhiteBalanceScale? = null
}

/**
 * The program that makes the finals cannot go on. Trying each frame again is pointless and it says nothing about
 * the frames or the engine's quality, so a render ends and a check stores nothing. The message is for the user.
 */
class EngineStoppedException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Who makes the finals: stored checks, export journals and the version lock of an export go by this [id] and version. */
data class FinalsMaker(val id: String, val detection: Detection)

/** A [FinalsMaker] that is installed. */
data class FinalsRef(val id: String, val version: String)

/**
 * Who makes this engine's finals, looked up now. An extension, not a member: an engine wrapped with `by` would
 * otherwise answer with the version of the engine inside it.
 */
suspend fun RawEngine.finalsMaker(): FinalsMaker = separateFinalsMaker() ?: FinalsMaker(id, detect())

/** Who makes the finals, given that the engine itself is installed as [engineVersion]. Throws when a separate program is not usable. */
suspend fun RawEngine.finalsRef(engineVersion: String): FinalsRef {
    val maker = separateFinalsMaker() ?: return FinalsRef(id, engineVersion)
    return when (val d = maker.detection) {
        is Detection.Installed -> FinalsRef(maker.id, d.version)
        Detection.NotInstalled -> throw IllegalStateException("${maker.id}, which makes the finals, is not installed.")
        is Detection.Broken -> throw IllegalStateException("${maker.id}, which makes the finals, does not work: ${d.reason}.")
    }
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
