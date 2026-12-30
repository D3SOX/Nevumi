package me.d3sox.nevumi.ui

import me.d3sox.nevumi.testing.*
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.artwork.ArtworkLibrary
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.playlists.Playlists
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.storage.openMusicStore
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class PlaylistDetailsUiTest {
    @Test fun playlistOptionsExposeAllQueueActionsAndUseItsSavedSortOrder() = withUiLibrary {
        val audio = northernLight.toString()
        val songs = runBlocking { listOf("Zulu", "Alpha", "Bravo").map { title ->
            library.importTrack(TrackMetadata(title, durationMs = 3_000), TrackSource(title, SourceKind.LOCAL, audio))
        } }
        val playlists = Playlists(store)
        val playlist = runBlocking { playlists.create("Evening", listOf(songs[0].id, songs[1].id, songs[0].id, songs[2].id)) }
        val ordered = listOf(songs[0].id, songs[0].id, songs[2].id, songs[1].id)
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), playlists = playlists).closing()
        runComposeUiTest {
            setContent { MusicPlayerApp(controller) }
            waitUntil(timeoutMillis = 3_000) { controller.state.value.playlists.isNotEmpty() }
            runBlocking { controller.setPlaylistSort(playlist.id, me.d3sox.nevumi.playlists.PlaylistSort.TITLE, true).join() }
            openLibraryPage("Playlists"); onNodeWithText("Evening").performClick()
            for (label in listOf("Play next", "Play after", "Add to queue")) {
                runBlocking {
                    controller.playTrack(songs[0].id, listOf(songs[0].id)).join(); controller.pause().join()
                    controller.enqueue(listOf(songs[0].id, songs[2].id), me.d3sox.nevumi.queue.QueueAction.APPEND).join()
                    controller.enqueue(songs[1].id, me.d3sox.nevumi.queue.QueueAction.PLAY_NEXT).join()
                }
                val before = controller.state.value.queue.upNext.map { it.trackId }
                onNodeWithContentDescription("Playlist options").performClick()
                onNodeWithText(label, substring = false).performClick()
                waitUntil(timeoutMillis = 3_000) { controller.state.value.queue.upNext.size == 7 }
                val expected = when (label) {
                    "Play next" -> ordered + before
                    "Play after" -> before.take(1) + ordered + before.drop(1)
                    else -> before + ordered
                }
                kotlin.test.assertEquals(expected, controller.state.value.queue.upNext.map { it.trackId })
            }
        }
    }

    @Test fun removingARepeatedSongFromASortedPlaylistRemovesTheSelectedCustomOrderOccurrence() = withUiLibrary {
        val playlists = Playlists(store)
        val songs = runBlocking { listOf("Bravo", "Alpha", "Charlie").map { title ->
            library.importTrack(TrackMetadata(title), TrackSource(title, SourceKind.LOCAL, "/music/$title.flac"))
        } }
        val custom = listOf(songs[0].id, songs[1].id, songs[2].id, songs[0].id)
        val playlist = runBlocking { playlists.create("Evening", custom) }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), playlists = playlists, preferences = MusicPreferences(store).withOptionsButtons()).closing()
        runComposeUiTest {
            setContent { MusicPlayerApp(controller) }
            waitUntil(timeoutMillis = 3_000) { controller.state.value.playlists.isNotEmpty() }
            openLibraryPage("Playlists"); onNodeWithText("Evening").performClick()
            onNodeWithContentDescription("Playlist song order").performClick()
            onNode(hasText("Title") and hasAnyAncestor(isPopup())).performClick()
            onNode(hasScrollAction()).performScrollToIndex(3)
            onAllNodesWithContentDescription("Track options: Bravo")[1].performClick()
            onNodeWithText("Remove from playlist").performClick()
            waitUntil(timeoutMillis = 3_000) { controller.state.value.playlists.single().trackIds.size == 3 }
            kotlin.test.assertEquals(custom.dropLast(1), runBlocking { playlists.get(playlist.id)!! }.trackIds)
        }
    }

    @Test fun searchingAPlaylistShowsOnlyMatchingSongsAndRemovesTheChosenOccurrence() = withUiLibrary {
        val playlists = Playlists(store)
        val songs = runBlocking { listOf("Bravo" to "Zed", "Alpha" to "Ada", "Charlie" to "Bravo Band").map { (title, artist) ->
            library.importTrack(TrackMetadata(title, artist = artist), TrackSource(title, SourceKind.LOCAL, "/music/$title.flac"))
        } }
        val custom = listOf(songs[0].id, songs[1].id, songs[2].id, songs[0].id)
        val playlist = runBlocking { playlists.create("Evening", custom) }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), playlists = playlists, preferences = MusicPreferences(store).withOptionsButtons()).closing()
        runComposeUiTest {
            setContent { MusicPlayerApp(controller) }
            waitUntil(timeoutMillis = 3_000) { controller.state.value.playlists.isNotEmpty() }
            openLibraryPage("Playlists"); onNodeWithText("Evening").performClick()
            onNodeWithContentDescription("Search this playlist").performClick()
            // The search matches artists too, so "Charlie" by "Bravo Band" shows next to both "Bravo" entries.
            onNode(hasSetTextAction()).performTextInput("BRAVO")
            waitUntil(timeoutMillis = 3_000) { onAllNodesWithContentDescription("Track options: Alpha").fetchSemanticsNodes().isEmpty() }
            onAllNodesWithContentDescription("Track options: Bravo").assertCountEquals(2)
            onAllNodesWithContentDescription("Track options: Charlie").assertCountEquals(1)
            onAllNodesWithContentDescription("Playlist options").assertCountEquals(0)
            onAllNodesWithContentDescription("Track options: Bravo")[1].performClick()
            onNodeWithText("Remove from playlist").performClick()
            waitUntil(timeoutMillis = 3_000) { controller.state.value.playlists.single().trackIds.size == 3 }
            kotlin.test.assertEquals(custom.dropLast(1), runBlocking { playlists.get(playlist.id)!! }.trackIds)
            onNode(hasSetTextAction()).performTextReplacement("nothing like this")
            onNodeWithText("No results for “nothing like this”").assertExists()
            onNodeWithContentDescription("Close search").performClick()
            onNodeWithContentDescription("Playlist options").assertExists()
            onAllNodesWithContentDescription("Track options: Alpha").assertCountEquals(1)
            // Escape closes the search, not the playlist.
            onNodeWithContentDescription("Search this playlist").performClick()
            onNode(hasSetTextAction()).performTextInput("alpha")
            onNode(hasSetTextAction()).performKeyInput { pressKey(androidx.compose.ui.input.key.Key.Escape) }
            onNodeWithContentDescription("Playlist options").assertExists()
            onAllNodes(hasSetTextAction()).assertCountEquals(0)
        }
    }

    @Test fun playlistSortingAndShuffleAreSavedAndShuffledPlaybackKeepsEveryOccurrence() {
        val directory = Files.createTempDirectory("playlist-sort-shuffle")
        val database = directory.resolve("music.db").toString()
        var store = openMusicStore(database)
        val audio = northernLight.toString()
        val tracks = runBlocking {
            val library = MusicLibrary(store)
            listOf(Triple("Bravo", "Zed", 1_000L), Triple("Alpha", "Ada", 3_000L), Triple("Charlie", "Bob", 2_000L)).mapIndexed { index, (title, artist, modified) ->
                library.importTrack(TrackMetadata(title, artist = artist, album = listOf("Second", "First", "Third")[index], durationMs = 3_000),
                    TrackSource("local:$title", SourceKind.LOCAL, audio, modifiedAt = modified))
            }
        }
        val custom = listOf(tracks[0].id, tracks[1].id, tracks[2].id, tracks[0].id)
        runBlocking { Playlists(store).create("Evening", custom) }
        fun player() = MusicController(MusicLibrary(store), PlaybackQueue(store), MpvPlaybackEngine("null"), playlists = Playlists(store))
        var controller = player()
        try {
            runComposeUiTest {
                setContent { MusicPlayerApp(controller) }
                waitUntil(timeoutMillis = 3_000) { controller.state.value.playlists.isNotEmpty() }
                openLibraryPage("Playlists"); onNodeWithText("Evening").performClick()
                val orders = listOf(
                    "Title" to listOf(tracks[1].id, tracks[0].id, tracks[0].id, tracks[2].id),
                    "Artist" to listOf(tracks[1].id, tracks[2].id, tracks[0].id, tracks[0].id),
                    "Album" to listOf(tracks[1].id, tracks[0].id, tracks[0].id, tracks[2].id),
                    "Recently added" to listOf(tracks[1].id, tracks[2].id, tracks[0].id, tracks[0].id),
                    "Custom order" to custom)
                for ((sort, expected) in orders) {
                    onNodeWithContentDescription("Playlist song order").performScrollTo().performClick()
                    onNode(hasText(sort) and hasAnyAncestor(isPopup())).performClick()
                    onNodeWithContentDescription("Play playlist").performClick()
                    waitUntil(timeoutMillis = 3_000) { controller.state.value.queue.entries.map { it.trackId } == expected }
                    runBlocking { controller.pause().join() }
                }
                onNodeWithContentDescription("Playlist song order").performClick()
                onNodeWithContentDescription("Playlist sort direction").performClick()
                onNodeWithContentDescription("Play playlist").performClick()
                waitUntil(timeoutMillis = 3_000) { controller.state.value.queue.entries.map { it.trackId } == custom.reversed() }
                runBlocking { controller.pause().join() }
                onNodeWithContentDescription("Shuffle playlist").performClick().assertIsSelected()
                onNodeWithContentDescription("Play playlist").performClick()
                waitUntil(timeoutMillis = 3_000) { controller.state.value.queue.unshuffledEntryIds != null }
                kotlin.test.assertEquals(custom.sorted(), controller.state.value.queue.entries.map { it.trackId }.sorted())
                runBlocking { controller.pause().join() }
            }
            runBlocking { controller.closeAndJoin() }; store.close()
            store = openMusicStore(database); controller = player()
            runComposeUiTest {
                setContent { MusicPlayerApp(controller) }
                waitUntil(timeoutMillis = 3_000) { controller.state.value.playlists.isNotEmpty() }
                openLibraryPage("Playlists"); onNodeWithText("Evening").performClick()
                onNodeWithContentDescription("Shuffle playlist").assertIsSelected()
                onNodeWithContentDescription("Playlist song order").assert(SemanticsMatcher.expectValue(
                    androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "Custom order · Descending"))
                onNodeWithContentDescription("Play playlist").performClick()
                waitUntil(timeoutMillis = 3_000) { controller.state.value.queue.unshuffledEntryIds != null }
                kotlin.test.assertEquals(custom.sorted(), controller.state.value.queue.entries.map { it.trackId }.sorted())
            }
        } finally { runBlocking { controller.closeAndJoin() }; store.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun playlistArtworkTitleAndDescriptionCanBeEditedAndRestoreAfterRestart() {
        val directory = Files.createTempDirectory("playlist-details")
        val database = directory.resolve("music.db").toString()
        var store = openMusicStore(database)
        val artwork = ArtworkLibrary(directory.resolve("artwork").toString())
        runBlocking { Playlists(store).create("Evening", emptyList()) }
        fun player() = MusicController(MusicLibrary(store), PlaybackQueue(store), MpvPlaybackEngine("null"),
            playlists = Playlists(store), artwork = artwork)
        var controller = player()
        val bytes = coverPng(0xFF0000)
        try {
            runComposeUiTest {
                setContent { MusicPlayerApp(controller, artworkPicker = ArtworkPicker { bytes }) }
                waitUntil(timeoutMillis = 3_000) { controller.state.value.playlists.isNotEmpty() }
                openLibraryPage("Playlists")
                onNodeWithText("Evening").performClick()
                onNodeWithContentDescription("Playlist options").performClick()
                onNodeWithText("Edit playlist").performClick()
                onNodeWithContentDescription("Playlist title").performTextReplacement("After hours")
                onNodeWithContentDescription("Playlist description").performTextInput("Music for late evenings")
                onNodeWithText("Change cover").performClick()
                onNodeWithText("Save").performClick()
                waitUntil(timeoutMillis = 3_000) { controller.state.value.playlists.single().name == "After hours" }
                onNodeWithText("Music for late evenings").assertIsDisplayed()
                val pixels = onNodeWithContentDescription("Playlist artwork: After hours").captureToImage().toPixelMap()
                assertTrue(pixels[pixels.width / 2, pixels.height / 2].red > .8f)
            }
            runBlocking { controller.closeAndJoin() }; store.close()
            store = openMusicStore(database); controller = player()
            runComposeUiTest {
                setContent { MusicPlayerApp(controller) }
                waitUntil(timeoutMillis = 3_000) { controller.state.value.playlists.isNotEmpty() }
                openLibraryPage("Playlists")
                onNodeWithText("After hours").performClick()
                onNodeWithText("Music for late evenings").assertIsDisplayed()
                val pixels = onNodeWithContentDescription("Playlist artwork: After hours").captureToImage().toPixelMap()
                val center = pixels[pixels.width / 2, pixels.height / 2]
                assertTrue(center.red > .8f && center.green < .2f, "The custom artwork must survive restart")
            }
        } finally { runBlocking { controller.closeAndJoin() }; store.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun aServerPlaylistCoverReplacesSongArtworkUntilACustomCoverIsChosen() = withUiLibrary {
        val artwork = ArtworkLibrary(directory.resolve("artwork").toString())
        val playlist = runBlocking {
            val track = library.importTrack(TrackMetadata("Song"), TrackSource("local", SourceKind.LOCAL, "/music/song.flac"))
            artwork.save(track.id, coverPng(0x0000FF))
            Playlists(store).create("Evening", listOf(track.id)).also { artwork.save("server-playlist-cover:${it.id}", coverPng(0x00FF00)) }
        }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"),
            playlists = Playlists(store), artwork = artwork).closing()
        runComposeUiTest {
            setContent { MusicPlayerApp(controller, artworkPicker = ArtworkPicker { coverPng(0xFF0000) }) }
            waitUntil(timeoutMillis = 3_000) { controller.state.value.artwork.containsKey("server-playlist-cover:${playlist.id}") }
            openLibraryPage("Playlists")
            onNodeWithText("Evening").performClick()
            fun center() = onNodeWithContentDescription("Playlist artwork: Evening").captureToImage().toPixelMap().let { it[it.width / 2, it.height / 2] }
            assertTrue(center().let { it.green > .8f && it.blue < .2f }, "The server cover must replace song artwork")
            onNodeWithContentDescription("Playlist options").performClick()
            onNodeWithText("Edit playlist").performClick()
            onNodeWithText("Change cover").performClick()
            onNodeWithText("Save").performClick()
            waitUntil(timeoutMillis = 3_000) { controller.state.value.artwork.containsKey("playlist:${playlist.id}") }
            waitForIdle()
            assertTrue(center().let { it.red > .8f && it.green < .2f }, "A custom cover must replace the server cover")
        }
    }
}
