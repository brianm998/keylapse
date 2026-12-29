import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
}

val libs = extensions.getByType<VersionCatalogsExtension>().named("libs")

kotlin {
    jvmToolchain(21)
}

dependencies {
    "testImplementation"(libs.findLibrary("kotlin-test").get())
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // Always run, so the suite always has fresh results to read.
    outputs.upToDateWhen { false }
}

// Allowed project dependencies. A module may depend on nothing else in this build.
val allowed: Map<String, Set<String>> = mapOf(
    "core" to emptySet(),
    "process" to emptySet(),
    "project" to setOf("core"),
    "metadata" to setOf("core", "process"),
    "engine-api" to setOf("core"),
    "engine-rawtherapee" to setOf("engine-api", "process"),
    "engine-adobe" to setOf("engine-api", "process"),
    "verify" to setOf("engine-api"),
    "video" to setOf("process"),
    "render" to setOf("engine-api", "process", "video"),
    "transfer" to setOf("core", "metadata", "process"),
    "cli" to setOf(
        "core", "process", "project", "metadata", "engine-api",
        "engine-rawtherapee", "engine-adobe", "verify", "video", "render", "transfer",
    ),
    "app" to setOf(
        "core", "process", "project", "metadata", "engine-api",
        "engine-rawtherapee", "engine-adobe", "verify", "video", "render", "transfer",
    ),
)

val checkModuleRules = tasks.register("checkModuleRules") {
    group = "verification"
    description = "Fails if this module depends on a project outside the dependency table, " +
        "or if core uses java.io, java.nio.file or java.net."
    val moduleName = project.name
    val projectDeps = provider {
        configurations
            .flatMap { c -> c.dependencies.withType<ProjectDependency>() }
            .map { it.name }
            .toSortedSet()
    }
    val sources = fileTree("src") { include("**/*.kt", "**/*.java") }
    doLast {
        val permitted = allowed[moduleName]
            ?: throw GradleException("Module '$moduleName' is not in the dependency table (build-logic keylapse.kotlin-module).")
        val extra = projectDeps.get() - permitted - moduleName  // test fixtures add a dependency on the module itself
        if (extra.isNotEmpty()) {
            throw GradleException("Module '$moduleName' may not depend on $extra. Allowed: ${permitted.sorted()}.")
        }
        if (moduleName == "core") {
            val banned = Regex("""\b(java\.io|java\.nio\.file|java\.net)\b""")
            val hits = sources.files.flatMap { f ->
                f.readLines().withIndex()
                    .filter { banned.containsMatchIn(it.value) }
                    .map { "${f.name}:${it.index + 1}: ${it.value.trim()}" }
            }
            if (hits.isNotEmpty()) {
                throw GradleException("core must stay pure Kotlin without I/O:\n" + hits.joinToString("\n"))
            }
        }
    }
}

tasks.named("check") { dependsOn(checkModuleRules) }
