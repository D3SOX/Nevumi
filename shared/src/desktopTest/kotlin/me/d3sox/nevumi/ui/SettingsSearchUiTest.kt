package me.d3sox.nevumi.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.storage.openMusicStore
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class SettingsSearchUiTest {
    @Test
    fun searchingAcrossCategoriesOpensTheSettingAndBackRestoresTheCategory() {
        val directory = Files.createTempDirectory("settings-search")
        val store = openMusicStore(directory.resolve("music.db").toString())
        val player = MusicController(MusicLibrary(store), PlaybackQueue(store), MpvPlaybackEngine("null"), preferences = MusicPreferences(store))
        try {
            runComposeUiTest {
                setContent { MusicPlayerApp(player) }
                waitUntil(timeoutMillis = 3_000) { !player.state.value.loading }
                onNodeWithContentDescription("Settings").performClick()
                onNodeWithContentDescription("Search settings").performClick()
                onNodeWithContentDescription("Search settings query").performTextInput("crossfade")
                onNodeWithText("Crossfade").assertIsDisplayed().performClick()
                onNodeWithContentDescription("Crossfade").assertIsDisplayed()
                onNodeWithContentDescription("Search settings").performClick()
                onNodeWithContentDescription("Search settings query").performTextReplacement("black")
                onNodeWithText("AMOLED black").assertIsDisplayed()
                onNodeWithContentDescription("Back").performClick()
                onNodeWithContentDescription("Crossfade").assertIsDisplayed()
                onNodeWithContentDescription("Search settings").performClick()
                onNodeWithContentDescription("Search settings query").performTextReplacement("black")
                onNodeWithText("AMOLED black").performClick()
                onNodeWithContentDescription("AMOLED black").assertIsDisplayed()
                onNodeWithContentDescription("Search settings").performClick()
                onNodeWithContentDescription("Search settings query").performTextReplacement("clear favorites")
                onNodeWithText("Clear favorites").assertIsDisplayed().performClick()
                onNodeWithText("Backup & restore").assertIsDisplayed()
                onNodeWithText("Clear favorites").performScrollTo().assertIsNotEnabled()
                onNodeWithContentDescription("Search settings").performClick()
                onNodeWithContentDescription("Search settings query").performTextReplacement("clear ratings")
                onNodeWithText("Clear ratings").performClick()
                onNodeWithText("Clear ratings").performScrollTo().assertIsNotEnabled()
                onNodeWithContentDescription("Search settings").performClick()
                onNodeWithContentDescription("Search settings query").performTextReplacement("scroll positions")
                onNodeWithText("Remember scroll positions").performClick()
                onNodeWithContentDescription("Remember scroll positions").performScrollTo().assertIsOn()
            }
        } finally { runBlocking { player.closeAndJoin() }; store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun linesPastedIntoTheQueryJoinAndTheCursorStaysAfterThem() {
        val directory = Files.createTempDirectory("settings-search-paste")
        val store = openMusicStore(directory.resolve("music.db").toString())
        val player = MusicController(MusicLibrary(store), PlaybackQueue(store), MpvPlaybackEngine("null"), preferences = MusicPreferences(store))
        try {
            runComposeUiTest {
                setContent { MusicPlayerApp(player) }
                waitUntil(timeoutMillis = 3_000) { !player.state.value.loading }
                onNodeWithContentDescription("Settings").performClick()
                onNodeWithContentDescription("Search settings").performClick()
                val query = onNodeWithContentDescription("Search settings query")
                query.performTextInput("black")
                query.performTextInputSelection(TextRange(0))
                query.performTextInput("amoled\n  ")
                query.assertTextEquals("amoled black")
                    .assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(7)))
                onNodeWithText("AMOLED black").assertIsDisplayed()
            }
        } finally { runBlocking { player.closeAndJoin() }; store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun everyRowOnASettingsPageIsFoundBySearch() {
        val directory = Files.createTempDirectory("settings-search-coverage")
        val store = openMusicStore(directory.resolve("music.db").toString())
        val player = MusicController(MusicLibrary(store), PlaybackQueue(store), MpvPlaybackEngine("null"), preferences = MusicPreferences(store))
        try {
            runComposeUiTest {
                setContent { MusicPlayerApp(player) }
                waitUntil(timeoutMillis = 3_000) { !player.state.value.loading }
                onNodeWithContentDescription("Settings").performClick()
                val pages = listOf("Appearance" to SettingsPage.APPEARANCE, "Local music" to SettingsPage.LOCAL_MUSIC,
                    "Library & gestures" to SettingsPage.LIBRARY, "Playback" to SettingsPage.PLAYBACK, "Downloads & cache" to SettingsPage.DOWNLOADS,
                    "Listening & scrobbling" to SettingsPage.LISTENING, "Backup & restore" to SettingsPage.BACKUP)
                for ((title, page) in pages) {
                    onNodeWithText(title).performScrollTo().performClick()
                    waitForIdle()
                    val rows = onAllNodesWithTag(SETTING_ROW_TAG).fetchSemanticsNodes()
                    assertTrue(rows.isNotEmpty(), "$title shows settings")
                    rows.forEach { row ->
                        val def = row.config.getOrNull(SettingDefKey)
                        val label = row.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)?.joinToString()
                        kotlin.test.assertNotNull(def, "$title shows \"$label\" without a SettingDef, so search cannot find it")
                        assertEquals(page, def.page, "${def.title} belongs to $title")
                        assertTrue(def.available(player), "${def.title} is shown, so search must offer it")
                    }
                    onNodeWithContentDescription("Back").performClick()
                }
            }
        } finally { runBlocking { player.closeAndJoin() }; store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun aSearchResultFarDownItsPageScrollsIntoView() {
        val directory = Files.createTempDirectory("settings-search-scroll")
        val store = openMusicStore(directory.resolve("music.db").toString())
        val player = MusicController(MusicLibrary(store), PlaybackQueue(store), MpvPlaybackEngine("null"), preferences = MusicPreferences(store))
        try {
            runComposeUiTest {
                setContent { MusicPlayerApp(player) }
                waitUntil(timeoutMillis = 3_000) { !player.state.value.loading }
                onNodeWithContentDescription("Settings").performClick()
                onNodeWithContentDescription("Search settings").performClick()
                onNodeWithContentDescription("Search settings query").performTextInput("confirm interrupting")
                onNodeWithText("Confirm interrupting Up next").performClick()
                waitUntil(timeoutMillis = 3_000) {
                    onAllNodesWithContentDescription("Confirm interrupting Up next").fetchSemanticsNodes().any { node ->
                        // The row has no size while its page slides in.
                        node.boundsInRoot.height > 0f && node.boundsInRoot.top >= 0f && node.boundsInRoot.bottom <= onRoot().fetchSemanticsNode().boundsInRoot.bottom
                    }
                }
                onNodeWithContentDescription("Confirm interrupting Up next").assertIsDisplayed()
            }
        } finally { runBlocking { player.closeAndJoin() }; store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun anOpenPageKeepsWhatWasTypedWhenTheWindowCrossesTheTwoPaneWidth() {
        val directory = Files.createTempDirectory("settings-two-pane-resize")
        val store = openMusicStore(directory.resolve("music.db").toString())
        val player = MusicController(MusicLibrary(store), PlaybackQueue(store), MpvPlaybackEngine("null"), preferences = MusicPreferences(store))
        try {
            runComposeUiTest {
                var width by androidx.compose.runtime.mutableStateOf(800.dp)
                // The test window is narrower than two panes, so the app is measured at a required width.
                setContent { Box(Modifier.requiredWidth(width).fillMaxHeight()) { MusicPlayerApp(player) } }
                waitUntil(timeoutMillis = 3_000) { !player.state.value.loading }
                onNodeWithContentDescription("Settings").performClick()
                onNodeWithText("Music server").performScrollTo().performClick()
                onNodeWithText("Server address").performTextInput("https://music.example.test")
                width = 1300.dp
                waitForIdle()
                // The overview now shows beside the page, and the page keeps the address and its search button.
                onNodeWithText("Library & playback").assertExists()
                onNode(hasSetTextAction() and hasText("https://music.example.test")).assertExists()
                assertEquals(2, onAllNodesWithContentDescription("Search settings").fetchSemanticsNodes().size)
                width = 800.dp
                waitForIdle()
                onNode(hasSetTextAction() and hasText("https://music.example.test")).assertExists()
            }
        } finally { runBlocking { player.closeAndJoin() }; store.close(); directory.toFile().deleteRecursively() }
    }
}
