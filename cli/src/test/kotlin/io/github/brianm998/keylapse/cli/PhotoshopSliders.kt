package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.verify.ControlResult
import io.github.brianm998.keylapse.verify.SettingsVerdict
import io.github.brianm998.keylapse.verify.SliderCheck
import java.nio.file.Files
import java.nio.file.Path

/** What the Photoshop slider check found: one [status] for the `sliders-real` row, its [detail], and the table for docs/results/controls.md. */
data class PhotoshopSliderOutcome(val status: CheckStatus, val detail: String, val table: String, val versions: String, val date: String)

/**
 * The slider check through Photoshop finals (task 4492). The caller makes [engine] only when Photoshop was asked for
 * and found; without it [notRunReason] says why, and nothing here renders. The controls come from the engine's own
 * exposed list (every one that is not a shared control), so controls exposed later are covered without a change here.
 */
object PhotoshopSliders {
    suspend fun run(
        engine: RawEngine?,
        notRunReason: String?,
        engineVersion: String,
        photoshopVersion: String,
        sample: Path?,
        machine: String,
        date: String,
        clean: (String) -> String = { it },
    ): PhotoshopSliderOutcome {
        val versions = "Photoshop $photoshopVersion"
        fun notRun(why: String) = PhotoshopSliderOutcome(CheckStatus.NOT_RUN, "Not run: $why", "", versions, date)
        if (engine == null) return notRun(notRunReason ?: "Photoshop was not used")
        if (sample == null) return notRun("no raw file to render")
        val exposed = engine.controls(engineVersion).filter { it.shared == null }
        if (exposed.isEmpty()) return notRun("the engine exposes no control beyond the shared ones, so there is nothing to render")
        val results: List<ControlResult> = try {
            SliderCheck.run(engine, engineVersion, sample, exposed)
        } catch (e: Exception) {
            return notRun("the render stopped: ${clean(e.message ?: e.javaClass.simpleName)}")
        }
        val byKey = results.associateBy { it.control.key }
        val unrendered = exposed.filter { it.key !in byKey }
        val table = SliderCheck.table("adobe", versions, machine, results)
        val parts = results.map { "${it.control.label} (${it.control.key}): ${it.verdict}${if (it.verdict == SettingsVerdict.PASS) "" else " - ${clean(it.message)}"}" } +
            unrendered.map { "${it.label} (${it.key}): not rendered" }
        val summary = parts.joinToString("; ")
        val status = when {
            unrendered.isNotEmpty() || results.any { it.verdict == SettingsVerdict.FAIL } -> CheckStatus.FAILED
            results.any { it.verdict == SettingsVerdict.INCONCLUSIVE } -> CheckStatus.NOT_RUN
            else -> CheckStatus.PASSED
        }
        val detail = when (status) {
            CheckStatus.PASSED -> "Photoshop finals: every exposed control changed the render. $summary"
            CheckStatus.FAILED -> "Photoshop finals: a control did not pass; hide it again. $summary"
            CheckStatus.NOT_RUN -> "Not run: Photoshop did not produce the renders. $summary"
        }
        return PhotoshopSliderOutcome(status, detail, table, versions, date)
    }

    /** One line a later `milestone2Real` run reads to set the `sliders-real` row. */
    fun write(file: Path, outcome: PhotoshopSliderOutcome, clean: (String) -> String) {
        Files.createDirectories(file.toAbsolutePath().parent)
        Files.writeString(file, listOf(outcome.status.name, outcome.date, clean(outcome.versions), clean(outcome.detail)).joinToString("\t") + "\n")
    }

    fun read(file: Path?): PhotoshopSliderOutcome? {
        if (file == null || !Files.isRegularFile(file)) return null
        val p = Files.readString(file).trimEnd('\n').split('\t')
        if (p.size != 4) return null
        val status = CheckStatus.entries.firstOrNull { it.name == p[0] } ?: return null
        return PhotoshopSliderOutcome(status, p[3], "", p[2], p[1])
    }
}
