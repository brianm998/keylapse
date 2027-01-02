plugins {
    id("keylapse.kotlin-module")
    application
}

dependencies {
    implementation(project(":core"))
    implementation(project(":process"))
    implementation(project(":project"))
    implementation(project(":metadata"))
    implementation(project(":engine-api"))
    implementation(project(":engine-rawtherapee"))
    implementation(project(":engine-adobe"))
    implementation(project(":verify"))
    implementation(project(":video"))
    implementation(project(":render"))
    implementation(project(":corpus"))
    // Clikt: MIT licence, so compatible with GPL-3.0.
    implementation(libs.clikt)

    testImplementation(testFixtures(project(":engine-api")))
}

application {
    applicationName = "keylapse"
    mainClass = "io.github.brianm998.keylapse.cli.MainKt"
}

// The command's version is the VERSION file at the repository root, written into a generated constant.
val generatedVersionDir = layout.buildDirectory.dir("generated/version")
val generateVersion = tasks.register("generateVersion") {
    val source = rootProject.layout.projectDirectory.file("VERSION")
    val target = generatedVersionDir.map { it.file("io/github/brianm998/keylapse/cli/Version.kt") }
    inputs.file(source)
    outputs.file(target)
    doLast {
        val version = source.asFile.readLines().first().trim()
        check(Regex("""[1-9]\d*\.\d+\.\d+""").matches(version)) { "VERSION is not MAJOR.MINOR.PATCH: $version" }
        target.get().asFile.apply {
            parentFile.mkdirs()
            writeText("package io.github.brianm998.keylapse.cli\n\n/** Generated from the VERSION file at the repository root. */\nconst val VERSION = \"$version\"\n")
        }
    }
}
sourceSets["main"].kotlin.srcDir(generateVersion.map { generatedVersionDir })

tasks.test {
    jvmArgumentProviders.add(ClasspathArgumentProvider(sourceSets["test"].runtimeClasspath, "keylapse.test.classpath"))
    useJUnitPlatform { excludeTags("photoshop-real", "milestone2-real", "milestone4-real", "sliders-real", "suggest-real", "photo-formats-real", "gain-fit-real", "white-balance-real", "lightroom-real", "deflicker-night-real") }
}

// Deliberately outside check. This task can bring Photoshop onto the user's screen.
tasks.register<Test>("photoshopReal") {
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("photoshop-real") }
}

// Deliberately outside check: real DNG Converter, RawTherapee and Photoshop runs on the coordinator Mac.
// Use scripts/real-checks.sh, which sets the environment and copies the report into docs/results.
tasks.register<Test>("milestone2Real") {
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("milestone2-real") }
    outputs.upToDateWhen { false }
    val state = layout.buildDirectory.dir("milestone2").get().asFile
    systemProperty("keylapse.real.state", state.resolve("state.tsv").path)
    systemProperty("keylapse.real.report", state.resolve("milestone-2.md").path)
    systemProperty("keylapse.real.sliderOutcome", layout.buildDirectory.dir("sliders").get().asFile.resolve("photoshop-outcome.tsv").path)
    testLogging { showStandardStreams = true }
}

