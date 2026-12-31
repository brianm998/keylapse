package io.github.brianm998.keylapse.corpus

import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.Keyframe
import io.github.brianm998.keylapse.core.KeyframeLayer
import io.github.brianm998.keylapse.core.Keyframes
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.corpus.CorpusCase
import io.github.brianm998.keylapse.corpus.github.FakeGithub
import io.github.brianm998.keylapse.corpus.github.GithubCorpus
import io.github.brianm998.keylapse.corpus.github.PackPlanner
import io.github.brianm998.keylapse.platform.CloneMethod
import io.github.brianm998.keylapse.platform.DiskSpace
import io.github.brianm998.keylapse.platform.FileCloner
import io.github.brianm998.keylapse.project.EngineRef
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.writeBytes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Generated files only: no real photos, no raw engine, and GitHub is a loopback fake. */
class CorpusManagerTest {
    private val fake = FakeGithub()

    @AfterTest
    fun stop() = fake.stop()

    private val exposure = ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
    private val planner = PackPlanner(maxPackBytes = 20_000, maxAssetsPerRelease = 4)
    private val cloner = object : FileCloner {
        override fun clone(source: Path, target: Path): CloneMethod {
            Files.copy(source, target, StandardCopyOption.COPY_ATTRIBUTES)
            return CloneMethod.COPIED
        }
    }
    private val space = object : DiskSpace {
        override fun freeBytes(path: Path): Long? = null
    }

    private fun tmp(): Path = Files.createTempDirectory("kl-mgr").toRealPath()

    private fun store(root: Path) = CorpusStore(root, space, cloner, margin = 0)

    private fun remote() = GithubCorpus(fake.client(), "alice/keylapse-corpus", planner)

    private fun manager(root: Path, withRemote: Boolean = false) = CorpusManager(store(root), if (withRemote) remote() else null)

    private fun addSequence(root: Path, cases: List<CorpusCase>, seed: Int = 1): CorpusSequence {
        val src = tmp().resolve("src")
        Files.createDirectories(src)
        val files = (1..12).map { i ->
            src.resolve("IMG_%04d.raw".format(i)).also { it.writeBytes(ByteArray(2000) { b -> (seed * 13 + i * 7 + b).toByte() }) }
        }
        val engines = listOf(
            io.github.brianm998.keylapse.corpus.EngineSettings(
                EngineRef("rawtherapee", "5.9"),
                keyframes = KeyframeLayer(listOf(Keyframes(exposure, listOf(1, 6, 12).map { Keyframe(it, SettingValue.Numeric(it / 10.0)) }))),
            ),
        )
        return store(root).add(files, "seq-24mp-01", 6000, 4000, engines, cases).sequence
    }

    private fun names(dir: Path): List<String> =
        if (!Files.exists(dir)) emptyList() else Files.walk(dir).use { s -> s.filter { Files.isRegularFile(it) }.map { dir.relativize(it).joinToString("/") }.sorted().toList() }

    private val two = listOf(CorpusCase(1, 6), CorpusCase(6, 12))

    @Test
    fun anInactiveCaseIsSkippedByRunnableAndCanBeActivatedAgain() {
        val root = tmp().resolve("corpus")
        val seq = addSequence(root, two)
        val m = manager(root)
        assertEquals(2, m.runnable().size)
        assertEquals(1, m.setActive(seq.id.take(8), 1, 6, false))
        assertEquals(listOf(CorpusCase(6, 12)), m.runnable().map { it.second })
        // stored, but never run
        assertEquals(listOf(false, true), store(root).open(seq.id)!!.cases.map { it.active })
        assertEquals(1, m.setActive("seq-24mp-01", 1, 6, true))
        assertEquals(2, m.runnable().size)
        assertEquals(2, m.setActive(seq.id, null, null, false))
        assertTrue(m.runnable().isEmpty())
        assertEquals(2, m.setActive(seq.id, null, null, true))
        assertEquals(2, m.runnable().size)
    }

    @Test
    fun addCaseValidatesKeypointsAndRefusesDuplicates() {
        val root = tmp().resolve("corpus")
        val seq = addSequence(root, listOf(CorpusCase(1, 6)))
        val m = manager(root)
        m.addCase(seq.id, 6, 12)
        assertEquals(2, store(root).open(seq.id)!!.cases.size)
        assertFailsWith<CorpusRefused> { m.addCase(seq.id, 6, 12) }
        assertFailsWith<CorpusRefused> { m.addCase(seq.id, 2, 12) } // 2 is not a keypoint
        assertFailsWith<CorpusRefused> { m.setActive(seq.id, 2, 3, false) }
        assertFailsWith<CorpusRefused> { m.addCase("zzzz", 1, 6) }
    }

