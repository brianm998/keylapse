plugins {
    id("keylapse.kotlin-module")
}

dependencies {
    implementation(project(":engine-api"))
    implementation(project(":process"))
    testImplementation(testFixtures(project(":engine-api")))
}

tasks.withType<Test>().configureEach {
    systemProperty("keylapse.test.classpath", sourceSets["test"].runtimeClasspath.asPath)
}
