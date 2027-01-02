package io.github.brianm998.keylapse.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import io.github.brianm998.keylapse.engine.adobe.AdobeApps
import io.github.brianm998.keylapse.platform.OperatingSystem
import io.github.brianm998.keylapse.platform.Platform
import io.github.brianm998.keylapse.platform.discoverTools
import java.nio.file.Path

/** Discovery for the real machine. Tests pass their own source. */
fun realDoctorInput(): DoctorInput {
    val platform = Platform.current()
    val home = Path.of(System.getProperty("user.home"))
    val results = platform.discoverTools(cliResources())
    val java = JavaInfo(
        System.getProperty("java.version").orEmpty(),
        System.getProperty("os.arch").orEmpty(),
        System.getProperty("java.home").orEmpty(),
    )
    return DoctorInput(platform.os, home, results, java, AdobeApps.findAll(platform.apps))
}

class DoctorCommand(
    private val source: () -> DoctorInput = ::realDoctorInput,
    private val print: (String) -> Unit = ::println,
) : CliktCommand(name = "doctor") {
    override fun help(context: Context) = "Check that RawTherapee, ExifTool, FFmpeg and ffprobe are installed and usable. Lists Adobe DNG Converter, Photoshop and Lightroom Classic as optional."

    override fun run() {
        val report = DoctorFormatter.format(source())
        print(report.text)
        if (report.exitCode != 0) throw ProgramResult(report.exitCode)
    }
}

// The installed packages start the CLI with the app's resources folder in compose.application.resources.dir.
// Otherwise Gradle installs the CLI jar under lib/. Never look in the working directory.
internal fun cliResources(): java.nio.file.Path? {
    io.github.brianm998.keylapse.platform.appResources()?.let { return it }
    val jar = java.nio.file.Path.of(DoctorCommand::class.java.protectionDomain.codeSource.location.toURI())
    return jar.parent?.takeIf { it.fileName.toString() == "lib" }?.resolveSibling("resources")
}
