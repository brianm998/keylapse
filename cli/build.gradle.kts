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
    implementation(project(":verify"))
    implementation(project(":video"))
    implementation(project(":render"))
}

application {
    applicationName = "keylapse"
    mainClass = "io.github.brianm998.keylapse.cli.MainKt"
}