// Deliberately outside check: the slider check on real files (scripts/real-checks.sh --sliders). Photoshop only with --photoshop (it then appears on screen).
tasks.register<Test>("slidersReal") {
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("sliders-real") }
    outputs.upToDateWhen { false }
    systemProperty("keylapse.real.sliders", layout.buildDirectory.dir("sliders").get().asFile.resolve("sliders.md").path)
    systemProperty("keylapse.real.sliderOutcome", layout.buildDirectory.dir("sliders").get().asFile.resolve("photoshop-outcome.tsv").path)
    testLogging { showStandardStreams = true; exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// Deliberately outside check: every photo format through RawTherapee and DNG Converter (and Photoshop only with --photoshop).
// Run it with scripts/real-checks.sh --formats; the report goes to cli/build/formats/photo-formats.md.
tasks.register<Test>("photoFormatsReal") {
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("photo-formats-real") }
    outputs.upToDateWhen { false }
    systemProperty("keylapse.real.formats", layout.buildDirectory.dir("formats").get().asFile.resolve("photo-formats.md").path)
    testLogging { showStandardStreams = true; exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// Deliberately outside check: Lightroom Classic finals, Gate A of docs/plans/lightroom-finals.md. Lightroom opens on the screen.
// Only the owner runs it, with scripts/real-checks.sh --lightroom; the report goes to cli/build/lightroom/gate-a.md.
tasks.register<Test>("lightroomReal") {
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("lightroom-real") }
    outputs.upToDateWhen { false }
    maxHeapSize = "4g"
    systemProperty("keylapse.real.lightroom", layout.buildDirectory.dir("lightroom").get().asFile.resolve("gate-a.md").path)
    testLogging { showStandardStreams = true; exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// Deliberately outside check: fit the instant estimate to real renders (scripts/real-checks.sh --gain-fit).
// The report goes to cli/build/gainfit/gain-fit.md.
tasks.register<Test>("gainFitReal") {
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("gain-fit-real") }
    outputs.upToDateWhen { false }
    maxHeapSize = "4g"
    systemProperty("keylapse.real.gainFit", layout.buildDirectory.dir("gainfit").get().asFile.resolve("gain-fit.md").path)
    testLogging { showStandardStreams = true; exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// Deliberately outside check: the white balance conversion measured against the local corpus (scripts/real-checks.sh --white-balance).
// Reads the corpus, never writes it; no window opens and Photoshop is never started. The report goes to cli/build/whitebalance/white-balance.md.
tasks.register<Test>("whiteBalanceReal") {
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("white-balance-real") }
    outputs.upToDateWhen { false }
    maxHeapSize = "4g"
    systemProperty("keylapse.real.whiteBalance", layout.buildDirectory.dir("whitebalance").get().asFile.resolve("white-balance.md").path)
    testLogging { showStandardStreams = true; exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// Deliberately outside check: deflicker with the real engines on the coordinator Mac. It takes a long time.
// Needs KEYLAPSE_TEST_SEQUENCE; the raw report goes to cli/build/milestone4/milestone-4-raw.md.
tasks.register<Test>("milestone4Real") {
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("milestone4-real") }
    outputs.upToDateWhen { false }
    testLogging { showStandardStreams = true; exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// Deliberately outside check: the whole deflicker run on a real night sequence (task 4960), previews through DNG Converter only.
// Needs KEYLAPSE_DEFLICKER_PROJECT (a saved project file; only a copy is read). About 40 minutes. The report goes to cli/build/deflicker-night/deflicker-night-sequence.md.
tasks.register<Test>("deflickerNightReal") {
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("deflicker-night-real") }
    outputs.upToDateWhen { false }
    maxHeapSize = "4g"
    systemProperty("keylapse.real.deflickerNight", layout.buildDirectory.dir("deflicker-night").get().asFile.resolve("deflicker-night-sequence.md").path)
    testLogging { showStandardStreams = true; exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// Deliberately outside check: suggested keyframes on the real sequence with RawTherapee (task 4474).
// Finds the sequence through KEYLAPSE_TEST_SEQUENCE or ~/.config/keylapse/test-sequence; the raw report goes to cli/build/suggest/suggest-raw.md.
tasks.register<Test>("suggestReal") {
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("suggest-real") }
    outputs.upToDateWhen { false }
    testLogging { showStandardStreams = true; exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// Deliberately outside check: the corpus cases through the real render path, with the engines installed here.
// The same code as `keylapse corpus run`; JUnit XML goes to cli/build/test-results/corpusTest. Never passes --photoshop, so Photoshop is never started.
// Narrow it with -Pkeylapse.corpus.size=small|medium|long, -Pkeylapse.corpus.engine=rawtherapee|adobe and -Pkeylapse.corpus.cases=LABEL[:FIRST-LAST],...
tasks.register<JavaExec>("corpusTest") {
    group = "verification"
    description = "Runs the active corpus cases with the installed engines and checks the output."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set(application.mainClass)
    outputs.upToDateWhen { false }
    // -Pkeylapse.corpus.group=small|medium|long runs one time group (mason's corpus-small, corpus-medium, corpus-long suites);
    // -Pkeylapse.corpus.night=YYYY-MM-DD picks the long case of that night. --require-pass: a machine without a corpus is not a pass.
    val group = providers.gradleProperty("keylapse.corpus.group").orNull
    val results = layout.buildDirectory.file("test-results/corpusTest/TEST-corpus-${group ?: "all"}.xml").get().asFile
    val arguments = mutableListOf("corpus", "run", "--require-pass", "--junit", results.path)
    group?.let { arguments += listOf("--group", it) }
    providers.gradleProperty("keylapse.corpus.night").orNull?.let { arguments += listOf("--night", it) }
    providers.gradleProperty("keylapse.corpus.size").orNull?.let { arguments += listOf("--size", it) }
    providers.gradleProperty("keylapse.corpus.engine").orNull?.let { arguments += listOf("--engine", it) }
    providers.gradleProperty("keylapse.corpus.cases").orNull?.let { arguments += it.split(',').filter(String::isNotBlank) }
    args(arguments)
}

// Archives carry the native tools. A development install finds the system's, unless -Pkeylapse.bundleTools asks for ours.
val bundleInstall = providers.gradleProperty("keylapse.bundleTools").map { it != "false" }.getOrElse(false)
val bundledTools = copySpec {
    from(rootProject.layout.buildDirectory.dir("native-tools/resources").map { it.asFile.listFiles().orEmpty() }) {
        into("resources")
        filesMatching(listOf("tools/ffmpeg", "tools/ffprobe", "tools/exiftool", "tools/exiftool_files/perl/bin/perl")) {
            permissions { unix("0755") }
        }
        includeEmptyDirs = false
    }
}
tasks.withType<AbstractArchiveTask>().matching { it.name in setOf("distZip", "distTar") }.configureEach {
    dependsOn(":bundleTools")
    // The archive holds one top folder, named like the archive.
    into(archiveFileName.map { it.removeSuffix(".${archiveExtension.get()}") }) { with(bundledTools) }
}
tasks.named<Sync>("installDist") {
    if (bundleInstall) {
        dependsOn(":bundleTools")
        with(bundledTools)
    }
}
