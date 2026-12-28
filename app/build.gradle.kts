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
