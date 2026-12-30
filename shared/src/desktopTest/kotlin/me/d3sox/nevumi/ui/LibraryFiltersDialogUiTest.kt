package me.d3sox.nevumi.ui

import me.d3sox.nevumi.testing.*
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.settings.MusicSettings
import me.d3sox.nevumi.settings.ThemeMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class LibraryFiltersDialogUiTest {
    @Test fun desktopActionsShareOneRow() = checkLayout("desktop", Size(1100f, 900f), wraps = false)
    @Test fun portraitKeepsSecondaryActionsTogetherAboveApply() = checkLayout("portrait", Size(390f, 844f), wraps = true)
    @Test fun landscapeUsesAvailableWidthForOneActionRow() = checkLayout("landscape", Size(844f, 390f), wraps = false)

    private fun checkLayout(name: String, size: Size, wraps: Boolean) = withUiLibrary {
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null")).closing()
        runSkikoComposeUiTest(size = size) {
            setContent { MusicTheme(MusicSettings(themeMode = ThemeMode.DARK), null) {
                LibraryFiltersDialog(controller.state.value, controller) {}
            } }
            val apply = onNodeWithText("Apply filters").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val clear = onNodeWithText("Clear filters").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val cancel = onNodeWithText("Cancel").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertEquals(clear.center.y, cancel.center.y, "Secondary actions must share a row")
            assertTrue(clear.right <= cancel.left)
            if (wraps) {
                assertTrue(apply.top >= cancel.bottom)
                assertEquals(cancel.right, apply.right)
            } else {
                assertEquals(cancel.center.y, apply.center.y, "Wide dialog actions must share a row")
                assertTrue(cancel.right <= apply.left)
            }
            captureUiSnapshot("filters-$name", onNode(isDialog()))
        }
    }
}
