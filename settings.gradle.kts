pluginManagement {
    includeBuild("build-logic")
}

rootProject.name = "keylapse"

dependencyResolutionManagement {
    repositories {
        mavenCentral()
        google()
    }
}

include(
    "core", "process", "project", "metadata", "engine-api", "engine-rawtherapee", "engine-adobe",
    "verify", "video", "render", "transfer", "cli", "app",
)
