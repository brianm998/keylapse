package io.github.brianm998.keylapse.engine.adobe.lightroom

import io.github.brianm998.keylapse.process.Ending
import io.github.brianm998.keylapse.process.JobLog
import io.github.brianm998.keylapse.process.ProcessRunner
import io.github.brianm998.keylapse.process.ProcessSpec
import io.github.brianm998.keylapse.process.Verdict
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.time.Duration.Companion.minutes

/** No catalog could be made. The message is meant for the user. */
class CatalogException(message: String) : Exception(message)

/**
 * Makes an empty Lightroom catalog with the structure of one the user already has, so it always fits the installed
 * version and nothing made by Adobe is shipped. Evidence: docs/spikes/lightroom-classic.md.
 *
 * The user's catalog is only read, by macOS's own `sqlite3`, and no photo, keyword, collection of theirs or personal
 * setting is copied. Lightroom must be closed.
 */
class CatalogBuilder(private val sqlite: List<String> = listOf("/usr/bin/sqlite3")) {
    /** Writes the new catalog to [target], which must not exist. Throws [CatalogException] with the reason when it cannot. */
    @OptIn(ExperimentalPathApi::class)
    suspend fun build(source: Path, target: Path): Unit = withContext(Dispatchers.IO) {
        val from = check(source)
        val folder = target.toAbsolutePath().normalize().parent
        require(Files.notExists(target, NOFOLLOW_LINKS)) { "Cannot replace $target" }
        Files.createDirectories(folder)
        require(folder.toRealPath() != from.parent) { "A new catalog is never made beside the user's own" }
        val before = stamp(from)
        val work = Files.createTempDirectory(folder, ".catalog-")
        try {
            Files.writeString(work.resolve(SCRIPT), script(from))
            // `-init` keeps the user's own ~/.sqliterc out. Everything else is in the script and relative to [work],
            // so no path has to survive being passed as an argument.
            val command = sqlite + listOf("-batch", "-bail", "-init", "/dev/null", NEW, ".read $SCRIPT")
            val run = JobLog(work.resolve("sqlite3.log")).use {
                ProcessRunner().run(ProcessSpec(command, work, totalTimeout = 2.minutes), it) { Verdict.Accepted }
            }
            if (run.startError != null) throw CatalogException("macOS's sqlite3 could not be started: ${run.startError}")
            if (run.ending != Ending.EXITED) throw CatalogException("Reading the Lightroom catalog ${from.fileName} took too long.")
            val error = run.tail.lastOrNull { it.startsWith("err| ") }?.removePrefix("err| ")
            // What it wrote decides, not the exit code.
            val problem = problem(work)
            if (problem != null) throw CatalogException("The Lightroom catalog ${from.fileName} could not be used: ${error ?: problem}.")
            if (stamp(from) != before || hasPendingChanges(from)) throw CatalogException(inUse(from))
            // A plain move never replaces.
            Files.move(work.resolve(NEW), target)
        } catch (e: IOException) {
            throw CatalogException("The new Lightroom catalog could not be written: ${e.message ?: e}")
        } finally {
            work.deleteRecursively()
        }
    }

    private fun check(source: Path): Path {
        if (!Files.isRegularFile(source)) {
            throw CatalogException("The Lightroom catalog $source is not there. Open Lightroom Classic once, then quit it.")
        }
        val from = source.toRealPath()
        val start = try {
            Files.newInputStream(from).use { it.readNBytes(HEADER.size) }
        } catch (e: IOException) {
            throw CatalogException("The Lightroom catalog ${from.fileName} cannot be read: ${e.message ?: e}")
        }
        if (!start.contentEquals(HEADER)) throw CatalogException("${from.fileName} is damaged or is not a Lightroom catalog.")
        if (hasPendingChanges(from)) throw CatalogException(inUse(from))
        return from
    }

    /** `immutable=1` ignores the write-ahead file, so a catalog with changes still in it is not read. Lightroom empties it on quitting. */
    private fun hasPendingChanges(catalog: Path): Boolean {
        val wal = catalog.resolveSibling("${catalog.fileName}-wal")
        return Files.exists(wal) && Files.size(wal) > 0
    }

    private fun inUse(catalog: Path) =
        "The Lightroom catalog ${catalog.fileName} is open, or Lightroom did not close it properly. Open it in Lightroom Classic, quit Lightroom, then try again."

