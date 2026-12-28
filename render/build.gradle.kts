plugins {
    id("keylapse.kotlin-module")
}

dependencies {
    implementation(project(":engine-api"))
    implementation(project(":process"))
    implementation(project(":video"))
    testImplementation(testFixtures(project(":engine-api")))
    testImplementation(libs.coroutines.test)
}

tasks.test {
    // The kill test starts a second JVM with the test classpath.
    systemProperty("keylapse.test.classpath", sourceSets["test"].runtimeClasspath.asPath)
}
