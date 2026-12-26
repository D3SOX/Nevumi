package me.d3sox.nevumi.ui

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
import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.playlists.Playlists
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.storage.openMusicStore
import me.d3sox.nevumi.youtube.*
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

/** The library stays composed behind the pages above it, so what it started goes on there. */
@OptIn(ExperimentalTestApi::class)
class CoveredLibraryUiTest {
    private open class FakeYouTube : YouTubeSource {
        override suspend fun browse(link: YouTubeLink) = YouTubeBrowsePage("")
        override suspend fun search(query: String, kind: YouTubeSearchKind, continuation: YouTubeContinuation?) = YouTubePage(emptyList(), null)
        override suspend fun page(videoId: String, kind: YouTubeCollectionKind): YouTubeCollection? = null
        override suspend fun browseMore(continuation: YouTubeContinuation) = YouTubePage(emptyList(), null)
        override suspend fun audio(videoId: String, fresh: Boolean) = YouTubeAudio("https://media.test/$videoId", "audio/mp4", 1, 128)
        override fun playbackLocation(videoId: String) = "http://127.0.0.1:9/$videoId"
        override suspend fun artwork(url: String) = ByteArray(0)
    }

    @Test
    fun anImportThatEndsBehindSettingsShowsItsResultOnceTheLibraryIsBack() {
        val directory = Files.createTempDirectory("covered-import-ui")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val picked = CompletableDeferred<PlaylistDocument?>()
        val files = object : PlaylistFiles {
            override suspend fun open() = picked.await()
            override suspend fun save(name: String, text: String) = false
        }
        val controller = MusicController(MusicLibrary(store), PlaybackQueue(store), MpvPlaybackEngine("null"), playlists = Playlists(store))
        try {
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
        } finally { runBlocking { controller.closeAndJoin() }; store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun aFollowedPlaylistCatchesUpWhenTheLibraryIsBack() {
        val directory = Files.createTempDirectory("covered-follow-ui")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val library = MusicLibrary(store)
        val playlists = Playlists(store, library = library)
        val preferences = MusicPreferences(store)
        runBlocking {
            preferences.update { it.copy(youTube = true) }
            playlists.follow(YouTubeLink("VLPLroad"), "Road Mix", "", emptyList())
        }
        val browsed = AtomicInteger()
        // The connection is lost when the playlist opens, so the update is due again right away.
        val source = object : FakeYouTube() {
            override suspend fun browse(link: YouTubeLink): YouTubeBrowsePage {
                browsed.incrementAndGet()
                throw YouTubeException("Could not reach YouTube. Check your connection.")
            }
        }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), playlists = playlists, preferences = preferences,
            youTube = source)
        try {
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
        } finally { runBlocking { controller.closeAndJoin() }; store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun coveringAPageEndsItsYouTubeLookup() {
        val directory = Files.createTempDirectory("covered-lookup-ui")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val preferences = MusicPreferences(store)
        runBlocking { preferences.update { it.copy(youTube = true) } }
        val lookup = MutableStateFlow("")
        val source = object : FakeYouTube() {
            override suspend fun page(videoId: String, kind: YouTubeCollectionKind): YouTubeCollection? {
                lookup.value = "started"
                try { awaitCancellation() } finally { lookup.value = "ended" }
            }
        }
        val controller = MusicController(MusicLibrary(store), PlaybackQueue(store), MpvPlaybackEngine("null"), preferences = preferences, youTube = source)
        try {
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
        } finally { runBlocking { controller.closeAndJoin() }; store.close(); directory.toFile().deleteRecursively() }
    }
}
