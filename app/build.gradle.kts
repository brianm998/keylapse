import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    id("keylapse.kotlin-module")
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.compose)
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
    implementation(project(":transfer"))
    implementation(project(":corpus"))

    implementation(libs.coroutines.core)
    implementation(libs.serialization.json)
    testImplementation(libs.coroutines.test)
    testImplementation(testFixtures(project(":engine-api")))

    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
}

evaluationDependsOn(":cli")

// The version and build number live in VERSION and BUILD at the repository root (scripts/bump-version.sh writes them).
// -Pkeylapse.version=X.Y.Z and -Pkeylapse.build=N override them. MSI needs three numbers, so the build number is not in the version.
fun rootFileLine(name: String) = rootProject.file(name).readLines().firstOrNull()?.trim().orEmpty()
val packageVersionNumber = providers.gradleProperty("keylapse.version").getOrElse(rootFileLine("VERSION"))
check(Regex("""[1-9]\d*\.\d+\.\d+""").matches(packageVersionNumber)) {
    "keylapse.version must be MAJOR.MINOR.PATCH with a major version of 1 or more: $packageVersionNumber"
}
val packageBuildNumber = providers.gradleProperty("keylapse.build").getOrElse(rootFileLine("BUILD_NUMBER"))
check(Regex("""[1-9]\d*""").matches(packageBuildNumber)) {
    "keylapse.build must be a whole number of 1 or more: $packageBuildNumber"
}
tasks.register("keylapseVersion") {
    group = "help"
    description = "Prints the package version and build number."
    val line = "$packageVersionNumber $packageBuildNumber"
    doLast { println(line) }
}

// The packages hold the desktop app and the `keylapse` command. The command's jars and launchers go into the
// app's resources as common/cli, beside the tools, and run on the package's own runtime (packaging/launchers).
val stagedResources = layout.buildDirectory.dir("package-resources")
val stageAppResources = tasks.register<Sync>("stageAppResources") {
    group = "distribution"
    dependsOn(":bundleTools", project(":cli").tasks.named("jar"))
    from(rootProject.layout.buildDirectory.dir("native-tools/resources"))
    from(project(":cli").tasks.named("jar")) { into("common/cli/lib") }
    from(project(":cli").configurations.named("runtimeClasspath")) { into("common/cli/lib") }
    from(rootProject.layout.projectDirectory.dir("packaging/launchers")) { into("common/cli") }
    into(stagedResources)
}

// The Windows installer shows the licence, which jpackage wants as RTF.
val licenceRtf = tasks.register("licenceRtf") {
    val source = rootProject.layout.projectDirectory.file("LICENSE")
    val target = layout.buildDirectory.file("package-licence/LICENSE.rtf")
    inputs.file(source)
    outputs.file(target)
    doLast {
        val body = source.asFile.readLines().joinToString("\\par\n") { line ->
            line.map { ch ->
                when {
                    ch == '\\' || ch == '{' || ch == '}' -> "\\$ch"
                    ch.code > 126 -> "\\u${ch.code}?"
                    else -> ch.toString()
                }
            }.joinToString("")
        }
        target.get().asFile.apply {
            parentFile.mkdirs()
            writeText("{\\rtf1\\ansi\\deff0{\\fonttbl{\\f0 Courier New;}}\\f0\\fs18 $body\\par}")
        }
    }
}

