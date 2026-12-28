plugins {
    id("keylapse.kotlin-module")
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose)
}

dependencies {
    implementation(project(":core"))
    implementation(project(":process"))
    implementation(project(":project"))
    implementation(project(":metadata"))
    implementation(project(":engine-api"))
    implementation(project(":engine-rawtherapee"))
    implementation(project(":verify"))
    implementation(project(":video"))
    implementation(project(":render"))

    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
}

compose.desktop {
    application {
        mainClass = "io.github.brianm998.keylapse.app.MainKt"
    }
}

tasks.withType<Test>().configureEach {
    // Interface tests must never open a window: any AWT window then throws HeadlessException.
    systemProperty("java.awt.headless", "true")
    systemProperty("keylapse.test.outputDir", layout.buildDirectory.dir("test-renders").get().asFile.absolutePath)
}
