package me.d3sox.nevumi.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.settings.*
import me.d3sox.nevumi.storage.openMusicStore
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class SettingChoiceIconsUiTest {
    @Test
    fun settingValuesShowUnderTheirLabelAndTheChoicesKeepTheirIcons() {
        val directory = Files.createTempDirectory("selected-setting-icons")
        val store = openMusicStore(directory.resolve("music.db").toString())
        val preferences = MusicPreferences(store)
        runBlocking { preferences.update { it.copy(themeMode = ThemeMode.DARK, amoledBlack = true) } }
        val player = MusicController(MusicLibrary(store), PlaybackQueue(store), MpvPlaybackEngine("null"), preferences = preferences)
        try {
            runComposeUiTest {
                setContent { MusicPlayerApp(player) }
                waitUntil(timeoutMillis = 3_000) { !player.state.value.loading }
                onNodeWithContentDescription("Settings").performClick()
                onNodeWithText("Library & gestures").performClick()
                // The value sits under the label, so neither shares its width with the other.
                val label = onNode(hasText("On launch") and hasAnyAncestor(hasContentDescription("On launch")), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                val value = onNode(hasText("Last opened page") and hasAnyAncestor(hasContentDescription("On launch")), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                assertTrue(value.top >= label.bottom - 1, "The value shows under its label")
                assertTrue(kotlin.math.abs(value.left - label.left) < 1, "The value lines up with its label")
                fun assertMenuIcon(choice: String) {
                    val item = onNode(hasText(choice) and hasClickAction() and hasAnyAncestor(isPopup()))
                    val bounds = item.fetchSemanticsNode().boundsInRoot
                    val text = onNode(hasText(choice) and hasAnyAncestor(isPopup()), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                    val width = (text.left - bounds.left - 2).toInt()
                    assertTrue(width >= 28, "The $choice choice needs room for its icon")
                    val image = item.captureToImage().toPixelMap()
                    val background = image[1, image.height / 2]
                    val painted = (0 until width).sumOf { x -> (0 until image.height).count { y -> image[x, y] != background } }
                    assertTrue(painted > 12, "The $choice icon must be painted")
                }
                onNodeWithContentDescription("On launch").performClick()
                assertMenuIcon("Last opened page")
                assertMenuIcon("Albums")
                onNode(hasText("Albums") and hasClickAction() and hasAnyAncestor(isPopup())).performClick()
                onNode(hasText("Albums") and hasAnyAncestor(hasContentDescription("On launch")), useUnmergedTree = true).assertExists()
            }
        } finally { runBlocking { player.closeAndJoin() }; store.close(); directory.toFile().deleteRecursively() }
    }
}
