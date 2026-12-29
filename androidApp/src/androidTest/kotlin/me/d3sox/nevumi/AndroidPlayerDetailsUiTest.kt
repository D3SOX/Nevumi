package me.d3sox.nevumi

import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.d3sox.nevumi.artwork.ArtworkLibrary
import me.d3sox.nevumi.library.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class AndroidPlayerDetailsUiTest {
    @get:Rule val compose = createEmptyComposeRule()
    @get:Rule val optionsButtons = ShowOptionsButtonsRule()

    @Test fun trackMenusUseThePlayingCoverAndTheSelectedQueueOccurrence() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as MusicApplication
        val audio = instrumentation.fixtureFile("fixture-cover.flac")
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.waitForLibrary(app.controller)
                val tracks = runBlocking { listOf("Playing cover", "Queued cover").map { title ->
                    app.controller.library.importTrack(TrackMetadata(title, "Cover artist", durationMs = 90_000),
                        TrackSource(title, SourceKind.LOCAL, audio.path))
                } }
                val artwork = org.jaudiotagger.audio.AudioFileIO.read(audio).tag.firstArtwork.binaryData
                runBlocking {
                    tracks.forEach { ArtworkLibrary(File(app.filesDir, "artwork").path).save(it.id, artwork) }
                    app.controller.reload().join(); app.controller.playTrack(tracks[0].id).join(); app.controller.pause().join()
                    app.controller.enqueue(listOf(tracks[1].id, tracks[1].id), me.d3sox.nevumi.queue.QueueAction.APPEND).join()
                }
                fun bounds(node: SemanticsNodeInteraction): androidx.compose.ui.geometry.Rect {
                    val semantics = node.fetchSemanticsNode()
                    return semantics.boundsInRoot.translate(semantics.positionOnScreen - semantics.positionInRoot)
                }
                fun check(source: SemanticsNodeInteraction, options: SemanticsNodeInteraction) {
                    val origin = bounds(source)
                    compose.mainClock.autoAdvance = false
                    options.performClick(); compose.mainClock.advanceTimeByFrame()
                    compose.mainClock.advanceTimeByFrame()
                    val moving = compose.onNodeWithTag("track-action-artwork", useUnmergedTree = true)
                    val start = bounds(moving)
                    assertTrue("The menu starts at its visible cover: $origin / $start",
                        (start.center - origin.center).getDistance() < 3f && kotlin.math.abs(start.width - origin.width) < 3f)
                    compose.mainClock.advanceTimeBy(400)
                    val opened = bounds(moving)
                    val frame = compose.onNodeWithTag("app-window").captureToImage().toPixelMap()
                    val artworkPixels = (0 until frame.height step 4).sumOf { y ->
                        (0 until frame.width step 4).count { x ->
                            val color = frame[x, y]
                            kotlin.math.abs(color.red - 224f / 255) < .015f && kotlin.math.abs(color.green - 80f / 255) < .015f &&
                                kotlin.math.abs(color.blue - 64f / 255) < .015f
                        }
                    }
                    assertTrue("The app frame keeps drawing the artwork while the menu is open", artworkPixels > 100)
                    assertTrue((opened.center - origin.center).getDistance() > 20f)
                    compose.onNodeWithContentDescription("Close song actions").performClick()
                    compose.mainClock.advanceTimeBy(96)
                    val returning = bounds(moving)
                    assertTrue((returning.center - opened.center).getDistance() > 2f && (returning.center - origin.center).getDistance() > 2f)
                    compose.mainClock.advanceTimeBy(400)
                    compose.onNodeWithTag("track-actions").assertDoesNotExist()
                    assertTrue((bounds(source).center - origin.center).getDistance() < 2f)
                    compose.mainClock.autoAdvance = true
                }
                compose.onNodeWithTag("mini-player").performClick()
                check(compose.onNodeWithTag("player-artwork", useUnmergedTree = true),
                    compose.onNodeWithContentDescription("Track options: Playing cover"))
                compose.onNodeWithContentDescription("Queue").performClick()
                val entry = app.controller.state.value.queue.upNext.last()
                val row = hasTestTag("queue-entry:${entry.id}")
                compose.onNode(hasScrollAction() and hasAnyDescendant(hasText("Up next"))).performScrollToNode(row)
                check(compose.onNodeWithContentDescription("Queue artwork: ${entry.id}", useUnmergedTree = true),
                    compose.onNode(hasContentDescription("Track options: Queued cover") and hasAnyAncestor(row)))
                assertEquals(entry.id, app.controller.state.value.queue.upNext.last().id)
                assertFalse(app.controller.state.value.playback.playing)
            }
        } finally { compose.mainClock.autoAdvance = true; runBlocking { app.controller.pause().join() }; audio.delete() }
    }

    /** Desktop has no cancelled touches, so the other rating checks are in TrackActionsUiTest. */
    @Test fun aCancelledPressKeepsTheEarlierRating() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MusicApplication
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitForLibrary(app.controller)
            runBlocking {
                val track = app.controller.library.importTrack(TrackMetadata("Rated song"), TrackSource("rated-song", SourceKind.LOCAL, "/rated-song.flac"))
                app.controller.library.setRating(track.id, 2)
                app.controller.reload().join()
            }
            compose.onNodeWithContentDescription("Track options: Rated song").performClick()
            compose.onNodeWithText("Rate song").performClick()
            compose.onNodeWithContentDescription("5 stars").performTouchInput { down(center) }
            compose.onNodeWithText("5 / 5").assertIsDisplayed()
            compose.onNodeWithContentDescription("5 stars").performTouchInput { cancel() }
            compose.onNodeWithText("2 / 5").assertIsDisplayed()
        }
    }

    @Test fun audioDetailsFollowThePlayingSource() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as MusicApplication
        val files = listOf("audio-info.wav", "fixture.mp3", "fixture.flac").map(instrumentation::fixtureFile)
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.waitForLibrary(app.controller)
                assertTrue(app.controller.state.value.preferences.showAudioInfo)
                val tracks = runBlocking { files.mapIndexed { index, file ->
                    app.controller.library.importTrack(TrackMetadata("Audio details $index", durationMs = 3_000),
                        TrackSource("details:$index", SourceKind.LOCAL, file.toURI().toString()))
                }.also { app.controller.reload().join() } }
                for ((index, format) in listOf("WAV", "MP3", "FLAC").withIndex()) {
                    runBlocking { app.controller.playTrack(tracks[index].id).join(); app.controller.pause().join() }
                    compose.waitUntil(5_000) { app.controller.state.value.playback.audioInfo?.let { it.format == format && it.sampleRateHz == 44_100 } == true }
                    if (index == 0) compose.onNodeWithTag("mini-player").performClick()
                    compose.waitUntil(5_000) {
                        runCatching {
                            compose.onNodeWithTag("playing-audio-info").assertIsDisplayed().assertTextContains(format, substring = true)
                        }.isSuccess
                    }
                    val details = compose.onNodeWithTag("playing-audio-info").assertIsDisplayed()
                    details.assertTextContains(format, substring = true).assertTextContains("44.1 kHz", substring = true)
                    if (format == "WAV") details.assertTextEquals("WAV · 706 kb/s · 44.1 kHz")
                    if (format == "MP3") details.assertTextEquals("MP3 · 64 kb/s · 44.1 kHz")
                }
            }
        } finally {
            runBlocking { app.controller.pause().join() }
            files.forEach { it.delete() }
        }
    }
}
