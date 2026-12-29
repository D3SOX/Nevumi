package me.d3sox.nevumi.ui

import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.storage.openMusicStore
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import androidx.compose.ui.graphics.toPixelMap
import me.d3sox.nevumi.artwork.ArtworkLibrary
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

@OptIn(ExperimentalTestApi::class)
class SavedQueuesUiTest {
    @Test fun savedQueuesCanBeOverwrittenSwitchedFromTheQueueMenuAndRemoved() {
        val directory = Files.createTempDirectory("saved-queues-ui")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val library = MusicLibrary(store)
        val audio = Path.of(System.getProperty("nevumi.testRoot"), "androidApp/src/androidTest/assets/fixture.flac").toString()
        val tracks = runBlocking { (1..2).map { library.importTrack(TrackMetadata("Song $it", durationMs = 3_000), TrackSource("source:$it", SourceKind.LOCAL, audio)) } }
        val queue = PlaybackQueue(store)
        val controller = MusicController(library, queue, MpvPlaybackEngine("null"))
        try {
            runComposeUiTest {
                setContent { MusicPlayerApp(controller) }
                waitForLibrary(controller)
                runBlocking { controller.playTrack(tracks[0].id, listOf(tracks[0].id)).join(); controller.pause().join() }
                onNodeWithContentDescription("Settings").performClick()
                onNodeWithText("Saved queues").performScrollTo().performClick()
                onNodeWithText("Save current queue").performClick()
                onNodeWithContentDescription("Queue name").performTextReplacement("Evening")
                onNodeWithText("Save queue").performClick()
                waitUntil(timeoutMillis = 5_000) { controller.state.value.savedQueues.size == 1 }
                val evening = controller.state.value.savedQueues.single()
                onNode(hasText("Evening") and hasClickAction()).assertIsSelected()
                runBlocking { controller.playTrack(tracks[1].id, listOf(tracks[1].id)).join(); controller.pause().join(); controller.saveQueue("Morning").join() }
                val morning = runBlocking { queue.saved().first { it.name == "Morning" } }
                onNodeWithContentDescription("Saved queue options: Evening").performClick()
                onNodeWithContentDescription("Overwrite saved queue: Evening").performClick()
                onNodeWithText("Cancel").performClick()
                assertEquals(evening.snapshot, runBlocking { queue.saved().first { it.id == evening.id }.snapshot })
                onNodeWithContentDescription("Saved queue options: Evening").performClick()
                onNodeWithContentDescription("Overwrite saved queue: Evening").performClick()
                onNodeWithText("Overwrite").performClick()
                waitUntil(timeoutMillis = 5_000) { controller.state.value.queue.selectedSavedQueueId == evening.id }
                assertEquals(listOf(tracks[1].id), runBlocking { queue.saved().first { it.id == evening.id }.snapshot.entries.map { it.trackId } })
                onNodeWithText("Use temporary queue").performClick()
                waitUntil(timeoutMillis = 5_000) { controller.state.value.queue.selectedSavedQueueId == null }
                onNodeWithContentDescription("Load queue: Morning").performClick()
                waitUntil(timeoutMillis = 5_000) { controller.state.value.queue.selectedSavedQueueId == morning.id }
                onNodeWithContentDescription("Back").performClick()
                onNodeWithTag("mini-player").performClick()
                onNodeWithContentDescription("Queue").performClick()
                onNodeWithContentDescription("Saved queues").performClick()
                onNode(hasText("Evening") and hasAnyAncestor(isPopup())).performClick()
                waitUntil(timeoutMillis = 5_000) { controller.state.value.queue.selectedSavedQueueId == evening.id }
                assertFalse(controller.state.value.playback.playWhenReady)
                onNode(hasText("Evening") and hasAnyAncestor(hasTestTag("queue-header"))).assertIsDisplayed()
                val playing = controller.state.value.queue.entries
                onNodeWithContentDescription("Saved queues").performClick()
                onNodeWithText("Manage saved queues").performClick()
                onNodeWithContentDescription("Saved queue options: Evening").performClick()
                onNodeWithContentDescription("Remove saved queue: Evening").performClick()
                waitUntil(timeoutMillis = 5_000) { runBlocking { queue.saved().map { it.name } } == listOf("Morning") }
                assertEquals(playing, controller.state.value.queue.entries)
                assertNull(controller.state.value.error)
            }
        } finally { runBlocking { controller.closeAndJoin() }; store.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun reopeningSavedQueuesAfterSelectingFromADetailPageShowsTheList() {
        val directory = Files.createTempDirectory("saved-queues-reopen-ui")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val library = MusicLibrary(store)
        val audio = Path.of(System.getProperty("nevumi.testRoot"), "androidApp/src/androidTest/assets/fixture.flac").toString()
        val track = runBlocking { library.importTrack(TrackMetadata("Song", durationMs = 3_000), TrackSource("source:1", SourceKind.LOCAL, audio)) }
        val queue = PlaybackQueue(store)
        val controller = MusicController(library, queue, MpvPlaybackEngine("null"))
        try {
            runComposeUiTest {
                setContent { MusicPlayerApp(controller) }
                waitForLibrary(controller)
                runBlocking { controller.playTrack(track.id, listOf(track.id)).join(); controller.pause().join(); controller.saveQueue("Evening").join() }
                fun selectFromDetailPage() {
                    onNode(hasText("Evening") and hasClickAction()).performClick()
                    onNodeWithText("Select queue").performClick()
                }
                onNodeWithContentDescription("Settings").performClick()
                onNodeWithText("Saved queues").performScrollTo().performClick()
                selectFromDetailPage()
                onNodeWithText("Saved queues").performScrollTo().performClick()
                onNodeWithText("Save current queue").assertIsDisplayed()
                selectFromDetailPage()
                onNodeWithContentDescription("Back").performClick()
                onNodeWithTag("mini-player").performClick()
                onNodeWithContentDescription("Queue").performClick()
                onNodeWithContentDescription("Saved queues").performClick()
                onNodeWithText("Manage saved queues").performClick()
                onNodeWithText("Save current queue").assertIsDisplayed()
                assertNull(controller.state.value.error)
            }
        } finally { runBlocking { controller.closeAndJoin() }; store.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun longPressingAQueueInTheQueueMenuOpensItsDetailsAtTheCurrentSong() {
        val directory = Files.createTempDirectory("saved-queue-details-ui")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val library = MusicLibrary(store)
        val audio = Path.of(System.getProperty("nevumi.testRoot"), "androidApp/src/androidTest/assets/fixture.flac").toString()
        val tracks = runBlocking { (1..40).map { library.importTrack(TrackMetadata("Song $it", durationMs = 3_000), TrackSource("source:$it", SourceKind.LOCAL, audio)) } }
        val queue = PlaybackQueue(store)
        val controller = MusicController(library, queue, MpvPlaybackEngine("null"))
        try {
            runComposeUiTest {
                setContent { MusicPlayerApp(controller) }
                waitForLibrary(controller)
                runBlocking {
                    controller.playTrack(tracks[30].id, tracks.map { it.id }, 30, "Album").join(); controller.pause().join()
                    controller.saveQueue("Evening").join(); controller.detachSavedQueue().join()
                }
                val entries = controller.state.value.savedQueues.single().snapshot.entries
                onNodeWithTag("mini-player").performClick()
                onNodeWithContentDescription("Queue").performClick()
                onNodeWithContentDescription("Saved queues").performClick()
                onNode(hasText("Evening") and hasAnyAncestor(isPopup())).performTouchInput { longClick() }
                onNodeWithText("Select queue").assertIsDisplayed()
                onNodeWithTag("snapshot-song:${entries[30].id}").assertIsDisplayed()
                onNodeWithTag("snapshot-song:${entries[0].id}").assertDoesNotExist()
                assertNull(controller.state.value.queue.selectedSavedQueueId)
                onNodeWithContentDescription("Back").performClick()
                onNodeWithText("Save current queue").assertIsDisplayed()
                assertNull(controller.state.value.error)
            }
        } finally { runBlocking { controller.closeAndJoin() }; store.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun savedQueueCoversShowTheCurrentSong() {
        val directory = Files.createTempDirectory("saved-queue-cover-ui")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val library = MusicLibrary(store)
        val artwork = ArtworkLibrary(directory.resolve("artwork").toString())
        val audio = Path.of(System.getProperty("nevumi.testRoot"), "androidApp/src/androidTest/assets/fixture.flac").toString()
        fun png(color: java.awt.Color) = ByteArrayOutputStream().also { output ->
            ImageIO.write(BufferedImage(32, 32, BufferedImage.TYPE_INT_RGB).apply {
                createGraphics().let { graphics -> graphics.color = color; graphics.fillRect(0, 0, 32, 32); graphics.dispose() }
            }, "png", output)
        }.toByteArray()
        val tracks = runBlocking { (1..2).map { library.importTrack(TrackMetadata("Song $it", durationMs = 3_000), TrackSource("source:$it", SourceKind.LOCAL, audio)) }
            .also { artwork.save(it[0].id, png(java.awt.Color.BLUE)); artwork.save(it[1].id, png(java.awt.Color.RED)) } }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), artwork = artwork)
        try {
            runComposeUiTest {
                setContent { MusicPlayerApp(controller) }
                waitForLibrary(controller)
                runBlocking { controller.playTrack(tracks[1].id, tracks.map { it.id }, 1, "Album").join(); controller.pause().join(); controller.saveQueue("Evening").join() }
                fun SemanticsNodeInteraction.isRed() = captureToImage().toPixelMap().let { it[it.width / 2, it.height / 2] }.let { it.red > .8f && it.blue < .2f }
                // The home card's cover is the square at its top.
                openLibraryPage("Home")
                waitUntil(timeoutMillis = 5_000) { onNode(hasClickLabel("Select saved queue: Evening")).captureToImage().toPixelMap()
                    .let { it[it.width / 2, it.width / 2] }.let { it.red > .8f && it.blue < .2f } }
                onNodeWithTag("mini-player").performClick()
                onNodeWithContentDescription("Queue").performClick()
                onNodeWithContentDescription("Saved queues").performClick()
                waitUntil(timeoutMillis = 5_000) { onNode(hasTestTag("saved-queue-artwork") and hasAnyAncestor(isPopup()), useUnmergedTree = true).isRed() }
                onNodeWithText("Manage saved queues").performClick()
                waitUntil(timeoutMillis = 5_000) { onNodeWithTag("saved-queue-artwork", useUnmergedTree = true).isRed() }
                assertNull(controller.state.value.error)
            }
        } finally { runBlocking { controller.closeAndJoin() }; store.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun aNewEmptyQueueKeepsOnlyThePlayingSong() {
        val directory = Files.createTempDirectory("empty-queue-ui")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val library = MusicLibrary(store)
        val audio = Path.of(System.getProperty("nevumi.testRoot"), "androidApp/src/androidTest/assets/fixture.flac").toString()
        val tracks = runBlocking { (1..3).map { library.importTrack(TrackMetadata("Song $it", durationMs = 3_000), TrackSource("source:$it", SourceKind.LOCAL, audio)) } }
        val queue = PlaybackQueue(store)
        val controller = MusicController(library, queue, MpvPlaybackEngine("null"))
        try {
            runComposeUiTest {
                setContent { MusicPlayerApp(controller) }
                waitForLibrary(controller)
                runBlocking { controller.playTrack(tracks[1].id, tracks.map { it.id }, 1, "Album").join(); controller.pause().join() }
                val playing = controller.state.value.queue.currentEntryId
                onNodeWithTag("mini-player").performClick()
                onNodeWithContentDescription("Queue").performClick()
                onNodeWithContentDescription("Saved queues").performClick()
                onNodeWithText("New empty queue").performClick()
                waitUntil(timeoutMillis = 5_000) { controller.state.value.queue.entries.size == 1 }
                assertEquals(playing, controller.state.value.queue.currentEntryId)
                assertEquals(listOf(tracks[1].id), runBlocking { queue.snapshot() }.entries.map { it.trackId })
                assertNull(controller.state.value.error)
            }
        } finally { runBlocking { controller.closeAndJoin() }; store.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun aRestoredRecoveryIntervalOutsideThePresetsOpensItsSettings() {
        val directory = Files.createTempDirectory("saved-queues-recovery-interval")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val preferences = me.d3sox.nevumi.settings.MusicPreferences(store)
        // Backups accept any interval from 1 to 60 minutes, so the choice must not require a preset.
        runBlocking { preferences.update { it.copy(queueRecoveryIntervalMinutes = 2) } }
        val controller = MusicController(MusicLibrary(store), PlaybackQueue(store), MpvPlaybackEngine("null"), preferences = preferences)
        try {
            runComposeUiTest {
                setContent { MusicPlayerApp(controller) }
                waitForLibrary(controller)
                onNodeWithContentDescription("Settings").performClick()
                onNodeWithText("Saved queues").performScrollTo().performClick()
                onNodeWithContentDescription("Recovery settings").performClick()
                onNodeWithContentDescription("Every").assertExists()
                onNodeWithText("2 minutes").assertExists()
                onNodeWithContentDescription("Capture automatically").assertIsOff().performClick()
                waitUntil(timeoutMillis = 3_000) { controller.state.value.preferences.queueRecoveryEnabled }
            }
        } finally { runBlocking { controller.closeAndJoin() }; store.close(); directory.toFile().deleteRecursively() }
    }
}
