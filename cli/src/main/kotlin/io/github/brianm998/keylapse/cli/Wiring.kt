package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.engine.rawtherapee.RawTherapeeEngine
import io.github.brianm998.keylapse.metadata.ExifToolReader
import io.github.brianm998.keylapse.metadata.MetadataSource
import io.github.brianm998.keylapse.platform.Platform
import io.github.brianm998.keylapse.platform.Tool
import io.github.brianm998.keylapse.platform.ToolDiscovery
import io.github.brianm998.keylapse.platform.ToolResult
import io.github.brianm998.keylapse.render.DiskSpace
import io.github.brianm998.keylapse.render.ProResEncoder
import io.github.brianm998.keylapse.render.RenderEncoder
import io.github.brianm998.keylapse.verify.EngineVerifier
import io.github.brianm998.keylapse.verify.VerificationStore
import java.nio.file.Path

/** A tool or setting the render needs is not available. Shown as it is, with exit code 1. */
class WiringException(message: String) : Exception(message)

/**
 * The parts a render is built from. This is the only place that knows which engine, encoder and
 * metadata reader are used; tests build their own with a fake engine and encoder. There is no
 * dependency-injection library: it is a plain class and [realWiring] fills it in by hand.
 */
class Wiring(
    /** Makes an engine that writes its finals into the given new folder. */
    val engineFor: (Path) -> RawEngine,
    val encoder: RenderEncoder,
    val metadata: (workDir: Path) -> MetadataSource,
    /** Where checked engine versions are remembered. */
    val verificationFolder: Path,
    /** Where the working folder goes unless the user chose one. */
    val defaultWorkBase: Path,
    val disk: DiskSpace = DiskSpace.SYSTEM,
    val verifier: (VerificationStore) -> EngineVerifier = { EngineVerifier(it) },
)

/** Finds RawTherapee, ExifTool and FFmpeg on this machine. Throws [WiringException] naming what is missing. */
fun realWiring(): Wiring {
    val platform = Platform.current()
    val results = ToolDiscovery(platform.os, platform.tools).findAll(pathVariable = System.getenv("PATH"))

    fun path(tool: Tool): Path = when (val r = results.firstOrNull { it.tool == tool }) {
        is ToolResult.Found -> r.path
        is ToolResult.Broken -> throw WiringException("${tool.id} at ${r.path} does not work: ${r.reason}. Run 'keylapse doctor'.")
        else -> throw WiringException("${tool.id} was not found. Run 'keylapse doctor' for what to install.")
    }

    val rawTherapee = path(Tool.RAWTHERAPEE)
    val exiftool = path(Tool.EXIFTOOL)
    val ffmpeg = path(Tool.FFMPEG)
    val ffprobe = path(Tool.FFPROBE)
    return Wiring(
        engineFor = { dir -> RawTherapeeEngine(workDir = dir, executable = rawTherapee) },
        encoder = ProResEncoder(ffmpeg.toString(), ffprobe.toString()),
        metadata = { dir -> ExifToolReader(dir, exiftool.toString()) },
        verificationFolder = platform.appDirs.dataDir.resolve("verification"),
        defaultWorkBase = platform.appDirs.cacheDir,
    )
}
