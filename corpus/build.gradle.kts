plugins {
    id("keylapse.kotlin-module")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    implementation(project(":core"))
    implementation(project(":project"))
    implementation(project(":process"))
    implementation(project(":engine-api"))
    implementation(project(":video"))
    implementation(libs.serialization.json)

    testImplementation(testFixtures(project(":engine-api")))
}