compose.desktop {
    application {
        nativeDistributions {
            targetFormats(TargetFormat.Deb, TargetFormat.Msi)
            packageName = "Keylapse"
            packageVersion = packageVersionNumber
            description = "Raw-photo timelapse editor with keyframed exposure and white balance"
            vendor = "Keylapse contributors"
            copyright = "Copyright (c) Keylapse contributors. GPL-3.0-or-later."
            licenseFile.set(licenceRtf.map { layout.buildDirectory.file("package-licence/LICENSE.rtf").get() })
            // The JRE inside a package is only what these modules provide, so name everything the app and CLI use.
            modules(
                "java.sql", "jdk.unsupported", "java.management", "java.desktop", "java.logging",
                "java.prefs", "java.xml", "jdk.crypto.ec",
            )
            appResourcesRootDir.set(stagedResources)
            linux {
                packageName = "keylapse"
                iconFile.set(rootProject.layout.projectDirectory.file("packaging/icons/keylapse.png"))
                debMaintainer = "Keylapse contributors <noreply@users.noreply.github.com>"
                menuGroup = "Graphics"
                appCategory = "Graphics"
                shortcut = true
            }
            windows {
                iconFile.set(rootProject.layout.projectDirectory.file("packaging/icons/keylapse.ico"))
                menuGroup = "Keylapse"
                shortcut = true
                dirChooser = true
                // Keep this value for every release so an upgrade replaces the old install.
                upgradeUuid = "6e0a4f4a-3c53-4a0d-9d52-1f6a7c1e6b41"
            }
            macOS {
                packageBuildVersion = packageBuildNumber
                bundleID = "io.github.brianm998.keylapse"
                minimumSystemVersion = "14.0"
                iconFile.set(rootProject.layout.projectDirectory.file("packaging/macos/keylapse.icns"))
                entitlementsFile.set(rootProject.layout.projectDirectory.file("packaging/macos/entitlements.plist"))
                runtimeEntitlementsFile.set(rootProject.layout.projectDirectory.file("packaging/macos/entitlements.plist"))
                infoPlist {
                    extraKeysRawXml = rootProject.layout.projectDirectory.file("packaging/macos/Info-extra.xml").asFile.readText()
                }
                // Credentials come from the environment and the keychain only. Without an identity the build stays unsigned.
                val identity = System.getenv("KEYLAPSE_SIGN_IDENTITY")
                if (!identity.isNullOrBlank()) {
                    signing {
                        sign.set(true)
                        this.identity.set(identity)
                        System.getenv("KEYLAPSE_SIGN_KEYCHAIN")?.takeIf { it.isNotBlank() }?.let { keychain.set(it) }
                    }
                }
            }
        }
        mainClass = "io.github.brianm998.keylapse.app.MainKt"
    }
}

tasks.withType<Test>().configureEach {
    // Always runs: tests read the programs found on PATH (WorkflowTest) and the Kotlin sources of the
    // interface (RightPanelTest), which Gradle cannot declare as inputs. No other module depends on :app.
    outputs.upToDateWhen { false }
    // Interface tests must never open a window: any AWT window then throws HeadlessException.
    systemProperty("java.awt.headless", "true")
    // Timing-sensitive interface tests share the runner's few cores: one test JVM, one class at a time (task 5006).
    maxParallelForks = 1
    systemProperty("keylapse.test.outputDir", layout.buildDirectory.dir("test-renders").get().asFile.absolutePath)
}

// The real-engine check of several engines per sequence (task 4685) runs only through scripts/real-checks.sh --engines.
tasks.named<Test>("test") {
    useJUnitPlatform { excludeTags("engines-real", "drag-real", "ladder-real", "workflow-real") }
}

