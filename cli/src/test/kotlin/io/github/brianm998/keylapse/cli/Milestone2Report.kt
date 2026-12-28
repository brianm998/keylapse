package io.github.brianm998.keylapse.cli

import java.nio.file.Files
import java.nio.file.Path

enum class CheckStatus(val word: String) { PASSED("passed"), FAILED("failed"), NOT_RUN("not run") }

/** One Milestone 2 criterion: a stable [id] and the wording from STARTUP.md or the acceptance task. */
data class Criterion(val id: String, val text: String)

data class CheckRow(val id: String, val status: CheckStatus, val detail: String, val versions: String, val date: String)

/**
 * Keeps the result of each real check in a small state file (so a later run, such as the permission-refused one,
 * adds to the earlier ones) and writes docs/results/milestone-2.md. Text is cleaned of personal paths first.
 */
class Milestone2Report(private val state: Path, private val hidden: Map<String, String> = emptyMap()) {
    private val rows = LinkedHashMap<String, CheckRow>()

    init {
        if (Files.isRegularFile(state)) {
            for (line in Files.readAllLines(state)) {
                val p = line.split('\t')
                if (p.size == 5) rows[p[0]] = CheckRow(p[0], CheckStatus.valueOf(p[1]), p[2], p[3], p[4])
            }
        }
    }

    /** Replaces the row for [id]. A "not run" never overwrites a real result from an earlier run. */
    fun record(id: String, status: CheckStatus, detail: String, versions: String, date: String) {
        require(CRITERIA.any { it.id == id }) { "Unknown criterion $id" }
        val old = rows[id]
        if (status == CheckStatus.NOT_RUN && old != null && old.status != CheckStatus.NOT_RUN) return
        rows[id] = CheckRow(id, status, clean(detail), clean(versions), date)
        Files.createDirectories(state.toAbsolutePath().parent)
        Files.write(state, rows.values.map { listOf(it.id, it.status.name, it.detail, it.versions, it.date).joinToString("\t") })
    }

    fun row(id: String): CheckRow? = rows[id]

    /** Replaces known private strings (home folder, sequence folder, scratch folder) and flattens line breaks. */
    fun clean(text: String): String {
        var t = text
        for ((secret, label) in hidden.entries.sortedByDescending { it.key.length }) if (secret.isNotBlank()) t = t.replace(secret, label)
        t = t.replace(Regex("""/(Users|home)/[^/\s'"]+"""), "<home>").replace(Regex("""[A-Za-z]:\\Users\\[^\\\s]+"""), "<home>")
        return t.replace('\t', ' ').replace(Regex("""\s*[\r\n]+\s*"""), " ").trim()
    }

    fun markdown(machine: String): String = buildString {
        appendLine("# Milestone 2 acceptance (real runs)")
        appendLine()
        appendLine("Written by `scripts/real-checks.sh`; do not edit by hand. Each row is passed, failed or not run, with the versions and the date of that run.")
        appendLine("A row that was not run says why. Nothing here is a claim beyond what the row's detail records.")
        appendLine()
        appendLine("Machine: $machine")
        appendLine()
        appendLine("| Criterion | Result | Versions | Date | Detail |")
        appendLine("|---|---|---|---|---|")
        for (c in CRITERIA) {
            val r = rows[c.id]
            val status = r?.status ?: CheckStatus.NOT_RUN
            val detail = r?.detail ?: "Not run: no result recorded yet. Run scripts/real-checks.sh on the coordinator Mac."
            appendLine("| ${cell(c.text)} | **${status.word}** | ${cell(r?.versions.orEmpty())} | ${r?.date.orEmpty()} | ${cell(detail)} |")
        }
        val count = CheckStatus.entries.associateWith { s -> CRITERIA.count { (rows[it.id]?.status ?: CheckStatus.NOT_RUN) == s } }
        appendLine()
        appendLine("Totals: ${count[CheckStatus.PASSED]} passed, ${count[CheckStatus.FAILED]} failed, ${count[CheckStatus.NOT_RUN]} not run.")
    }

    private fun cell(text: String) = text.replace("|", "\\|")

    companion object {
        val CRITERIA = listOf(
            Criterion("default-table", "Every row of the default-engine table is tested, and Linux always defaults to RawTherapee (fakes)"),
            Criterion("windows-spike", "The Windows spike says, with evidence, whether each Adobe program can be driven there"),
            Criterion("previews-500", "500 DNG Converter previews render in chunks, with time recorded"),
            Criterion("damaged-raw", "A damaged raw copy is caught although the converter exits with code 0"),
            Criterion("hang-recovery", "A simulated hang recovers"),
            Criterion("ps-bitdepth", "Photoshop finals pass the bit-depth check"),
            Criterion("ps-settings", "Photoshop finals pass the settings check"),
            Criterion("ps-preview-match", "Photoshop finals match DNG Converter previews within the limits in guide 8.3"),
            Criterion("ps-frames-prores", "Frames 1 to 25 render through Photoshop into a valid ProRes file"),
            Criterion("ps-open-documents", "A document opened in Photoshop beforehand is still open and unchanged afterwards"),
            Criterion("automation-refused", "With automation permission refused, the guidance appears"),
            Criterion("camera-regression", "A regression test catches the CameraRAWSettingsType.CAMERA mistake (fakes)"),
            Criterion("xmp-roundtrip", "Unknown XMP elements survive a round trip (fakes and files)"),
            Criterion("sliders-real", "Each exposed slider is confirmed on real renders to change the render"),
            Criterion("eight-bit-label", "Without Photoshop, the tool labels Adobe output \"8-bit final\" (fakes)"),
            Criterion("version-warning", "A changed engine version triggers a warning, and versions never mix within one render (fakes)"),
            Criterion("rawtherapee-verify", "RawTherapee passes the same bit-depth, settings and preview-match checks on real files"),
            Criterion("source-unchanged", "The source folder is identical before and after (names, sizes, times, SHA-256)"),
        )
    }
}
