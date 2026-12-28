import java.nio.file.Files
import java.nio.file.Path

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

    implementation(libs.coroutines.core)
    implementation(libs.serialization.json)
    testImplementation(libs.coroutines.test)
    testImplementation(testFixtures(project(":engine-api")))

    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
}

compose.desktop {
    application {
        nativeDistributions {
            packageName = "Keylapse"
            packageVersion = "1.0.0"
            modules("java.sql", "jdk.unsupported", "java.management")
            appResourcesRootDir.set(rootProject.layout.buildDirectory.dir("native-tools/resources"))
            macOS {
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
    if (System.getenv("KEYLAPSE_TEST_SEQUENCE").isNullOrBlank()) {
        val config = Path.of(System.getProperty("user.home"), ".config", "keylapse", "test-sequence")
        if (Files.isRegularFile(config)) {
            Files.readAllLines(config).firstOrNull()?.takeIf { it.isNotBlank() }?.let {
                environment("KEYLAPSE_TEST_SEQUENCE", it)
            }
        }
    }
    // Interface tests must never open a window: any AWT window then throws HeadlessException.
    systemProperty("java.awt.headless", "true")
    systemProperty("keylapse.test.outputDir", layout.buildDirectory.dir("test-renders").get().asFile.absolutePath)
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

// Compose shares resource preparation with :app:run. Only packaging requests acquisition.
tasks.configureEach {
    if (name == "prepareAppResources") mustRunAfter(":bundleTools")
    if (name == "createDistributable" || name == "createReleaseDistributable") {
        dependsOn(":bundleTools")
        // Compose 1.8.2 uses File.copyTo for resources, dropping POSIX execute bits.
        // Repair the image before it goes to an installer or release signing.
        doLast {
            val tools = outputs.files.asFileTree.matching {
                include("**/resources/tools/ffmpeg", "**/resources/tools/ffmpeg.exe")
            }.singleFile.parentFile
            if (tools.resolve("ffmpeg").isFile) {
                val programs = listOf("ffmpeg", "ffprobe", "exiftool").map { tools.resolve(it) }
                val perl = tools.resolve("exiftool_files/perl/bin/perl")
                for (program in programs + listOfNotNull(perl.takeIf { it.exists() })) {
                    check(program.setExecutable(true, false) && program.canExecute()) {
                        "Cannot make $program executable"
                    }
                }
            }
        }
    }
}
