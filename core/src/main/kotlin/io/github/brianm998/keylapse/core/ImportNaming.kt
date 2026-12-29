package io.github.brianm998.keylapse.core

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Names for files and folders created by card import (D15). Pure functions, no I/O. */
object ImportNaming {
    const val MAX_NAME_LENGTH = 100

    private val stampFormat = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT)
    private val dateFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT)
    private val reserved = Regex("(?i)(CON|PRN|AUX|NUL|COM[0-9]|LPT[0-9])")
    private const val FORBIDDEN = "/\\:*?\"<>|"

    /** `YYYYMMDD-HHMMSS_<original>` when [rename] is on and the time is known; else [original]. */
    fun fileName(original: String, localTime: LocalDateTime?, rename: Boolean): String {
        if (!rename || localTime == null) return original
        val prefix = stampFormat.format(localTime) + "_"
        return if (original.startsWith(prefix)) original else prefix + original
    }

    /** Puts `-n` before the extension: `A_B.ARW` becomes `A_B-2.ARW`. */
    fun alternative(name: String, n: Int): String {
        val dot = name.lastIndexOf('.')
        return if (dot <= 0) "$name-$n" else name.substring(0, dot) + "-$n" + name.substring(dot)
    }

    /** `2026-12-28_Name` with [datePrefix] and a time; the name alone otherwise. */
    fun folderName(sequenceName: String, firstLocalTime: LocalDateTime?, datePrefix: Boolean): String {
        if (!datePrefix || firstLocalTime == null) return sequenceName
        return dateFormat.format(firstLocalTime) + "_" + sequenceName
    }

    /** A name safe on macOS, Linux and Windows, or null when nothing is left. */
    fun cleanName(text: String): String? {
        val sb = StringBuilder()
        var inSpace = false
        for (c in text.trim()) {
            if (c.isWhitespace()) {
                if (!inSpace) sb.append('-')
                inSpace = true
                continue
            }
            inSpace = false
            sb.append(if (c in FORBIDDEN || c.isISOControl()) '_' else c)
        }
        var s = sb.toString().trimStart('.').trimEnd('.', ' ')
        if (s.isEmpty()) return null
        if (reserved.matches(s.substringBefore('.'))) s = "_$s"
        if (s.length > MAX_NAME_LENGTH) {
            var end = MAX_NAME_LENGTH
            if (Character.isHighSurrogate(s[end - 1]) && Character.isLowSurrogate(s[end])) end--
            s = s.substring(0, end).trimEnd('.', ' ')
        }
        return s.ifEmpty { null }
    }
}
