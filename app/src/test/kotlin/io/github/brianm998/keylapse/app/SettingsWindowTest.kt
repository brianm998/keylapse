package io.github.brianm998.keylapse.app

import io.github.brianm998.keylapse.app.state.Settings
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.ui.settings.SettingsContent
import io.github.brianm998.keylapse.app.ui.settings.SettingsView
import androidx.compose.ui.graphics.toArgb
import kotlin.test.*

class SettingsWindowTest {
    private fun render(name: String, view: SettingsView) {
        val r = OffscreenRenderer.render(name, 560, 560) {
            SettingsContent(view, {}, {}, {}, {}, {}, {})
        }
        r.image.use {
            val background = KeylapseColors.Panel.toArgb()
            // The window follows the dark theme: the corner is dark, and something is drawn over it.
            val corner = r.pixel(2, 2)
            assertTrue(((corner shr 16) and 0xFF) < 0x60, name)
            assertTrue((0 until it.height).any { y -> (0 until it.width step 4).any { x -> r.pixel(x, y) != corner } }, name)
            assertNotEquals(0, background)
        }
    }

    @Test
    fun everyStateRendersOffscreen() {
        val off = Settings()
        val on = Settings(debugBehaviours = true)
        render("settings-off", SettingsView(off, false))
        render("settings-notice", SettingsView(on, false, showNotice = true))
        render("settings-key-absent", SettingsView(on.copy(noticeShown = true), false))
        render("settings-key-saved", SettingsView(on.copy(noticeShown = true), true))
        render("settings-key-replace", SettingsView(on.copy(noticeShown = true), true, replacing = true))
    }
}
