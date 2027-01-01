package io.github.brianm998.keylapse.engine.adobe

import io.github.brianm998.keylapse.engine.AdobeProgram
import io.github.brianm998.keylapse.platform.AppLookup
import io.github.brianm998.keylapse.platform.AppLookupSupport
import java.nio.file.Path

enum class AdobeSource { SPOTLIGHT, APPLICATIONS_FOLDER, USER_PATH }

/** What is known about an installed program. Never a claim that it can be used. */
enum class Readiness {
    /** Found on disk. Only a passing test render may promote it; the subscription is never queried. */
    INSTALLED_NOT_PROVEN,
    PROVEN_BY_TEST_RENDER,
}

data class AdobeInstall(
    val program: AdobeProgram,
    val app: Path,
    val version: String,
    /** The Camera Raw version, where it could be read. */
    val cameraRaw: String?,
    val source: AdobeSource,
)

sealed interface AdobeLookupResult {
    val program: AdobeProgram

    /** Every version found, newest first, and the one chosen. */
    data class Found(
        override val program: AdobeProgram,
        val installs: List<AdobeInstall>,
        val selected: AdobeInstall,
        val readiness: Readiness?,
    ) : AdobeLookupResult

    data class NotInstalled(override val program: AdobeProgram, val searched: List<String>) : AdobeLookupResult
    data class Unsupported(override val program: AdobeProgram, val reason: String, val offered: Boolean = false) : AdobeLookupResult
}

object AdobeApps {
    const val DNG_BUNDLE_ID = "com.adobe.DNGConverter"
    const val PHOTOSHOP_BUNDLE_ID = "com.adobe.Photoshop"
    const val LIGHTROOM_BUNDLE_ID = "com.adobe.LightroomClassicCC7"

    /**
     * Where each program keeps its Camera Raw `Info.plist`, relative to the `.app` folder.
     * [UNTESTED]: the places are from the Adobe layouts we know of; when none matches, the
     * Camera Raw version is simply unknown.
     */
    private val CAMERA_RAW_PLISTS: Map<AdobeProgram, List<List<String>>> = mapOf(
        AdobeProgram.DNG_CONVERTER to listOf(
            listOf("Contents", "Frameworks", "AdobeCameraRaw.framework", "Resources", "Info.plist"),
            listOf("Contents", "Frameworks", "Camera Raw.framework", "Resources", "Info.plist"),
        ),
        AdobeProgram.PHOTOSHOP to listOf(
            listOf("..", "Plug-ins", "File Formats", "Camera Raw.plugin", "Contents", "Info.plist"),
            listOf("Contents", "Plug-ins", "File Formats", "Camera Raw.plugin", "Contents", "Info.plist"),
        ),
    )

    fun bundleId(program: AdobeProgram) = when (program) {
        AdobeProgram.DNG_CONVERTER -> DNG_BUNDLE_ID
        AdobeProgram.PHOTOSHOP -> PHOTOSHOP_BUNDLE_ID
        AdobeProgram.LIGHTROOM -> LIGHTROOM_BUNDLE_ID
    }

