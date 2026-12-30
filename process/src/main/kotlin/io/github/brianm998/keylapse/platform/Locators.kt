package io.github.brianm998.keylapse.platform

import java.nio.file.Path

class MacToolLocator(private val home: Path) : ToolLocator {
    override val pathSeparator = ":"
    override fun executableNames(tool: Tool) = listOf(tool.baseName)

    // The bundle place for rawtherapee-cli in the current Mac release is [UNTESTED]; the
    // RawTherapee-on-Mac spike will confirm it. Keep these as data.
    override fun usualDirs(tool: Tool): List<Path> {
        val common = listOf("/opt/homebrew/bin", "/usr/local/bin", "/opt/local/bin").map { Path.of(it) } +
            home.resolve(".local").resolve("bin")
        return if (tool == Tool.RAWTHERAPEE) {
            RAWTHERAPEE_MAC_BUNDLE_DIRS.map { Path.of(it) } + common
        } else {
            common
        }
    }

    companion object {
        val RAWTHERAPEE_MAC_BUNDLE_DIRS = listOf(
            "/Applications/RawTherapee.app/Contents/MacOS",
            "/Applications/RawTherapee.app/Contents/Resources/bin",
        )
    }
}

class LinuxToolLocator(private val home: Path) : ToolLocator {
    override val pathSeparator = ":"
    override fun executableNames(tool: Tool) = listOf(tool.baseName)
    override fun usualDirs(tool: Tool): List<Path> =
        listOf("/usr/bin", "/usr/local/bin", "/snap/bin", "/opt/rawtherapee/bin", "/opt/ffmpeg").map { Path.of(it) } +
            home.resolve(".local").resolve("bin")
}

class WindowsToolLocator(private val home: Path, private val env: Map<String, String>) : ToolLocator {
    override val pathSeparator = ";"
    override fun executableNames(tool: Tool) = listOf(tool.baseName + ".exe")
    override fun usualDirs(tool: Tool): List<Path> {
        val programFiles = Path.of(env["ProgramFiles"] ?: "C:\\Program Files")
        val programData = Path.of(env["ProgramData"] ?: "C:\\ProgramData")
        return listOf(
            programFiles.resolve("RawTherapee"),
            programFiles.resolve("ExifTool"),
            programFiles.resolve("ffmpeg").resolve("bin"),
            programData.resolve("chocolatey").resolve("bin"),
            home.resolve("scoop").resolve("shims"),
        )
    }
}

class MacAppDirs(home: Path) : AppDirs {
    override val configDir: Path = home.resolve(".config").resolve("keylapse")
    override val dataDir: Path = home.resolve("Library").resolve("Application Support").resolve("Keylapse")
    override val cacheDir: Path = home.resolve("Library").resolve("Caches").resolve("Keylapse")
}

class LinuxAppDirs(home: Path, private val env: Map<String, String>) : AppDirs {
    override val configDir: Path = home.resolve(".config").resolve("keylapse")
    private fun base(name: String, fallback: Path): Path =
        env[name]?.takeIf { it.isNotBlank() }?.let { Path.of(it) } ?: fallback

    override val dataDir: Path = base("XDG_DATA_HOME", home.resolve(".local").resolve("share")).resolve("keylapse")
    override val cacheDir: Path = base("XDG_CACHE_HOME", home.resolve(".cache")).resolve("keylapse")
}

class WindowsAppDirs(home: Path, env: Map<String, String>) : AppDirs {
    override val configDir: Path = home.resolve(".config").resolve("keylapse")
    private val local: Path = env["LOCALAPPDATA"]?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        ?: home.resolve("AppData").resolve("Local")
    override val dataDir: Path = (env["APPDATA"]?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        ?: home.resolve("AppData").resolve("Roaming")).resolve("Keylapse")
    override val cacheDir: Path = local.resolve("Keylapse").resolve("Cache")
}
