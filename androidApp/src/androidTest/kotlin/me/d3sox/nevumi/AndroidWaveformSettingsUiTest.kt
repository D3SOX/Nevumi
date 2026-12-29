package me.d3sox.nevumi

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import me.d3sox.nevumi.artwork.ArtworkLibrary
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.playback.AndroidAudioWaveforms
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

class AndroidWaveformSettingsUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun usersCanPrepareTheirLibraryAndOpenCachedWaveformsAfterRecreatingTheActivity() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as MusicApplication
        val audio = File(app.filesDir, "prepared-audio").apply { mkdirs() }
        val tracks = runBlocking {
            app.controller.updatePreferences { it.copy(precomputeWaveforms = false) }.join()
            listOf("wav", "mp3", "flac").map { format ->
                val file = File(audio, "waveform.$format")
                instrumentation.context.assets.open("waveform.$format").use { input -> file.outputStream().use { input.copyTo(it) } }
                app.controller.library.importTrack(TrackMetadata("Prepared $format", artist = "Waveform fixture", durationMs = 800),
                    TrackSource("prepared:$format", SourceKind.LOCAL, file.toURI().toString(), modifiedAt = file.lastModified(), indexedSize = file.length()))
            }.also { list ->
                ArtworkLibrary(File(app.filesDir, "artwork").path).save(list.first().id,
                    instrumentation.context.assets.open("cover.png").use { it.readBytes() })
                app.controller.reload().join()
            }
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                compose.waitForLibrary(app.controller)
                compose.onNodeWithContentDescription("Settings").performClick()
                compose.onNodeWithText("Song analysis").assertDoesNotExist()
                compose.onNodeWithText("Playback").performScrollTo().performClick()
                compose.onNodeWithText("Song analysis").performScrollTo().performClick()
                compose.onNodeWithText("Prepare all songs").performClick()
                compose.waitUntil(5_000) { compose.onAllNodesWithText("3 of 3 prepared").fetchSemanticsNodes().isNotEmpty() }
                val reader = AndroidAudioWaveforms(app)
                runBlocking { tracks.forEach { assertEquals(128, reader.cached(it.sources.first())?.size) } }
                activity.recreate()
                compose.waitUntil(5_000) { compose.onAllNodesWithText("3 of 3 prepared").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithContentDescription("Back").performClick()
                compose.onNodeWithContentDescription("Playback speed").assertExists()
                compose.onNodeWithContentDescription("Back").performClick()
                compose.onNodeWithContentDescription("Back").performClick()
                runBlocking { app.controller.playTrack(tracks.first().id, tracks.map { it.id }).join(); app.controller.pause().join() }
                compose.waitUntil(5_000) { app.controller.state.value.playback.durationMs > 0 }
                compose.onNodeWithTag("mini-player").performClick()
                compose.waitUntil(1_000) { compose.onAllNodesWithTag("audio-waveform").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("audio-waveform").assertIsDisplayed()
            }
        } finally { runBlocking { app.controller.pause().join() }; audio.deleteRecursively() }
    }
}
