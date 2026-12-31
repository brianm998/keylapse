package io.github.brianm998.keylapse.app.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.live.DragTiming
import io.github.brianm998.keylapse.app.state.GithubEnvFile
import io.github.brianm998.keylapse.app.state.Settings
import io.github.brianm998.keylapse.app.state.SettingsStore
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.theme.KeylapseTheme
import java.io.IOException

/** What the window shows. [keySaved] is all it ever learns about the key. */
internal data class SettingsView(
    val settings: Settings,
    val keySaved: Boolean,
    val showNotice: Boolean = false,
    val replacing: Boolean = false,
    val message: String? = null,
)

@Composable
internal fun SettingsContent(
    view: SettingsView,
    onDebug: (Boolean) -> Unit,
    onChange: (Settings) -> Unit,
    onSaveKey: (String) -> Unit,
    onReplace: () -> Unit,
    onRemoveKey: () -> Unit,
    onNoticeDone: () -> Unit,
) = KeylapseTheme {
    val s = view.settings
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.padding(20.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Settings", style = MaterialTheme.typography.headlineSmall)
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Switch(checked = s.debugBehaviours, onCheckedChange = onDebug)
                Spacer(Modifier.width(10.dp))
                Text("Debug behaviours")
            }
            if (view.showNotice) DebugNotice(enterKey = onNoticeDone, skip = onNoticeDone)
            view.message?.let { Text(it, color = KeylapseColors.Failed) }
            if (s.debugBehaviours) {
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Switch(checked = s.logDragTimes, onCheckedChange = { onChange(s.copy(logDragTimes = it)) })
                    Spacer(Modifier.width(10.dp))
                    Text("Log slider drag times")
                }
                Text("GitHub key", style = MaterialTheme.typography.titleSmall)
                if (view.keySaved && !view.replacing) {
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Saved", color = KeylapseColors.TextDim)
                        OutlinedButton(onClick = onReplace) { Text("Replace") }
                        OutlinedButton(onClick = onRemoveKey) { Text("Remove") }
                    }
                } else {
                    var typed by remember { mutableStateOf("") }
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            typed, { typed = it }, singleLine = true, label = { Text("Key") },
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.weight(1f),
                        )
                        Button(enabled = typed.isNotBlank(), onClick = { onSaveKey(typed); typed = "" }) { Text("Save key") }
                    }
                }
                OutlinedTextField(
                    s.repository, { onChange(s.copy(repository = it)) }, singleLine = true,
                    label = { Text("Repository (owner/name)") }, modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    s.corpusFolder, { onChange(s.copy(corpusFolder = it)) }, singleLine = true,
                    label = { Text("Local corpus folder") }, modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    s.sizeCapGb.toString(),
                    { text -> text.toIntOrNull()?.takeIf { it >= 1 }?.let { onChange(s.copy(sizeCapGb = it)) } },
                    singleLine = true, label = { Text("GitHub size cap (GB)") }, modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/** The live window content: keeps the stores in step with what the user does. */
@Composable
internal fun SettingsWindowContent(store: SettingsStore, env: GithubEnvFile) {
    var view by remember { mutableStateOf(SettingsView(store.load(), env.hasKey())) }
    fun persist(settings: Settings, update: (SettingsView) -> SettingsView = { it }) {
        view = try {
            store.save(settings)
            DragTiming.enabled = settings.dragTimesLogged
            update(view).copy(settings = settings, message = null)
        } catch (e: IOException) {
            view.copy(message = "Could not save settings.")
        }
    }
    fun keyAction(action: () -> Unit, after: (SettingsView) -> SettingsView) {
        view = try {
            action()
            after(view).copy(keySaved = env.hasKey(), message = null)
        } catch (e: IOException) {
            view.copy(message = "Could not write github.env.")
        } catch (e: IllegalArgumentException) {
            view.copy(message = "The key must be one line without spaces.")
        }
    }
    SettingsContent(
        view,
        onDebug = { on ->
            val next = view.settings.copy(debugBehaviours = on)
            persist(next) { it.copy(showNotice = next.needsNotice) }
        },
        onChange = { persist(it) },
        onSaveKey = { key -> keyAction({ env.save(key) }) { it.copy(replacing = false) } },
        onReplace = { view = view.copy(replacing = true) },
        onRemoveKey = { keyAction(env::remove) { it } },
        onNoticeDone = { persist(view.settings.copy(noticeShown = true)) { it.copy(showNotice = false) } },
    )
}
