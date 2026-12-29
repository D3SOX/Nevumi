package me.d3sox.nevumi

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.activity.BackEventCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.d3sox.nevumi.library.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidPlayerCollapseTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun downwardSwipesRestoreTheMiniPlayerContentsAndBottomNavigation() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as MusicApplication
        val audio = instrumentation.fixtureFile("fixture.flac")
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                compose.waitUntil(5_000) { !app.controller.state.value.loading }
                val song = runBlocking { app.controller.library.importTrack(TrackMetadata("Collapse fixture"),
                    TrackSource("collapse-fixture", SourceKind.LOCAL, audio.path)) }
                runBlocking {
                    app.controller.reload().join()
                    app.controller.playTrack(song.id).join()
                    app.controller.pause().join()
                }
                compose.waitUntil(5_000) { app.controller.state.value.playback.durationMs == 3_000L }
                val entry = app.controller.state.value.queue.currentEntryId
                val artwork = compose.onNodeWithTag("player-artwork", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                val navigation = compose.onNodeWithTag("library-navigation").fetchSemanticsNode().boundsInRoot
                compose.onNodeWithTag("mini-player").performClick()
                compose.waitForIdle()
                scenario.onActivity {
                    it.onBackPressedDispatcher.dispatchOnBackStarted(BackEventCompat(0f, 800f, 0f, BackEventCompat.EDGE_LEFT))
                }
                compose.waitForIdle()
                scenario.onActivity {
                    it.onBackPressedDispatcher.dispatchOnBackProgressed(BackEventCompat(300f, 800f, .9993f, BackEventCompat.EDGE_LEFT))
                }
                compose.waitForIdle()
                compose.onNodeWithTag("player-artwork", useUnmergedTree = true).assertIsDisplayed()
                compose.onNodeWithContentDescription("Play").assertIsDisplayed()
                compose.onNodeWithTag("library-navigation").assertIsDisplayed()
                scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                for (index in 0 until 40) {
                    compose.onNodeWithTag("mini-player").performClick()
                    compose.onNodeWithTag("now-playing").performTouchInput {
                        down(center.copy(y = 64f))
                        moveTo(center.copy(y = height * (.5f + (index % 20) * .01f)), 250L + index * 31)
                        if (index % 2 == 0) up() else cancel()
                    }
                    compose.waitUntil(2_000) {
                        runCatching { compose.onNodeWithTag("player-artwork", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.width == artwork.width }.getOrDefault(false)
                    }
                    compose.onNodeWithTag("library-navigation").assertIsDisplayed()
                }
                compose.onNodeWithContentDescription("Mini-player artwork: Collapse fixture", useUnmergedTree = true).assertIsDisplayed()
                compose.onNodeWithContentDescription("Play").assertIsDisplayed()
                compose.onNodeWithTag("library-navigation").assertIsDisplayed()
                assertEquals(artwork, compose.onNodeWithTag("player-artwork", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot)
                assertEquals(navigation, compose.onNodeWithTag("library-navigation").fetchSemanticsNode().boundsInRoot)
                assertEquals(entry, app.controller.state.value.queue.currentEntryId)
            }
        } finally { runBlocking { app.controller.pause().join() }; audio.delete() }
    }
}
