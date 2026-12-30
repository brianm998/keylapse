package io.github.brianm998.keylapse.corpus.run

import io.github.brianm998.keylapse.core.deflicker.FlickerMeasurement
import io.github.brianm998.keylapse.core.deflicker.FlickerVerdict
import kotlin.math.abs

/** Plain-text flicker report: the verdict, the numbers and the worst frames with their values. */
object FlickerReport {
    fun text(m: FlickerMeasurement, verdict: FlickerVerdict): String = buildString {
        when (verdict) {
            FlickerVerdict.Pass -> appendLine("flicker: pass")
            is FlickerVerdict.Fail -> {
                appendLine("flicker: FAIL")
                verdict.reasons.forEach { appendLine("  $it") }
            }
            is FlickerVerdict.NotJudged -> appendLine("flicker: not judged (${verdict.reason})")
        }
        appendLine("  frames: ${m.frames}, unusable (clipped or too dark): ${m.unusableFrames}, regions measured: ${m.regionsMeasured}")
        appendLine("  RMS %.3f EV (%s), largest jump %.3f EV (%s)".format(m.rmsEv, m.rmsRegion, m.jumpEv, m.jumpRegion))
        if (m.worst.isNotEmpty()) {
            appendLine("  worst frames:")
            for (w in m.worst) appendLine("    frame %d: %+.3f EV (%s)".format(w.frame, w.deviationEv, w.region))
        }
    }

    /** True only for a real fail; not judged is neither. */
    fun failed(verdict: FlickerVerdict) = verdict is FlickerVerdict.Fail
}
