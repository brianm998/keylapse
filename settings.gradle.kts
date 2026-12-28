pluginManagement {
    includeBuild("build-logic")
}

rootProject.name = "keylapse"

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

include(
    "core", "process", "project", "metadata", "engine-api", "engine-rawtherapee",
    "verify", "video", "render", "cli",
)
