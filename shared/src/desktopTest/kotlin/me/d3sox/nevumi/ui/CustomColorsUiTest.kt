package me.d3sox.nevumi.ui

import me.d3sox.nevumi.testing.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.settings.*
import kotlinx.coroutines.runBlocking
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class CustomColorsUiTest {
    @Test fun customColorsArePickedLiveAndSavedWithoutArtworkOverridingThem() = withUiLibrary {
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), preferences = MusicPreferences(store)).closing()
        runComposeUiTest {
            setContent { MusicPlayerApp(controller) }
            waitForStartup(controller)
            onNodeWithContentDescription("Settings").performClick()
            onNodeWithText("Appearance").performScrollTo().performClick()
            onNodeWithContentDescription("Colors").performClick()
            onNodeWithText("Custom").performClick()
            onNodeWithContentDescription("Custom color: Green").performScrollTo().performClick()
            waitUntil(timeoutMillis = 3_000) { controller.state.value.preferences.customColor == 0xFF4CAF50 }
            assertEquals(ColorMode.CUSTOM, controller.state.value.preferences.colors)
            onNodeWithContentDescription("Custom color: Green").assertIsOn()
            onNodeWithContentDescription("Custom color: Purple").assertIsOff()
        }
        runBlocking { controller.closeAndJoin() }; reopen()
        val restored = runBlocking { MusicPreferences(store).load() }
        assertEquals(ColorMode.CUSTOM, restored.colors)
        assertEquals(0xFF4CAF50, restored.customColor)
    }
}
