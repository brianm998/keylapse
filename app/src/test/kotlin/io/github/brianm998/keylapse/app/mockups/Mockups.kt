package io.github.brianm998.keylapse.app.mockups

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.theme.KeylapseTheme

/**
 * Static mock-ups with invented data, for the owner's approval of the layout.
 * Nothing here is used by the real interface, and no real photo appears: pictures are generated gradients.
 */
enum class MockView(val label: String) { Frame("Frame"), Grid("Grid"), Compare("Compare") }

private val Accent = Color(0xFF6FA8DC)
private val KeyframeColor = Color(0xFFE6B84A)
private val StepColor = Color(0xFF7BC47F)
private val RenderingColor = Color(0xFF6FA8DC)
private val FailedColor = Color(0xFFD9534F)
private const val FRAMES = 832
private const val CURRENT = 42
private val Keyframes = listOf(0, 120, 310, 505, 700, 831)
private val Steps = listOf(60, 200, 260, 420, 590, 640)
private val Rendering = 28..46
private val Failed = listOf(17, 233, 234, 560)

@Composable
fun MockupWindow(view: MockView, chromeHidden: Boolean) {
    KeylapseTheme {
        Column(Modifier.fillMaxSize().background(KeylapseColors.Background)) {
            TopBar(view)
            Row(Modifier.weight(1f).fillMaxWidth()) {
                if (!chromeHidden) LeftPanel()
                Box(Modifier.weight(1f).fillMaxHeight().background(Color(0xFF1A1A1A)).padding(10.dp)) {
                    when (view) {
                        MockView.Frame -> Picture(0, Modifier.fillMaxSize())
                        MockView.Grid -> GridView()
                        MockView.Compare -> CompareView()
                    }
                }
                if (!chromeHidden) RightPanel()
            }
            PlaybackBar()
            if (!chromeHidden) {
                CurvesStrip()
                ThumbnailStrip()
            }
        }
    }
}

@Composable
private fun Label(text: String, dim: Boolean = false, size: Int = 13, modifier: Modifier = Modifier) =
    Text(text, color = if (dim) KeylapseColors.TextDim else KeylapseColors.Text, fontSize = size.sp, modifier = modifier)

@Composable
private fun TopBar(view: MockView) {
    Row(
        Modifier.fillMaxWidth().height(40.dp).background(KeylapseColors.Panel).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Label("Coastal dusk", size = 15, modifier = Modifier.width(300.dp))
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.Center) {
            MockView.entries.forEach { v ->
                val on = v == view
                Box(
                    Modifier.padding(horizontal = 3.dp).background(if (on) Color(0xFF4A4A4A) else Color.Transparent, RoundedCornerShape(4.dp))
                        .padding(horizontal = 16.dp, vertical = 5.dp),
                ) { Label(v.label, dim = !on) }
            }
        }
        Box(Modifier.width(300.dp), contentAlignment = Alignment.CenterEnd) {
            Box(Modifier.background(Accent, RoundedCornerShape(4.dp)).padding(horizontal = 18.dp, vertical = 5.dp)) {
                Text("Export", color = Color(0xFF14202B), fontSize = 13.sp)
            }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(bottom = 6.dp).border(1.dp, KeylapseColors.Border).padding(10.dp)) {
        Label(title.uppercase(), dim = true, size = 11)
        Column(Modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) { content() }
    }
}

@Composable
private fun LeftPanel() {
    Column(Modifier.width(250.dp).fillMaxHeight().background(KeylapseColors.Panel).padding(8.dp)) {
        Section("Sequence") {
            Label("832 frames, 24 fps"); Label("Length 34.7 s", dim = true)
        }
        Section("Engine") {
            Label("RawTherapee"); Label("Final bit depth: 16-bit (checked)", dim = true)
        }
        Section("Keyframes") {
            Keyframes.forEachIndexed { i, f ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.width(8.dp).height(8.dp).background(KeyframeColor))
                    Label("Keyframe ${i + 1}", modifier = Modifier.padding(start = 8.dp).weight(1f))
                    Label("frame $f", dim = true)
                }
            }
        }
        Section("History") {
            Label("Added keyframe 3", dim = true); Label("Smoothed exposure", dim = true); Label("Set deflicker to 60%", dim = true)
        }
    }
}

