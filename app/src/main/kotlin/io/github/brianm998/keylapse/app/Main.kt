package io.github.brianm998.keylapse.app

import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.*
import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.ui.shell.*
import io.github.brianm998.keylapse.platform.Platform
import java.awt.Dimension
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.Toolkit
import java.awt.event.InputEvent
import java.io.IOException

@Composable
fun ApplicationScope.KeylapseWindow() {
    val store = remember { LayoutStore(Platform.current().appDirs) }
    val displays = remember { GraphicsEnvironment.getLocalGraphicsEnvironment() }
    val saved = remember { store.load(displays.screenDevices.map { it.defaultConfiguration.bounds }) }
    val desktop = remember { displays.maximumWindowBounds }
    val state = rememberWindowState(
        position = saved?.let { WindowPosition(it.x.dp, it.y.dp) } ?: WindowPosition(Alignment.Center),
        width = (saved?.width ?: minOf(1280, desktop.width)).dp,
        height = (saved?.height ?: minOf(840, desktop.height)).dp,
    )
    val scope = rememberCoroutineScope()
    val app = remember { AppState(scope).apply { saved?.let { setViewMode(it.view) } } }
    var layout by remember { mutableStateOf(saved?.arrangement ?: PanelLayout()) }
    val commands = remember {
        val meta = Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx == InputEvent.META_DOWN_MASK
        shortcuts(meta, app) { layout = layout.toggle(it) }
    }
    var normal by remember {
        val width = state.size.width.value.toInt()
        val height = state.size.height.value.toInt()
        mutableStateOf(Rectangle(
            saved?.x ?: (desktop.x + (desktop.width - width) / 2),
            saved?.y ?: (desktop.y + (desktop.height - height) / 2),
            width, height,
        ))
    }
    fun quit() {
        app.close()
        normal.let {
            try {
                store.save(WindowLayout(it.x, it.y, it.width, it.height, layout, app.viewMode.value,
                    state.placement == WindowPlacement.Maximized))
            } catch (e: IOException) {
                System.err.println("Could not save window settings: ${e.message}")
            }
        }
        exitApplication()
    }
    Window(onCloseRequest = ::quit, state = state, title = "Keylapse") {
        LaunchedEffect(Unit) {
            window.minimumSize = Dimension(640, 480)
            if (saved?.maximized == true) state.placement = WindowPlacement.Maximized
        }
        LaunchedEffect(state.position, state.size, state.placement, state.isMinimized) {
            if (!state.isMinimized && state.placement == WindowPlacement.Floating && window.isShowing) {
                normal = window.bounds
            }
        }
        MenuBar {
            Menu("File") { Item("Quit", onClick = ::quit) }
            commands.groupBy { it.menu }.forEach { (name, items) ->
                Menu(name) {
                    items.forEach { Item(it.label, shortcut = it.keys, onClick = it.invoke) }
                }
            }
        }
        val mode by app.viewMode.collectAsState()
        Workspace(mode, layout, app::setViewMode, app) { layout = it }
    }
}

fun main() = application { KeylapseWindow() }
