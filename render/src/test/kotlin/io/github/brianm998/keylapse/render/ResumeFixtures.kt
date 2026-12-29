package io.github.brianm998.keylapse.render

import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.*
import io.github.brianm998.keylapse.video.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

/** An encoder whose "video" lists the hash of every frame, so two renders compare frame by frame. */
class HashingEncoder : RenderEncoder {
    override suspend fun encode(images: ImageSequence, expected: ExpectedVideo, target: Path, extraSourceFormats: Set<String>): VideoOutcome =
        done(target, images.all.joinToString("") { RenderJournal.sha256(it) + "\n" }, images.count)

    override suspend fun join(segments: List<Segment>, expected: ExpectedVideo, target: Path): VideoOutcome =
        done(target, segments.joinToString("") { Files.readString(it.file) }, segments.sumOf { it.frames })

    private fun done(target: Path, text: String, frames: Int) = VideoOutcome.Done(
        Files.writeString(target, text),
        StreamInfo("prores", "yuv422p10le", 32, 24, FrameRate(24), frames, "bt709", "bt709", "bt709", "tv"),
    )
}

object ResumeFixtures {
    const val FRAMES = 76 // chunks of 25, 25, 25 and 1

    /** Source files with a fixed modification time, so two processes see the same inputs. */
    fun sourceFolder(root: Path): Path {
        val folder = Files.createDirectories(root.resolve("photos"))
        for (i in 1..FRAMES) {
            val file = folder.resolve("$i.raw")
            if (!Files.exists(file)) Files.writeString(file, "raw $i")
            Files.setLastModifiedTime(file, FileTime.fromMillis(1_700_000_000_000L))
        }
        return folder
    }

    fun plan(source: Path, exposure: Double = 1.0) = ChunkPlan(
        (1..FRAMES).map { FrameJob(source.resolve("$it.raw"), it, mapOf("exposure" to SettingValue.Numeric(exposure * it / FRAMES))) },
        40, 30,
    )

    /** A fake engine that calls [beforeChunk] with the number of the batch (0, 1, ...) about to be rendered. */
    fun engines(version: String = "1.0", beforeChunk: suspend (Int) -> Unit = {}): (Path) -> RawEngine {
        var calls = 0
        return { dir ->
            val fake = FakeEngine(dir, detection = Detection.Installed(version, Path.of("fake-engine")))
            object : RawEngine by fake {
                override suspend fun renderFinals(jobs: List<FrameJob>, format: PhotoFormat): Flow<FrameResult> {
                    beforeChunk(calls++)
                    return fake.renderFinals(jobs, format)
                }
            }
        }
    }
}

/** Run in a second JVM by the kill test: renders and dies without cleaning up in the middle of a chunk. */
object ResumeCrashMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val (source, journal, output, crashAt) = args
        val engines = ResumeFixtures.engines { if (it == crashAt.toInt()) Runtime.getRuntime().halt(137) }
        runBlocking {
            FinalRender(engines, HashingEncoder())
                .render(ResumeFixtures.plan(Path.of(source)), FrameRate(24), Path.of(output), Path.of(journal))
                .collect { }
        }
    }
}

private operator fun <T> Array<T>.component4() = this[3]
