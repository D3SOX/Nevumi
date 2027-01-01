package me.d3sox.nevumi.ui

import me.d3sox.nevumi.testing.*
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.runBlocking
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.lyrics.LyricLine
import me.d3sox.nevumi.lyrics.Lyrics
import me.d3sox.nevumi.lyrics.LyricsLibrary
import me.d3sox.nevumi.lyrics.LyricsQuery
import me.d3sox.nevumi.lyrics.LyricsSource
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.settings.DEFAULT_PLAYER_BUTTONS
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.settings.PlayerButton
import me.d3sox.nevumi.settings.PlayerLayout
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class PlayerCustomizationUiTest {
    @Test fun everyLayoutKeepsTheCoverTitleAndControlsInPortraitAndLandscape() = withUiLibrary {
        val audio = testAssets.resolve("fixture.flac").toString()
        val track = runBlocking { library.importTrack(TrackMetadata("Layout fixture", durationMs = 10_000), TrackSource("layout", SourceKind.LOCAL, audio)) }
        val lyrics = object : LyricsLibrary {
            override suspend fun lyrics(track: Track, online: Set<LyricsSource>, query: LyricsQuery?) =
                Lyrics(LyricsSource.EMBEDDED, listOf(LyricLine(0, "First line"), LyricLine(9_000, "Second line")))
        }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), preferences = MusicPreferences(store), lyrics = lyrics).closing()
        runComposeUiTest {
            var window by mutableStateOf(DpSize(360.dp, 740.dp))
            setContent { Box(Modifier.size(window)) { MusicPlayerApp(controller) } }
            waitForStartup(controller)
            runBlocking { controller.playTrack(track.id).join(); controller.pause().join() }
            onNodeWithTag("mini-player").performTouchInput { click(Offset(width * .15f, height * .12f)) }
            for (size in listOf(DpSize(360.dp, 740.dp), DpSize(820.dp, 420.dp))) for (layout in PlayerLayout.entries) {
                window = size
                runBlocking { controller.updatePreferences { it.copy(playerLayout = layout) }.join() }
                waitUntil(timeoutMillis = 3_000) { onAllNodesWithTag("lyrics-panel").fetchSemanticsNodes().isNotEmpty() == (layout == PlayerLayout.LYRICS) }
                waitForIdle()
                val cover = onNodeWithTag("player-artwork", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                val play = onNode(hasContentDescription("Play") and hasClickAction()).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertTrue(cover.width >= 64f && cover.height >= 64f, "$layout shows the cover at $size: $cover")
                assertFalse(cover.overlaps(play), "$layout keeps the cover off the controls at $size")
                onNodeWithTag("now-playing-title").assertIsDisplayed()
                assertTrue(onAllNodesWithText("First line").fetchSemanticsNodes().any { it.boundsInRoot.height > 0f }, "$layout shows the current line at $size")
                onNodeWithContentDescription("Queue").assertIsDisplayed()
                // The cover moves through another copy on its way to the queue and the mini player.
                onNodeWithContentDescription("Queue").performClick()
                onNodeWithContentDescription("Now playing").performClick()
                onNodeWithContentDescription("Album artwork: Layout fixture").assertExists()
            }
        }
    }

    @Test fun buttonsCanBeSwappedReorderedAndReset() = withUiLibrary {
        val audio = testAssets.resolve("fixture.flac").toString()
        val track = runBlocking { library.importTrack(TrackMetadata("Button fixture", durationMs = 10_000), TrackSource("button", SourceKind.LOCAL, audio)) }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), preferences = MusicPreferences(store)).closing()
        // Wide enough to dock the player beside the settings.
        runSkikoComposeUiTest(size = Size(1200f, 800f)) {
            setContent { MusicPlayerApp(controller) }
            waitForStartup(controller)
            runBlocking { controller.playTrack(track.id).join(); controller.pause().join() }
            val player = hasAnyAncestor(hasTestTag("now-playing-pane"))
            fun saved() = controller.state.value.preferences.playerButtons
            onNodeWithContentDescription("Playback settings").performClick()
            onNodeWithText("Customize Now playing").performClick()
            onNodeWithText("Add button").performScrollTo().assertIsNotEnabled()
            onNodeWithContentDescription("Remove button: MilkDrop visualizer").performScrollTo().performClick()
            waitUntil(timeoutMillis = 3_000) { PlayerButton.VISUALIZER !in saved() }
            onNode(hasContentDescription("MilkDrop visualizer") and player).assertDoesNotExist()
            onNodeWithText("Add button").performScrollTo().performClick()
            onNodeWithText("Sleep timer").performClick()
            waitUntil(timeoutMillis = 3_000) { saved().last() == PlayerButton.SLEEP_TIMER }
            onNodeWithContentDescription("Reorder: Sleep timer").performScrollTo()
                .fetchSemanticsNode().config[SemanticsActions.CustomActions].first { it.label == "Move up" }.action()
            waitUntil(timeoutMillis = 3_000) { saved().takeLast(2) == listOf(PlayerButton.SLEEP_TIMER, PlayerButton.QUEUE) }
            // Dragging a button to the top settles there.
            val handle = onNodeWithContentDescription("Reorder: Audio effects").performScrollTo()
            handle.performTouchInput { down(center); repeat(10) { moveBy(Offset(0f, -12f)) }; up() }
            waitUntil(timeoutMillis = 3_000) { saved().first() == PlayerButton.AUDIO_EFFECTS }
            onNode(hasContentDescription("Sleep timer") and player).performClick()
            onNodeWithText("30 min").performClick()
            waitUntil(timeoutMillis = 3_000) { controller.state.value.sleepTimerEndsAt != null }
            onNodeWithText("Done").performClick()
            onNodeWithText("Reset").performClick()
            waitUntil(timeoutMillis = 3_000) { saved() == DEFAULT_PLAYER_BUTTONS }
            onNode(hasContentDescription("MilkDrop visualizer") and player).assertExists()
            onNodeWithContentDescription("Back").performClick()
            onNodeWithTag("library-pager").assertIsDisplayed()
        }
    }
}