    /**
     * Looks in Spotlight, then the usual application folders, then [userPath] (an `.app` or a
     * folder holding them), and returns every version found, newest first. [chosen] is the app
     * path the user picked; when it is absent from the finds, the newest is selected.
     */
    fun find(
        program: AdobeProgram,
        lookup: AppLookup,
        userPath: Path? = null,
        chosen: Path? = null,
    ): AdobeLookupResult {
        when (lookup.support) {
            AppLookupSupport.NOT_AVAILABLE -> return AdobeLookupResult.Unsupported(program, lookup.supportNote.ifBlank { "not available on this system" })
            AppLookupSupport.NOT_PROVEN -> return AdobeLookupResult.Unsupported(program, lookup.supportNote.ifBlank { "not proven on Windows" })
            AppLookupSupport.SUPPORTED -> {}
        }
        val id = bundleId(program)
        val found = LinkedHashMap<Path, AdobeSource>()
        fun consider(app: Path, source: AdobeSource) {
            val key = app.toAbsolutePath().normalize()
            if (key in found || !lookup.isApp(key)) return
            if (lookup.plistString(key.resolve("Contents").resolve("Info.plist"), "CFBundleIdentifier") != id) return
            found[key] = source
        }
        lookup.indexed(id).orEmpty().forEach { consider(it, AdobeSource.SPOTLIGHT) }
        lookup.usualApps().forEach { consider(it, AdobeSource.APPLICATIONS_FOLDER) }
        if (userPath != null) {
            if (lookup.isApp(userPath)) consider(userPath, AdobeSource.USER_PATH)
            else lookup.appsIn(userPath).forEach { consider(it, AdobeSource.USER_PATH) }
        }
        val installs = found.mapNotNull { (app, source) -> read(program, lookup, app, source) }
            .sortedWith(Comparator<AdobeInstall> { a, b -> VersionOrder.compare(b.version, a.version) }.thenBy { it.app.toString() })
        if (installs.isEmpty()) {
            val searched = buildList {
                add("Spotlight")
                add("the Applications folders")
                if (userPath != null) add(userPath.toString())
            }
            return AdobeLookupResult.NotInstalled(program, searched)
        }
        val wanted = chosen?.toAbsolutePath()?.normalize()
        val selected = installs.firstOrNull { it.app == wanted } ?: installs.first()
        val readiness = if (program != AdobeProgram.DNG_CONVERTER) Readiness.INSTALLED_NOT_PROVEN else null
        return AdobeLookupResult.Found(program, installs, selected, readiness)
    }

    /** Lightroom is left out until the command line can use it (docs/plans/lightroom-finals.md, part 4). */
    fun findAll(lookup: AppLookup, userPaths: Map<AdobeProgram, Path> = emptyMap()): List<AdobeLookupResult> =
        listOf(AdobeProgram.DNG_CONVERTER, AdobeProgram.PHOTOSHOP).map { find(it, lookup, userPaths[it]) }

    /** Warnings about Camera Raw versions of the selected installs that differ. Empty when they agree or are unknown. */
    fun cameraRawWarnings(results: List<AdobeLookupResult>): List<String> {
        val versions = results.filterIsInstance<AdobeLookupResult.Found>()
            .mapNotNull { r -> r.selected.cameraRaw?.let { r.program to it } }
        if (versions.map { it.second }.distinct().size < 2) return emptyList()
        return listOf(
            "Camera Raw versions differ (" + versions.joinToString(", ") { "${label(it.first)} ${it.second}" } +
                "). The same settings may look different in the two programs.",
        )
    }

    fun label(program: AdobeProgram) = when (program) {
        AdobeProgram.DNG_CONVERTER -> "Adobe DNG Converter"
        AdobeProgram.PHOTOSHOP -> "Adobe Photoshop"
        AdobeProgram.LIGHTROOM -> "Adobe Lightroom Classic"
    }

    /** Photoshop or Lightroom becomes proven only through a passing test render, reported by the caller. */
    fun afterTestRender(found: AdobeLookupResult.Found, passed: Boolean): AdobeLookupResult.Found =
        if (passed && found.readiness != null) found.copy(readiness = Readiness.PROVEN_BY_TEST_RENDER) else found

    private fun read(program: AdobeProgram, lookup: AppLookup, app: Path, source: AdobeSource): AdobeInstall? {
        val info = app.resolve("Contents").resolve("Info.plist")
        val version = lookup.plistString(info, "CFBundleShortVersionString")
            ?: lookup.plistString(info, "CFBundleVersion") ?: return null
        val cameraRaw = CAMERA_RAW_PLISTS[program].orEmpty().firstNotNullOfOrNull { parts ->
            val plist = parts.fold(app) { p, part -> if (part == "..") (p.parent ?: p) else p.resolve(part) }
            lookup.plistString(plist, "CFBundleShortVersionString")
        }
        return AdobeInstall(program, app, version, cameraRaw, source)
    }

    /** Orders versions by their numeric parts, so 9.0 sorts below 16.1. */
    object VersionOrder : Comparator<String> {
        override fun compare(a: String, b: String): Int {
            val x = parts(a)
            val y = parts(b)
            for (i in 0 until maxOf(x.size, y.size)) {
                val c = (x.getOrElse(i) { 0 }).compareTo(y.getOrElse(i) { 0 })
                if (c != 0) return c
            }
            return 0
        }

        private fun parts(v: String) = Regex("""\d+""").findAll(v).map { it.value.toIntOrNull() ?: 0 }.toList()
    }
}
