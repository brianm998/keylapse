plugins {
    id("keylapse.kotlin-module")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    implementation(project(":core"))
    implementation(libs.serialization.json)
}
