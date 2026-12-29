plugins {
    id("keylapse.kotlin-module")
}

dependencies {
    implementation(project(":engine-api"))
    implementation(project(":process"))
    testImplementation(testFixtures(project(":engine-api")))
}

tasks.withType<Test>().configureEach {
    jvmArgumentProviders.add(ClasspathArgumentProvider(sourceSets["test"].runtimeClasspath, "keylapse.test.classpath"))
}
