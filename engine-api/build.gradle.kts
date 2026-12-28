plugins {
    id("keylapse.kotlin-module")
    `java-library`
    `java-test-fixtures`
}

dependencies {
    api(project(":core"))
    api(libs.coroutines.core)
    testImplementation(libs.coroutines.test)
}
