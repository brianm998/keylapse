package io.github.brianm998.keylapse.app.ui.shell

import io.github.brianm998.keylapse.app.state.ViewMode
import io.github.brianm998.keylapse.platform.AppDirs
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.awt.Rectangle
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

enum class Area(val initial: Int, val range: IntRange) {
    LEFT(250, 150..480),
    RIGHT(250, 150..480),
    CURVES(80, 48..320),
    STRIP(86, 54..240),
}

enum class Group { Steps, Sequence, Engine, Keyframes, History, Metadata, Histogram, Basic, Deflicker }

@Serializable
data class PanelLayout(
    val sizes: Map<Area, Int> = Area.entries.associateWith { it.initial },
    val hidden: Set<Area> = emptySet(),
    val collapsed: Set<Group> = emptySet(),
) {
    init {
        require(Area.entries.all { sizes[it] in it.range })
    }

    fun toggle(area: Area) = copy(hidden = hidden.toggle(area))
    fun toggle(group: Group) = copy(collapsed = collapsed.toggle(group))

    /** Opens [group] if it is folded. */
    fun expand(group: Group) = copy(collapsed = collapsed - group)

    /** Shows [area] if it is hidden. */
    fun show(area: Area) = copy(hidden = hidden - area)
    fun resize(area: Area, size: Int) = copy(sizes = sizes + (area to size.coerceIn(area.range)))
}

private fun <T> Set<T>.toggle(item: T) = if (item in this) this - item else this + item

@Serializable
data class WindowLayout(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val arrangement: PanelLayout,
    val view: ViewMode,
    val maximized: Boolean,
    /** The frame window's last size and position; null gives the default. */
    val frame: FrameBounds? = null,
)

/** Where the frame window was; kept while it is closed and across restarts. */
@Serializable
data class FrameBounds(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val maximized: Boolean = false,
) {
    fun usableOn(screens: List<Rectangle>) =
        width >= 200 && height >= 150 && screens.any { it.contains(x, y, width, height) }
}

class LayoutStore(dirs: AppDirs) {
    private val path = dirs.dataDir.resolve("layout.json")
    private val json = Json { encodeDefaults = true }

    /** Null requests the centred default on the current display. */
    fun load(screens: List<Rectangle>): WindowLayout? = try {
        json.decodeFromString<WindowLayout>(
            // The Keyframes tab is gone; a view saved as it opens in Grid.
            Files.readString(path).replace(Regex("\"view\"\\s*:\\s*\"KEYFRAMES\""), "\"view\":\"GRID\""),
        ).takeIf { layout ->
            layout.width >= 640 && layout.height >= 480 &&
                screens.any { it.contains(layout.x, layout.y, layout.width, layout.height) }
        }?.let { layout ->
            // The frame bounds are judged apart from the main window's: unusable ones give the default position.
            layout.copy(frame = layout.frame?.takeIf { it.usableOn(screens) })
        }
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    fun save(layout: WindowLayout) {
        Files.createDirectories(path.parent)
        val temp = Files.createTempFile(path.parent, "layout-", ".tmp")
        try {
            Files.writeString(temp, json.encodeToString(layout))
            Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}
