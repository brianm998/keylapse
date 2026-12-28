plugins {
    id("keylapse.kotlin-module")
}

dependencies {
    implementation(project(":engine-api"))
    implementation(project(":process"))
    implementation(project(":video"))
}
