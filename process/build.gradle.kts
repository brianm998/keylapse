plugins {
    id("keylapse.kotlin-module")
    `java-library`
}

dependencies {
    api(libs.coroutines.core)
}

tasks.withType<Test>().configureEach {
    // The fake tool in the tests is started with the current JVM and this class path.
    systemProperty("keylapse.test.classpath", sourceSets["test"].runtimeClasspath.asPath)
}
