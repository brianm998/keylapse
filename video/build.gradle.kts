plugins {
    id("keylapse.kotlin-module")
}

dependencies {
    implementation(project(":process"))
    testImplementation(testFixtures(project(":engine-api")))
}

tasks.register<Test>("testBundledVideo") {
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    filter.includeTestsMatching("*FfmpegEncodeTest")
    doFirst {
        val image = rootProject.file("app/build/compose/binaries/main/app")
        for (tool in listOf("ffmpeg", "ffprobe")) {
            val program = image.walkTopDown().single {
                it.parentFile.name == "tools" && it.name in setOf(tool, "$tool.exe")
            }
            systemProperty("keylapse.$tool", program.absolutePath)
        }
    }
}
