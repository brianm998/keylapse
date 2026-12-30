package io.github.brianm998.keylapse.corpus.github

import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.Keyframe
import io.github.brianm998.keylapse.core.KeyframeLayer
import io.github.brianm998.keylapse.core.Keyframes
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.corpus.CorpusSequence
import io.github.brianm998.keylapse.corpus.EngineSettings
import io.github.brianm998.keylapse.corpus.FrameHashing
import io.github.brianm998.keylapse.project.EngineRef
import java.nio.file.Files
import java.nio.file.Path

/** A generated sequence: made-up bytes, never a real photo. */
class Generated(val sequence: CorpusSequence, val files: List<Path>) {
    companion object {
        /** Packs of at most this size give about 15 frames per pack with the generated names. */
        val SMALL_PLANNER get() = PackPlanner(maxPackBytes = 20_000, maxAssetsPerRelease = 4)

        fun sequence(dir: Path, count: Int, size: Int = 1000): Generated {
            Files.createDirectories(dir)
            val files = (1..count).map { i ->
                dir.resolve("IMG_%04d.raw".format(i)).also { f ->
                    Files.write(f, ByteArray(size + i % 7) { b -> (i * 31 + b * 7).toByte() })
                }
            }
            val exposure = ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
            val engines = listOf(
                EngineSettings(
                    EngineRef("rawtherapee", "5.9"),
                    keyframes = KeyframeLayer(listOf(Keyframes(exposure, listOf(1, count).map { Keyframe(it, SettingValue.Numeric(it / 10.0)) }))),
                ),
            )
            val seq = CorpusSequence.create("seq-24mp-01", 6000, 4000, FrameHashing.describe(files), engines)
            return Generated(seq, files)
        }

        fun tmp(): Path = Files.createTempDirectory("kl-gh").toRealPath()
    }
}
