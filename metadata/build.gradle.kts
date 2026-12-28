plugins {
    id("keylapse.kotlin-module")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    implementation(project(":core"))
    api(project(":process"))
    implementation(libs.serialization.json)
}
