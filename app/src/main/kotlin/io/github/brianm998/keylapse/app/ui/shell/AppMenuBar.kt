package io.github.brianm998.keylapse.app.ui.shell

import androidx.compose.runtime.Composable
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyShortcut
import androidx.compose.ui.window.MenuBarScope
import androidx.compose.ui.window.MenuScope

/** One menu item. [opensInMain] marks items that show something in the main window; the frame window brings the main window forward first. */
class MenuEntry(
    val label: String,
    val keys: KeyShortcut? = null,
    val enabled: Boolean = true,
    val opensInMain: Boolean = false,
    val children: List<MenuEntry>? = null,
    val separatorBefore: Boolean = false,
    val run: () -> Unit = {},
)

class MenuGroup(val name: String, val entries: List<MenuEntry>)

/** What the menus need from the application; both windows are given the same one. Plain values, so it can be built without a window. */
class AppMenuInputs(
    val meta: Boolean,
    val commands: List<Shortcut>,
    val recent: List<Pair<String, () -> Unit>>,
    val hasSequence: Boolean,
    val importRunning: Boolean,
    /** Null when the Export Test Data entry is hidden. */
    val testDataReady: Boolean?,
    val testDataReason: String?,
    val helpTitle: String,
    val guideTitle: String,
    val openFolder: () -> Unit,
    val export: () -> Unit,
    val exportTestData: () -> Unit,
    val importFromCard: () -> Unit,
    val cancelImport: () -> Unit,
    val settings: () -> Unit,
    val suggest: () -> Unit,
    val about: () -> Unit,
    val guide: () -> Unit,
    val quit: () -> Unit,
)

/** The single definition of the menu bar, used by the main window and the frame window. */
fun appMenuModel(i: AppMenuInputs): List<MenuGroup> {
    val file = buildList {
        add(MenuEntry("Open Folder…", openFolderShortcut(i.meta), opensInMain = true, run = i.openFolder))
        add(MenuEntry("Open Recent", enabled = i.recent.isNotEmpty(), children = i.recent.map { (label, run) -> MenuEntry(label, opensInMain = true, run = run) }))
        add(MenuEntry("Export…", enabled = i.hasSequence, opensInMain = true, run = i.export))
        if (i.testDataReady != null) {
            add(MenuEntry("Export Test Data…", enabled = i.testDataReady, opensInMain = true, run = i.exportTestData))
            i.testDataReason?.let { add(MenuEntry("($it)", enabled = false)) }
        }
        add(MenuEntry("Import from Card…", opensInMain = true, run = i.importFromCard))
        add(MenuEntry("Cancel Import", enabled = i.importRunning, run = i.cancelImport))
        // Cmd+comma on a Mac, Ctrl+comma elsewhere. Compose has no app-menu hook, so it sits in File.
        add(MenuEntry("Settings…", KeyShortcut(Key.Comma, meta = i.meta, ctrl = !i.meta), opensInMain = true, run = i.settings))
        add(MenuEntry("Quit", run = i.quit))
    }
    val rest = i.commands.groupBy { it.menu }.map { (name, items) ->
        val entries = items.map { MenuEntry(it.title(), it.keys, enabled = it.enabled(), run = it.invoke) }
        MenuGroup(name, if (name == "Edit") entries + MenuEntry("Suggest Keyframes…", enabled = i.hasSequence, opensInMain = true, separatorBefore = true, run = i.suggest) else entries)
    }
    val help = MenuGroup(i.helpTitle, listOf(
        MenuEntry("About Keylapse", opensInMain = true, run = i.about),
        MenuEntry(i.guideTitle, opensInMain = true, run = i.guide),
    ))
    return listOf(MenuGroup("File", file)) + rest + help
}

/** Draws [groups]; [bringMainForward] runs before an item that opens something in the main window, and is null in the main window itself. */
@Composable
fun MenuBarScope.AppMenuBar(groups: List<MenuGroup>, bringMainForward: (() -> Unit)? = null) {
    groups.forEach { g -> Menu(g.name) { Entries(g.entries, bringMainForward) } }
}

@Composable
private fun MenuScope.Entries(entries: List<MenuEntry>, forward: (() -> Unit)?) {
    entries.forEach { e ->
        if (e.separatorBefore) Separator()
        if (e.children != null) Menu(e.label, enabled = e.enabled) { Entries(e.children, forward) }
        else Item(e.label, shortcut = e.keys, enabled = e.enabled, onClick = { if (e.opensInMain) forward?.invoke(); e.run() })
    }
}
