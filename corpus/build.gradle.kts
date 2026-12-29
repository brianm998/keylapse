plugins {
    id("keylapse.kotlin-module")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    implementation(project(":core"))
    implementation(project(":project"))
    implementation(libs.serialization.json)
}
