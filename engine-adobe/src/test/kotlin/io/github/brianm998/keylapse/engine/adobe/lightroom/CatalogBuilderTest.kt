package io.github.brianm998.keylapse.engine.adobe.lightroom

import io.github.brianm998.keylapse.platform.OperatingSystem
import io.github.brianm998.keylapse.platform.Platform
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.io.path.createTempDirectory
import kotlin.io.path.name
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A made-up catalog stands in for the user's; Lightroom is never started. */
class CatalogBuilderTest {
    private val sqlite = Path.of("/usr/bin/sqlite3")
    private val root: Path = createTempDirectory("keylapse-catalog")
    // Windows refuses a quote or a question mark in a file name; the other systems keep them.
    private val oddName = if (System.getProperty("os.name").startsWith("Windows")) "Ann's Été 100% #1" else "Ann's \"Été\" 100% #1?"
    private val theirs = Files.createDirectories(root.resolve(oddName))
    private val source = theirs.resolve("It's mine é.lrcat")
    private val target = root.resolve("cache").resolve("Keylapse.lrcat")

    @AfterTest fun cleanup() { root.toFile().deleteRecursively() }

    private fun needsSqlite() = assumeTrue(
        Platform.current().os == OperatingSystem.MACOS && Files.isExecutable(sqlite), "needs macOS's /usr/bin/sqlite3",
    )

    private fun sql(db: Path, text: String): String {
        // Run beside the file, so its odd folder name is never an argument.
        val plain = Files.writeString(root.resolve("in.sql"), text)
        val p = ProcessBuilder(sqlite.toString(), "-batch", "-bail", "-init", "/dev/null", db.name)
            .directory(db.parent.toFile()).redirectInput(plain.toFile()).redirectErrorStream(true).start()
        val out = p.inputStream.readAllBytes().toString(Charsets.UTF_8)
        assertEquals(0, p.waitFor(), out)
        return out.trim()
    }

    private fun theirCatalog(extra: String = "") = sql(
        source,
        """
        create table Adobe_variablesTable (id_local integer primary key, id_global unique not null, name, type, value not null default '');
        create table Adobe_images (
            id_local integer primary key, -- a comment; with a semicolon
            path
        );
        create table AgLibraryKeyword (id_local integer primary key, name, parent);
        create table AgLibraryCollection (id_local integer primary key, creationId, name, systemOnly not null default '');
        create table AgLibraryCollectionContent (id_local integer primary key, content);
        create table MigrationSchemaVersion (version);
        create table autoNumbered (id integer primary key autoincrement, x);
        create unique index byPath on Adobe_images (path);
        create view seen as select path from Adobe_images;
        create trigger onImage after insert on Adobe_images begin
            update Adobe_variablesTable set value = 'x;y' where name = 'x';
            delete from AgLibraryCollectionContent where id_local = 99;
        end;
        insert into Adobe_variablesTable (id_global, name, value) values ('SECRET-id', 'Adobe_DBVersion', '1504001'),
            ('b', 'Adobe_identityPlate', 'SECRET'), ('c', 'Adobe_lastScannedCatalogPath', '/Users/SECRET'),
            ('d', 'AgMetadata_autoWriteXmp', 0), ('e', 'Adobe_storeProviderID', 'SECRET-store'),
            ('f', 'AgLibrary_BackupPeriodicity', 'libraryBackupPeriodicity_oncePerWeek');
        insert into Adobe_images values (1, 'SECRET.arw');
        insert into AgLibraryKeyword values (1, null, null), (2, 'SECRET', 1), (3, 'SECRET', null);
        insert into AgLibraryCollection values (1, 'com.adobe.ag.library.collection', 'quick collection', 1.0),
            (2, 'com.adobe.ag.library.collection', 'SECRET', 0.0), (3, 'com.adobe.ag.library.smart_collection', 'SECRET', ''),
            (4, 'com.adobe.ag.library.smart_collection', 'SECRET', 1.0);
        insert into AgLibraryCollectionContent values (1, 'SECRET');
        insert into autoNumbered (x) values ('SECRET');
        insert into MigrationSchemaVersion values (7);
        $extra
        """.trimIndent(),
    )