@Composable
private fun Slider(name: String, value: Float, shown: String) {
    Column {
        Row { Label(name, modifier = Modifier.weight(1f)); Label(shown, dim = true) }
        Canvas(Modifier.fillMaxWidth().height(14.dp)) {
            val y = size.height / 2
            drawLine(Color(0xFF555555), Offset(0f, y), Offset(size.width, y), strokeWidth = 3f)
            drawCircle(KeylapseColors.Text, 6f, Offset(size.width * value, y))
        }
    }
}

@Composable
private fun RightPanel() {
    Column(Modifier.width(250.dp).fillMaxHeight().background(KeylapseColors.Panel).padding(8.dp)) {
        Section("Histogram") {
            Canvas(Modifier.fillMaxWidth().height(90.dp).background(Color(0xFF222222))) {
                val p = Path()
                p.moveTo(0f, size.height)
                for (i in 0..60) {
                    val x = i / 60f
                    val h = (Math.exp(-((x - 0.35) * (x - 0.35)) / 0.03) * 0.9 + Math.exp(-((x - 0.75) * (x - 0.75)) / 0.01) * 0.5).toFloat()
                    p.lineTo(x * size.width, size.height * (1 - h))
                }
                p.lineTo(size.width, size.height); p.close()
                drawPath(p, Color(0xFF8A8A8A))
            }
        }
        Section("Basic controls") {
            Slider("Exposure", 0.56f, "+0.4 EV")
            Slider("Temperature", 0.42f, "5200 K")
            Slider("Tint", 0.5f, "0")
        }
        Section("Deflicker") {
            Slider("Strength", 0.6f, "60%")
            Slider("Smoothing window", 0.3f, "25 frames")
        }
    }
}

@Composable
private fun PlaybackBar() {
    Row(
        Modifier.fillMaxWidth().height(34.dp).background(KeylapseColors.Panel).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        Label("Play"); Label("|<    >|", dim = true)
        Label("frame $CURRENT / $FRAMES    24 fps", dim = true)
    }
}

@Composable
private fun CurvesStrip() {
    Canvas(Modifier.fillMaxWidth().height(80.dp).background(Color(0xFF242424)).border(1.dp, KeylapseColors.Border)) {
        fun x(f: Int) = size.width * f / (FRAMES - 1)
        fun curve(color: Color, fn: (Float) -> Float) {
            val p = Path()
            for (i in 0..200) {
                val t = i / 200f
                val y = size.height * (1 - fn(t))
                if (i == 0) p.moveTo(t * size.width, y) else p.lineTo(t * size.width, y)
            }
            drawPath(p, color, style = Stroke(2f))
        }
        curve(Color(0xFFE6B84A)) { t -> 0.5f + 0.3f * Math.sin(t * 9.0).toFloat() * (1 - t * 0.4f) }
        curve(Color(0xFF9A9A9A)) { t -> 0.45f + 0.2f * Math.cos(t * 6.0).toFloat() }
        Keyframes.forEach { drawLine(Color(0x55E6B84A), Offset(x(it), 0f), Offset(x(it), size.height)) }
        drawLine(Color.White, Offset(x(CURRENT), 0f), Offset(x(CURRENT), size.height), strokeWidth = 2f)
    }
}

