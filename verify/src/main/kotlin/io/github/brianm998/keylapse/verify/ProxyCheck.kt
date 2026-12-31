package io.github.brianm998.keylapse.verify

import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.RawEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.math.roundToLong

/**
 * What the accuracy check found for one proxy size. The default settings passed or not ([defaultPassed]); of the
 * controls that were moved, [failedControls] (engine keys) did not match the full raw. [checkedControls] are all the
 * controls that were tried, so a control nobody tried is never taken to be fine.
 */
data class ProxySizeResult(
    val factor: Int,
    val defaultPassed: Boolean,
    val failedControls: Set<String>,
    val checkedControls: Set<String>,
    val message: String = "",
) {
    init {
        require(factor > 1) { "a proxy is smaller than the original" }
        require(checkedControls.containsAll(failedControls)) { "a failed control must have been checked" }
    }
}

/** The result of one check: one entry per proxy size. */
data class ProxyCheckResult(val sizes: List<ProxySizeResult>) {
    fun forFactor(factor: Int): ProxySizeResult? = sizes.firstOrNull { it.factor == factor }

    /**
     * Whether a frame with [settings] (engine keys) may be previewed from the proxy of [factor]: the default
     * passed, and every control that differs from its default (in [controls]) was checked and passed. A setting
     * the engine does not expose, or one that is not a number, is not known to be safe, so the full raw is used.
     */
    fun allows(factor: Int, settings: Map<String, SettingValue>, controls: List<ControlSpec>): Boolean {
        val size = forFactor(factor) ?: return false
        if (!size.defaultPassed) return false
        val byKey = controls.associateBy { it.key }
        for ((key, value) in settings) {
            val spec = byKey[key] ?: return false
            val v = (value as? SettingValue.Numeric)?.value ?: return false
            if (v == spec.default) continue
            if (key !in size.checkedControls || key in size.failedControls) return false
        }
        return true
    }
}

/** One comparison for the results file: [control] is null for the default settings. */
data class ProxyMeasure(
    val factor: Int,
    val control: ControlSpec?,
    val value: Double?,
    val report: PreviewMatchReport,
)

sealed interface ProxyCheckOutcome {
    data class Checked(val result: ProxyCheckResult, val measures: List<ProxyMeasure>, val frame: Path) : ProxyCheckOutcome

    /** Nothing was decided (no frame that is neither clipped nor black, no proxies, a render that failed, a proxy that does not render at the default settings): full raws are used. */
    data class NotChecked(val reason: String) : ProxyCheckOutcome
}

/**
 * Decides whether previews from proxies may stand in for previews from the full raw (docs/technical-guide.md,
 * "Raw proxies"). One frame of the sequence is rendered from the full raw and from each proxy size, once at the
 * default settings and once for every control at a moderate value on each side of its default (a third of the way
 * to the limit). Each proxy preview is compared with the full-raw preview by [PreviewMatch.comparePreviews], with
 * the same limits as the preview-versus-final check; the limits are not loosened here.
 */
object ProxyCheck {
    /** At most this many frames are looked at while searching for one that is neither clipped nor black. */
    const val MAX_CANDIDATES = 6

    /** The long edge, in pixels, of the previews that are compared. */
    const val PREVIEW_EDGE = 640

    /** A frame whose average channel value (of 255) is below this counts as black. */
    const val BLACK_BELOW = 8.0

    /** A frame whose average channel value is above this, or with this share of clipped samples, counts as clipped. */
    const val WHITE_ABOVE = 245.0
    const val CLIPPED_SHARE = 0.01

    private const val FULL_BASE = 0
    private const val PROXY_BASE = 1000
    private const val PICK_BASE = 100_000

    /** The values to try for [c]: a third of the way to each end of its range, on the step, never the default itself. */
    fun testValues(c: ControlSpec): List<Double> {
        fun at(end: Double): Double? {
            val raw = c.default + (end - c.default) / 3
            val stepped = (c.min + ((raw - c.min) / c.step).roundToLong() * c.step).coerceIn(c.min, c.max)
            return stepped.takeIf { it != c.default }
        }
        return listOfNotNull(at(c.min), at(c.max)).distinct()
    }

    /** True when the preview file is a usable frame for the check: readable, not black and not clipped. */
    fun usable(preview: Path): Boolean {
        val image = try { ImageIO.read(preview.toFile()) } catch (_: IOException) { null } ?: return false
        var sum = 0.0
        var clipped = 0L
        val n = image.width.toLong() * image.height
        for (y in 0 until image.height) for (x in 0 until image.width) {
            val rgb = image.getRGB(x, y)
            var top = 0
            for (c in 0..2) {
                val v = (rgb shr (16 - 8 * c)) and 255
                sum += v
                if (v > top) top = v
            }
            if (top >= 254) clipped++
        }
        if (n == 0L) return false
        val mean = sum / (n * 3)
        return mean >= BLACK_BELOW && mean <= WHITE_ABOVE && clipped.toDouble() / n < CLIPPED_SHARE
    }

    /**
     * [candidates] are the original raws of the sequence; [proxyFor] gives the proxy file of an original at a factor,
     * or null when it does not exist. Frames without every proxy are not considered. [controls] are the exposed ones.
     */
    suspend fun run(
        engine: RawEngine,
        version: String,
        candidates: List<Path>,
        factors: List<Int>,
        proxyFor: (Path, Int) -> Path?,
        controls: List<ControlSpec> = engine.controls(version),
    ): ProxyCheckOutcome {
        require(factors.isNotEmpty()) { "no proxy sizes to check" }
        val usableFrames = candidates.filter { raw -> factors.all { proxyFor(raw, it) != null } }
        if (usableFrames.isEmpty()) return ProxyCheckOutcome.NotChecked("No frame has all its proxies yet.")
        val picks = if (usableFrames.size <= MAX_CANDIDATES) usableFrames else {
            List(MAX_CANDIDATES) { usableFrames[it * (usableFrames.size - 1) / (MAX_CANDIDATES - 1)] }.distinct()
        }
        return try {
            check(engine, picks, factors, proxyFor, controls)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ProxyCheckOutcome.NotChecked("The engine stopped while rendering: ${e.message}")
        }
    }

