import java.nio.file.Files
import java.nio.file.Path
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

// The sequence folder the opt-in tests read: KEYLAPSE_TEST_SEQUENCE, else the first line of ~/.config/keylapse/test-sequence.
val testSequence: String? = System.getenv("KEYLAPSE_TEST_SEQUENCE")?.takeIf { it.isNotBlank() }
    ?: Path.of(System.getProperty("user.home"), ".config", "keylapse", "test-sequence")
        .takeIf { Files.isRegularFile(it) }
        ?.let { Files.readAllLines(it).firstOrNull()?.takeIf { line -> line.isNotBlank() } }

// Names, sizes and times of the files in the sequence folder, so a changed sequence reruns the tests that read it.
fun sequenceFingerprint(folder: String): String =
    File(folder).walkTopDown().filter { it.isFile }.sortedBy { it.path }
        .joinToString("\n") { "${it.relativeTo(File(folder)).path} ${it.length()} ${it.lastModified()}" }

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // Test tasks may be up to date or come from the build cache: MASON reads the JUnit XML that stays in
    // build/test-results. Tasks named *Real and renderMockups always run (they set upToDateWhen themselves
    // or are matched here), as do tasks that read what Gradle cannot see (see :app).
    if (name.endsWith("Real") || name == "renderMockups") outputs.upToDateWhen { false }
    // What tests read besides the classpath: the sequence folder and the optional tool and sample settings.
    inputs.property("testSequence", testSequence ?: "")
    inputs.property("testSequenceFiles", provider { testSequence?.let(::sequenceFingerprint) ?: "" })
    for (variable in listOf("KEYLAPSE_CAMERA_SAMPLES", "KEYLAPSE_CAMERA_PHOTOSHOP", "KEYLAPSE_EXIFTOOL", "KEYLAPSE_CAMERA_REPORT")) {
        inputs.property("env.$variable", System.getenv(variable) ?: "")
    }
    if (testSequence != null) environment("KEYLAPSE_TEST_SEQUENCE", testSequence)
}

// Allowed project dependencies. A module may depend on nothing else in this build.
val allowed: Map<String, Set<String>> = mapOf(
    "core" to emptySet(),
    "process" to emptySet(),
    "project" to setOf("core"),
    "corpus" to setOf("core", "project", "process", "engine-api", "video"),
    "metadata" to setOf("core", "process"),
    "engine-api" to setOf("core"),
    "engine-rawtherapee" to setOf("engine-api", "process"),
    "engine-adobe" to setOf("engine-api", "process"),
    "verify" to setOf("engine-api"),
    "video" to setOf("process", "engine-api"),  // engine-api only for its test fixtures (TiffWriter)
    "render" to setOf("engine-api", "process", "video"),
    "transfer" to setOf("core", "metadata", "process"),
    "cli" to setOf(
        "core", "process", "project", "metadata", "engine-api",
        "engine-rawtherapee", "engine-adobe", "verify", "video", "render", "transfer", "corpus",
    ),
    "app" to setOf(
        "core", "process", "project", "metadata", "engine-api",
        "engine-rawtherapee", "engine-adobe", "verify", "video", "render", "transfer", "corpus",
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
