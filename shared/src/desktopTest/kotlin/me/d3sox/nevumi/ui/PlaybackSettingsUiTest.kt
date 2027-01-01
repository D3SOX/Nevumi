package me.d3sox.nevumi.ui

import me.d3sox.nevumi.testing.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.playback.PlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.storage.openMusicStore
import me.d3sox.nevumi.visualizer.MilkDropSettings
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class PlaybackSettingsUiTest {
    @Test fun quickControlsSaveTransitionsSpeedTimersAndVisualizerChoices() {
        val directory = Files.createTempDirectory("nevumi-playback-settings")
        val database = directory.resolve("music.db").toString()
        val store = openMusicStore(database)
        val preferences = MusicPreferences(store)
        val controller = MusicController(MusicLibrary(store), PlaybackQueue(store), MpvPlaybackEngine("null"), preferences = preferences)
        var openedEffects = false
        val visualizer = MilkDropSettings("Original/locked.milk", automatic = false, favorites = setOf("Original/locked.milk"),
            favoritesOnly = true, collection = "Original MilkDrop", category = "Waveform")
        try {
            runComposeUiTest {
                setContent { MaterialTheme { PlaybackQuickSettings(controller.state.collectAsState().value,
                    controller, { openedEffects = true }, {}, {}) } }
                waitForStartup(controller)
                fun saved() = controller.state.value.preferences
                fun choose(transition: String) = onNode(hasText(transition) and isSelectable()).performScrollTo().performClick()
                choose("Crossfade")
                waitUntil(timeoutMillis = 5_000) { saved().crossfadeDurationMs == 5_000L }
                onNodeWithContentDescription("Increase Crossfade").performScrollTo().performClick()
                waitUntil(timeoutMillis = 5_000) { saved().crossfadeDurationMs == 6_000L }
                choose("Gapless")
                waitUntil(timeoutMillis = 5_000) { saved().crossfadeDurationMs == 0L && saved().gaplessPlayback }
                choose("Crossfade")
                waitUntil(timeoutMillis = 5_000) { saved().crossfadeDurationMs == 6_000L }
                choose("Pause")
                waitUntil(timeoutMillis = 5_000) { saved().crossfadeDurationMs == 0L && !saved().gaplessPlayback }
                onNodeWithText("Speed and pitch").performScrollTo().performClick()
                onNodeWithContentDescription("Increase Playback speed").performScrollTo().performClick()
                waitUntil(timeoutMillis = 5_000) { saved().speed > 1.0 }
                onNodeWithText("Sleep timer").performScrollTo().performClick()
                onNodeWithContentDescription("Increase Playback speed").assertDoesNotExist()
                onNodeWithText("End of song").performScrollTo().assertIsNotEnabled()
                onNodeWithText("15 min").performScrollTo().performClick()
                waitUntil(timeoutMillis = 5_000) { controller.state.value.sleepTimerEndsAt != null }
                val fifteen = requireNotNull(controller.state.value.sleepTimerEndsAt)
                onNodeWithText("Sleep timer").performScrollTo().performClick()
                onNodeWithText("+5 min").performScrollTo().performClick()
                waitUntil(timeoutMillis = 5_000) { controller.state.value.sleepTimerEndsAt == fifteen + 5 * 60_000 }
                onNodeWithText("Cancel timer").performScrollTo().performClick()
                waitUntil(timeoutMillis = 5_000) { controller.state.value.sleepTimerEndsAt == null }
                onNodeWithText("Sleep timer").performScrollTo().performClick()
                onNodeWithText("Custom").performScrollTo().performClick()
                onNodeWithText("Start timer").assertIsNotEnabled()
                onNodeWithText("Minutes").performTextInput("181")
                onNodeWithText("Start timer").assertIsNotEnabled()
                onNodeWithText("Minutes").performTextReplacement("45")
                val started = System.currentTimeMillis()
                onNodeWithText("Start timer").performClick()
                waitUntil(timeoutMillis = 5_000) { controller.state.value.sleepTimerEndsAt?.let { it - started in 45 * 60_000L..46 * 60_000L } == true }
                onNodeWithText("Audio effects").performScrollTo().performClick()
                assertTrue(openedEffects)
                runBlocking { controller.updatePreferences { it.copy(milkDrop = visualizer) }.join() }
            }
        } finally { runBlocking { controller.closeAndJoin() }; store.close() }
        val restored = openMusicStore(database)
        try {
            val saved = runBlocking { MusicPreferences(restored).load() }
            assertFalse(saved.gaplessPlayback)
            assertEquals(visualizer, saved.milkDrop)
        } finally { restored.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun bitPerfectOutputKeepsTheCrossfadeForLater() = withUiLibrary {
        val preferences = MusicPreferences(store)
        runBlocking { preferences.update { it.copy(bitPerfectOutput = true, crossfadeDurationMs = 6_000) } }
        val engine = object : PlaybackEngine by MpvPlaybackEngine("null") {
            override val supportsBitPerfectOutput = true
        }
        val controller = MusicController(library, PlaybackQueue(store), engine, preferences = preferences).closing()
        runComposeUiTest {
            setContent { MaterialTheme { PlaybackQuickSettings(controller.state.collectAsState().value, controller, {}, {}, {}) } }
            waitForStartup(controller)
            onNodeWithText("Crossfade").assertDoesNotExist()
            onNodeWithText("Automix").assertDoesNotExist()
            onNodeWithText("Speed and pitch").assertIsNotEnabled()
            onNodeWithText("Gapless").assertIsSelected()
            onNodeWithText("Pause").performScrollTo().performClick()
            waitUntil(timeoutMillis = 5_000) { !controller.state.value.preferences.gaplessPlayback }
            assertEquals(6_000L, controller.state.value.preferences.crossfadeDurationMs)
        }
    }

    @Test fun previousTrackLimitButtonsChangeTheLimitByOneTrack() = withUiLibrary {
        val preferences = MusicPreferences(store)
        runBlocking { preferences.update { it.copy(showPreviousQueueTracks = true, previousQueueTrackLimit = 51) } }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), preferences = preferences).closing()
        runComposeUiTest {
            setContent { MusicPlayerApp(controller) }
            waitForStartup(controller)
            onNodeWithContentDescription("Settings").performClick()
            onNodeWithText("Playback").performScrollTo().performClick()
            onNodeWithContentDescription("Decrease Previous track limit").performScrollTo().performClick()
            waitUntil(timeoutMillis = 5_000) { controller.state.value.preferences.previousQueueTrackLimit == 50 }
            onNodeWithContentDescription("Increase Previous track limit").performClick()
            waitUntil(timeoutMillis = 5_000) { controller.state.value.preferences.previousQueueTrackLimit == 51 }
        }
    }

    @Test fun linuxWindowSettingsKeepMusicPlayingAndShowTheTrayIconWhenChosen() = withUiLibrary {
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), preferences = MusicPreferences(store)).closing()
        runComposeUiTest {
            setContent { MusicPlayerApp(controller) }
            waitForStartup(controller)
            assertFalse(controller.state.value.preferences.keepPlayingInBackground)
            assertFalse(controller.state.value.preferences.trayIcon)
            onNodeWithContentDescription("Settings").performClick()
            onNodeWithText("Playback").performScrollTo().performClick()
            onNodeWithContentDescription("Keep playing after closing").performScrollTo().performClick()
            waitUntil(timeoutMillis = 5_000) { controller.state.value.preferences.keepPlayingInBackground }
            onNodeWithContentDescription("Tray icon").performScrollTo().performClick()
            waitUntil(timeoutMillis = 5_000) { controller.state.value.preferences.trayIcon }
            onNodeWithContentDescription("Back").performClick()
            onNodeWithContentDescription("Search settings").performClick()
            onNodeWithContentDescription("Search settings query").performTextInput("tray")
            onNodeWithText("Tray icon").assertIsDisplayed()
        }
    }
}
