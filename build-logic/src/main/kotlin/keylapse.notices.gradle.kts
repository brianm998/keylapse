import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.maven.MavenModule
import org.gradle.maven.MavenPomArtifact
import org.gradle.api.artifacts.result.ResolvedArtifactResult
import org.gradle.internal.component.external.model.DefaultModuleComponentIdentifier
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/*
 * Third-party notices for the Gradle (JVM) dependencies that Keylapse ships.
 * Apply to the root project only. Programs that are not Gradle dependencies (FFmpeg, ExifTool, the
 * Java runtime) are covered by docs/legal/bundling.md, which this file points to.
 *
 *  - generateThirdPartyNotices writes build/notices/THIRD-PARTY-NOTICES.md
 *  - checkLicences fails for a dependency whose licence is unknown or not compatible with GPL-3.0
 *  - `check` depends on checkLicences
 *
 * Not legal advice. Licence text is read from each dependency's POM (and its parents).
 * A dependency whose POM has no usable licence can be fixed in gradle/licence-overrides.properties
 * as `group\:artifact=SPDX-id`, with the reason in a comment.
 */

// SPDX id -> verdict. Anything not listed here is unknown and fails the check.
val compatible = setOf(
    "Apache-2.0", "MIT", "BSD-2-Clause", "BSD-3-Clause", "ISC", "CC0-1.0", "Unlicense", "Zlib",
    "LGPL-2.1-or-later", "LGPL-3.0-or-later", "GPL-3.0-or-later", "GPL-3.0-only",
)
val incompatible = setOf(
    "GPL-2.0-only", "EPL-1.0", "EPL-2.0", "CDDL-1.0", "CDDL-1.1", "MPL-2.0", "AGPL-3.0-only", "Proprietary",
    "GPL-2.0-only WITH Classpath-exception-2.0",
)

fun toSpdx(name: String?, url: String?): String? {
    val n = (name ?: "").lowercase().trim()
    val u = (url ?: "").lowercase()
    return when {
        "apache" in n && ("2" in n) || "apache.org/licenses/license-2.0" in u -> "Apache-2.0"
        n == "mit" || "mit license" in n || "opensource.org/licenses/mit" in u || "mit-license" in u -> "MIT"
        "bsd" in n && ("3" in n || "new" in n || "revised" in n) -> "BSD-3-Clause"
        "bsd" in n && "2" in n -> "BSD-2-Clause"
        n == "isc" || "isc license" in n -> "ISC"
        "cc0" in n || "publicdomain/zero" in u -> "CC0-1.0"
        "unlicense" in n -> "Unlicense"
        "eclipse public license" in n && "2" in n || "epl-2.0" in n -> "EPL-2.0"
        "eclipse public license" in n || "epl-1.0" in n -> "EPL-1.0"
        "mozilla" in n -> "MPL-2.0"
        "cddl" in n || "common development" in n -> "CDDL-1.1"
        "classpath" in n && "gpl" in n -> "GPL-2.0-only WITH Classpath-exception-2.0"
        "lesser general public" in n || "lgpl" in n -> if ("2.1" in n) "LGPL-2.1-or-later" else "LGPL-3.0-or-later"
        "affero" in n || "agpl" in n -> "AGPL-3.0-only"
        "gpl" in n || "general public license" in n ->
            if ("3" in n) "GPL-3.0-or-later" else "GPL-2.0-only"
        else -> null
    }
}

data class Dep(val id: ModuleComponentIdentifier, val licences: List<String>, val spdx: List<String>)

fun Element.childText(tag: String): String? =
    (0 until childNodes.length).map { childNodes.item(it) }
        .filterIsInstance<Element>().firstOrNull { it.tagName == tag }?.textContent?.trim()

fun Element.children(tag: String): List<Element> =
    (0 until childNodes.length).map { childNodes.item(it) }.filterIsInstance<Element>().filter { it.tagName == tag }

