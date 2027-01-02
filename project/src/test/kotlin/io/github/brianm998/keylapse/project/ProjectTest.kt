package io.github.brianm998.keylapse.project

import io.github.brianm998.keylapse.core.BaseLayer
import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.DeflickerLayer
import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.Keyframe
import io.github.brianm998.keylapse.core.KeyframeLayer
import io.github.brianm998.keylapse.core.Keyframes
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.SettingsLayers
import io.github.brianm998.keylapse.core.resolveAll
import io.github.brianm998.keylapse.core.deflicker.Area
import io.github.brianm998.keylapse.core.deflicker.DeflickerAnalysis
import io.github.brianm998.keylapse.core.deflicker.FlickerSummary
import io.github.brianm998.keylapse.core.deflicker.FrameJump
import io.github.brianm998.keylapse.core.deflicker.RegionFlicker
import io.github.brianm998.keylapse.core.deflicker.DeflickerState
import io.github.brianm998.keylapse.core.deflicker.Smoothing
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProjectTest {
    private val exposure = ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
    private val wb = ControlKey("wb", InterpolationKind.MIRED, SettingValue.Numeric(5500.0))
    private val profile = ControlKey("profile", InterpolationKind.HOLD, SettingValue.Text("a"))

    private fun layer(vararg frames: Pair<Int, Double>) = KeyframeLayer(
        listOf(Keyframes(exposure, frames.map { Keyframe(it.first, SettingValue.Numeric(it.second)) })),
    )

    private fun sample() = Project(
        sourceFolder = "/photos/seq",
        frames = listOf(FrameRecord("a.ARW", 10, 1000), FrameRecord("b.ARW", 20, 2000)),
        engine = EngineRef("rawtherapee", "5.10"),
        engines = mapOf(
            "rawtherapee" to EngineRecord(
                version = "5.10",
                base = BaseLayer(mapOf("exposure" to SettingValue.Numeric(0.5), "profile" to SettingValue.Text("x"))),
                keyframes = KeyframeLayer(
                    listOf(
                        Keyframes(exposure, listOf(Keyframe(1, SettingValue.Numeric(0.0)), Keyframe(2, SettingValue.Numeric(1.0)))),
                        Keyframes(wb, listOf(Keyframe(1, SettingValue.Numeric(4000.0)))),
                        Keyframes(profile, listOf(Keyframe(2, SettingValue.Text("b")))),
                    ),
                ),
                deflicker = DeflickerLayer(mapOf(2 to -0.25)),
            ),
        )
    )

    private val analysis = DeflickerAnalysis(mapOf(1 to -2.5, 2 to -2.3), Smoothing.Fixed(9), Area(1, 2, 8, 9), DeflickerState.CONVERGED)

    /** [sample] plus a second, set-up engine with its own version, base, keyframes and deflicker result. */
    private fun twoEngines(): Project = sample().let {
        it.copy(
            engines = it.engines + ("adobe" to EngineRecord(
                version = "16.1",
                base = BaseLayer(mapOf("exposure" to SettingValue.Numeric(-1.0))),
                keyframes = layer(3 to 0.7),
                deflicker = DeflickerLayer(mapOf(1 to 0.9, 2 to 0.8)),
                analysis = analysis.copy(smoothing = Smoothing.Fixed(5)),
            )),
        ).withAnalysis(analysis)
    }

    /** The JSON of [p] as schema version 4 wrote it: shared base, deflicker and analysis, keyframes per engine. */
    private fun asV4(p: Project, version: Int = 4): JsonObject {
        val json = ProjectFile.json.parseToJsonElement(ProjectFile.encode(p)).jsonObject
        val engines = json.getValue("engines").jsonObject
        val active = engines.getValue(p.engine.id).jsonObject
        val layers = JsonObject(
            mapOf(
                "base" to (active["base"] ?: JsonObject(emptyMap())),
                "keyframes" to JsonObject(engines.mapValues { it.value.jsonObject["keyframes"] ?: JsonArray(emptyList()) }),
                "deflicker" to (active["deflicker"] ?: JsonObject(emptyMap())),
            ),
        )
        return JsonObject(
            json.filterKeys { it != "engines" } + mapOf(
                "schemaVersion" to JsonPrimitive(version), "layers" to layers,
                "analysis" to (active["analysis"] ?: JsonNull),
            ),
        )
    }

    private fun tmp(): Path = Files.createTempDirectory("keylapse-project-test")

    @Test
    fun engineLockNoticesAChangedVersionOrEngine() {
        val project = sample()
        val locked = project.engine
        assertEquals(EngineLockStatus.Same, project.checkEngine(locked))
        val newer = EngineRef(locked.id, locked.version + ".1")
        val changed = project.checkEngine(newer)
        assertTrue(changed is EngineLockStatus.VersionChanged)
        assertTrue("every frame again" in changed.warning, changed.warning)
        assertTrue(project.checkEngine(EngineRef("other", "1")) is EngineLockStatus.OtherEngine)
        assertEquals(newer, project.relockedTo(newer).engine)
        assertEquals(EngineLockStatus.Same, project.relockedTo(newer).checkEngine(newer))
    }

    @Test
    fun roundTripKeepsEverything() {
        val p = sample()
        val back = ProjectFile.decode(ProjectFile.encode(p))
        assertEquals(p.sourceFolder, back.sourceFolder)
        assertEquals(p.frames, back.frames)
        assertEquals(p.engine, back.engine)
        assertEquals(p.engines, back.engines)
        assertEquals(p.base.values, back.base.values)
        assertEquals(p.deflicker.offsets, back.deflicker.offsets)
        assertEquals(p.preview, back.preview)
        assertEquals(p.export, back.export)
        val kf = back.keyframes.byControl
        assertEquals(setOf("exposure", "wb", "profile"), kf.keys)
        assertEquals(listOf(1, 2), kf.getValue("exposure").frames.map { it.frame })
        assertEquals(SettingValue.Text("b"), kf.getValue("profile").frames.single().value)
        assertEquals(InterpolationKind.MIRED, kf.getValue("wb").control.kind)
    }

    @Test
    fun deflickerAnalysisSurvivesSaveAndBecomesStaleAfterEditing() {
        val saved = ProjectFile.decode(ProjectFile.encode(sample().withAnalysis(analysis)))
        assertEquals(analysis, saved.analysis)
        val json = asV4(saved)
        val oldFields = json.getValue("analysis").jsonObject.filterKeys { it in setOf("target", "window", "area", "state") }
        val legacy = JsonObject(json + mapOf("schemaVersion" to JsonPrimitive(3), "analysis" to JsonObject(oldFields)))
        assertEquals(analysis, ProjectFile.decode(legacy.toString()).analysis)
        val edited = saved.withKeyframes(layer(1 to 0.2))
        assertEquals(analysis.copy(state = DeflickerState.STALE), edited.analysis)
        assertEquals(saved.deflicker.offsets, edited.deflicker.offsets)
    }

    @Test
    fun flickerSummarySurvivesSaveAndAnalysisWithoutOneStillOpens() {
        val summary = FlickerSummary(0.35, 0.008, RegionFlicker("cell row 1 column 2", 0.12), RegionFlicker("cell row 1 column 2", 0.09), 2, 0.05,
            listOf(FrameJump(7, 0.2), FrameJump(3, 0.06)))
        val withSummary = analysis.copy(flicker = summary)
        val saved = ProjectFile.decode(ProjectFile.encode(sample().withAnalysis(withSummary)))
        assertEquals(summary, saved.analysis?.flicker)
        assertEquals(summary, saved.withKeyframes(layer(1 to 0.2)).analysis?.flicker)
        val plain = ProjectFile.encode(sample().withAnalysis(analysis)).replace(Regex(",\\s*\"flicker\": null"), "")
        assertNull(ProjectFile.decode(plain).analysis?.flicker)
    }

    @Test
    fun versionTwoKeepsOffsetsWithoutClaimingTheyAreCurrent() {
        val v2 = JsonObject(asV4(sample(), 2).filterKeys { it != "analysis" })
        val migrated = ProjectFile.decode(v2.toString())
        assertEquals(sample().deflicker.offsets, migrated.deflicker.offsets)
        assertEquals(DeflickerState.STALE, migrated.analysis?.state)
    }

    @Test
    fun switchingEngineKeepsOldKeyframes() {
        val p = sample().withEngine(EngineRef("other", "1.0"))
        assertTrue(p.keyframes.byControl.isEmpty())
        val edited = p.withKeyframes(layer(1 to 2.0))
        val back = ProjectFile.decode(ProjectFile.encode(edited))
        assertEquals(setOf("rawtherapee", "other"), back.keyframesByEngine.keys)
        assertEquals(3, back.keyframesByEngine.getValue("rawtherapee").byControl.size)
        assertEquals(1, back.keyframes.byControl.size)
    }

    @Test
    fun autoSmoothingIsSavedAndAnOlderFixedWindowKeepsItsResult() {
        val auto = sample().withAnalysis(analysis.copy(smoothing = Smoothing.Auto))
        assertEquals(auto, ProjectFile.decode(ProjectFile.encode(auto)))
        assertEquals(Smoothing.Auto, ProjectFile.decode(ProjectFile.encode(auto)).analysis?.smoothing)
        // A version 7 file always has a window: it stays fixed, and the result and offsets are not marked stale.
        val fixed = sample().withAnalysis(analysis)
        val v7 = ProjectFile.encode(fixed).replace("\"schemaVersion\": 9", "\"schemaVersion\": 7")
        val old = ProjectFile.decode(v7)
        assertEquals(fixed, old)
        assertEquals(Smoothing.Fixed(9), old.analysis?.smoothing)
        assertEquals(DeflickerState.CONVERGED, old.analysis?.state)
        assertEquals(fixed.deflicker.offsets, old.deflicker.offsets)
    }

    @Test
    fun saveAndLoadKeepsTwoEnginesApart() {
        val p = twoEngines()
        val back = ProjectFile.decode(ProjectFile.encode(p))
        assertEquals(p, back)
        assertEquals("5.10", back.engine.version)
        assertEquals("16.1", back.engineRef("adobe").version)
        val adobe = back.withEngine(back.engineRef("adobe"))
        assertEquals(EngineRef("adobe", "16.1"), adobe.engine)
        assertEquals(SettingValue.Numeric(-1.0), adobe.base.values["exposure"])
        assertEquals(mapOf(1 to 0.9, 2 to 0.8), adobe.deflicker.offsets)
        assertEquals(Smoothing.Fixed(5), adobe.analysis?.smoothing)
        assertEquals(listOf(3), adobe.keyframes.byControl.getValue("exposure").frames.map { it.frame })
        assertEquals(mapOf(2 to -0.25), back.deflicker.offsets)
    }

    @Test
    fun everyOlderVersionLoadsWithNothingLost() {
        val p = twoEngines()
        for (v in 2..4) {
            val old = ProjectFile.decode(asV4(p, v).toString())
            // Everything of the active engine, and the other engine's keyframes; the rest of that one is default.
            val rt = old.recordOf("rawtherapee")
            assertEquals(p.recordOf("rawtherapee").keyframes, rt.keyframes, "v$v")
            assertEquals(p.base, old.base, "v$v")
            assertEquals(p.deflicker, old.deflicker, "v$v")
            assertEquals("5.10", old.engine.version)
            val other = old.recordOf("adobe")
            assertEquals(p.recordOf("adobe").keyframes, other.keyframes, "v$v")
            assertEquals(EngineRecord(keyframes = other.keyframes), other, "v$v")
            if (v == 4) assertEquals(analysis, old.analysis)
        }
    }

    @Test
    fun editingOneEngineLeavesTheOtherRecordEqual() {
        val p = twoEngines()
        val before = p.recordOf("adobe")
        val edited = p.withKeyframes(layer(1 to 0.4)).withBase(BaseLayer(mapOf("exposure" to SettingValue.Numeric(2.0))))
            .withDeflicker(DeflickerLayer(mapOf(1 to 1.0)), null)
        assertEquals(before, edited.recordOf("adobe"))
        val other = p.withEngine(p.engineRef("adobe")).withKeyframes(layer(9 to 0.1))
        assertEquals(p.recordOf("rawtherapee"), other.recordOf("rawtherapee"))
        assertEquals(analysis, other.recordOf("rawtherapee").analysis)
    }

    private fun resolved(p: Project) =
        resolveAll(SettingsLayers(p.base, p.keyframes, deflicker = p.deflicker), 2, listOf(exposure, wb, profile))

    @Test
    fun oneEnginesDeflickerNeverReachesAnotherEnginesResolvedSettings() {
        // Only rawtherapee has offsets; adobe (set up, no deflicker) must resolve without them.
        val p = sample().copy(engines = sample().engines + ("adobe" to EngineRecord(version = "16.1", keyframes = layer(1 to 0.0, 2 to 1.0))))
        val adobe = p.withEngine(p.engineRef("adobe"))
        assertEquals(listOf(0.0, 1.0), resolved(adobe).map { (it.values.getValue("exposure") as SettingValue.Numeric).value })
        assertEquals(resolved(adobe), resolved(p.viewedThrough("adobe")!!))
        // Back on rawtherapee its own offset applies again, on frame 2 only.
        val back = adobe.withEngine(p.engine)
        assertEquals(listOf(0.0, 0.75), resolved(back).map { (it.values.getValue("exposure") as SettingValue.Numeric).value })
    }

    @Test
    fun aSingleEngineProjectResolvesAsTheSharedLayersDid() {
        val p = sample()
        val r = p.recordOf("rawtherapee")
        val expected = resolveAll(SettingsLayers(r.base, r.keyframes, deflicker = r.deflicker), 2, listOf(exposure, wb, profile))
        assertEquals(expected, resolved(p))
        assertEquals(expected, resolved(ProjectFile.decode(asV4(p).toString())))
    }

    @Test
    fun switchingBackBringsBackTheDeflickerResultNotStale() {
        val p = twoEngines()
        val there = p.withEngine(p.engineRef("adobe"))
        assertEquals(DeflickerState.CONVERGED, there.analysis?.state)
        val back = there.withEngine(EngineRef("rawtherapee", "5.10"))
        assertEquals(p.deflicker, back.deflicker)
        assertEquals(analysis, back.analysis)
    }

    @Test
    fun anotherEnginesVersionChangeIsNoticedAndAnUnknownOneTakesTheInstalled() {
        val p = twoEngines()
        val newer = EngineRef("adobe", "17.0")
        val there = p.withEngine(newer)
        assertEquals(EngineRef("adobe", "16.1"), there.engine)
        val status = there.checkEngine(newer)
        assertTrue(status is EngineLockStatus.VersionChanged)
        assertEquals(newer, there.relockedTo(newer).engine)
        val unknown = p.copy(engines = p.engines + ("adobe" to p.recordOf("adobe").copy(version = null)))
        assertEquals(newer, unknown.withEngine(newer).engine)
        assertEquals(EngineLockStatus.Same, unknown.withEngine(newer).checkEngine(newer))
    }

    @Test
    fun setUpEnginesAndViewsThroughAnotherEngine() {
        val p = twoEngines()
        assertEquals(listOf("rawtherapee", "adobe"), p.setUpEngines.map { it.id })
        val view = p.viewedThrough("adobe")!!
        assertEquals(p.recordOf("adobe").deflicker, view.deflicker)
        assertEquals("rawtherapee", p.engine.id)
        assertEquals(null, p.viewedThrough("capture-one"))
    }

    @Test
    fun failedSaveLeavesOldFileIntact() {
        val file = tmp().resolve("p.keylapse.json")
        ProjectFile.save(file, sample())
        val before = Files.readString(file)
        assertFailsWith<IllegalStateException> {
            ProjectFile.save(file, sample().copy(sourceFolder = "/other")) { throw IllegalStateException("disk gone") }
        }
        assertEquals(before, Files.readString(file))
        Files.list(file.parent).use { assertEquals(listOf(file.fileName.toString()), it.map { p -> p.fileName.toString() }.toList()) }
        assertEquals("/photos/seq", ProjectFile.load(file).sourceFolder)
    }

    @Test
    fun saveReplacesFile() {
        val file = tmp().resolve("p.json")
        ProjectFile.save(file, sample())
        ProjectFile.save(file, sample().copy(sourceFolder = "/other"))
        assertEquals("/other", ProjectFile.load(file).sourceFolder)
    }

    @Test
    fun newerSchemaIsRefused() {
        val newer = ProjectFile.encode(sample()).replace("\"schemaVersion\": 9", "\"schemaVersion\": 99")
        val e = assertFailsWith<ProjectFormatException> { ProjectFile.decode(newer) }
        assertTrue("newer Keylapse" in e.message!! && "99" in e.message!!)
    }

    @Test
    fun exportPhotoFormatIsRememberedAndOlderFilesHaveNone() {
        assertNull(ProjectFile.decode(ProjectFile.encode(sample())).exportPhotoFormat)
        val chosen = sample().copy(exportPhotoFormat = "JPEG")
        assertEquals("JPEG", ProjectFile.decode(ProjectFile.encode(chosen)).exportPhotoFormat)
        // A version 5 file, as saved before the choice existed, opens with the default and is otherwise unchanged.
        val v5 = ProjectFile.encode(sample()).replace("\"schemaVersion\": 9", "\"schemaVersion\": 5")
            .replace(Regex(",\\s*\"exportPhotoFormat\": null"), "")
        assertEquals(sample(), ProjectFile.decode(v5))
    }

    @Test
    fun theProgramForTheFinalsIsRememberedAndOlderFilesHaveNone() {
        val chosen = sample().copy(exportFinals = "lightroom")
        assertEquals("lightroom", ProjectFile.decode(ProjectFile.encode(chosen)).exportFinals)
        // A version 8 file, as saved before the choice existed.
        val v8 = ProjectFile.encode(sample()).replace("\"schemaVersion\": 9", "\"schemaVersion\": 8")
            .replace(Regex(",\\s*\"exportFinals\": null"), "")
        assertTrue("exportFinals" !in v8)
        assertEquals(sample(), ProjectFile.decode(v8))
    }

    @Test
    fun unreviewedFramesAreSavedPerEngineAndOlderFilesHaveNone() {
        val p = twoEngines().let {
            it.copy(engines = it.engines + ("adobe" to it.recordOf("adobe").copy(unreviewed = setOf(3, 1))))
        }
        val back = ProjectFile.decode(ProjectFile.encode(p))
        assertEquals(p, back)
        assertEquals(setOf(1, 3), back.unreviewedOf("adobe"))
        assertEquals(emptySet(), back.unreviewedOf("rawtherapee"))
        // A version 6 file has no marks at all.
        val v6 = ProjectFile.encode(sample()).replace("\"schemaVersion\": 9", "\"schemaVersion\": 6")
            .replace(Regex(",\\s*\"unreviewed\": \\[\\s*\\]"), "")
        assertTrue("unreviewed" !in v6)
        assertEquals(sample(), ProjectFile.decode(v6))
    }

    @Test
    fun garbageIsRefusedWithMessage() {
        assertFailsWith<ProjectFormatException> { ProjectFile.decode("not json") }
        assertFailsWith<ProjectFormatException> { ProjectFile.decode("{}") }
    }

    @Test
    fun version1SampleMigrates() {
        val v1 = """
            {
              "schemaVersion": 1,
              "sourceFolder": "/photos/old",
              "frames": [{"name": "a.ARW", "size": 5, "modifiedMillis": 7}],
              "engineId": "rawtherapee",
              "engineVersion": "5.9",
              "base": {"exposure": {"number": 0.25}},
              "keyframes": [
                {"control": {"id": "exposure", "kind": "LINEAR", "default": {"number": 0.0}},
                 "points": [{"frame": 1, "value": {"number": 1.5}}]}
              ],
              "deflicker": {"1": 0.1},
              "preview": {"width": 1280, "height": 720, "jpegQuality": 80},
              "export": {"fps": 30, "codec": "h264", "bitDepth": 16}
            }
        """.trimIndent()
        val p = ProjectFile.decode(v1)
        assertEquals(EngineRef("rawtherapee", "5.9"), p.engine)
        assertEquals(listOf(FrameRecord("a.ARW", 5, 7)), p.frames)
        assertEquals(SettingValue.Numeric(0.25), p.base.values["exposure"])
        assertEquals(SettingValue.Numeric(1.5), p.keyframes.byControl.getValue("exposure").frames.single().value)
        assertEquals(mapOf(1 to 0.1), p.deflicker.offsets)
        assertEquals(PreviewSettings(1280, 720, 80), p.preview)
        assertEquals(30, p.export.fps)
        assertTrue("\"schemaVersion\": 9" in ProjectFile.encode(p))
    }

    @Test
    fun workingFolderHasAreas() {
        val source = tmp()
        val wf = WorkingFolder.create(tmp(), "proj", source)
        for (d in listOf(wf.settings, wf.previews, wf.proxies, wf.finals, wf.segments, wf.logs)) assertTrue(Files.isDirectory(d))
        assertEquals(6, listOf(wf.settings, wf.previews, wf.proxies, wf.finals, wf.segments, wf.logs).toSet().size)
    }

    @Test
    fun workingFolderInsideSourceIsRefusedAndNothingCreated() {
        val source = tmp()
        assertFailsWith<WorkingFolderException> { WorkingFolder.create(source.resolve("cache"), "proj", source) }
        assertFailsWith<WorkingFolderException> { WorkingFolder.create(source, "proj", source) }
        Files.list(source).use { assertEquals(0, it.count()) }
    }

    @Test
    fun workingFolderThroughSymlinkIsRefused() {
        val source = tmp()
        val elsewhere = tmp()
        val link = elsewhere.resolve("link")
        try {
            Files.createSymbolicLink(link, source)
        } catch (e: Exception) {
            return // symbolic links not permitted on this machine
        }
        assertFailsWith<WorkingFolderException> { WorkingFolder.create(link, "proj", source) }
        // the working folder name itself is a link into the source
        Files.createSymbolicLink(elsewhere.resolve("proj"), source)
        assertFailsWith<WorkingFolderException> { WorkingFolder.create(elsewhere, "proj", source) }
        Files.list(source).use { assertEquals(0, it.count()) }
    }

    @Test
    fun diffListsMissingChangedAndNew() {
        val dir = tmp()
        fun write(name: String, text: String, mtime: Long) {
            val f = dir.resolve(name)
            Files.writeString(f, text)
            Files.setLastModifiedTime(f, FileTime.fromMillis(mtime))
        }
        write("same.ARW", "aaaa", 1000)
        write("changed.ARW", "bbbbbb", 3000)
        write("new.ARW", "c", 4000)
        val p = sample().copy(
            frames = listOf(
                FrameRecord("same.ARW", 4, 1000),
                FrameRecord("changed.ARW", 5, 2000),
                FrameRecord("gone.ARW", 9, 9),
            ),
        )
        val diff = FrameDiff.compare(p, dir)
        assertEquals(listOf("gone.ARW"), diff.missing.map { it.name })
        assertEquals(listOf(FrameRecord("changed.ARW", 6, 3000)), diff.changed)
        assertEquals(listOf("new.ARW"), diff.added.map { it.name })
        assertTrue(FrameDiff.compare(listOf(FrameRecord("x", 1, 1)), listOf(FrameRecord("x", 1, 1))).isClean)
    }
}
