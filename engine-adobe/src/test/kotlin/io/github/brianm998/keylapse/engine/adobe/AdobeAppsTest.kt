package io.github.brianm998.keylapse.engine.adobe

import io.github.brianm998.keylapse.engine.AdobeProgram
import io.github.brianm998.keylapse.platform.AppLookup
import io.github.brianm998.keylapse.platform.AppLookupSupport
import io.github.brianm998.keylapse.platform.NotProvenAppLookup
import io.github.brianm998.keylapse.platform.UnavailableAppLookup
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FakeAppLookup(
    private val plists: Map<Path, Map<String, String>> = emptyMap(),
    private val spotlight: List<Path>? = emptyList(),
    private val usual: List<Path> = emptyList(),
    private val folders: Map<Path, List<Path>> = emptyMap(),
) : AppLookup {
    override val support = AppLookupSupport.SUPPORTED
    override val supportNote = ""
    override fun indexed(bundleId: String) = spotlight
    override fun usualApps() = usual
    override fun appsIn(dir: Path) = folders[dir].orEmpty()
    override fun plistString(plist: Path, key: String) = plists[plist]?.get(key)
    override fun isApp(path: Path) = path.fileName.toString().endsWith(".app")

    companion object {
        fun info(app: Path) = app.resolve("Contents").resolve("Info.plist")
    }
}

/** An absolute path on every system. On Windows a path with no drive letter is not absolute, and [AdobeApps] looks up absolute ones. */
private fun abs(path: String): Path = Path.of(path).toAbsolutePath()

class AdobeAppsTest {
    private val dng1 = abs("/Applications/Adobe DNG Converter.app")
    private val dng2 = abs("/Other/Adobe DNG Converter.app")
    private val ps = abs("/Applications/Adobe Photoshop 2025/Adobe Photoshop 2025.app")
    private val psPlugin = abs("/Applications/Adobe Photoshop 2025/Plug-ins/File Formats/Camera Raw.plugin/Contents/Info.plist")

    private fun app(id: String, v: String) = mapOf("CFBundleIdentifier" to id, "CFBundleShortVersionString" to v)
    private fun i(p: Path) = FakeAppLookup.info(p)

    @Test fun spotlightThenApplicationsThenUserPathAllReturnedNewestFirst() {
        val user = abs("/Users/x/Adobe")
        val lookup = FakeAppLookup(
            plists = mapOf(i(dng1) to app("com.adobe.DNGConverter", "16.4"), i(dng2) to app("com.adobe.DNGConverter", "9.0"),
                i(abs("/Users/x/Adobe/D.app")) to app("com.adobe.DNGConverter", "17.1")),
            spotlight = listOf(dng2), usual = listOf(dng1, dng2),
            folders = mapOf(user to listOf(abs("/Users/x/Adobe/D.app"))),
        )
        val r = assertIs<AdobeLookupResult.Found>(AdobeApps.find(AdobeProgram.DNG_CONVERTER, lookup, userPath = user))
        assertEquals(listOf("17.1", "16.4", "9.0"), r.installs.map { it.version })
        assertEquals("17.1", r.selected.version)
        assertEquals(AdobeSource.SPOTLIGHT, r.installs.last().source)
        assertNull(r.readiness)
        val other = AdobeApps.find(AdobeProgram.DNG_CONVERTER, lookup, userPath = user, chosen = dng2)
        assertEquals("9.0", assertIs<AdobeLookupResult.Found>(other).selected.version)
    }

    @Test fun spotlightOffFallsBackToApplications() {
        val lookup = FakeAppLookup(plists = mapOf(i(dng1) to app("com.adobe.DNGConverter", "16.4")), spotlight = null, usual = listOf(dng1))
        val r = assertIs<AdobeLookupResult.Found>(AdobeApps.find(AdobeProgram.DNG_CONVERTER, lookup))
        assertEquals(AdobeSource.APPLICATIONS_FOLDER, r.selected.source)
    }

    @Test fun wrongBundleIdIsIgnored() {
        val lookup = FakeAppLookup(plists = mapOf(i(dng1) to app("com.example.other", "1.0")), usual = listOf(dng1))
        assertIs<AdobeLookupResult.NotInstalled>(AdobeApps.find(AdobeProgram.DNG_CONVERTER, lookup))
    }

    @Test fun photoshopIsInstalledNotProvenUntilTestRenderPasses() {
        val lookup = FakeAppLookup(plists = mapOf(i(ps) to app("com.adobe.Photoshop", "26.1")), usual = listOf(ps))
        val r = assertIs<AdobeLookupResult.Found>(AdobeApps.find(AdobeProgram.PHOTOSHOP, lookup))
        assertEquals(Readiness.INSTALLED_NOT_PROVEN, r.readiness)
        assertEquals(Readiness.INSTALLED_NOT_PROVEN, AdobeApps.afterTestRender(r, passed = false).readiness)
        assertEquals(Readiness.PROVEN_BY_TEST_RENDER, AdobeApps.afterTestRender(r, passed = true).readiness)
    }

    @Test fun cameraRawVersionsAreReadAndDifferencesWarned() {
        val dngRaw = dng1.resolve("Contents/Frameworks/AdobeCameraRaw.framework/Resources/Info.plist")
        val lookup = FakeAppLookup(
            plists = mapOf(
                i(dng1) to app("com.adobe.DNGConverter", "16.4"), dngRaw to mapOf("CFBundleShortVersionString" to "16.4"),
                i(ps) to app("com.adobe.Photoshop", "26.1"), psPlugin to mapOf("CFBundleShortVersionString" to "17.1"),
            ),
            usual = listOf(dng1, ps),
        )
        val results = AdobeApps.findAll(lookup)
        assertEquals("17.1", assertIs<AdobeLookupResult.Found>(results[1]).selected.cameraRaw)
        assertEquals(1, AdobeApps.cameraRawWarnings(results).size)
        val same = FakeAppLookup(plists = mapOf(i(ps) to app("com.adobe.Photoshop", "26.1"), psPlugin to mapOf("CFBundleShortVersionString" to "16.4"),
            i(dng1) to app("com.adobe.DNGConverter", "16.4"), dngRaw to mapOf("CFBundleShortVersionString" to "16.4")), usual = listOf(dng1, ps))
        assertTrue(AdobeApps.cameraRawWarnings(AdobeApps.findAll(same)).isEmpty())
    }

    @Test fun linuxAndWindowsAreNotOffered() {
        val l = assertIs<AdobeLookupResult.Unsupported>(AdobeApps.find(AdobeProgram.PHOTOSHOP, UnavailableAppLookup))
        assertEquals("not available on this system", l.reason)
        val w = assertIs<AdobeLookupResult.Unsupported>(AdobeApps.find(AdobeProgram.PHOTOSHOP, NotProvenAppLookup))
        assertEquals("not proven on Windows", w.reason)
    }

    @Test fun versionsCompareNumerically() {
        assertTrue(AdobeApps.VersionOrder.compare("16.1", "9.0") > 0)
        assertTrue(AdobeApps.VersionOrder.compare("16.10", "16.9") > 0)
    }
}