@Composable
private fun ThumbnailStrip() {
    Box(Modifier.fillMaxWidth().height(86.dp).background(KeylapseColors.Panel)) {
        Row(Modifier.fillMaxSize().padding(top = 18.dp)) {
            for (i in 0 until 52) Picture(i * 16, Modifier.weight(1f).fillMaxHeight(), plain = true)
        }
        Canvas(Modifier.fillMaxSize()) {
            fun x(f: Int) = size.width * f / (FRAMES - 1)
            // Marks sit on a lane above the thumbnails.
            Steps.forEach { drawRect(StepColor, Offset(x(it) - 2f, 2f), Size(4f, 12f)) }
            Keyframes.forEach {
                val c = Offset(x(it), 8f)
                val d = Path().apply { moveTo(c.x, c.y - 7); lineTo(c.x + 7, c.y); lineTo(c.x, c.y + 7); lineTo(c.x - 7, c.y); close() }
                drawPath(d, KeyframeColor)
            }
            drawRect(RenderingColor, Offset(x(Rendering.first), 14f), Size(x(Rendering.last) - x(Rendering.first), 3f))
            Failed.forEach {
                drawLine(FailedColor, Offset(x(it) - 4, 4f), Offset(x(it) + 4, 12f), strokeWidth = 3f)
                drawLine(FailedColor, Offset(x(it) + 4, 4f), Offset(x(it) - 4, 12f), strokeWidth = 3f)
            }
            drawRect(Color.White, Offset(x(CURRENT) - 1f, 0f), Size(2f, size.height))
        }
    }
}

/** A generated sky-and-sea picture. [seed] shifts the light, as if time had passed. */
@Composable
private fun Picture(seed: Int, modifier: Modifier, plain: Boolean = false) {
    Canvas(modifier.then(if (plain) Modifier else Modifier.border(1.dp, KeylapseColors.Border))) {
        val k = ((seed % 400) / 400f)
        val sky = Brush.verticalGradient(
            listOf(Color(0xFF1B2A55).copy(alpha = 1f), Color(0xFFE08A5A).copy(alpha = 1f - k * 0.4f), Color(0xFFF5C27A)),
            endY = size.height * 0.62f,
        )
        drawRect(sky, size = Size(size.width, size.height * 0.62f))
        drawRect(
            Brush.verticalGradient(listOf(Color(0xFF2E4A6B), Color(0xFF0E1A2B)), startY = size.height * 0.62f, endY = size.height),
            topLeft = Offset(0f, size.height * 0.62f), size = Size(size.width, size.height * 0.38f),
        )
        drawCircle(Color(0xFFFFE8B0), size.height * 0.07f, Offset(size.width * (0.3f + k * 0.4f), size.height * 0.5f))
        val hill = Path().apply {
            moveTo(0f, size.height * 0.64f)
            lineTo(size.width * 0.2f, size.height * 0.5f); lineTo(size.width * 0.45f, size.height * 0.62f)
            lineTo(size.width * 0.7f, size.height * 0.46f); lineTo(size.width, size.height * 0.64f); close()
        }
        drawPath(hill, Color(0xFF10151C))
    }
}

@Composable
private fun GridView() {
    val cols = 5
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (r in 0 until 4) {
            Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (c in 0 until cols) {
                    val f = r * cols + c
                    val selected = f in 7..9
                    Box(Modifier.weight(1f).fillMaxHeight().then(if (selected) Modifier.border(3.dp, Accent) else Modifier)) {
                        Picture(f * 20, Modifier.fillMaxSize())
                        Label("${f + 30}", dim = true, size = 11, modifier = Modifier.align(Alignment.BottomStart).padding(4.dp))
                        if (f + 30 in Failed.map { it }) Label("failed", size = 11)
                    }
                }
            }
        }
    }
}

@Composable
private fun CompareView() {
    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        listOf("Before" to 0, "After" to 250).forEach { (name, seed) ->
            Box(Modifier.weight(1f).fillMaxHeight()) {
                Picture(seed, Modifier.fillMaxSize())
                Box(Modifier.align(Alignment.TopStart).padding(8.dp).background(Color(0xAA000000), RoundedCornerShape(3.dp)).padding(6.dp)) {
                    Label(name, size = 12)
                }
            }
        }
    }
}