    @Test
    fun removingOneOfTwoCasesKeepsThePhotosAndTheLastOneDeletesThem() {
        val root = tmp().resolve("corpus")
        val seq = addSequence(root, two)
        val m = manager(root)
        val first = m.planRemoval(seq.id, 1 to 6, includeLocal = true, includeGithub = false)
        assertFalse(first.local!!.dropsSequence)
        m.remove(first)
        assertEquals(listOf(CorpusCase(6, 12)), store(root).open(seq.id)!!.cases)
        assertEquals(12, names(root.resolve(seq.id).resolve("frames")).size)

        val last = m.planRemoval(seq.id, 6 to 12, includeLocal = true, includeGithub = false)
        assertTrue(last.local!!.dropsSequence)
        assertEquals(13, last.local!!.items.size) // 12 frames and the manifest
        assertEquals(12, names(root.resolve(seq.id).resolve("frames")).size) // planning deleted nothing
        m.remove(last)
        assertFalse(Files.exists(root.resolve(seq.id)))
    }

    @Test
    fun aPlanThatIsNotCarriedOutChangesNothing() {
        val root = tmp().resolve("corpus")
        val seq = addSequence(root, two)
        val before = names(root)
        val manifest = Files.readString(root.resolve(seq.id).resolve("sequence.json"))
        manager(root).planRemoval(seq.id, null, includeLocal = true, includeGithub = false) // shown, then refused: never passed to remove
        assertEquals(before, names(root))
        assertEquals(manifest, Files.readString(root.resolve(seq.id).resolve("sequence.json")))
    }

    @Test
    fun anUnknownFileIsNeverDeletedAndAnInterruptedRemovalCanBeFinished() {
        val root = tmp().resolve("corpus")
        val seq = addSequence(root, two)
        val dir = root.resolve(seq.id)
        val stranger = dir.resolve("frames").resolve("notes.txt").also { it.writeBytes(byteArrayOf(1, 2, 3)) }
        val other = dir.resolve("mine.txt").also { it.writeBytes(byteArrayOf(4)) }
        val outside = root.resolve("README-mine.txt").also { it.writeBytes(byteArrayOf(5)) }
        val m = manager(root)
        val plan = m.planRemoval(seq.id, null, includeLocal = true, includeGithub = false)
        assertEquals(setOf("${seq.id}/frames/notes.txt", "${seq.id}/mine.txt"), plan.local!!.keptUnknown.toSet())
        // interrupted: some frames and then nothing more
        val frames = store(root).frameFiles(seq)
        frames.take(5).forEach { Files.delete(it) }
        val resumed = m.planRemoval(seq.id, null, includeLocal = true, includeGithub = false)
        assertEquals(8, resumed.local!!.items.size) // 7 frames left and the manifest
        m.remove(resumed)
        assertTrue(Files.exists(stranger) && Files.exists(other) && Files.exists(outside))
        assertEquals(listOf("frames/notes.txt", "mine.txt"), names(dir))
        // run again: nothing else goes
        m.remove(m.planRemoval(seq.id, null, includeLocal = true, includeGithub = false))
        assertEquals(listOf("frames/notes.txt", "mine.txt"), names(dir))
    }

    @Test
    fun aRemovalStoppedAfterTheManifestWentLeavesOnlyEmptyFoldersWhichAreCleaned() {
        val root = tmp().resolve("corpus")
        val seq = addSequence(root, two)
        val dir = root.resolve(seq.id)
        store(root).frameFiles(seq).forEach { Files.delete(it) }
        Files.delete(dir.resolve("sequence.json"))
        val m = manager(root)
        m.remove(m.planRemoval(seq.id, null, includeLocal = true, includeGithub = false))
        assertFalse(Files.exists(dir))
    }

    @Test
    fun removeOnGithubDeletesThePacksAndTheCatalogueButNotTheLocalCopy() {
        val root = tmp().resolve("corpus")
        val seq = addSequence(root, two)
        val m = manager(root, withRemote = true)
        remote().upload(seq, store(root).frameFiles(seq), tmp(), null)
        assertTrue(fake.releases.values.sumOf { it.assets.size } >= 2)
        val plan = m.planRemoval(seq.id, null, includeLocal = false, includeGithub = true)
        assertNull(plan.local)
        assertTrue(plan.github!!.items.any { it.startsWith("pack ") })
        assertTrue(fake.files.isNotEmpty())
        m.remove(plan)
        assertTrue(fake.files.isEmpty())
        assertEquals(0, fake.releases.values.sumOf { it.assets.size })
        assertEquals(12, names(root.resolve(seq.id).resolve("frames")).size)
        assertTrue(m.overview().rows.single().stored == Stored.LOCAL)
    }

    @Test
    fun anInterruptedGithubRemovalIsFinishedByRunningItAgain() {
        val root = tmp().resolve("corpus")
        val seq = addSequence(root, two)
        remote().upload(seq, store(root).frameFiles(seq), tmp(), null)
        // the manifest went, the packs and packs.json did not
        fake.files.remove("sequences/${seq.id}/sequence.json")
        val m = manager(root, withRemote = true)
        assertEquals(Stored.BOTH, m.overview().rows.single().stored)
        m.remove(m.planRemoval(seq.id, null, includeLocal = false, includeGithub = true))
        assertTrue(fake.files.isEmpty())
        assertEquals(0, fake.releases.values.sumOf { it.assets.size })
    }

