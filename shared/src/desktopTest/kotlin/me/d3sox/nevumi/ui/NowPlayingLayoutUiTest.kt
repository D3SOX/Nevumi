package me.d3sox.nevumi.ui

import me.d3sox.nevumi.testing.*
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.LocalFiles
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import kotlinx.coroutines.runBlocking
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class NowPlayingLayoutUiTest {
    @Test
    fun waveformSeekingKeepsThePlaybackPositionControlAccessible() = withMusicApp { player ->
        val songs = player.state.value.tracks
        runBlocking { player.playTrack(songs[0].id).join(); player.pause().join() }
        onNodeWithTag("mini-player").performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("audio-waveform").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithContentDescription("Playback position").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(1_500f) }
        waitUntil(timeoutMillis = 3_000) { player.state.value.playback.positionMs in 1_450..1_550 }
        onNodeWithContentDescription("Audio output").performClick()
        onNodeWithText("This device").assertIsDisplayed()
        onNodeWithContentDescription("Close audio output").performClick()
    }

    @Test
    fun queueHasAFixedMiniPlayerAndScopedClearOptionsWithUndo() = withMusicApp { player ->
        val songs = player.state.value.tracks
        runBlocking {
            player.playTrack(songs[0].id, songs.map { it.id }).join(); player.pause().join()
            player.enqueue(listOf(songs[0].id, songs[1].id), me.d3sox.nevumi.queue.QueueAction.APPEND).join()
        }
        onNodeWithTag("mini-player").performClick()
        onNodeWithContentDescription("Queue").performClick()
        onNodeWithTag("queue-mini-player").assertIsDisplayed()
        onNodeWithContentDescription("Queue play/pause").assertHasClickAction()
        onNodeWithContentDescription("Clear queue").performClick()
        onNodeWithText("Duplicated tracks").assertIsDisplayed().performClick()
        onNodeWithText("Clear").performClick()
        waitUntil(timeoutMillis = 3_000) { player.state.value.queue.entries.size == 3 }
        val before = player.state.value.queue.entries
        onNodeWithContentDescription("Clear queue").performClick()
        onNodeWithText("Next").performClick()
        onNodeWithText("Clear").performClick()
        waitUntil(timeoutMillis = 3_000) { player.state.value.queue.entries.size == 1 }
        onNodeWithText("Undo").performClick()
        waitUntil(timeoutMillis = 3_000) { player.state.value.queue.entries == before }
        kotlin.test.assertEquals(songs[0].id, player.state.value.queue.currentTrackId)
    }

    @Test
    fun contextAndTrackActionsSitAboveTheTransportRowAndRepeatCountIsInItsMenu() = withMusicApp { player ->
        val songs = player.state.value.tracks
        runBlocking { player.playTrack(songs[0].id, songs.map { it.id }, contextName = "My album").join(); player.pause().join() }
        onNodeWithTag("mini-player").performClick()
        onNodeWithText("Playing from").assertIsDisplayed()
        onNodeWithText("My album").assertIsDisplayed()
        onNodeWithContentDescription("Shuffle").assertIsDisplayed()
        onNodeWithContentDescription("Audio output").assertIsDisplayed()
        fun center(label: String) = onNodeWithContentDescription(label, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.center
        assertTrue(center("Favorite").y < center("Next track").y)
        assertTrue(center("Manage playlists").y < center("Next track").y)
        assertTrue(center("Queue").y > center("Next track").y)
        assertTrue(kotlin.math.abs(center("Shuffle").y - center("Repeat").y) < 2)
        onNodeWithContentDescription("Repeat").performClick()
        onNodeWithText("Repeat count").assertIsDisplayed()
    }

    @Test
    fun splitScreenWindowsKeepTheTransportWholeAndTheRestReachable() = withUiLibrary {
        val songs = runBlocking { LocalFiles(library).scan(fixtureMusic.toString()) }
        val player = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null")).closing()
        runComposeUiTest {
            var window by mutableStateOf(DpSize(560.dp, 420.dp))
            setContent { Box(Modifier.size(window).testTag("window")) { MusicPlayerApp(player) } }
            waitForStartup(player)
            runBlocking { player.playTrack(songs[0].id, songs.map { it.id }).join(); player.pause().join() }
            // The narrow mini-player has its volume slider in the middle.
            onNodeWithTag("mini-player").performTouchInput { click(Offset(width * .15f, centerY)) }
            // A wide window keeps the cover beside controls wide enough for the transport row; a squarer one gives the cover up.
            listOf(DpSize(560.dp, 420.dp) to true, DpSize(384.dp, 380.dp) to false).forEach { (size, cover) ->
                window = size
                waitForIdle()
                val bounds = onNodeWithTag("window").fetchSemanticsNode().boundsInRoot
                listOf("Shuffle", "Previous track", "Play", "Next track", "Repeat").forEach { label ->
                    val node = onNodeWithContentDescription(label).fetchSemanticsNode()
                    val visible = node.boundsInRoot
                    assertTrue(minOf(node.size.width, node.size.height) >= with(density) { 48.dp.roundToPx() } &&
                        visible.width.roundToInt() == node.size.width && visible.height.roundToInt() == node.size.height &&
                        visible.left >= bounds.left && visible.right <= bounds.right && visible.bottom <= bounds.bottom, "$label is cut off at $size")
                }
                assertEquals(cover, onAllNodesWithContentDescription("Album artwork: ${songs[0].metadata.title}").fetchSemanticsNodes().any { it.size.width > 0 }, "Cover at $size")
                onNodeWithContentDescription("Queue").performScrollTo().assertIsDisplayed()
            }
        }
    }
}
