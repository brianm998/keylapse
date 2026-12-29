plugins {
    id("keylapse.kotlin-module")
}

dependencies {
    implementation(project(":core"))
    implementation(project(":metadata"))
    implementation(project(":process"))
}
