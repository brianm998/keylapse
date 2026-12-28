package io.github.brianm998.keylapse.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.MenuBar
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.theme.KeylapseTheme

/** The empty workspace shown when no project is open. */
@Composable
fun Workspace() {
    KeylapseTheme {
        Box(
            Modifier.fillMaxSize().background(KeylapseColors.Background),
            contentAlignment = Alignment.Center,
        ) {
            Text("No project open", color = KeylapseColors.TextDim)
        }
    }
}

@Composable
fun ApplicationScope.KeylapseWindow() {
    Window(onCloseRequest = ::exitApplication, title = "Keylapse") {
        MenuBar {
            Menu("File") {
                Item("Quit", onClick = ::exitApplication)
            }
        }
        Workspace()
    }
}

fun main() = application { KeylapseWindow() }
