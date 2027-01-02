package io.github.brianm998.keylapse.cli

import java.util.Locale

/** The Markdown report of [WhiteBalanceCheck]. Only sequence labels, frame numbers and numbers: no path, file name or photo metadata. */
object WhiteBalanceReport {
    private fun f2(x: Double) = String.format(Locale.ROOT, "%.2f", x)
    private fun f3(x: Double) = String.format(Locale.ROOT, "%+.3f", x)
    private fun g(x: Double) = String.format(Locale.ROOT, "%.0f", x)
    private fun tint(x: Double) = String.format(Locale.ROOT, "%.3f", x)

    fun render(outcome: WhiteBalanceOutcome, environment: List<String>): String {
        val out = StringBuilder()
        out.appendLine("# White balance conversion against the local corpus")
        out.appendLine()
        for (line in environment) out.appendLine(line)
        out.appendLine()
        when (outcome) {
            is WhiteBalanceOutcome.Skipped -> {
                out.appendLine("**SKIPPED**: ${outcome.reason}. Nothing was measured; this is not a pass.")
                return out.toString()
            }
            is WhiteBalanceOutcome.Done -> Unit
        }
        out.appendLine("Errors are in stops (log2). Settings part: the raw R/G and B/G of the converted settings, and of today's rule (temperature copied, tint at its default), against the raw R/G and B/G of the owner's settings in the target engine, through the engine's own model and the camera's colour matrices. Render part: previews of each target engine against the preview of the source engine at the owner's settings, with every other control at its default; mean Lab a/b distance over a 48 x 48 grid of cells that are neither clipped nor near black in both pictures, and the R/G and B/G error of the mean linear RGB (picture minus reference; negative is less red or blue).")
        out.appendLine("Frames the owner had marked \"to review\" in the target or source engine are listed apart and are in no median.")
        for (s in (outcome as WhiteBalanceOutcome.Done).sequences) {
            out.appendLine()
            out.appendLine("## ${s.label} (${s.frames} frames${if (s.typicalCamera) ", typical camera colour" else ""})")
            for (d in s.directions) direction(out, d)
        }
        return out.toString()
    }

    private fun direction(out: StringBuilder, d: DirectionResult) {
        out.appendLine()
        out.appendLine("### ${d.from} to ${d.to}")
        out.appendLine()
        out.appendLine("Settings part: ${d.counted.size} frames counted, ${d.review.size} to review.")
        if (d.counted.isNotEmpty()) {
            out.appendLine()
            out.appendLine("| Settings | Median R | Median B | Median worst | Max worst |")
            out.appendLine("|---|---|---|---|---|")
            for ((name, pick) in listOf<Pair<String, (SettingsRow) -> StopError>>("converted" to { it.convertedError }, "today's rule" to { it.copiedError })) {
                val st = StopStats(d.counted.map(pick))
                out.appendLine("| $name | ${f2(st.medianR)} | ${f2(st.medianB)} | ${f2(st.medianWorst)} | ${f2(st.maxWorst)} |")
            }
        }
        if (d.review.isNotEmpty()) {
            out.appendLine()
            out.appendLine("To review, kept out of the medians:")
            out.appendLine()
            out.appendLine("| Frame | Owner's setting | Converted | Converted R / B | Today's rule R / B |")
            out.appendLine("|---|---|---|---|---|")
            for (r in d.review) {
                out.appendLine("| ${r.frame} | ${g(r.owner.temperature)} K, ${tint(r.owner.tint)} | ${g(r.converted.temperature)} K, ${tint(r.converted.tint)} | ${f3(r.convertedError.r)} / ${f3(r.convertedError.b)} | ${f3(r.copiedError.r)} / ${f3(r.copiedError.b)} |")
            }
        }
        out.appendLine()
        val render = d.render
        if (render == null) {
            out.appendLine("Render part: skipped, ${d.renderSkipped}.")
            return
        }
        out.appendLine("Render part: ${render.rows.size} frames spread over the range of temperatures (frames ${render.rows.joinToString(", ") { it.frame.toString() }}).")
        out.appendLine()
        out.appendLine("| Settings | Frames | Mean a/b | Median a/b | Max a/b | Median R/G | Median B/G | Median worst | Max worst |")
        out.appendLine("|---|---|---|---|---|---|---|---|---|")
        for ((name, pick) in listOf<Pair<String, (RenderRow) -> Look?>>("copied" to { it.copied }, "hand-set" to { it.handSet }, "converted" to { it.converted })) {
            val looks = render.rows.mapNotNull(pick)
            if (looks.isEmpty()) { out.appendLine("| $name | 0 | no picture could be compared | | | | | | |"); continue }
            val st = LookStats(looks)
            out.appendLine("| $name | ${st.count} | ${f2(st.meanAb)} | ${f2(st.medianAb)} | ${f2(st.maxAb)} | ${f3(st.medianRg)} | ${f3(st.medianBg)} | ${f2(st.medianWorst)} | ${f2(st.maxWorst)} |")
        }
        if (render.sweep.isNotEmpty()) {
            out.appendLine()
            out.appendLine("Green sweep (converted settings with the target's Green times the factor):")
            out.appendLine()
            out.appendLine("| Green x | Frames | Median R/G | Median B/G | Median worst | Mean a/b |")
            out.appendLine("|---|---|---|---|---|---|")
            for (row in render.sweep) {
                if (row.looks.isEmpty()) { out.appendLine("| ${String.format(Locale.ROOT, "%.3f", row.factor)} | 0 | no picture could be compared | | | |"); continue }
                val st = LookStats(row.looks)
                out.appendLine("| ${String.format(Locale.ROOT, "%.3f", row.factor)} | ${st.count} | ${f3(st.medianRg)} | ${f3(st.medianBg)} | ${f2(st.medianWorst)} | ${f2(st.meanAb)} |")
            }
        }
    }
}
