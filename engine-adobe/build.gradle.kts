plugins {
    id("keylapse.kotlin-module")
}

dependencies {
    implementation(project(":engine-api"))
    implementation(project(":process"))
}

tasks.withType<Test>().configureEach {
    systemProperty("keylapse.test.classpath", sourceSets["test"].runtimeClasspath.asPath)
}
