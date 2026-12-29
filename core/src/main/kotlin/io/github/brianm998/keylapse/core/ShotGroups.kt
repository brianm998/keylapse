package io.github.brianm998.keylapse.core

import java.time.Duration
import java.time.LocalDateTime

/** One photo as the grouping sees it. [id] is whatever the caller uses to find the photo again (its position). */
data class ShotPhoto(
    val id: Int,
    val time: LocalDateTime?,
    val camera: String?,
    /** Breaks ties between equal times; also the stable key of a group's first photo. */
    val path: String,
)

/** Photos that belong to one shoot, in capture order. [time]s are null only for the last group of photos without one. */
data class ShotGroup(
    val photos: List<ShotPhoto>,
    val camera: String?,
) {
    val first: ShotPhoto get() = photos.first()
    val start: LocalDateTime? get() = photos.first().time
    val end: LocalDateTime? get() = photos.last().time
}

/**
 * Splits the photos of a card into separate timelapses (D15). Pure: no I/O. Each camera is handled on its own, so
 * two cameras shooting at once do not mix. Photos without a capture time form one last group.
 */
object ShotGroups {
    const val MIN_GAP_SECONDS = 10L * 60

    /** [DESIGN] The larger of 10 minutes and 10 times the median gap between neighbouring photos. */
    private fun defaultFor(sorted: List<ShotPhoto>): Long {
        val gaps = sorted.zipWithNext { a, b -> Duration.between(a.time, b.time).seconds }.sorted()
        if (gaps.isEmpty()) return MIN_GAP_SECONDS
        val n = gaps.size
        val median = if (n % 2 == 1) gaps[n / 2].toDouble() else (gaps[n / 2 - 1] + gaps[n / 2]) / 2.0
        return maxOf(MIN_GAP_SECONDS, Math.round(median * 10))
    }

    private fun byCamera(photos: List<ShotPhoto>): Map<String?, List<ShotPhoto>> =
        photos.filter { it.time != null }.groupBy { it.camera }
            .mapValues { (_, v) -> v.sortedWith(compareBy<ShotPhoto> { it.time }.thenBy { it.path }) }

    /** The gap shown to the user when they have not chosen one: the longest default of any camera. */
    fun defaultGapSeconds(photos: List<ShotPhoto>): Long =
        byCamera(photos).values.maxOfOrNull { defaultFor(it) } ?: MIN_GAP_SECONDS

    /**
     * Groups [photos]. [gapSeconds] is the gap after which a new group starts; null uses each camera's own default.
     * Groups come in order of their first photo's time, then path; the group without times is last.
     * Every photo is in exactly one group.
     */
    fun group(photos: List<ShotPhoto>, gapSeconds: Long? = null): List<ShotGroup> {
        val groups = ArrayList<ShotGroup>()
        for ((camera, sorted) in byCamera(photos)) {
            val limit = gapSeconds ?: defaultFor(sorted)
            var current = ArrayList<ShotPhoto>()
            for (p in sorted) {
                if (current.isNotEmpty() && Duration.between(current.last().time, p.time).seconds > limit) {
                    groups += ShotGroup(current, camera)
                    current = ArrayList()
                }
                current += p
            }
            if (current.isNotEmpty()) groups += ShotGroup(current, camera)
        }
        groups.sortWith(compareBy<ShotGroup> { it.start }.thenBy { it.first.path })
        val untimed = photos.filter { it.time == null }.sortedBy { it.path }
        if (untimed.isNotEmpty()) groups += ShotGroup(untimed, null)
        return groups
    }
}