// Deliberately outside check: RawTherapee and DNG Converter (Photoshop only with KEYLAPSE_ENGINES_PHOTOSHOP=1, which opens it on
// screen) on a copy of 30 photos of KEYLAPSE_TEST_SEQUENCE. The report goes to app/build/engines/multiple-engines.md.
tasks.register<Test>("enginesReal") {
    val testTask = tasks.named<Test>("test").get()
    testClassesDirs = testTask.testClassesDirs
    classpath = testTask.classpath
    useJUnitPlatform { includeTags("engines-real") }
    outputs.upToDateWhen { false }
    maxHeapSize = "2g"
    systemProperty("keylapse.real.engines", layout.buildDirectory.dir("engines").get().asFile.resolve("multiple-engines.md").path)
    System.getenv("KEYLAPSE_ENGINES_PHOTOSHOP")?.let { environment("KEYLAPSE_ENGINES_PHOTOSHOP", it) }
    testLogging { showStandardStreams = true; exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// Deliberately outside check: slider drags with RawTherapee and DNG Converter on a copy of a few photos of
// KEYLAPSE_TEST_SEQUENCE (task 4833). The report goes to app/build/drag/slider-drag.md. No Photoshop, no window.
tasks.register<Test>("dragReal") {
    val testTask = tasks.named<Test>("test").get()
    testClassesDirs = testTask.testClassesDirs
    classpath = testTask.classpath
    useJUnitPlatform { includeTags("drag-real") }
    outputs.upToDateWhen { false }
    maxHeapSize = "3g"
    systemProperty("java.awt.headless", "true")
    systemProperty("keylapse.real.drag", layout.buildDirectory.dir("drag").get().asFile.resolve("slider-drag.md").path)
    testLogging { showStandardStreams = true; exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// Deliberately outside check: slider ladders with RawTherapee and DNG Converter on a copy of a few photos of
// KEYLAPSE_TEST_SEQUENCE (task 4834). The report goes to app/build/ladder/slider-ladder.md. No Photoshop, no window.
tasks.register<Test>("ladderReal") {
    val testTask = tasks.named<Test>("test").get()
    testClassesDirs = testTask.testClassesDirs
    classpath = testTask.classpath
    useJUnitPlatform { includeTags("ladder-real") }
    outputs.upToDateWhen { false }
    maxHeapSize = "3g"
    systemProperty("java.awt.headless", "true")
    systemProperty("keylapse.real.ladder", layout.buildDirectory.dir("ladder").get().asFile.resolve("slider-ladder.md").path)
    testLogging { showStandardStreams = true; exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// Regenerates the layout mock-ups in docs/design. Run: ./gradlew :app:renderMockups
tasks.register<Test>("renderMockups") {
    val testTask = tasks.named<Test>("test").get()
    testClassesDirs = testTask.testClassesDirs
    classpath = testTask.classpath
    filter.includeTestsMatching("*MockupRenderTest")
    systemProperty("keylapse.mockups.outputDir", rootProject.layout.projectDirectory.dir("docs/design").asFile.absolutePath)
    outputs.upToDateWhen { false }
}

// The `keylapse` command (packaging/launchers) runs the package's own java, which Compose leaves out of the runtime
// by default. Compose 1.8.2 has no public setting for it. Only the Linux and Windows packages offer that command.
if (!System.getProperty("os.name").startsWith("Mac")) {
    tasks.matching { it.name == "createRuntimeImage" }.configureEach {
        val strip = javaClass.getMethod("getStripNativeCommands\$compose").invoke(this)
        @Suppress("UNCHECKED_CAST")
        (strip as Property<Boolean>).set(false)
        doLast {
            val java = outputs.files.asFileTree.matching { include("**/bin/java", "**/bin/java.exe") }
            check(!java.isEmpty) { "The packaged runtime has no java command, which `keylapse` needs" }
        }
    }
}

// Compose shares resource preparation with :app:run. Only packaging requests acquisition.
tasks.configureEach {
    if (name == "prepareAppResources") mustRunAfter(":bundleTools", stageAppResources)
    if (Regex("package(Release)?(Deb|Msi)").matches(name)) dependsOn(stageAppResources)
    if (name == "createDistributable" || name == "createReleaseDistributable") {
        dependsOn(":bundleTools", stageAppResources)
        // Compose 1.8.2 uses File.copyTo for resources, dropping POSIX execute bits.
        // Repair the image before it goes to an installer or release signing.
        doLast {
            val tools = outputs.files.asFileTree.matching {
                include("**/resources/tools/ffmpeg", "**/resources/tools/ffmpeg.exe")
            }.singleFile.parentFile
            if (tools.resolve("ffmpeg").isFile) {
                val programs = listOf("ffmpeg", "ffprobe", "exiftool").map { tools.resolve(it) }
                val perl = tools.resolve("exiftool_files/perl/bin/perl")
                val command = tools.parentFile.resolve("cli/keylapse")
                for (program in programs + listOfNotNull(perl.takeIf { it.exists() }, command.takeIf { it.exists() })) {
                    check(program.setExecutable(true, false) && program.canExecute()) {
                        "Cannot make $program executable"
                    }
                }
            }
        }
    }
}

// Deliberately outside check: edit, preview, deflicker, preview and export on every frame of KEYLAPSE_TEST_SEQUENCE
// (task 5034). Adobe through DNG Converter's 8-bit route; no Photoshop, no window. A long run (an hour or more). The report
// goes to app/build/workflow/whole-workflow.md.
tasks.register<Test>("workflowReal") {
    val testTask = tasks.named<Test>("test").get()
    testClassesDirs = testTask.testClassesDirs
    classpath = testTask.classpath
    useJUnitPlatform { includeTags("workflow-real") }
    outputs.upToDateWhen { false }
    maxHeapSize = "4g"
    systemProperty("java.awt.headless", "true")
    systemProperty("keylapse.real.workflow", layout.buildDirectory.dir("workflow").get().asFile.resolve("whole-workflow.md").path)
    for (name in listOf("KEYLAPSE_WORKFLOW_FRAMES", "KEYLAPSE_WORKFLOW_TEMP")) System.getenv(name)?.let { environment(name, it) }
    testLogging { showStandardStreams = true; exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
