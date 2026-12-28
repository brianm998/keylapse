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
    // Clikt: MIT licence, so compatible with GPL-3.0.
    implementation(libs.clikt)

    testImplementation(testFixtures(project(":engine-api")))
}

application {
    applicationName = "keylapse"
    mainClass = "io.github.brianm998.keylapse.cli.MainKt"
}

tasks.test {
    systemProperty("keylapse.test.classpath", sourceSets["test"].runtimeClasspath.asPath)
    useJUnitPlatform { excludeTags("photoshop-real") }
}

// Deliberately outside check. This task can bring Photoshop onto the user's screen.
tasks.register<Test>("photoshopReal") {
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("photoshop-real") }
}
