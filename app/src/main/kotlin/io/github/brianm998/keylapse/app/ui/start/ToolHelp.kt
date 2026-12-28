package io.github.brianm998.keylapse.app.ui.start

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.brianm998.keylapse.app.ToolProblem
import io.github.brianm998.keylapse.app.theme.KeylapseColors

/** Wrapped text for sentences; a [io.github.brianm998.keylapse.app.ui.shell.Label] is one line. */
@Composable
internal fun Note(text: String, bright: Boolean = false, modifier: Modifier = Modifier) {
    Text(text, color = if (bright) KeylapseColors.Text else KeylapseColors.TextDim, fontSize = 12.sp, modifier = modifier)
}

/** The programs that are missing or broken, each with why it is needed and where to get it. */
@Composable
internal fun ToolHelp(problems: List<ToolProblem>) {
    if (problems.isEmpty()) return
    Column {
        Note("Programs that are missing:", bright = true)
        for (p in problems) {
            Note(p.why, modifier = Modifier.padding(top = 4.dp))
            Note("Get it: ${p.whereToGet}", bright = true)
        }
    }
}
