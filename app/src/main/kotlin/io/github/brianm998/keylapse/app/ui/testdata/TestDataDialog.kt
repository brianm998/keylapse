package io.github.brianm998.keylapse.app.ui.testdata

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.state.TestDataCopyController
import io.github.brianm998.keylapse.app.state.TestDataCopyState
import io.github.brianm998.keylapse.app.state.TestDataSummary
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.ui.export.sizeText
import io.github.brianm998.keylapse.app.ui.shell.Label
import io.github.brianm998.keylapse.app.ui.start.Note

/** The labels of the buttons the dialog shows in [state], in order. The confirmation has exactly Proceed and Cancel. */
fun testDataButtons(state: TestDataCopyState): List<String> = when (state) {
    TestDataCopyState.Idle -> emptyList()
    is TestDataCopyState.Preparing -> listOf("Cancel")
    is TestDataCopyState.Ready -> listOf("Proceed", "Cancel")
    is TestDataCopyState.Running -> listOf("Cancel")
    is TestDataCopyState.Done -> listOf("Close")
}

/** The lines of numbers in the confirmation, one per line. */
fun testDataFacts(s: TestDataSummary): List<String> = buildList {
    add("Frames: ${s.frames}")
    add("Picture size: ${s.width} × ${s.height} pixels (stored as ${s.label})")
    for (e in s.engines) {
        add("Engine ${e.id} ${e.version}: ${if (e.rendered) "rendered" else "not rendered"}, ${e.keypoints} keypoints")
    }
    add("Local space needed: ${sizeText(s.neededBytes + s.stagingBytes + s.marginBytes)} (including a ${sizeText(s.marginBytes)} margin)")
    add("Local space free: ${s.freeBytes?.let { sizeText(it) } ?: "not known"}")
    add("Upload size: ${sizeText(s.uploadBytes)} (your cap is ${sizeText(s.capBytes)})")
}

/**
 * The Export Test Data dialog, drawn inside the window like Export and card import. The confirmation and the result take
 * the window with a scrim; while the copy runs it is a small panel with no scrim, so editing goes on.
 */
@Composable
fun TestDataOverlay(controller: TestDataCopyController, quit: () -> Unit = {}) {
    val state by controller.state.collectAsState()
    val ask by controller.quitAsk.collectAsState()
    if (ask) {
        Scrim {
            Panel {
                Label("A copy of test data is running", dim = false)
                Note("If you quit now it stops. What is copied or uploaded so far is kept, and Proceed in Export Test Data continues from there.")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DialogButton("Keep going", true, controller::stayOpen)
                    DialogButton("Stop and quit", true) { controller.stopForQuit(); quit() }
                }
            }
        }
        return
    }
    when (val s = state) {
        TestDataCopyState.Idle -> Unit
        is TestDataCopyState.Preparing -> Scrim {
            Panel {
                Label("Export Test Data", dim = false)
                Note(s.text)
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Buttons(testDataButtons(s), controller)
            }
        }
        is TestDataCopyState.Ready -> Scrim {
            Panel {
                Label("Export Test Data", dim = false)
                testDataFacts(s.summary).forEach { Note(it, bright = true) }
                s.summary.sentences().forEach { Note(it) }
                Buttons(testDataButtons(s), controller, proceedEnabled = s.summary.canProceed)
            }
        }
        is TestDataCopyState.Running -> Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.BottomEnd) {
            Panel(Modifier.width(380.dp)) {
                Label("${s.phase} test data", dim = false)
                Note(if (s.stopping) "Stopping… ${s.text}" else s.text)
                if (s.total > 0) LinearProgressIndicator(progress = { s.fraction }, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(Modifier.fillMaxWidth())
                Note("You can keep working. Cancel stops it; Proceed continues later.")
                Buttons(testDataButtons(s), controller)
            }
        }
        is TestDataCopyState.Done -> Scrim {
            Panel {
                Label(if (s.complete) "Test data finished" else "Test data not finished", dim = false)
                Note(s.message, bright = true)
                Buttons(testDataButtons(s), controller)
            }
        }
    }
}

@Composable
private fun Buttons(labels: List<String>, controller: TestDataCopyController, proceedEnabled: Boolean = true) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        labels.forEach { label ->
            when (label) {
                "Proceed" -> DialogButton(label, proceedEnabled) { controller.proceed() }
                else -> DialogButton(label, true) { controller.cancel() }
            }
        }
    }
}

@Composable
private fun Scrim(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize().background(Color(0xAA000000)).clickable(enabled = false) {}, contentAlignment = Alignment.Center) { content() }
}

@Composable
private fun Panel(modifier: Modifier = Modifier.width(620.dp), content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.heightIn(max = 760.dp).background(KeylapseColors.Panel).border(1.dp, KeylapseColors.Border)
            .verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

@Composable
private fun DialogButton(text: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.padding(top = 6.dp).background(if (enabled) KeylapseColors.Selected else KeylapseColors.Background, RoundedCornerShape(4.dp))
            .clickable(enabled = enabled, onClick = onClick).padding(horizontal = 10.dp, vertical = 5.dp),
    ) { Note(text, bright = enabled) }
}