    @Test
    fun removingACaseOnGithubOnlyEditsTheManifest() {
        val root = tmp().resolve("corpus")
        val seq = addSequence(root, two)
        remote().upload(seq, store(root).frameFiles(seq), tmp(), null)
        val assets = fake.releases.values.sumOf { it.assets.size }
        val m = manager(root, withRemote = true)
        m.remove(m.planRemoval(seq.id, 1 to 6, includeLocal = false, includeGithub = true))
        assertEquals(assets, fake.releases.values.sumOf { it.assets.size })
        assertEquals(listOf(CorpusCase(6, 12)), remote().remoteManifest(seq.id)!!.cases)
        assertEquals(2, store(root).open(seq.id)!!.cases.size)
    }

    @Test
    fun listShowsWhereEachSequenceIsStored() {
        val a = tmp().resolve("a")
        val seq = addSequence(a, two)
        val m = manager(a, withRemote = true)
        assertEquals(Stored.LOCAL, m.overview().rows.single().stored)
        remote().upload(seq, store(a).frameFiles(seq), tmp(), null)
        val row = m.overview().rows.single()
        assertEquals(Stored.BOTH, row.stored)
        assertEquals(12, row.frames)
        assertEquals(listOf("rawtherapee 5.9"), row.engines)
        val other = manager(tmp().resolve("b"), withRemote = true).overview().rows.single()
        assertEquals(Stored.GITHUB, other.stored)
        assertNotNull(other.label)
        assertNotNull(manager(a, withRemote = false).overview().githubNote)
    }

    @Test
    fun syncSendsReceivesAndReportsAConflictWithoutGuessing() {
        val a = tmp().resolve("a")
        val b = tmp().resolve("b")
        val seq = addSequence(a, listOf(CorpusCase(1, 6)))
        val ma = manager(a, true)
        val mb = manager(b, true)
        val first = ma.sync()
        assertEquals(1, first.sent)
        val second = mb.sync()
        assertEquals(1, second.received)
        assertEquals(12, names(b.resolve(seq.id).resolve("frames")).size)
        assertNotNull(store(b).open(seq.id))

        // a changes the cases, b has not: it goes to GitHub, then to b
        ma.addCase(seq.id, 6, 12)
        assertEquals(1, ma.sync().sent)
        assertEquals(1, mb.sync().received)
        assertEquals(2, store(b).open(seq.id)!!.cases.size)

        // both change: a conflict, nothing written on either side
        ma.setActive(seq.id, 1, 6, false)
        mb.setActive(seq.id, 6, 12, false)
        assertEquals(1, ma.sync().sent)
        val conflict = mb.sync()
        assertEquals(1, conflict.conflicts)
        assertEquals(0, conflict.sent + conflict.received)
        assertEquals(listOf(true, false), store(b).open(seq.id)!!.cases.map { it.active })
        assertEquals(listOf(false, true), remote().remoteManifest(seq.id)!!.cases.map { it.active })
    }

    @Test
    fun aCaseAddedAfterTheAppsUploadIsSentAndIsNoConflict() {
        val root = tmp().resolve("a")
        val seq = addSequence(root, emptyList())
        // What Export Test Data does: upload, then record it. No corpus sync has run yet.
        remote().upload(seq, store(root).frameFiles(seq), tmp(), null)
        store(root).markSynced(seq)
        val m = manager(root, true)
        m.addCase(seq.id, 1, 6)
        val report = m.sync()
        assertEquals(0, report.conflicts, report.lines.toString())
        assertEquals(1, report.sent)
        assertEquals(listOf(1 to 12, 1 to 6), remote().remoteManifest(seq.id)!!.cases.map { it.start to it.end })
    }

    @Test
    fun fetchDownloadsOnlyWhatIsMissing() {
        val a = tmp().resolve("a")
        val b = tmp().resolve("b")
        val seq = addSequence(a, two)
        remote().upload(seq, store(a).frameFiles(seq), tmp(), null)
        val mb = manager(b, true)
        val report = mb.fetch(seq.id, 1, 6)
        assertTrue(report.framesFetched >= 6)
        val have = names(b.resolve(seq.id).resolve("frames"))
        assertTrue(have.containsAll((1..6).map { "IMG_%04d.raw".format(it) }))
        val all = mb.fetch(null, null, null)
        assertEquals(12, names(b.resolve(seq.id).resolve("frames")).size)
        assertTrue(all.framesFetched >= 6)
        val none = mb.fetch(null, null, null)
        assertEquals(0, none.framesFetched)
        assertEquals(1, store(b).list().usable.size)
    }
}
