package me.d3sox.nevumi.ui

import me.d3sox.nevumi.testing.*
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.playlists.Playlists
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.youtube.*
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

/** The library stays composed behind the pages above it, so what it started goes on there. */
@OptIn(ExperimentalTestApi::class)
class CoveredLibraryUiTest {
    @Test
    fun anImportThatEndsBehindSettingsShowsItsResultOnceTheLibraryIsBack() = withUiLibrary {
        val picked = CompletableDeferred<PlaylistDocument?>()
        val files = object : PlaylistFiles {
            override suspend fun open() = picked.await()
            override suspend fun save(name: String, text: String) = false
        }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), playlists = Playlists(store)).closing()
        runComposeUiTest {
            setContent { MusicPlayerApp(controller, playlistFiles = files) }
            waitForStartup(controller)
            openLibraryPage("Playlists")
            onNodeWithContentDescription("Import M3U").performClick()
            onNodeWithContentDescription("Settings").performClick()
            onNodeWithTag("settings-page").assertIsDisplayed()
            picked.complete(PlaylistDocument("Evening", "#EXTM3U\nmissing.flac\n", "/music"))
            waitUntil(timeoutMillis = 5_000) { controller.state.value.playlists.size == 1 }
            waitForIdle()
            onNode(isDialog()).assertDoesNotExist()
            onNodeWithContentDescription("Back").performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodes(isDialog()).fetchSemanticsNodes().isNotEmpty() }
            onNodeWithText("missing.flac").assertIsDisplayed()
        }
    }

    @Test
    fun aFollowedPlaylistCatchesUpWhenTheLibraryIsBack() = withUiLibrary {
        val playlists = Playlists(store, library = library)
        val preferences = MusicPreferences(store)
        runBlocking {
            preferences.update { it.copy(youTube = true) }
            playlists.follow(YouTubeLink("VLPLroad"), "Road Mix", "", emptyList())
        }
        val browsed = AtomicInteger()
        // The connection is lost when the playlist opens, so the update is due again right away.
        val source = object : EmptyYouTube() {
            override suspend fun browse(link: YouTubeLink): YouTubeBrowsePage {
                browsed.incrementAndGet()
                throw YouTubeException("Could not reach YouTube. Check your connection.")
            }
        }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), playlists = playlists, preferences = preferences,
            youTube = source).closing()
        runComposeUiTest {
            setContent { MusicPlayerApp(controller) }
            waitForStartup(controller)
            openLibraryPage("Playlists")
            onNodeWithText("Road Mix").performClick()
            waitUntil(timeoutMillis = 5_000) { browsed.get() == 1 }
            onNodeWithContentDescription("Settings").performClick()
            waitForIdle()
            assertEquals(1, browsed.get())
            onNodeWithContentDescription("Back").performClick()
            waitUntil(timeoutMillis = 5_000) { browsed.get() == 2 }
        }
    }

    @Test
    fun coveringAPageEndsItsYouTubeLookup() = withUiLibrary {
        val preferences = MusicPreferences(store)
        runBlocking { preferences.update { it.copy(youTube = true) } }
        val lookup = MutableStateFlow("")
        val source = object : EmptyYouTube() {
            override suspend fun page(videoId: String, kind: YouTubeCollectionKind): YouTubeCollection? {
                lookup.value = "started"
                try { awaitCancellation() } finally { lookup.value = "ended" }
            }
        }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), preferences = preferences, youTube = source).closing()
        runComposeUiTest {
            var active by mutableStateOf(true)
            setContent {
                val state by controller.state.collectAsState()
                CompositionLocalProvider(LocalNavigationActive provides active) {
                    YouTubePageHost(state, controller) {
                        val open = LocalOpenYouTubeLinkedPage.current
                        Button({ open("aaaaaaaaaaa", YouTubeCollectionKind.ARTIST) }) { Text("Go to artist") }
                    }
                }
            }
            waitUntil(timeoutMillis = 15_000) { controller.state.value.preferences.youTube }
            onNodeWithText("Go to artist").performClick()
            waitUntil(timeoutMillis = 5_000) { lookup.value == "started" }
            active = false
            waitUntil(timeoutMillis = 5_000) { lookup.value == "ended" }
        }
    }
}