    private suspend fun check(
        engine: RawEngine,
        picks: List<Path>,
        factors: List<Int>,
        proxyFor: (Path, Int) -> Path?,
        controls: List<ControlSpec>,
    ): ProxyCheckOutcome {
        val first = engine.renderPreviews(picks.mapIndexed { i, p -> FrameJob(p, PICK_BASE + i, emptyMap()) }, PREVIEW_EDGE).toList()
            .associateBy { it.index }
        val frame = picks.withIndex().firstOrNull { (i, _) ->
            (first[PICK_BASE + i] as? FrameResult.Ok)?.file?.let { Files.isRegularFile(it) && usable(it) } == true
        }?.value ?: return ProxyCheckOutcome.NotChecked("No frame is neither clipped nor black, so there is nothing to compare.")

        // Every render of one setting, by label: default first, then each control on each side.
        class Setting(val control: ControlSpec?, val value: Double?, val settings: Map<String, SettingValue>)
        val settings = ArrayList<Setting>()
        settings += Setting(null, null, emptyMap())
        for (c in controls) for (v in testValues(c)) settings += Setting(c, v, mapOf(c.key to SettingValue.Numeric(v)))

        class Rendered(val files: Map<Int, Path>, val reasons: Map<Int, String>)

        suspend fun render(source: Path, base: Int, fromProxy: Boolean): Rendered {
            val jobs = settings.mapIndexed { i, s -> FrameJob(source, base + i, s.settings, fromProxy) }
            val results = engine.renderPreviews(jobs, PREVIEW_EDGE).toList().associateBy { it.index }
            val files = HashMap<Int, Path>()
            val reasons = HashMap<Int, String>()
            for (i in settings.indices) {
                when (val r = results[base + i]) {
                    is FrameResult.Ok -> if (Files.isRegularFile(r.file)) files[i] = r.file else reasons[i] = "the output file is missing"
                    is FrameResult.Failed -> reasons[i] = r.reason
                    null -> reasons[i] = "the engine gave no result"
                }
            }
            return Rendered(files, reasons)
        }

        val full = render(frame, FULL_BASE, false)
        if (full.files[0] == null) return ProxyCheckOutcome.NotChecked("The full raw did not render at the default settings.")
        val measures = ArrayList<ProxyMeasure>()
        val sizes = ArrayList<ProxySizeResult>()
        for ((k, factor) in factors.withIndex()) {
            val proxy = proxyFor(frame, factor) ?: return ProxyCheckOutcome.NotChecked("The proxy for 1/$factor went missing.")
            val small = render(proxy, PROXY_BASE * (k + 1), true)
            // A proxy that does not render at all is a fault of the proxy or the engine, not a measured difference.
            if (small.files[0] == null) {
                return ProxyCheckOutcome.NotChecked(
                    "The 1/$factor proxy did not render at the default settings: ${small.reasons[0] ?: "no reason given"}",
                )
            }
            var defaultPassed = false
            val failed = LinkedHashSet<String>()
            val checked = LinkedHashSet<String>()
            val notes = ArrayList<String>()
            for ((i, s) in settings.withIndex()) {
                val reference = full.files[i]
                val candidate = small.files[i]
                // A render that is missing is not a measurement: the control stays unchecked, so full raws are used for it.
                if (s.control != null && (reference == null || candidate == null)) {
                    val why = if (candidate == null) "the proxy did not render: ${small.reasons[i]}" else "the full raw did not render: ${full.reasons[i]}"
                    notes += "${s.control.label} at ${s.value}: not checked, $why"
                    continue
                }
                val report = if (reference == null || candidate == null) {
                    PreviewMatchReport(PreviewVerdict.FAIL, "The full raw did not render.")
                } else {
                    PreviewMatch.comparePreviews(reference, candidate)
                }
                measures += ProxyMeasure(factor, s.control, s.value, report)
                if (s.control == null) {
                    defaultPassed = report.passed
                    notes += "default: " + report.message
                } else {
                    checked += s.control.key
                    if (!report.passed) {
                        failed += s.control.key
                        notes += "${s.control.label} at ${s.value}: ${report.message}"
                    }
                }
            }
            sizes += ProxySizeResult(factor, defaultPassed, failed, checked, notes.joinToString("\n"))
        }
        return ProxyCheckOutcome.Checked(ProxyCheckResult(sizes), measures, frame)
    }

    /** The markdown rows for docs/results/proxies.md. */
    fun table(engineId: String, version: String, machine: String, measures: List<ProxyMeasure>): String = buildString {
        appendLine("| Engine | Version | Machine | Proxy | Control | Value | Median | Mean | 99th | Bias R/G/B | Result |")
        appendLine("|---|---|---|---|---|---|---|---|---|---|---|")
        for (m in measures) {
            val r = m.report
            val bias = if (r.bias.size == 3) r.bias.joinToString("/") { "%+.2f".format(it) } else "-"
            appendLine(
                "| $engineId | $version | $machine | 1/${m.factor} | ${m.control?.let { "${it.label} (`${it.key}`)" } ?: "default"} | " +
                    "${m.value ?: "-"} | %.2f | %.2f | %.2f | $bias | ${r.verdict} |".format(r.median, r.mean, r.percentile99),
            )
        }
    }
}
