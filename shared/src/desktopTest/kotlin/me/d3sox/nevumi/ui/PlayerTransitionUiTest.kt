package me.d3sox.nevumi.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.settings.TrackAction
import me.d3sox.nevumi.storage.openMusicStore
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class PlayerTransitionUiTest {
    private var windowHeight by mutableStateOf(740.dp)

    private fun withPlayer(test: ComposeUiTest.(MusicController, Track) -> Unit) {
        val directory = Files.createTempDirectory("nevumi-player-transition")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val library = MusicLibrary(store)
        val audio = Path.of(System.getProperty("nevumi.testRoot"), "androidApp/src/androidTest/assets/fixture.flac").toString()
        val track = runBlocking { library.importTrack(TrackMetadata("Transition song", "Artist", durationMs = 3_000),
            TrackSource("transition", SourceKind.LOCAL, audio)) }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), preferences = MusicPreferences(store))
        try {
            runComposeUiTest {
                setContent { Box(Modifier.size(1000.dp, windowHeight)) { MusicPlayerApp(controller) } }
                waitForLibrary(controller)
                runBlocking {
                    controller.updatePreferences { it.copy(quickAction = TrackAction.FAVORITE) }.join()
                    controller.playTrack(track.id).join(); controller.pause().join()
                }
                test(controller, track)
            }
        } finally { runBlocking { controller.closeAndJoin() }; store.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun theFavoriteToastFollowsAHeldMiniPlayerDragAndItsReversal() = withPlayer { _, _ ->
        onNodeWithContentDescription("Quick action: Favorite: Transition song").performClick()
        onNodeWithText("Undo").assertIsDisplayed()
        val bottom = onNodeWithTag("action-snackbar").fetchSemanticsNode().boundsInRoot.top
        mainClock.autoAdvance = false
        onNodeWithTag("mini-player").performTouchInput { down(center); moveBy(Offset(0f, -80f), 300) }
        mainClock.advanceTimeByFrame()
        val dragged = onNodeWithTag("action-snackbar").fetchSemanticsNode().boundsInRoot.top
        assertTrue(dragged < bottom - 20f, "A partial swipe must move the toast before the player settles: $bottom -> $dragged")
        onRoot().performTouchInput { moveBy(Offset(0f, 40f), 300) }
        mainClock.advanceTimeByFrame()
        val reversed = onNodeWithTag("action-snackbar").fetchSemanticsNode().boundsInRoot.top
        assertTrue(reversed > dragged + 10f && reversed < bottom, "The toast must follow the reversed finger: $bottom / $dragged / $reversed")
        onRoot().performTouchInput { cancel() }
        mainClock.autoAdvance = true
    }

    @Test fun aHeldSearchPlayerDragStaysUnderTheFingerWhenThePageTransitionCompletes() = withPlayer { _, _ ->
        mainClock.autoAdvance = false
        onNodeWithContentDescription("Search").performClick()
        mainClock.advanceTimeBy(32)
        onNodeWithTag("mini-player").performTouchInput { down(center); moveBy(Offset(0f, -80f), 100) }
        mainClock.advanceTimeByFrame()
        val held = onNodeWithTag("mini-player").fetchSemanticsNode().boundsInRoot.top
        mainClock.advanceTimeBy(400)
        val afterNavigation = onNodeWithTag("mini-player").fetchSemanticsNode().boundsInRoot.top
        assertTrue(abs(afterNavigation - held) < 2f, "Finishing Search navigation must not move a held player: $held -> $afterNavigation")
        onRoot().performTouchInput { moveBy(Offset(0f, -40f), 100) }
        mainClock.advanceTimeByFrame()
        val next = onNodeWithTag("mini-player").fetchSemanticsNode().boundsInRoot.top
        assertTrue(abs(next - afterNavigation + 40f) < 2f, "The next pointer move must remain one-to-one: $afterNavigation -> $next")
        onRoot().performTouchInput { cancel() }
        mainClock.autoAdvance = true
    }

    /** The mini player's bounds, or none while the player is fully open. */
    private fun ComposeUiTest.miniPlayer() = onAllNodesWithTag("mini-player").fetchSemanticsNodes().firstOrNull()?.boundsInRoot

    /** Swipes the open player down and leaves it on its way with the clock stopped. */
    private fun ComposeUiTest.swipeThePlayerDown() {
        onNodeWithTag("mini-player").performClick()
        waitForIdle()
        mainClock.autoAdvance = false
        onNodeWithTag("now-playing").performTouchInput {
            down(center.copy(y = 32f)); moveBy(Offset(0f, 200f), 50); moveBy(Offset(0f, 200f), 50); up()
        }
        repeat(3) { mainClock.advanceTimeByFrame() }
    }

    @Test fun aSwipedDownPlayerReachesItsPlaceWhenTheWindowChangesInAnyFrame() = withPlayer { _, _ ->
        val resting = checkNotNull(miniPlayer())
        val misplaced = mutableListOf<String>()
        for (frames in 0..20) {
            swipeThePlayerDown()
            repeat(frames) { mainClock.advanceTimeByFrame() }
            windowHeight = 700.dp
            mainClock.autoAdvance = true
            waitForIdle()
            miniPlayer().let { if (it != resting.translate(0f, -40f)) misplaced += "after $frames frames: $it" }
            windowHeight = 740.dp
            waitForIdle()
        }
        assertEquals(emptyList(), misplaced)
    }

    @Test fun aSwipedDownPlayerReachesItsPlaceAfterVisitingAnotherPage() = withPlayer { _, _ ->
        val resting = checkNotNull(miniPlayer())
        swipeThePlayerDown()
        assertTrue(checkNotNull(miniPlayer()).top < resting.top - 5f, "The player must still be moving")
        onNodeWithContentDescription("Settings").performSemanticsAction(SemanticsActions.OnClick)
        mainClock.autoAdvance = true
        waitForIdle()
        onNodeWithContentDescription("Back").performClick()
        waitForIdle()
        assertEquals(resting, miniPlayer())
    }
}