    private fun hash(file: Path) = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))
    private fun names(folder: Path) = Files.list(folder).use { s -> s.map { it.name }.sorted().toList() }
    private fun build() = runBlocking { CatalogBuilder().build(source, target) }

    /** Runs the build, which must fail and leave nothing behind, and returns its message. */
    private fun refusal(): String {
        val message = assertFailsWith<CatalogException> { build() }.message!!
        if (Files.exists(target.parent)) assertEquals(emptyList(), names(target.parent))
        return message
    }

    @Test fun theNewCatalogHasTheStructureAndNothingPersonal() {
        needsSqlite()
        theirCatalog()
        val before = hash(source)
        val beside = names(theirs)
        build()

        assertContentEquals(before, hash(source))
        assertEquals(beside, names(theirs))
        assertEquals(listOf("Keylapse.lrcat"), names(target.parent), "no working files are left")
        assertFalse("SECRET" in Files.readAllBytes(target).toString(Charsets.ISO_8859_1))

        val shape = "select type, name, sql from sqlite_master order by type, name;"
        assertEquals(sql(source, shape), sql(target, shape))
        assertEquals("ok", sql(target, "pragma integrity_check;"))
        assertEquals("0", sql(target, "select count(*) from Adobe_images;"))
        assertEquals("1||", sql(target, "select * from AgLibraryKeyword;"))
        assertEquals("quick collection", sql(target, "select name from AgLibraryCollection;"))
        assertEquals("7", sql(target, "select version from MigrationSchemaVersion;"))
        assertEquals(
            "Adobe_DBVersion 1504001\nAgLibrary_BackupPeriodicity libraryBackupPeriodicity_never\nAgMetadata_autoWriteXmp 0",
            sql(target, "select name || ' ' || value from Adobe_variablesTable where name != 'Adobe_storeProviderID' order by name;"),
        )
        assertEquals("36", sql(target, "select length(value) from Adobe_variablesTable where name = 'Adobe_storeProviderID';"))
    }

    @Test fun anExistingFileIsNeverReplaced() {
        needsSqlite()
        theirCatalog()
        Files.createDirectories(target.parent)
        Files.writeString(target, "mine")
        assertFailsWith<IllegalArgumentException> { build() }
        assertEquals("mine", Files.readString(target))
    }

    @Test fun nothingIsMadeBesideTheUsersCatalog() {
        needsSqlite()
        theirCatalog()
        val beside = names(theirs)
        assertFailsWith<IllegalArgumentException> { runBlocking { CatalogBuilder().build(source, theirs.resolve("new.lrcat")) } }
        assertEquals(beside, names(theirs))
    }

    @Test fun changesNotYetInTheCatalogStopTheBuild() {
        needsSqlite()
        theirCatalog()
        val wal = theirs.resolve("${source.name}-wal")
        Files.writeString(wal, "pending")
        assertTrue("quit Lightroom" in refusal())
        // Lightroom leaves an empty one at times; that is fine.
        Files.write(wal, ByteArray(0))
        build()
        assertTrue(Files.isRegularFile(target))
    }

    @Test fun aMissingCatalogAndOneThatIsNoCatalogAreToldApart() {
        assertTrue("is not there" in refusal())
        Files.writeString(source, "not a database")
        assertTrue("is damaged or is not" in refusal())
        Files.write(source, ByteArray(0))
        assertTrue("is damaged or is not" in refusal())
    }

    @Test fun aDatabaseThatIsNotALightroomCatalogIsRefused() {
        needsSqlite()
        sql(source, "create table other (x); insert into other values (1);")
        assertTrue("could not be used" in refusal())
    }

    @Test fun aCatalogWithoutAVersionIsRefused() {
        needsSqlite()
        theirCatalog("delete from Adobe_variablesTable where name = 'Adobe_DBVersion';")
        assertTrue("could not be used" in refusal())
    }

    @Test fun aDamagedCatalogIsRefused() {
        needsSqlite()
        theirCatalog()
        val bytes = Files.readAllBytes(source)
        for (i in 100 until bytes.size) bytes[i] = 0x55
        Files.write(source, bytes)
        assertTrue("could not be used" in refusal())
    }

    @Test fun aMissingProgramIsNamed() {
        Files.write(source, "SQLite format 3\u0000".toByteArray() + ByteArray(100))
        val e = assertFailsWith<CatalogException> {
            runBlocking { CatalogBuilder(listOf(root.resolve("absent").toString())).build(source, target) }
        }
        assertTrue("could not be started" in e.message!!, e.message)
    }

    /** By hand only: KEYLAPSE_TEST_CATALOG is a copy of a catalog Lightroom made; the result goes to KEYLAPSE_TEST_CATALOG_OUT. */
    @Test fun aCatalogMadeByLightroom() {
        needsSqlite()
        val theirs = System.getenv("KEYLAPSE_TEST_CATALOG")
        val out = System.getenv("KEYLAPSE_TEST_CATALOG_OUT")
        assumeTrue(theirs != null && out != null, "needs KEYLAPSE_TEST_CATALOG and KEYLAPSE_TEST_CATALOG_OUT")
        runBlocking { CatalogBuilder().build(Path.of(theirs!!), Path.of(out!!)) }
        val shape = "select type, name, sql from sqlite_master where name not like 'sqlite%' order by type, name;"
        assertEquals(sql(Path.of(theirs), shape), sql(Path.of(out), shape))
    }
}