fun Project.collectDeps(): Map<String, Dep> {
    val overrides = java.util.Properties().apply {
        val f = rootProject.file("gradle/licence-overrides.properties")
        if (f.exists()) f.reader().use { load(it) }
    }
    val ids = linkedMapOf<String, ModuleComponentIdentifier>()
    rootProject.allprojects.forEach { p ->
        val conf = p.configurations.findByName("runtimeClasspath") ?: return@forEach
        if (!conf.isCanBeResolved) return@forEach
        conf.incoming.resolutionResult.allComponents.forEach { c ->
            val id = c.id
            if (id is ModuleComponentIdentifier) ids["${id.group}:${id.module}:${id.version}"] = id
        }
    }
    fun pomOf(id: ModuleComponentIdentifier): Element? {
        val res = dependencies.createArtifactResolutionQuery()
            .forComponents(id)
            .withArtifacts(MavenModule::class.java, MavenPomArtifact::class.java)
            .execute()
        val art = res.resolvedComponents.flatMap { it.getArtifacts(MavenPomArtifact::class.java) }
            .filterIsInstance<ResolvedArtifactResult>().firstOrNull() ?: return null
        return DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(art.file).documentElement
    }
    fun licencesOf(id: ModuleComponentIdentifier, depth: Int = 0): List<Pair<String?, String?>> {
        if (depth > 8) return emptyList()
        val pom = pomOf(id) ?: return emptyList()
        val own = pom.children("licenses").flatMap { it.children("license") }
            .map { it.childText("name") to it.childText("url") }
        if (own.isNotEmpty()) return own
        val parent = pom.children("parent").firstOrNull() ?: return emptyList()
        val pid = DefaultModuleComponentIdentifier.newId(
            org.gradle.api.internal.artifacts.DefaultModuleIdentifier.newId(
                parent.childText("groupId")!!, parent.childText("artifactId")!!,
            ),
            parent.childText("version")!!,
        )
        return licencesOf(pid, depth + 1)
    }
    return ids.mapValues { (_, id) ->
        val key = "${id.group}:${id.module}"
        val ov = overrides.getProperty(key)
        if (ov != null) {
            Dep(id, listOf("override: $ov"), listOf(ov))
        } else {
            val ls = licencesOf(id)
            Dep(id, ls.map { it.first ?: it.second ?: "?" }, ls.map { toSpdx(it.first, it.second) ?: "UNKNOWN" })
        }
    }
}

// A dependency may offer several licences ("or"); it passes if any one is compatible.
fun verdict(d: Dep): String = when {
    d.spdx.isEmpty() -> "unknown (no licence in POM)"
    d.spdx.any { it in compatible } -> "ok"
    d.spdx.all { it in incompatible } -> "incompatible with GPL-3.0"
    else -> "unknown"
}

val notices = tasks.register("generateThirdPartyNotices") {
    group = "documentation"
    description = "Writes build/notices/THIRD-PARTY-NOTICES.md for the JVM dependencies Keylapse ships."
    val out = layout.buildDirectory.file("notices/THIRD-PARTY-NOTICES.md")
    outputs.file(out)
    outputs.upToDateWhen { false }
    doLast {
        val deps = collectDeps().values.sortedBy { "${it.id.group}:${it.id.module}" }
        val sb = StringBuilder()
        sb.appendLine("# Third-party notices")
        sb.appendLine()
        sb.appendLine("Keylapse is licensed under GPL-3.0. It uses the libraries below. Each keeps its own licence;")
        sb.appendLine("the licence names are copied from the libraries' own metadata. FFmpeg, ExifTool and the Java")
        sb.appendLine("runtime are programs, not Gradle libraries: see docs/legal/bundling.md for their licences,")
        sb.appendLine("versions and where to get their source code.")
        sb.appendLine()
        sb.appendLine("| Library | Version | Licence | Check |")
        sb.appendLine("|---|---|---|---|")
        deps.forEach { d ->
            sb.appendLine("| ${d.id.group}:${d.id.module} | ${d.id.version} | ${d.licences.joinToString(" / ").ifEmpty { "none found" }} | ${verdict(d)} |")
        }
        out.get().asFile.apply { parentFile.mkdirs(); writeText(sb.toString()) }
    }
}

val checkLicences = tasks.register("checkLicences") {
    group = "verification"
    description = "Fails if a shipped dependency has an unknown licence or one not compatible with GPL-3.0."
    doLast {
        val bad = collectDeps().values.filter { verdict(it) != "ok" }
        if (bad.isNotEmpty()) {
            throw GradleException(
                "Dependencies with an unknown or incompatible licence (add a reviewed entry to " +
                    "gradle/licence-overrides.properties only after reading the licence):\n" +
                    bad.joinToString("\n") { "  ${it.id.group}:${it.id.module}:${it.id.version} -> ${it.licences} ${verdict(it)}" },
            )
        }
    }
}

tasks.named("check") { dependsOn(checkLicences, notices) }
