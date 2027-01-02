package io.github.brianm998.keylapse.engine.adobe.lightroom

import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.AdobeProgram
import io.github.brianm998.keylapse.engine.Detection
import io.github.brianm998.keylapse.engine.EngineStoppedException
import io.github.brianm998.keylapse.engine.FinalsProgress
import io.github.brianm998.keylapse.engine.FinalsRef
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.OpenResult
import io.github.brianm998.keylapse.engine.PhotoFormat
import io.github.brianm998.keylapse.engine.adobe.AdobeEngine
import io.github.brianm998.keylapse.engine.adobe.AdobeInstall
import io.github.brianm998.keylapse.engine.adobe.AdobeSource
import io.github.brianm998.keylapse.engine.adobe.PhotoshopFinals
import io.github.brianm998.keylapse.engine.finalsRef
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createTempDirectory
import kotlin.io.path.name
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class LightroomFinalsTest {
    private val root = createTempDirectory("keylapse-été-lightroom").toRealPath()
    private val source = Files.createDirectories(root.resolve("photos"))
    private val prefs = Files.createDirectories(root.resolve("Lightroom").resolve("Preferences"))
    private val modules = root.resolve("Lightroom").resolve("Modules")
    private val cache = root.resolve("cache")
    private val places = LightroomPlaces(cache.resolve("lightroom"), root.resolve("data").resolve("catalog.properties"), prefs, modules)
    private val theirs = Files.writeString(root.resolve("Mine.lrcat"), "the user's catalog")
    private val own = places.work.resolve("Keylapse").resolve("Keylapse.lrcat")
    private val notices = CopyOnWriteArrayList<String>()
    private val waits = LightroomSession.Waits(
        ready = 5.seconds, stall = 600.milliseconds, stop = 3.seconds, quit = 300.milliseconds, poll = 10.milliseconds, look = 20.milliseconds, alive = 100.milliseconds,
    )
    private var app: StandInLightroom = StandInLightroom(modules)
    private val install = AdobeInstall(AdobeProgram.LIGHTROOM, root, "16.1", null, AdobeSource.USER_PATH)

    init { nextCatalog(theirs) }

    @AfterTest fun cleanup() {
        app.end()
        root.toFile().deleteRecursively()
    }

    private fun nextCatalog(path: Path) = Files.writeString(
        prefs.resolve("Lightroom Classic CC 7 Startup Preferences.agprefs"),
        "prefs = {\n\tlibraryToLoad20 = \"${path.toString().replace("\\", "\\\\")}\",\n}\n",
    )

    private fun session(waits: LightroomSession.Waits = this.waits) = LightroomSession(places, app, { notices += it }, { from, to ->
        assertEquals(theirs, from)
        Files.writeString(to, "empty")
    }, waits)

    private fun engine(session: LightroomSession = session(), photoshop: PhotoshopFinals? = null) =
        AdobeEngine(null, root.resolve("work"), photoshop = photoshop, lightroom = LightroomFinals(install, session, 4))

    private fun job(says: String, index: Int = 0, settings: Map<String, SettingValue> = emptyMap()) =
        FrameJob(Files.writeString(source.resolve("$index-$says.ARW"), says), index, settings)

    private fun jobs(vararg says: String) = says.mapIndexed { i, s -> job(s, i + 40) }
    private fun names(folder: Path) = if (Files.exists(folder)) Files.list(folder).use { s -> s.map { it.name }.sorted().toList() } else null

    /** Nothing of Keylapse's is left in Lightroom, and its own folder holds only the lock. */
    private fun assertTidy() {
        assertNull(names(modules), "the Modules folder was not there before")
        assertEquals(listOf("session.lock"), names(places.work))
        assertEquals("the user's catalog", Files.readString(theirs))
    }

    @Test fun threeChunksRunInOneSession() = runBlocking {
        val engine = engine()
        repeat(3) { chunk ->
            val results = engine.renderFinals((0 until 4).map { job("ok", chunk * 4 + it) }).toList()
            assertEquals(4, results.count { it is FrameResult.Ok }, results.toString())
            assertTrue(results.all { Files.isRegularFile((it as FrameResult.Ok).file) && !it.bitsVerified })
        }
        assertEquals(0, app.quits)
        engine.finishFinals()
        engine.finishFinals()
        assertEquals(listOf(own, theirs), app.opened.toList())
        assertEquals(1, app.quits)
        assertEquals(listOf(true, false), app.plugins.toList(), "the plug-in is gone before the user's catalog opens")
        assertEquals(3, app.jobs.size)
        assertEquals(1, notices.size, notices.toString())
        assertTidy()
    }

    @Test fun aNewSessionCanFollow() = runBlocking {
        val engine = engine()
        assertIs<FrameResult.Ok>(engine.renderFinals(jobs("ok")).toList().single())
        engine.finishFinals()
        app.end() // the user quits their own catalog
        nextCatalog(own) // and Lightroom still names Keylapse's
        assertIs<FrameResult.Ok>(engine.renderFinals(jobs("ok")).toList().single())
        engine.finishFinals()
        assertEquals(listOf(own, theirs, own, theirs), app.opened.toList())
    }

    @Test fun theUsersCatalogOpensOnlyOnceAfterACheckAndARender() = runBlocking {
        val session = session()
        session.openUserCatalogOnce {
            repeat(2) {
                val engine = engine(session)
                session.openUserCatalogOnce { engine.renderFinals(jobs("ok")).toList().also { assertIs<FrameResult.Ok>(it.single()) } }
                engine.finishFinals()
                assertFalse(app.open)
                nextCatalog(own) // Lightroom now names Keylapse's
            }
        }
        assertEquals(listOf(own, own, theirs), app.opened.toList())
        assertTidy()
    }

    @Test fun theUsersCatalogOpensAgainWhenTheWorkIsCancelledOrFails() = runBlocking {
        val session = session()
        assertFailsWith<IllegalStateException> {
            session.openUserCatalogOnce {
                engine(session).run { renderFinals(jobs("ok")).toList(); finishFinals() }
                error("the render failed")
            }
        }
        assertEquals(listOf(own, theirs), app.opened.toList())
        app.end()
        val rendered = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.Default) {
            session.openUserCatalogOnce {
                engine(session).run { renderFinals(jobs("ok")).toList(); finishFinals() }
                rendered.complete(Unit)
                awaitCancellation()
            }
        }
        rendered.await()
        job.cancelAndJoin()
        assertEquals(listOf(own, theirs, own, theirs), app.opened.toList())
    }

    @Test fun everyBadFileFailsOnlyItsOwnFrame() = runBlocking {
        val engine = engine()
        val results = engine.renderFinals(jobs("ok", "missing", "half", "depth", "ignored", "silent", "last")).toList()
        assertEquals((40..46).toList(), results.map { it.index })
        assertEquals(listOf(40, 46), results.filterIsInstance<FrameResult.Ok>().map { it.index }, results.toString())
        val reasons = results.filterIsInstance<FrameResult.Failed>().onEach { assertTrue(it.retryable) }.map { it.reason }
        for ((reason, part) in reasons.zip(listOf("Missing Lightroom", "Invalid Lightroom file", "16-bit", "did not use Exposure2012", "No unique"))) {
            assertTrue(part in reason, "$reason / $part")
        }
        engine.finishFinals()
        assertTidy()
    }

    @Test fun everyFormatIsMadeAndChecked() = runBlocking {
        val engine = engine()
        assertEquals(PhotoFormat.entries.toSet(), engine.supportedFormats())
        for (format in PhotoFormat.entries) {
            val ok = assertIs<FrameResult.Ok>(engine.renderFinals(jobs("ok"), format).toList().single())
            assertTrue(ok.file.name.endsWith("." + format.extension))
        }
        assertTrue("16-bit" !in assertIs<FrameResult.Failed>(engine.renderFinals(jobs("depth"), PhotoFormat.TIFF8).toList().single()).reason)
        engine.finishFinals()
    }

    @Test fun theJobAsksForWhatTheSidecarSays() = runBlocking {
        val engine = engine()
        val set = mapOf("Exposure2012" to 0.5, "Temperature" to 5200.0, "Tint" to 7.0, "Vibrance" to -12.0).mapValues { SettingValue.Numeric(it.value) }
        engine.renderFinals(listOf(job("ok", 1), job("ok", 2, set))).toList()
        engine.finishFinals()
        val (asShot, custom) = app.jobs.single().drop(2).map { it.split('\t').drop(3) }
        assertTrue("WhiteBalance=As Shot" in asShot && asShot.none { it.startsWith("Temperature") }, asShot.toString())
        assertTrue(custom.containsAll(listOf("Exposure2012=0.50", "Temperature=5200", "Tint=7", "Vibrance=-12", "Sharpness=0")), custom.toString())
        assertFalse(custom.any { it.startsWith("WhiteBalance") })
    }

    @Test fun progressFollowsTheResults() = runBlocking {
        val seen = CopyOnWriteArrayList<Int>()
        withContext(FinalsProgress { seen += it }) { engine().renderFinals(jobs("ok", "ok", "ok")).toList() }
        assertEquals(3, seen.last())
        assertEquals(seen.sorted(), seen.toList())
    }

    /** What the render and the check see when Lightroom cannot go on: one clear error, once. */
    private fun stopped(engine: AdobeEngine, vararg says: String): String = runBlocking {
        val first = assertFailsWith<EngineStoppedException> { engine.renderFinals(jobs(*says)).toList() }.message!!
        val opened = app.opened.size
        assertEquals(first, assertFailsWith<EngineStoppedException> { engine.renderFinals(jobs("ok")).toList() }.message)
        assertEquals(opened, app.opened.size, "Lightroom is not started again for a retry")
        engine.finishFinals()
        first
    }

    @Test fun anOpenLightroomIsLeftAlone() {
        app.open = true
        assertTrue("Quit Lightroom Classic" in stopped(engine(), "ok"))
        assertEquals(0, app.quits)
        assertTrue(app.opened.isEmpty() && app.isRunning())
        assertTidy()
    }

    @Test fun withoutACatalogNothingStarts() {
        Files.delete(prefs.resolve("Lightroom Classic CC 7 Startup Preferences.agprefs"))
        assertTrue("Open Lightroom Classic once" in stopped(engine(), "ok"))
        assertTrue(app.opened.isEmpty())
        assertTidy()
    }

    @Test fun aCatalogThatCannotBeBuiltStopsBeforeLightroomStarts() {
        val session = LightroomSession(places, app, { notices += it }, { _, _ -> throw CatalogException("is damaged") }, waits)
        assertEquals("is damaged", stopped(engine(session), "ok"))
        assertTrue(app.opened.isEmpty())
        assertNull(names(modules))
    }

    @Test fun whenNotReadyInTimeLightroomStaysOpenForTheUser() {
        app.greeting = null
        val reason = stopped(engine(session(LightroomSession.Waits(ready = 200.milliseconds, quit = 200.milliseconds, poll = 10.milliseconds, look = 20.milliseconds))), "ok")
        assertTrue("Look at its window" in reason && "After an update" in reason && "Photoshop" in reason, reason)
        assertEquals(0, app.quits)
        assertTrue(app.isRunning())
        assertNull(names(modules))
        assertTrue(theirs.toString() in notices.last(), notices.toString())
    }

    @Test fun anotherCatalogIsNeverTouchedOrClosed() {
        app.greeting = "REFUSED\tanother catalog is open"
        assertTrue("another catalog is open" in stopped(engine(), "ok"))
        assertEquals(0, app.quits)
        assertTrue(app.isRunning())
        assertEquals(listOf(own), app.opened.toList())
        assertNull(names(modules))
    }

    @Test fun closingLightroomStopsTheExportAndBringsTheUsersCatalogBack() {
        assertTrue("was closed" in stopped(engine(), "ok", "closes"))
        assertEquals(listOf(own, theirs), app.opened.toList())
        assertTidy()
    }

    @Test fun aStallStopsTheExport() {
        assertTrue("no progress" in stopped(engine(), "ok", "stalls", "ok"))
        assertEquals(listOf(own, theirs), app.opened.toList())
        assertTidy()
    }

    @Test fun aFailureOfTheWholeJobStopsTheExport() {
        assertTrue("something broke" in stopped(engine(), "fails"))
        assertTidy()
    }

    @Test fun whenMacOSRefusesControlTheUserIsToldWhereToAllowIt() = runBlocking {
        app.answer = QuitAnswer.REFUSED
        val engine = engine()
        assertIs<FrameResult.Ok>(engine.renderFinals(jobs("ok")).toList().single())
        engine.finishFinals()
        assertTrue("Privacy & Security > Automation" in notices.last() && theirs.toString() in notices.last(), notices.toString())
        assertEquals(listOf(own), app.opened.toList())
        assertNull(names(modules))
    }

    @Test fun whenLightroomDoesNotQuitItIsNotForced() = runBlocking {
        app.willQuit = false
        val engine = engine()
        assertIs<FrameResult.Ok>(engine.renderFinals(jobs("ok")).toList().single())
        engine.finishFinals()
        assertEquals(1, app.quits)
        assertTrue("still open" in notices.last(), notices.toString())
        assertTrue(Files.exists(own), "its open catalog is not deleted")
        assertNull(names(modules))
    }

    @Test fun cancellingStopsThePlugInBeforeThePhotosGo() = runBlocking {
        val engine = engine()
        val work = CoroutineScope(Dispatchers.Default).launch { engine.renderFinals(jobs("ok", "stalls")).toList() }
        while (app.jobs.isEmpty()) delay(5)
        delay(50)
        work.cancelAndJoin()
        assertTrue("STOPPED" in Files.readAllLines(app.folder!!.resolve("status.txt")))
        assertEquals(0, app.quits)
        engine.finishFinals()
        assertEquals(1, app.quits)
        assertEquals(listOf(own, theirs), app.opened.toList())
        assertTidy()
    }

    /** The sign of life is written from another thread, and must not land in the folder while it is deleted. */
    @Test fun nothingIsWrittenWhileTheWorkingFilesAreDeleted() = runBlocking {
        val busy = LightroomSession.Waits(ready = 5.seconds, stall = 5.seconds, stop = 3.seconds, quit = 3.seconds, poll = 2.milliseconds, look = 5.milliseconds, alive = 1.milliseconds)
        repeat(60) {
            val engine = engine(session(busy))
            assertIs<FrameResult.Ok>(engine.renderFinals(jobs("ok")).toList().single())
            engine.finishFinals()
            assertTidy()
            app.end()
        }
        assertTrue(notices.none { "could not" in it }, notices.toString())
    }

    @Test fun twoKeylapsesCannotUseLightroomAtOnce() = runBlocking {
        val first = engine()
        assertIs<FrameResult.Ok>(first.renderFinals(jobs("ok")).toList().single())
        assertTrue("Another Keylapse" in stopped(engine(), "ok"))
        assertNull(session().cleanUpAfterCrash())
        assertIs<FrameResult.Ok>(first.renderFinals(jobs("ok")).toList().single())
        first.finishFinals()
        assertTidy()
    }

    @Test fun afterACrashThePlugInGoesAndTheUsersCatalogIsOffered() = runBlocking {
        assertNull(session().cleanUpAfterCrash())
        assertFalse(Files.exists(places.work), "nothing is made when there is nothing to clean")
        RestoreRecord(places.record, places.work).remember(theirs)
        Files.createDirectories(own.parent)
        val left = Files.createDirectories(places.work.resolve("session-1"))
        LightroomPlugin(modules).install(left, own)
        nextCatalog(own)
        // Lightroom is still open: the plug-in goes, and nothing is offered yet.
        app.open = true
        assertNull(session().cleanUpAfterCrash())
        assertEquals(emptyList(), names(modules))
        app.open = false
        assertEquals(theirs, session().cleanUpAfterCrash())
        assertEquals(listOf("session.lock"), names(places.work))
        // Once Lightroom names the user's own again, there is nothing to offer.
        nextCatalog(theirs)
        assertNull(session().cleanUpAfterCrash())
        assertFalse(Files.exists(places.record))
    }

    @Test fun otherPlugInsAreLeftAlone() {
        val other = Files.createDirectories(modules.resolve("Other.lrplugin"))
        val same = Files.createDirectories(modules.resolve("Keylapse.lrplugin"))
        Files.writeString(same.resolve("Info.lua"), "return { LrToolkitIdentifier = 'someone.else' }")
        assertTrue("left alone" in stopped(engine(), "ok"))
        assertTrue(app.opened.isEmpty())
        assertEquals(listOf("Info.lua"), names(same))
        same.toFile().deleteRecursively()
        runBlocking {
            val engine = engine()
            assertIs<FrameResult.Ok>(engine.renderFinals(jobs("ok")).toList().single())
            engine.finishFinals()
        }
        assertEquals(listOf("Other.lrplugin"), names(modules))
        assertTrue(Files.isDirectory(other))
    }

    @Test fun choosingLightroomDoesNotChangeTheEngineVersion() = runBlocking {
        val photoshop = PhotoshopFinals(AdobeInstall(AdobeProgram.PHOTOSHOP, root, "27", null, AdobeSource.USER_PATH), {}, listOf("none"))
        val engine = engine(photoshop = photoshop)
        assertEquals("27", assertIs<Detection.Installed>(engine.detect()).version)
        assertEquals(FinalsRef("adobe-lightroom", "16.1"), engine.finalsRef("27"))
        assertEquals(FinalsRef("adobe", "27"), AdobeEngine(null, root.resolve("work"), photoshop = photoshop).finalsRef("27"))
        // Looking at one photo never starts Lightroom.
        assertIs<OpenResult.Unsupported>(engine.canOpen(job("ok").source))
        assertTrue(app.opened.isEmpty())
    }

    @Test fun macOSsRefusalIsRecognised() {
        assertEquals(QuitAnswer.REFUSED, MacLightroom.answer(listOf("err| execution error: Not authorized to send Apple events to Adobe Lightroom Classic. (-1743)")))
        assertEquals(QuitAnswer.ASKED, MacLightroom.answer(emptyList()))
        assertEquals(QuitAnswer.ASKED, MacLightroom.answer(listOf("err| execution error: AppleEvent timed out. (-1712)")))
    }

    @Test fun aRunningProgramIsFoundByItsExecutable() {
        val java = ProcessHandle.current().info().command().orElse(null)
        assumeTrue(java != null, "this system does not name its processes")
        assertTrue(MacLightroom.isRunning(java!!))
        assertFalse(MacLightroom.isRunning("/no such program"))
    }

    // ---- the real plug-in, run by lua

    private fun lua(foreign: Path? = null): LuaLightroom {
        assumeTrue(LuaLightroom.available, "needs the lua program")
        return LuaLightroom(modules, root, foreign).also { app = it }
    }

    private val slow = LightroomSession.Waits(ready = 10.seconds, stall = 20.seconds, stop = 15.seconds, quit = 5.seconds, poll = 20.milliseconds, look = 50.milliseconds, alive = 500.milliseconds)

    @Test fun thePlugInMakesEveryFormatAndReportsEachFailure() = runBlocking {
        val lua = lua()
        val engine = engine(session(slow))
        val set = mapOf("Exposure2012" to 1.0, "Temperature" to 5200.0, "Tint" to -7.0, "Dehaze" to 20.0, "Vibrance" to 0.0).mapValues { SettingValue.Numeric(it.value) }
        val batch = listOf("ok", "ignored", "damaged", "unreadable", "ok").mapIndexed { i, s -> job(s, i, set) } + job("ok", 5)
        val results = engine.renderFinals(batch).toList()
        assertEquals(listOf(0, 4, 5), results.filterIsInstance<FrameResult.Ok>().map { it.index }, "$results ${Files.readString(lua.log)}")
        val reasons = results.filterIsInstance<FrameResult.Failed>().map { it.reason }
        assertEquals("Lightroom did not use Exposure2012 1.00 (it has 0)", reasons[0])
        assertEquals("Lightroom could not export the photo: dng_error_bad_format", reasons[1])
        assertTrue("could not add the photo" in reasons[2], reasons[2])
        // The frames that could not be used do not get in the way of the next job.
        for (format in PhotoFormat.entries) assertIs<FrameResult.Ok>(engine.renderFinals(jobs("ok"), format).toList().single())
        engine.finishFinals()
        assertEquals(listOf(own, theirs), lua.opened.toList())
        assertEquals("", Files.readString(lua.log))
        assertTidy()
    }

    @Test fun thePlugInAcceptsEitherSpellingOfAnAccent() = runBlocking {
        val lua = lua()
        lua.reports = Path.of(java.text.Normalizer.normalize(own.toString(), java.text.Normalizer.Form.NFD))
        val engine = engine(session(slow))
        assertIs<FrameResult.Ok>(engine.renderFinals(jobs("ok")).toList().single())
        engine.finishFinals()
    }

    @Test fun thePlugInRefusesAnotherCatalog() {
        val lua = lua()
        lua.reports = theirs
        assertTrue("another catalog is open" in stopped(engine(session(slow)), "ok"))
        assertEquals(0, lua.quits)
    }

    @Test fun thePlugInRefusesACatalogWithOtherPhotos() {
        val lua = lua(foreign = root.resolve("holiday.ARW"))
        assertTrue("photos that Keylapse did not add" in stopped(engine(session(slow)), "ok"))
        assertEquals(0, lua.jobs.size)
    }

    @Test fun cancellingInLightroomStopsTheExport() {
        lua()
        assertTrue("cancelled in Lightroom" in stopped(engine(session(slow)), "userCancels", "ok"))
    }

    @Test fun thePlugInStopsAfterThePhotoBeingMade() = runBlocking {
        val lua = lua()
        val engine = engine(session(slow))
        val work = CoroutineScope(Dispatchers.Default).launch { engine.renderFinals(jobs("slow", "slow", "slow", "slow")).toList() }
        val results by lazy { lua.folder!!.resolve("result-1.txt") }
        while (lua.folder == null || !Files.exists(results) || "RESULT" !in Files.readString(results)) delay(10)
        work.cancelAndJoin()
        val lines = Files.readAllLines(results)
        assertEquals("CANCELLED", lines.last())
        assertTrue(lines.count { it.startsWith("RESULT") } in 1..3, lines.toString())
        engine.finishFinals()
        assertTidy()
    }

    /** The plug-in of a Keylapse that is gone: the sign of life is old. */
    @Test fun withoutKeylapseThePlugInDoesNothing() {
        val lua = lua()
        val exchange = Files.createDirectories(root.resolve("left"))
        LightroomPlugin(modules).install(exchange, own)
        Files.writeString(exchange.resolve("job-1.txt"), "nonsense\n")
        for (age in listOf(null, 1_000L)) {
            age?.let { Files.writeString(exchange.resolve("alive.txt"), "${System.currentTimeMillis() / 1000 - it}\n") }
            val process = lua.lua(modules.resolve("Keylapse.lrplugin"), own)
            try {
                Thread.sleep(500)
                assertTrue(process.isAlive, Files.readString(lua.log))
            } finally {
                process.destroy()
                process.waitFor()
            }
            assertEquals(listOfNotNull(age?.let { "alive.txt" }, "job-1.txt"), names(exchange))
        }
    }
}
