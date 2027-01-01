package io.github.brianm998.keylapse.app.ui.right

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import io.github.brianm998.keylapse.engine.ControlSpec
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Cursor
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.geom.Path2D
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage

/**
 * Which slider value the pointer is over, shared by the right panel and the workspace. The workspace hands
 * Up and Down to [handle] before the frame browser sees them; the panel says what a step does in [adjust].
 */
internal class HoveredValue {
    /** The control whose value is under the pointer, or null. */
    var hovered: ControlSpec? by mutableStateOf(null)
        private set

    /** True while a value field has the keyboard focus for typing. */
    var typing: Boolean by mutableStateOf(false)

    /** Applies [steps] (negative for down) of the control's step to the control. Set by the panel. */
    var adjust: ((ControlSpec, Int) -> Unit)? = null

    /** Called when Up or Down goes up. Set by the panel. */
    var released: (() -> Unit)? = null

    /** Called when the pointer leaves the hovered value, or moves to another. Set by the panel. */
    var left: (() -> Unit)? = null

    fun enter(spec: ControlSpec) {
        if (hovered != null && hovered?.cliName != spec.cliName) left?.invoke()
        hovered = spec
    }

    fun leave(spec: ControlSpec) {
        if (hovered?.cliName == spec.cliName) {
            hovered = null
            left?.invoke()
        }
    }

    /** Up and Down on a hovered value; false (key untouched) for anything else. */
    fun handle(event: KeyEvent): Boolean {
        val spec = hovered ?: return false
        if (event.isCtrlPressed || event.isMetaPressed || event.isAltPressed) return false
        val sign = when (event.key) {
            Key.DirectionUp -> 1
            Key.DirectionDown -> -1
            else -> return false
        }
        // Repeats arrive as further key-down events.
        if (event.type != KeyEventType.KeyDown) {
            if (event.type == KeyEventType.KeyUp) { released?.invoke(); return true }
            return false
        }
        adjust?.invoke(spec, sign * if (event.isShiftPressed) 10 else 1)
        return true
    }
}

private const val SIZE = 32

/** Our own hand with a small up and a small down arrow beside it. Drawn at runtime, not copied from anywhere. */
internal fun drawValueCursor(size: Int = SIZE): BufferedImage {
    val image = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
    val g = image.createGraphics()
    try {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.scale(size / SIZE.toDouble(), size / SIZE.toDouble())
        val outline = BasicStroke(1.4f)
        fun shape(s: java.awt.Shape, fill: Color) {
            g.color = fill; g.fill(s)
            g.color = Color.BLACK; g.stroke = outline; g.draw(s)
        }
        val skin = Color(245, 245, 245)
        // Palm, then four fingers and a thumb.
        shape(RoundRectangle2D.Double(5.0, 14.0, 14.0, 12.0, 5.0, 5.0), skin)
        for (i in 0 until 4) shape(RoundRectangle2D.Double(5.0 + i * 3.6, 5.0 + if (i == 1 || i == 2) -2.0 else 0.0, 3.6, 14.0, 3.6, 3.6), skin)
        shape(RoundRectangle2D.Double(1.5, 15.0, 4.5, 8.0, 4.0, 4.0), skin)
        // Arrows: up above, down below, to the right of the hand.
        fun arrow(up: Boolean, top: Double) {
            val p = Path2D.Double()
            val (tip, base) = if (up) top to top + 6 else top + 6 to top
            p.moveTo(25.0, tip); p.lineTo(21.5, base); p.lineTo(28.5, base); p.closePath()
            shape(p, Color(30, 30, 30))
            g.color = Color.WHITE; g.stroke = BasicStroke(1f); g.draw(p)
        }
        arrow(true, 6.0)
        arrow(false, 18.0)
    } finally {
        g.dispose()
    }
    return image
}

/** The cursor over a slider value: our hand with arrows, or the standard hand where custom cursors cannot be made. */
internal val valueCursor: Cursor by lazy {
    val standard = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
    if (GraphicsEnvironment.isHeadless()) return@lazy standard
    runCatching {
        val toolkit = Toolkit.getDefaultToolkit()
        val best = toolkit.getBestCursorSize(SIZE, SIZE)
        if (best.width <= 0 || best.height <= 0) return@runCatching standard
        val side = minOf(best.width, best.height)
        // The canvas the system wants; the drawing sits in its top-left corner at full size when it can.
        val canvas = BufferedImage(best.width, best.height, BufferedImage.TYPE_INT_ARGB)
        val g = canvas.createGraphics()
        g.drawImage(drawValueCursor(minOf(side, SIZE)), 0, 0, null)
        g.dispose()
        toolkit.createCustomCursor(canvas, Point(minOf(side, SIZE) * 11 / SIZE, minOf(side, SIZE) * 3 / SIZE), "keylapse-value")
    }.getOrDefault(standard)
}
