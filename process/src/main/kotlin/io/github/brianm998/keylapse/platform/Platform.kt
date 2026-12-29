package io.github.brianm998.keylapse.platform

import java.nio.file.Path

enum class OperatingSystem {
    MACOS, LINUX, WINDOWS;

    companion object {
        /** Maps the `os.name` property. Fails loudly for systems the project does not support. */
        fun fromName(osName: String): OperatingSystem {
            val n = osName.lowercase()
            return when {
                n.startsWith("mac") || n.contains("darwin") -> MACOS
                n.startsWith("win") -> WINDOWS
                n.contains("linux") || n.contains("nix") || n.contains("bsd") -> LINUX
                else -> throw UnsupportedOperationException("Unsupported operating system: $osName")
            }
        }
    }
}

/** Which folder dialog a system uses. */
enum class FileDialogKind { NATIVE_PANEL, SWING }

/** Everything that differs between systems, behind small interfaces. */
class Platform(
    val os: OperatingSystem,
    val tools: ToolLocator,
    val appDirs: AppDirs,
    val cloner: FileCloner,
    val diskSpace: DiskSpace,
    val apps: AppLookup = UnavailableAppLookup,
    val fileDialog: FileDialogKind = FileDialogKind.SWING,
    val volumes: Volumes = Volumes.None,
) {
    companion object {
        /**
         * The one place that picks an implementation by operating system. Everything else is
         * injected, so any system's rules can be run from any host.
         */
        fun forSystem(
            os: OperatingSystem,
            home: Path,
            env: Map<String, String>,
            commands: CommandRunner = ProcessCommandRunner,
            guard: SourceFolderGuard = SourceFolderGuard(),
            diskSpace: DiskSpace = FileStoreDiskSpace,
        ): Platform = when (os) {
            OperatingSystem.MACOS -> Platform(
                os, MacToolLocator(home), MacAppDirs(home), MacFileCloner(commands, guard), diskSpace, MacAppLookup(home),
                FileDialogKind.NATIVE_PANEL, VolumeRules.mac(),
            )
            OperatingSystem.LINUX -> Platform(
                os, LinuxToolLocator(home), LinuxAppDirs(home, env), LinuxFileCloner(commands, guard), diskSpace,
                volumes = VolumeRules.linux(env["USER"] ?: env["LOGNAME"] ?: home.fileName?.toString().orEmpty()),
            )
            OperatingSystem.WINDOWS -> Platform(
                os, WindowsToolLocator(home, env), WindowsAppDirs(home, env), WindowsFileCloner(guard), diskSpace, NotProvenAppLookup,
                FileDialogKind.SWING, VolumeRules.windows(),
            )
        }

        fun current(): Platform = forSystem(
            OperatingSystem.fromName(System.getProperty("os.name")),
            Path.of(System.getProperty("user.home")),
            System.getenv(),
        )
    }
}
