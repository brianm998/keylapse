package io.github.brianm998.keylapse.app.ui.about

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.theme.KeylapseTheme
import io.github.brianm998.keylapse.platform.ToolResult
import io.github.brianm998.keylapse.platform.appResources
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun toolDescription(result: ToolResult): String = result.tool.id + "  " + when (result) {
    is ToolResult.Found -> "${result.version}  (${result.source})\n${result.path}"
    is ToolResult.Broken -> "${result.reason}\n${result.path}"
    is ToolResult.Missing -> "Not found"
}

internal enum class Document(val label: String, val file: String) {
    NOTICES("Notices", "THIRD-PARTY-NOTICES.md"),
    LICENCES("Licences", "LICENCES.txt"),
    SOURCES("Source code", "SOURCES.txt");

    fun read(root: Path?): List<String> = try {
        root?.resolve(file)?.toFile()?.readLines() ?: listOf("Available in packaged builds.")
    } catch (e: java.io.IOException) {
        listOf("Could not read $file. ${e.message}")
    }
}

@Composable
fun AboutDialog(tools: List<ToolResult>) = KeylapseTheme {
    var page by remember { mutableStateOf<Document?>(null) }
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.padding(20.dp)) {
            Text("Keylapse", style = MaterialTheme.typography.headlineSmall)
            Row {
                TextButton(onClick = { page = null }) { Text("Tools") }
                Document.entries.forEach { doc ->
                    TextButton(onClick = { page = doc }) { Text(doc.label) }
                }
            }
            key(page) {
                val current = page
                val lines by produceState(tools.map(::toolDescription), current) {
                    if (current != null) value = withContext(Dispatchers.IO) { current.read(appResources()) }
                }
                SelectionContainer {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(lines) { Text(it, style = MaterialTheme.typography.bodyMedium) }
                    }
                }
            }
        }
    }
}