    private fun stamp(file: Path) = Files.size(file) to Files.getLastModifiedTime(file)

    /** Why the files `sqlite3` left are not a good catalog, or null when they are. */
    private fun problem(work: Path): String? {
        fun result(name: String) = work.resolve(name).takeIf { Files.isRegularFile(it) }?.let { Files.readString(it) }
        val missing = result(COMPARED) ?: return "it has no Lightroom structure"
        return when {
            missing != "0 1" -> "its structure could not be copied"
            result(CHECKED) != "ok" -> "the copy of its structure did not pass the check"
            !Files.isRegularFile(work.resolve(NEW)) -> "no new catalog was written"
            else -> null
        }
    }

    private fun script(source: Path): String {
        // The address is ASCII and percent-encoded; a quote in it is legal there but not in SQL.
        val address = (source.toUri().toASCIIString() + "?immutable=1").replace("'", "''")
        val definitions = "type, name, sql from src.sqlite_master where sql is not null and name not like 'sqlite\\_%' escape '\\'"
        fun write(file: String, types: String, order: String) =
            "select writefile('$file', group_concat(sql || ';', char(10))) from (select $definitions and type in ($types) order by $order);"
        val settings = SETTINGS.joinToString("\n") { name ->
            "$INSERT_SETTING '${uuid()}', name, value from src.Adobe_variablesTable where name = '$name' order by id_local limit 1;"
        }
        return """
            pragma page_size = 4096;
            attach '$address' as src;
            ${write("tables.sql", "'table'", "rowid")}
            ${write("rest.sql", "'index', 'trigger', 'view'", "case type when 'index' then 1 when 'trigger' then 2 else 3 end, rowid")}
            begin;
            .read tables.sql
            insert into main.MigrationSchemaVersion select * from src.MigrationSchemaVersion;
            insert into main.AgLibraryKeyword select * from src.AgLibraryKeyword where parent is null and name is null;
            insert into main.AgLibraryCollection select * from src.AgLibraryCollection
                where creationId = 'com.adobe.ag.library.collection' and systemOnly = 1;
            %SETTINGS%
            $INSERT_SETTING '${uuid()}', 'Adobe_storeProviderID', '${uuid()}';
            $INSERT_SETTING '${uuid()}', '$BACKUPS', '$NO_BACKUPS';
            .read rest.sql
            commit;
            select writefile('$COMPARED',
                (select count(*) from (select $definitions except select type, name, sql from main.sqlite_master)) || ' ' ||
                (select count(*) from main.Adobe_variablesTable where name = 'Adobe_DBVersion' and value is not null));
            detach src;
            select writefile('$CHECKED', group_concat(integrity_check)) from pragma_integrity_check;
        """.trimIndent().replace("%SETTINGS%", settings) + "\n"
    }

    private fun uuid() = UUID.randomUUID().toString().uppercase()

    private companion object {
        val HEADER = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
        const val SCRIPT = "build.sql"
        const val NEW = "new.lrcat"
        const val COMPARED = "compared.txt"
        const val CHECKED = "checked.txt"
        const val INSERT_SETTING =
            "insert into main.Adobe_variablesTable (id_local, id_global, name, value) select (select coalesce(max(id_local), 0) + 1 from main.Adobe_variablesTable),"

        /**
         * Without it Lightroom takes its default, once a week, and may ask on quitting whether to back up. It then
         * stays open until someone answers. This is only for Keylapse's own catalog, which is deleted after the export.
         */
        const val BACKUPS = "AgLibrary_BackupPeriodicity"
        const val NO_BACKUPS = "libraryBackupPeriodicity_never"

        /**
         * The only settings copied. The others hold the owner's name, a sync account, folder paths and a hardware
         * address; and with every harmless one copied too, Lightroom did not start the plug-in.
         */
        val SETTINGS = listOf(
            "Adobe_CrsVersion", "Adobe_DBVersion", "Adobe_entityIDCounter", "AgLibraryKeyword_rootTagID",
            "AgMetadata_autoWriteXmp", "CullingSchemaVersion", "LR4ToneCurvesOkOrWereRepaired",
            "didRepairLR4StackData", "libraryDefaultSmartCollectionsHaveBeenAdded",
        )
    }
}
