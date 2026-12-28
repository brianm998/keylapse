plugins {
    id("keylapse.kotlin-module")
}

dependencies {
    implementation(project(":engine-api"))
}

dependencies {
    testImplementation(testFixtures(project(":engine-api")))
}
