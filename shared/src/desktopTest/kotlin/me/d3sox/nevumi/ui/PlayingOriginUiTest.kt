package me.d3sox.nevumi.ui

import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.graphics.toArgb
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.playlists.Playlists
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.queue.QueueAction
import me.d3sox.nevumi.storage.openMusicStore
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import org.jetbrains.compose.resources.getString

@OptIn(ExperimentalTestApi::class)
class PlayingOriginUiTest {
    @Test fun playingFromShowsTheSelectedLiveQueueAndOpensItsContents() {
        val directory = Files.createTempDirectory("playing-live-queue-ui")
        val store = openMusicStore(directory.resolve("music.db").toString())
        val library = MusicLibrary(store)
        val audio = Path.of(System.getProperty("nevumi.testRoot"), "androidApp/src/androidTest/assets/fixture.flac").toString()
        val songs = runBlocking { (1..2).map { index ->
            library.importTrack(TrackMetadata("Song $index", durationMs = 3_000),
                TrackSource("source:$index", SourceKind.LOCAL, audio))
        } }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"))
        try {
            runComposeUiTest {
                setContent { MusicPlayerApp(controller) }
                waitForLibrary(controller)
                runBlocking {
                    controller.playTrack(songs[0].id, listOf(songs[0].id), contextName = "My album").join()
                    controller.pause().join()
                    controller.saveQueue("Evening mix").join()
                }
                waitUntil(timeoutMillis = 3_000) { controller.state.value.savedQueues.isNotEmpty() }
                val savedId = requireNotNull(controller.state.value.queue.selectedSavedQueueId)
                onNodeWithTag("mini-player").performClick()
                fun header(name: String) = onNode(hasText(name) and hasAnyAncestor(hasContentDescription("Playing context")), useUnmergedTree = true)
                header("Evening mix").assertIsDisplayed()
                System.getenv("NEVUMI_UI_SNAPSHOTS")?.let { output ->
                    val pixels = onNodeWithTag("now-playing").captureToImage().toPixelMap()
                    val image = java.awt.image.BufferedImage(pixels.width, pixels.height, java.awt.image.BufferedImage.TYPE_INT_ARGB)
                    for (y in 0 until pixels.height) for (x in 0 until pixels.width) image.setRGB(x, y, pixels[x, y].toArgb())
                    javax.imageio.ImageIO.write(image, "png", Path.of(output).also(Files::createDirectories).resolve("now-playing-live-queue.png").toFile())
                }
                onNodeWithContentDescription("Playing context").performClick()
                onNode(hasText("Evening mix") and hasAnyAncestor(hasTestTag("queue-header"))).assertIsDisplayed()
                onNodeWithTag("queue-mini-player").performClick()
                runBlocking { controller.renameSavedQueue(savedId, "Night mix").join() }
                waitUntil(timeoutMillis = 3_000) { controller.state.value.savedQueues.any { it.name == "Night mix" } }
                header("Night mix").assertIsDisplayed()
                runBlocking {
                    controller.enqueue(listOf(songs[1].id), QueueAction.PLAY_NEXT).join()
                    controller.skip(1).join()
                    controller.pause().join()
                }
                header("Night mix").assertIsDisplayed()
                runBlocking { controller.detachSavedQueue().join() }
                header("Up next").assertIsDisplayed()
                runBlocking { controller.loadSavedQueue(savedId, confirmed = true).join() }
                header("Night mix").assertIsDisplayed()
                runBlocking { controller.removeSavedQueue(savedId).join() }
                header("Up next").assertIsDisplayed()
                runBlocking { controller.playTrack(songs[0].id, contextName = "My album", confirmed = true).join(); controller.pause().join() }
                header("My album").assertIsDisplayed()
                kotlin.test.assertNull(controller.state.value.error)
            }
        } finally { runBlocking { controller.closeAndJoin() }; store.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun playingFromOpensTheAlbumOrPlaylistAtTheCurrentTrack() {
        val directory = Files.createTempDirectory("playing-origin-ui")
        val store = openMusicStore(directory.resolve("music.db").toString())
        val library = MusicLibrary(store)
        val playlists = Playlists(store)
        val audio = Path.of(System.getProperty("nevumi.testRoot"), ".test-environment", "music", "Fixture Artist", "Fixture Album", "01 Northern Light.flac").toString()
        val songs = runBlocking { (0 until 30).map { index ->
            library.importTrack(TrackMetadata("Song %02d".format(index), "Test artist", "Test album", trackNumber = index + 1, durationMs = 3_000),
                TrackSource("source:$index", SourceKind.LOCAL, audio))
        }.also { playlists.create("Night mix", it.map { song -> song.id }) } }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), playlists = playlists)
        try {
            runComposeUiTest {
                setContent { MusicPlayerApp(controller) }
                waitUntil(timeoutMillis = 3_000) { controller.state.value.started }
                for ((page, title) in listOf("Albums" to "Test album", "Playlists" to "Night mix")) {
                    openLibraryPage(page); onNodeWithText(title).performClick()
                    onNode(hasScrollAction()).performScrollToIndex(26)
                    onNodeWithTag("track-row:${songs[25].id}").performClick()
                    waitUntil(timeoutMillis = 3_000) { controller.state.value.queue.currentTrackId == songs[25].id }
                    runBlocking { controller.pause().join() }
                    onNodeWithTag("mini-player").performClick()
                    onNodeWithContentDescription("Playing context").performClick()
                    onNodeWithTag("track-row:${songs[25].id}").assertIsDisplayed()
                    kotlin.test.assertEquals(page, runBlocking { getString(controller.state.value.preferences.lastLibraryTab.label) })
                    onNode(hasScrollAction()).performScrollToIndex(1)
                    onNodeWithTag("track-row:${songs[0].id}").assertIsDisplayed()
                    openLibraryPage("Recently added")
                    onNodeWithContentDescription("Settings").performClick()
                    onNodeWithContentDescription("Back").performClick()
                    waitUntil(timeoutMillis = 3_000) { controller.state.value.preferences.lastLibraryTab == LibraryTab.RECENT }
                    val recent = (hasText("Recently added") or hasContentDescription("Recently added")) and hasClickAction()
                    if (onAllNodes(recent).fetchSemanticsNodes().isNotEmpty()) onNode(recent).assertIsSelected()
                    else onNodeWithText("More").assertIsSelected()
                    openLibraryPage(page)
                    if (onAllNodesWithTag("track-row:${songs[0].id}").fetchSemanticsNodes().isEmpty() &&
                        onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty()) onNodeWithText(title).performClick()
                    onNodeWithTag("track-row:${songs[0].id}").assertIsDisplayed()
                }
            }
        } finally { runBlocking { controller.closeAndJoin() }; store.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun theTitleOpensWhereTheSongWasQueuedFromRatherThanWhatTheQueuePlays() {
        val directory = Files.createTempDirectory("playing-song-origin-ui")
        val store = openMusicStore(directory.resolve("music.db").toString())
        val library = MusicLibrary(store)
        val playlists = Playlists(store)
        val audio = Path.of(System.getProperty("nevumi.testRoot"), "androidApp/src/androidTest/assets/fixture.flac").toString()
        val songs = runBlocking { (0 until 4).map { index ->
            library.importTrack(TrackMetadata("Song $index", "Test artist", if (index < 2) "Test album" else "Other album",
                trackNumber = index + 1, durationMs = 3_000), TrackSource("source:$index", SourceKind.LOCAL, audio))
        }.also { playlists.create("Night mix", listOf(it[3].id)) } }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), playlists = playlists)
        try {
            runComposeUiTest {
                setContent { MusicPlayerApp(controller) }
                waitUntil(timeoutMillis = 3_000) { controller.state.value.started && controller.state.value.playlists.isNotEmpty() }
                openLibraryPage("Albums"); onNodeWithText("Test album").performClick()
                onNodeWithTag("track-row:${songs[0].id}").performClick()
                waitUntil(timeoutMillis = 3_000) { controller.state.value.queue.currentTrackId == songs[0].id }
                runBlocking { controller.pause().join() }
                openLibraryPage("Playlists"); onNodeWithText("Night mix").performClick()
                onNodeWithContentDescription("Playlist options").performClick()
                onNodeWithText("Play next", substring = false).performClick()
                waitUntil(timeoutMillis = 3_000) { controller.state.value.queue.upNext.size == 1 }
                runBlocking { controller.skip(1).join(); controller.pause().join() }
                openLibraryPage("Albums")
                onNodeWithTag("mini-player").performClick()
                // The queue still plays the album, but this song came from the playlist.
                onNodeWithTag("now-playing-title").performClick()
                waitUntil(timeoutMillis = 3_000) { controller.state.value.preferences.lastLibraryTab == LibraryTab.PLAYLISTS }
                onNodeWithTag("track-row:${songs[3].id}").assertIsDisplayed()
                // Back on the album's own song, the title opens the album.
                runBlocking { controller.skip(1).join(); controller.pause().join() }
                waitUntil(timeoutMillis = 3_000) { controller.state.value.queue.currentTrackId == songs[1].id }
                onNodeWithTag("mini-player").performClick()
                onNodeWithTag("now-playing-title").performClick()
                waitUntil(timeoutMillis = 3_000) { controller.state.value.preferences.lastLibraryTab == LibraryTab.ALBUMS }
                onNodeWithTag("track-row:${songs[1].id}").assertIsDisplayed()
                // Queued again from the player's menu, the song still opens its album.
                openLibraryPage("Playlists")
                waitUntil(timeoutMillis = 3_000) { controller.state.value.preferences.lastLibraryTab == LibraryTab.PLAYLISTS }
                onNodeWithTag("mini-player").performClick()
                onNodeWithContentDescription("Track options: Song 1").performClick()
                onNodeWithText("Play next", substring = false).performScrollTo().performClick()
                waitUntil(timeoutMillis = 3_000) { controller.state.value.queue.upNext.size == 1 }
                runBlocking { controller.skip(1).join(); controller.pause().join() }
                onNodeWithTag("now-playing-title").performClick()
                waitUntil(timeoutMillis = 3_000) { controller.state.value.preferences.lastLibraryTab == LibraryTab.ALBUMS }
                onNodeWithTag("track-row:${songs[1].id}").assertIsDisplayed()
            }
        } finally { runBlocking { controller.closeAndJoin() }; store.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun theArtistOpensItsPageOrAsksWhichOfSeveral() {
        val directory = Files.createTempDirectory("playing-artist-ui")
        val store = openMusicStore(directory.resolve("music.db").toString())
        val library = MusicLibrary(store)
        val audio = Path.of(System.getProperty("nevumi.testRoot"), "androidApp/src/androidTest/assets/fixture.flac").toString()
        val songs = runBlocking { listOf("Solo artist", "Nova feat. Echo").mapIndexed { index, artist ->
            library.importTrack(TrackMetadata("Song $index", artist, durationMs = 3_000), TrackSource("source:$index", SourceKind.LOCAL, audio))
        } }
        // A station that names a library artist still shows what it plays now, so its line opens nothing.
        // Its stream needs a server, so a file stands in for the audio.
        val station = runBlocking { library.importTrack(TrackMetadata("Station", "Solo artist"), TrackSource("radio:1", SourceKind.RADIO, audio))
            .let { library.importTrack(it.metadata, TrackSource("station-file", SourceKind.LOCAL, audio), linkTo = it.id) } }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"))
        try {
            runComposeUiTest {
                setContent { MusicPlayerApp(controller) }
                waitForLibrary(controller)
                fun play(track: Track) {
                    runBlocking { controller.playTrack(track.id, listOf(track.id), confirmed = true).join(); controller.pause().join() }
                    onNodeWithTag("mini-player").performClick()
                }
                play(songs[0])
                onNodeWithTag("now-playing-artist").assertHasClickAction().performClick()
                waitUntil(timeoutMillis = 3_000) { controller.state.value.preferences.lastLibraryTab == LibraryTab.ARTISTS }
                onNode(hasText("Solo artist") and !hasClickAction()).assertIsDisplayed()
                play(songs[1])
                onNodeWithTag("now-playing-artist").performClick()
                onNodeWithText("Echo").performClick()
                onNode(hasText("Echo") and !hasClickAction()).assertIsDisplayed()
                onNodeWithTag("track-row:${songs[1].id}").assertIsDisplayed()
                play(station)
                waitUntil(timeoutMillis = 3_000) { onAllNodes(hasTestTag("now-playing-artist") and hasText("Solo artist")).fetchSemanticsNodes().isEmpty() }
                onNodeWithTag("now-playing-artist").assertHasNoClickAction()
            }
        } finally { runBlocking { controller.closeAndJoin() }; store.close(); directory.toFile().deleteRecursively() }
    }
}
