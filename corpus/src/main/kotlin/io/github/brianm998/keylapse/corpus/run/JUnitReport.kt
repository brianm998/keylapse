package io.github.brianm998.keylapse.corpus.run

import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Locale

/** JUnit XML with one test case per case and engine. Names and messages hold neutral labels only. */
object JUnitReport {
    fun render(report: RunReport, suiteName: String = "keylapse corpus"): String {
        val total = report.results.sumOf { it.seconds }
        val sb = StringBuilder()
        sb.append("""<?xml version="1.0" encoding="UTF-8"?>""").append('\n')
        sb.append("<testsuites>\n")
        sb.append(
            """  <testsuite name="${esc(suiteName)}" tests="${report.results.size}" failures="${report.failed}" errors="0" skipped="${report.skipped}" time="${time(total)}">""",
        ).append('\n')
        for (r in report.results) {
            sb.append("""    <testcase classname="${esc(r.suite)}" name="${esc(r.name)}" time="${time(r.seconds)}">""")
            when (r.status) {
                Status.PASSED -> Unit
                Status.FAILED -> sb.append("""<failure message="${esc(r.message.orEmpty())}"/>""")
                Status.SKIPPED -> sb.append("""<skipped message="${esc(r.message.orEmpty())}"/>""")
            }
            if (r.notes.isNotEmpty()) sb.append("<system-out>").append(esc(r.notes.joinToString("\n"))).append("</system-out>")
            sb.append("</testcase>\n")
        }
        sb.append("  </testsuite>\n</testsuites>\n")
        return sb.toString()
    }

    fun write(file: Path, report: RunReport) {
        val dir = file.toAbsolutePath().parent
        Files.createDirectories(dir)
        val temp = Files.createTempFile(dir, file.fileName.toString(), ".tmp")
        try {
            Files.writeString(temp, render(report))
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private fun time(seconds: Double) = String.format(Locale.ROOT, "%.3f", seconds)

    private fun esc(text: String): String = buildString {
        for (c in text) when {
            c == '&' -> append("&amp;")
            c == '<' -> append("&lt;")
            c == '>' -> append("&gt;")
            c == '"' -> append("&quot;")
            c == '\n' || c == '\t' || c.code >= 0x20 -> append(c)
            else -> append(' ')
        }
    }
}
