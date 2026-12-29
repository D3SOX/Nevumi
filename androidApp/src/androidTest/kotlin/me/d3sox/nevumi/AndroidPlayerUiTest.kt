package me.d3sox.nevumi

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.d3sox.nevumi.library.*
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidPlayerUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    private fun awaitNowPlaying() {
        try {
            compose.waitUntil(5_000) {
                compose.onNodeWithTag("now-playing").fetchSemanticsNode().boundsInRoot.top < compose.onRoot().fetchSemanticsNode().boundsInRoot.height * .1f
            }
        } catch (error: Throwable) {
            throw AssertionError("Root: ${compose.onRoot().fetchSemanticsNode().boundsInRoot}; player: ${compose.onNodeWithTag("now-playing").fetchSemanticsNode().boundsInRoot}; mini: ${compose.onAllNodesWithTag("mini-player").fetchSemanticsNodes().map { it.boundsInRoot }}; queue: ${compose.onNodeWithTag("queue-header", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot}", error)
        }
    }

    @Test
    fun swipesConnectTheMiniPlayerNowPlayingAndQueueOnAndroid() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val audio = instrumentation.fixtureFile("fixture.flac")
        val app = context.applicationContext as MusicApplication
        runBlocking {
            app.controller.library.importTrack(TrackMetadata("Gesture Fixture", "Fixture Artist"),
                TrackSource("ui-flac", SourceKind.LOCAL, audio.toURI().toString()))
            app.controller.reload().join()
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("Gesture Fixture").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Gesture Fixture").performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithContentDescription("Pause").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("mini-player").performTouchInput {
                swipe(center, center.copy(y = center.y - 800), 250)
            }
            awaitNowPlaying()
            compose.onNodeWithTag("now-playing").assertIsDisplayed().performTouchInput {
                swipe(center, center.copy(y = center.y - 800), 250)
            }
            compose.waitUntil(5_000) {
                compose.onNodeWithTag("queue-mini-player").fetchSemanticsNode().boundsInRoot.top < compose.onRoot().fetchSemanticsNode().boundsInRoot.height * .1f
            }
            compose.onNodeWithTag("queue-header").assertIsDisplayed().performTouchInput {
                swipe(center, center.copy(y = center.y + 800), 250)
            }
            awaitNowPlaying()
            compose.onNodeWithTag("now-playing").assertIsDisplayed().performTouchInput {
                swipe(center, center.copy(y = center.y + 800), 250)
            }
            compose.onNodeWithTag("mini-player").assertIsDisplayed()
        }
    }
}
