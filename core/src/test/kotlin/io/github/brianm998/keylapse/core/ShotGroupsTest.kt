package io.github.brianm998.keylapse.core

import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ShotGroupsTest {
    private val t0 = LocalDateTime.of(2024, 5, 1, 20, 0, 0)
    private var next = 0
    private fun p(secs: Long?, camera: String? = "A") =
        ShotPhoto(next, secs?.let { t0.plusSeconds(it) }, camera, "P%05d".format(next++))

    private fun run(start: Long, count: Int, step: Long, camera: String? = "A") = List(count) { p(start + it * step, camera) }

    @Test fun twoSequencesAnHourApartAreSplit() {
        val g = ShotGroups.group(run(0, 20, 5) + run(3600 + 100, 20, 5))
        assertEquals(listOf(20, 20), g.map { it.photos.size })
    }

    @Test fun aConstantFifteenMinuteIntervalIsNotSplit() {
        assertEquals(1, ShotGroups.group(run(0, 30, 900)).size)
    }

    @Test fun interleavedCamerasBecomeSeparateGroups() {
        val photos = (0 until 10).flatMap { listOf(p(it * 5L, "A"), p(it * 5L + 1, "B")) }
        val g = ShotGroups.group(photos)
        assertEquals(2, g.size)
        assertTrue(g.all { gr -> gr.photos.all { it.camera == gr.camera } })
    }

    @Test fun edgeCases() {
        assertEquals(emptyList(), ShotGroups.group(emptyList()))
        assertEquals(1, ShotGroups.group(listOf(p(0))).size)
        val equal = ShotGroups.group(listOf(p(5), p(5), p(5)))
        assertEquals(listOf(3), equal.map { it.photos.size })
        assertEquals(equal.single().photos.map { it.path }.sorted(), equal.single().photos.map { it.path })
        val mixed = ShotGroups.group(listOf(p(null), p(0), p(5), p(null, null)))
        assertEquals(listOf(2, 2), mixed.map { it.photos.size })
        assertEquals(null, mixed.last().start)
    }

    @Test fun aChosenGapOverridesTheDefaultAndEveryPhotoIsInOneGroup() {
        val photos = run(0, 10, 60) + run(5000, 10, 60) + listOf(p(null))
        assertEquals(2, ShotGroups.group(photos, 1800).size - 1)
        assertEquals(20, ShotGroups.group(photos, 30).size - 1)
        val ids = ShotGroups.group(photos, 100).flatMap { g -> g.photos.map { it.id } }
        assertEquals(photos.map { it.id }.sorted(), ids.sorted())
        assertEquals(600L, ShotGroups.defaultGapSeconds(photos))
        assertEquals(9000L, ShotGroups.defaultGapSeconds(run(0, 10, 900)))
    }

    @Test fun fiveThousandPhotosGroupQuickly() {
        val photos = run(0, 5000, 3)
        val begun = System.nanoTime()
        ShotGroups.group(photos)
        assertTrue((System.nanoTime() - begun) / 1_000_000 < 2000)
    }
}
