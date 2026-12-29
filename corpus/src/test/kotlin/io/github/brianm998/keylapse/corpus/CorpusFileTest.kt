package io.github.brianm998.keylapse.corpus

import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.Keyframe
import io.github.brianm998.keylapse.core.KeyframeLayer
import io.github.brianm998.keylapse.core.Keyframes
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.corpus.CorpusCase
import io.github.brianm998.keylapse.project.EngineRef
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class CorpusFileTest {
    private val exposure = ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))

    private fun layer(vararg frames: Int) =
        KeyframeLayer(listOf(Keyframes(exposure, frames.map { Keyframe(it, SettingValue.Numeric(it / 10.0)) })))

    private fun makeFrames(dir: Path, count: Int = 12, prefix: String = "IMG_"): List<Path> =
        (1..count).map { i ->
            dir.resolve("$prefix%04d.raw".format(i)).also { it.writeBytes(ByteArray(64) { b -> (i * 7 + b).toByte() }) }
        }

    private fun sequence(files: List<Path>, keyframes: KeyframeLayer = layer(1, 6, 12), cases: List<CorpusCase> = emptyList()) =
        CorpusSequence.create(
            "seq-24mp-01", 6000, 4000, FrameHashing.describe(files),
            listOf(EngineSettings(EngineRef("rawtherapee", "5.9"), keyframes = keyframes)), cases,
        )

    @Test
    fun sameFramesInAnotherFolderUnderOtherNamesGiveTheSameId() {
        val a = Files.createTempDirectory("corpus-a")
        val b = Files.createTempDirectory("corpus-b")
        val first = sequence(makeFrames(a))
        val second = sequence(makeFrames(b, prefix = "DSC_"))
        assertEquals(first.id, second.id)
    }

    @Test
    fun changedByteOrReorderChangesTheId() {
        val dir = Files.createTempDirectory("corpus-c")
        val files = makeFrames(dir)
        val base = sequence(files).id
        assertNotEquals(base, sequence(files.reversed()).id)
        files[3].writeBytes(ByteArray(64) { 1 })
        assertNotEquals(base, sequence(files).id)
    }

    @Test
    fun roundTripAndAtomicSave() {
        val dir = Files.createTempDirectory("corpus-d")
        val seq = sequence(makeFrames(dir), cases = listOf(CorpusCase(1, 6), CorpusCase(6, 12, active = false)))
        val file = dir.resolve("out/seq.json")
        CorpusFile.save(file, seq)
        val back = CorpusFile.load(file)
        assertEquals(seq.id, back.id)
        assertEquals(seq.cases, back.cases)
        assertEquals(CorpusFile.encode(seq), CorpusFile.encode(back))
        assertEquals(listOf("seq.json"), Files.list(file.parent).use { s -> s.map { it.fileName.toString() }.toList() })
    }

    @Test
    fun defaultCaseIsTheWholeSequence() {
        val dir = Files.createTempDirectory("corpus-e")
        assertEquals(listOf(CorpusCase(1, 12, true)), sequence(makeFrames(dir)).cases)
    }

    @Test
    fun missingEndKeypointsAreRefused() {
        val files = makeFrames(Files.createTempDirectory("corpus-f"))
        val first = assertFailsWith<CorpusFormatException> { sequence(files, layer(2, 12)) }
        assertTrue("first frame" in first.message!!)
        val last = assertFailsWith<CorpusFormatException> { sequence(files, layer(1, 6)) }
        assertTrue("last frame" in last.message!!)
    }

    @Test
    fun badCasesAreRefused() {
        val files = makeFrames(Files.createTempDirectory("corpus-g"))
        val reversed = assertFailsWith<CorpusFormatException> { sequence(files, cases = listOf(CorpusCase(12, 6))) }
        assertTrue("reversed" in reversed.message!!)
        val notKey = assertFailsWith<CorpusFormatException> { sequence(files, cases = listOf(CorpusCase(1, 7))) }
        assertTrue("not a keypoint" in notKey.message!!)
    }

    @Test
    fun newerMissingAndTamperedFilesAreRefused() {
        val seq = sequence(makeFrames(Files.createTempDirectory("corpus-h")))
        val text = CorpusFile.encode(seq)
        val newer = assertFailsWith<CorpusFormatException> { CorpusFile.decode(text.replace("\"formatVersion\": 1", "\"formatVersion\": 2")) }
        assertTrue("newer" in newer.message!!)
        val none = assertFailsWith<CorpusFormatException> { CorpusFile.decode(text.replace("\"formatVersion\": 1,", "")) }
        assertTrue("no format version" in none.message!!)
        val tampered = assertFailsWith<CorpusFormatException> { CorpusFile.decode(text.replace(seq.id, "0".repeat(64))) }
        assertTrue("does not match" in tampered.message!!)
        assertFailsWith<CorpusFormatException> { CorpusFile.decode("not json") }
    }

    @Test
    fun labelMustBeNeutral() {
        val files = makeFrames(Files.createTempDirectory("corpus-i"))
        assertFailsWith<CorpusFormatException> {
            CorpusSequence.create("beach-2024", 6000, 4000, FrameHashing.describe(files),
                listOf(EngineSettings(EngineRef("rawtherapee", "5.9"), keyframes = layer(1, 12))))
        }
    }
}
