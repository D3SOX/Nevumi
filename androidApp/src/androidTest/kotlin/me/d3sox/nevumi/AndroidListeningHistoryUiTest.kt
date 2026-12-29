package me.d3sox.nevumi

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.d3sox.nevumi.history.ListeningHistory
import me.d3sox.nevumi.library.MusicLibrary
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AndroidListeningHistoryUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun completingASongRecordsOneListenAndOnePlay() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as MusicApplication
        val resolver = app.contentResolver
        val audio = instrumentation.addDeviceSong("fixture.flac", "Music/Nevumi-history-${UUID.randomUUID()}", "history-${UUID.randomUUID()}.flac")
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                val controller = app.controller
                compose.waitUntil(5_000) { !controller.state.value.loading }
                runBlocking { controller.importSource(audio.toString()).join() }
                val track = controller.state.value.tracks.single { song -> song.sources.any { it.location == audio.toString() } }
                compose.onNodeWithText(track.metadata.title).performClick()
                compose.waitUntil(10_000) { controller.state.value.playback.ended && controller.state.value.listens.singleOrNull()?.ended == true }
                assertEquals(1, runBlocking { ListeningHistory(app.store, MusicLibrary(app.store)).statistics().getValue(track.id).playCount })
            }
        } finally { resolver.delete(audio, null, null) }
    }
}
