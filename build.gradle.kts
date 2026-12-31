plugins {
    base
    id("keylapse.notices")
}

// Only native distributions need a compiler or tool downloads. Always recheck cached bytes.
tasks.register<Exec>("bundleTools") {
    group = "distribution"
    dependsOn("generateThirdPartyNotices", "checkLicences")
    val python = providers.environmentVariable("KEYLAPSE_PYTHON").getOrElse("python3")
    commandLine(python, "-B", "packaging/bundle.py", System.getProperty("java.home"))
    if (gradle.startParameter.isOffline) args("--offline")
}

// Offline archive fixtures use only the standard library. Keep a JDK-only checkout usable.
val testBundleTools = tasks.register<Exec>("testBundleTools") {
    val python = providers.environmentVariable("KEYLAPSE_PYTHON").getOrElse("python3")
    commandLine(python, "-B", "packaging/test_bundle.py")
    onlyIf {
        runCatching {
            ProcessBuilder(python, "-c", "import sys; sys.exit(sys.version_info < (3, 12))")
                .start().waitFor() == 0
        }.getOrDefault(false)
    }
}
tasks.check { dependsOn(testBundleTools) }

// The bump script runs in a temporary copy, never on the real VERSION and BUILD.
val testBumpVersion = tasks.register<Exec>("testBumpVersion") {
    val python = providers.environmentVariable("KEYLAPSE_PYTHON").getOrElse("python3")
    commandLine(python, "-B", "packaging/test_version.py")
    onlyIf {
        runCatching {
            ProcessBuilder(python, "-c", "import sys; sys.exit(sys.version_info < (3, 8))")
                .start().waitFor() == 0
        }.getOrDefault(false)
    }
}
tasks.check { dependsOn(testBumpVersion) }
