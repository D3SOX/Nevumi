package me.d3sox.nevumi.ui

import me.d3sox.nevumi.testing.*
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import kotlinx.coroutines.runBlocking
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.playlists.Playlists
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.settings.MusicPreferences
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class LibraryHeaderUiTest {
    @Test fun portraitHeaderFollowsNavigationAndPlaylistEdits() = checkHeader(Size(390f, 844f), "portrait")
    @Test fun desktopHeaderFollowsNavigationAndPlaylistEdits() = checkHeader(Size(1100f, 900f), "desktop")

    private fun checkHeader(size: Size, name: String) = withUiLibrary {
        val playlists = Playlists(store)
        val preferences = MusicPreferences(store)
        val title = "An evening playlist with a very long name for quiet weekends"
        val (songs, playlist) = runBlocking {
            preferences.update { it.copy(libraryTabs = LibraryTab.entries, startupTab = LibraryTab.SONGS) }
            val songs = (1..3).map { index ->
                library.importTrack(TrackMetadata("Song $index", artist = "Evening artist", album = "Evening album",
                    albumArtist = "Evening album artist", genres = listOf("Evening genre"), folder = "Evening folder"),
                    TrackSource("local:$index", SourceKind.LOCAL, "/music/$index.flac"))
            }
            library.setFavorite(songs.first().id, true)
            playlists.create("Evening mixes ▸ Shared songs", listOf(songs[0].id, songs[1].id, songs[0].id))
            playlists.create("Evening mixes ▸ Nested ▸ Another mix", listOf(songs[1].id))
            playlists.create("Empty mixes ▸ Empty playlist", emptyList())
            songs to playlists.create(title, listOf(songs.first().id, songs.first().id))
        }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"),
            playlists = playlists, preferences = preferences).closing()
        runSkikoComposeUiTest(size = size) {
            setContent { MusicPlayerApp(controller) }
            waitForStartup(controller)
            // The app shows a copy of the controller state, which can be a moment behind it.
            fun header(description: String): SemanticsNodeInteraction {
                val expected = hasTestTag("library-header") and hasContentDescriptionExactly(description)
                waitUntil("The header reads \"$description\"", timeoutMillis = 5_000) { onAllNodes(expected).fetchSemanticsNodes().isNotEmpty() }
                return onNode(expected)
            }
            header("Songs, 3 songs")
            openLibraryPage("Favorites")
            header("Favorites, 1 song")
            runBlocking { controller.updatePreferences { it.copy(sourceFilter = SourceKind.LOCAL) }.join() }
            header("Favorites, 1 of 1 song").assertHasClickAction().performClick()
            onNodeWithText("Cancel").performClick()
            runBlocking { controller.updatePreferences { it.copy(sourceFilter = null) }.join() }
            for ((tab, collection) in listOf("Albums" to "Evening album", "Artists" to "Evening artist",
                "Album artists" to "Evening album artist", "Genres" to "Evening genre", "Folders" to "Evening folder")) {
                openLibraryPage(tab)
                onNodeWithText(collection).performClick()
                header("$collection, 3 songs")
                assertLibraryBackInHeader()
                if (tab == "Albums") {
                    capture("album-header-$name")
                    onNode(hasScrollToIndexAction()).performScrollToIndex(3)
                    assertLibraryBackInHeader()
                }
                onNodeWithContentDescription("Back").performClick()
                header("$tab, 3 songs")
                onNodeWithContentDescription("Back").assertDoesNotExist()
                onNodeWithContentDescription("Nevumi logo").assertIsDisplayed()
            }
            openLibraryPage("Playlists")
            header("Playlists")
            onNodeWithText(title).performClick()
            header("$title, 2 songs")
            assertLibraryBackInHeader()
            onNodeWithContentDescription("Settings").assertIsDisplayed()
            capture("playlist-header-$name")
            onNodeWithContentDescription("Playlist options").performClick()
            onNodeWithText("Rearrange").performClick()
            assertLibraryBackInHeader()
            onNodeWithContentDescription("Finish rearranging").performClick()
            assertLibraryBackInHeader()
            runBlocking { controller.removePlaylistTrack(playlist.id, 0).join() }
            header("$title, 1 song")
            openLibraryPage("Songs")
            header("Songs, 3 songs")
            openLibraryPage("Playlists")
            header("$title, 1 song")
            runBlocking { controller.removePlaylistTrack(playlist.id, 0).join() }
            header("$title, 0 songs")
            onNodeWithContentDescription("Back").performClick()
            header("Playlists")
            onNodeWithText("Evening mixes").performClick()
            header("Evening mixes, 2 songs")
            assertLibraryBackInHeader()
            assertLibraryTitle("Evening mixes")
            onNodeWithText("Evening mixes").assertDoesNotExist()
            capture("playlist-folder-header-$name")
            onNodeWithText("Nested").performClick()
            header("Evening mixes ▸ Nested, 1 song")
            assertLibraryBackInHeader()
            onNodeWithContentDescription("Back").performClick()
            header("Evening mixes, 2 songs")
            onNodeWithContentDescription("Back").performClick()
            header("Playlists")
            onNodeWithContentDescription("Back").assertDoesNotExist()
            onNodeWithContentDescription("Nevumi logo").assertIsDisplayed()
            onNodeWithText("Empty mixes").performClick()
            header("Empty mixes, 0 songs")
            openLibraryPage("Home")
            waitUntil(timeoutMillis = 5_000) { onAllNodes(hasClickLabel("Open mix: Favorites mix")).fetchSemanticsNodes().isNotEmpty() }
            onNode(hasClickLabel("Open mix: Favorites mix")).performClick()
            header("Favorites mix, 1 song")
            assertLibraryBackInHeader()
            assertLibraryTitle("Favorites mix")
            onNodeWithText("Favorites mix").assertDoesNotExist()
            capture("home-mix-header-$name")
            onNodeWithContentDescription("Back").performClick()
            header("Home")
            onNodeWithContentDescription("Back").assertDoesNotExist()
            openLibraryPage("History")
            header("History, 0 songs")
            openLibraryPage("Favorites")
            runBlocking { controller.setFavorite(songs.first().id, false).join() }
            header("Favorites, 0 songs")
        }
    }

    private fun ComposeUiTest.capture(name: String) {
        mainClock.advanceTimeByFrame()
        waitForIdle()
        captureUiSnapshot(name)
    }
}
