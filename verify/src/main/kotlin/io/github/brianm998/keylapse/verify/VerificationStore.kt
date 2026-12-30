package io.github.brianm998.keylapse.verify

import io.github.brianm998.keylapse.engine.PhotoFormat
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Clock
import java.time.Instant
import java.util.Properties
import java.util.UUID

/** The combined result of the bit-depth and settings checks for one engine version on one machine. */
data class VerificationRecord(
    val engineId: String,
    val version: String,
    val machineId: String,
    val date: Instant,
    val bitDepth: BitDepthVerdict,
    val settings: SettingsVerdict,
    val bitDepthMessage: String,
    val settingsMessage: String,
    val previewMatch: PreviewVerdict = PreviewVerdict.INCONCLUSIVE,
    val previewMatchMessage: String = "Preview match not checked.",
) {
    /** True when the previews matched the finals at every exposure tried (docs/technical-guide.md 8.3). */
    val previewMatched: Boolean get() = previewMatch == PreviewVerdict.PASS

    /** Only a record where both checks passed allows the engine to be described as 16-bit. */
    val passed: Boolean get() = bitDepth == BitDepthVerdict.PASS && settings == SettingsVerdict.PASS

    /**
     * The one rule for whether a render in [format] may start on this record, for the CLI and the app. The settings
     * check must always pass. Only a 16-bit choice also needs the bit-depth check: a failed or inconclusive one does
     * not stop an 8-bit render, which is never described as 16-bit.
     */
    fun allows(format: PhotoFormat): Boolean =
        settings == SettingsVerdict.PASS && (format.bitsPerSample != 16 || bitDepth == BitDepthVerdict.PASS)
}

/**
 * Keeps verification results in [folder], keyed by engine ID, exact engine version and this machine's random ID
 * (made on first use and kept in `machine-id`; no serial number is read). A different version finds nothing, so
 * an engine update is unverified until it is checked again. A results file that cannot be read in full is treated
 * as empty, that is, as "not verified". Writes go to a temporary file that is then renamed over the old one.
 */
class VerificationStore(private val folder: Path, private val clock: Clock = Clock.systemUTC()) {
    private val lock = Any()

    /** This machine's ID, created in the storage folder if missing or unreadable. */
    val machineId: String
        get() = synchronized(lock) { readMachineId() ?: createMachineId() }

    /** The stored result for this engine version on this machine, or null (not verified). */
    fun lookup(engineId: String, version: String): VerificationRecord? = synchronized(lock) {
        val machine = readMachineId() ?: return null
        load().firstOrNull { it.engineId == engineId && it.version == version && it.machineId == machine }
    }

    /** True only when a stored result for exactly this version on this machine passed both checks. */
    fun isVerified16Bit(engineId: String, version: String): Boolean = lookup(engineId, version)?.passed == true

    /** Stores the outcome of both checks, replacing any older result for the same engine, version and machine. */
    fun save(
        engineId: String,
        version: String,
        bitDepth: BitDepthReport,
        settings: SettingsReport,
        preview: PreviewMatchSummary = PreviewMatchSummary(PreviewVerdict.INCONCLUSIVE, "Preview match not checked."),
    ): VerificationRecord = synchronized(lock) {
        val machine = readMachineId() ?: createMachineId()
        val record = VerificationRecord(
            engineId, version, machine, clock.instant(), bitDepth.verdict, settings.verdict, bitDepth.message, settings.message,
            preview.verdict, preview.message,
        )
        val kept = load().filterNot { it.engineId == engineId && it.version == version && it.machineId == machine }
        write(kept + record)
        record
    }

    private val resultsFile: Path get() = folder.resolve(RESULTS)

    private fun readMachineId(): String? = try {
        Files.readString(folder.resolve(MACHINE)).trim().takeIf { runCatching { UUID.fromString(it) }.isSuccess }
    } catch (_: IOException) {
        null
    }

    private fun createMachineId(): String {
        val id = UUID.randomUUID().toString()
        atomicWrite(folder.resolve(MACHINE)) { Files.writeString(it, id + "\n") }
        return id
    }

    private fun load(): List<VerificationRecord> = try {
        val p = Properties()
        Files.newBufferedReader(resultsFile).use { p.load(it) }
        if (p.getProperty("format") != FORMAT) {
            emptyList()
        } else {
            val n = p.getProperty("count")!!.toInt()
            if (n < 0 || p.size != 2 + n * FIELDS.size) {
                emptyList()
            } else {
                List(n) { i ->
                    fun f(name: String) = p.getProperty("r$i.$name")!!
                    VerificationRecord(
                        f("engine"), f("version"), f("machine"), Instant.parse(f("date")),
                        BitDepthVerdict.valueOf(f("bitDepth")), SettingsVerdict.valueOf(f("settings")),
                        f("bitDepthMessage"), f("settingsMessage"),
                        PreviewVerdict.valueOf(f("previewMatch")), f("previewMatchMessage"),
                    ).also { require(it.engineId.isNotBlank() && it.version.isNotBlank()) }
                }
            }
        }
    } catch (_: Exception) {
        emptyList()
    }

    private fun write(records: List<VerificationRecord>) {
        val p = Properties()
        p.setProperty("format", FORMAT)
        p.setProperty("count", records.size.toString())
        records.forEachIndexed { i, r ->
            p.setProperty("r$i.engine", r.engineId)
            p.setProperty("r$i.version", r.version)
            p.setProperty("r$i.machine", r.machineId)
            p.setProperty("r$i.date", r.date.toString())
            p.setProperty("r$i.bitDepth", r.bitDepth.name)
            p.setProperty("r$i.settings", r.settings.name)
            p.setProperty("r$i.bitDepthMessage", r.bitDepthMessage)
            p.setProperty("r$i.settingsMessage", r.settingsMessage)
            p.setProperty("r$i.previewMatch", r.previewMatch.name)
            p.setProperty("r$i.previewMatchMessage", r.previewMatchMessage)
        }
        atomicWrite(resultsFile) { tmp -> Files.newBufferedWriter(tmp).use { p.store(it, "Keylapse engine verification results") } }
    }

    private fun atomicWrite(target: Path, writer: (Path) -> Unit) {
        Files.createDirectories(folder)
        val tmp = Files.createTempFile(folder, target.fileName.toString(), ".tmp")
        try {
            writer(tmp)
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    companion object {
        const val RESULTS = "engine-verification.properties"
        const val MACHINE = "machine-id"
        private const val FORMAT = "keylapse-verification-2"
        private val FIELDS = listOf("engine", "version", "machine", "date", "bitDepth", "settings", "bitDepthMessage", "settingsMessage", "previewMatch", "previewMatchMessage")
    }
}

/** The outcome of the preview-match check over all exposures tried. */
data class PreviewMatchSummary(val verdict: PreviewVerdict, val message: String)
