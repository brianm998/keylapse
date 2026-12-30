package io.github.brianm998.keylapse.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.theme.KeylapseColors

internal const val NOTICE_TEXT =
    "Debug behaviours can upload test data to GitHub. This needs the file ~/.config/keylapse/github.env, " +
        "and you can enter the key here. You can skip this and keep working locally."

/** Shown once, the first time Debug behaviours is turned on. Either button counts as having seen it. */
@Composable
internal fun DebugNotice(enterKey: () -> Unit, skip: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().background(KeylapseColors.Panel).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Debug behaviours", style = MaterialTheme.typography.titleMedium)
        Text(NOTICE_TEXT, style = MaterialTheme.typography.bodyMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = enterKey) { Text("Enter key") }
            TextButton(onClick = skip) { Text("Skip") }
        }
    }
}
