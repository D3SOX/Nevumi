package me.d3sox.nevumi.ui

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.d3sox.nevumi.app.ActionNotice
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.downloads.*
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.playlists.Playlist
import me.d3sox.nevumi.playlists.Playlists
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.soundcloud.*
import me.d3sox.nevumi.youtube.*
import me.d3sox.nevumi.storage.openMusicStore
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class DownloadsScreenUiTest {
    @Test fun theChosenGroupStaysPutAndSearchStaysWhileItFilters() {
        val directory = Files.createTempDirectory("tabs")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val controller = MusicController(MusicLibrary(store), PlaybackQueue(store), MpvPlaybackEngine("null"))
        val tracks = (0..20).map { Track("t$it", TrackMetadata("Song $it", "Artist"), emptyList()) }
        val downloads = tracks.associate { it.id to DownloadRecord(it.id, DownloadStatus.COMPLETE, sizeBytes = 2_000_000) }
        val playlist = PlaylistDownloadProgress(Playlist("p", "Mix", emptyList(), autoDownload = true), 1, 1, 1f)
        val job = SoundCloudJob("j", SoundCloudTrack(1, "", "Gate Song", "DJ"), ScGateDestination.CLIENT, ScGateFormat.MP3_320, "http://x",
            state = SoundCloudJobState.NEEDS_TAGS)
        var state by mutableStateOf(controller.state.value.copy(tracks = tracks, downloads = downloads, playlistDownloads = listOf(playlist), soundCloudJobs = listOf(job)))
        try {
            var arriving by mutableStateOf(state.copy(downloads = emptyMap(), playlistDownloads = emptyList(), soundCloudJobs = emptyList()))
            runComposeUiTest {
                setContent { MaterialTheme { DownloadsScreen(arriving, controller) {} } }
                waitForIdle()
                arriving = arriving.copy(downloads = downloads)
                waitForIdle()
                // A playlist that starts downloading while the page is open does not take it over.
                arriving = arriving.copy(playlistDownloads = listOf(playlist))
                waitForIdle()
                onNodeWithText("Mix").assertDoesNotExist()
                onNodeWithText("Song 0").assertExists()
            }
            runComposeUiTest {
                setContent { MaterialTheme { CompositionLocalProvider(LocalArtworkPicker provides ArtworkPicker { null }) { DownloadsScreen(state, controller) {} } } }
                onNodeWithText("Gate Song").assertExists()
                onNodeWithContentDescription("Check tags: Gate Song", substring = true).performClick()
                waitForIdle()
                onNodeWithText("Mix").assertDoesNotExist()
                // The tags were saved elsewhere, so the editor closes and the page comes back.
                state = state.copy(soundCloudJobs = listOf(job.copy(state = SoundCloudJobState.COMPLETE)))
                waitForIdle()
                onNodeWithText("Gate Song").assertExists()
                onNodeWithText("Mix").assertDoesNotExist()
                onNodeWithText("Songs · 21").performClick()
                onNodeWithText("Search songs").performTextInput("Song 1")
                waitForIdle()
                state = state.copy(downloads = downloads - "t20" - "t19")
                waitForIdle()
                onNodeWithText("Search songs").assertExists()
                onNodeWithText("Song 10").assertExists()
                onNodeWithText("Song 2").assertDoesNotExist()
                // A library refresh that renames an artist updates the results without changing the order of songs.
                onNodeWithText("Search songs").performTextReplacement("fan")
                waitForIdle()
                state = state.copy(tracks = tracks.map { if (it.id == "t0") it.copy(metadata = it.metadata.copy(artist = "Big fan")) else it })
                waitForIdle()
                onNodeWithText("Song 0").assertExists()
            }
        } finally { runBlocking { controller.closeAndJoin() }; store.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun aNoticeOpensTheGroupOfItsDownload() {
        val directory = Files.createTempDirectory("focus")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val controller = MusicController(MusicLibrary(store), PlaybackQueue(store), MpvPlaybackEngine("null"))
        val playlist = PlaylistDownloadProgress(Playlist("p", "Mix", emptyList(), autoDownload = true), 0, 1, 0f)
        val video = YouTubeJob("y", YouTubeTrack("v", "Tube Song", "Band"), YouTubeDestination.DEVICE, YouTubeJobState.DOWNLOADING)
        val job = SoundCloudJob("j", SoundCloudTrack(1, "", "Gate Song", "DJ"), ScGateDestination.CLIENT, ScGateFormat.MP3_320, "http://x",
            state = SoundCloudJobState.WORKING)
        val state = controller.state.value.copy(playlistDownloads = listOf(playlist), youTubeJobs = listOf(video), soundCloudJobs = listOf(job))
        try {
            var focus by mutableStateOf(DownloadsFocus(DownloadGroup.YOUTUBE, 1))
            var open by mutableStateOf(true)
            runComposeUiTest {
                // Navigation keeps the page's saved state while another page of the same depth is shown.
                setContent { MaterialTheme { val pages = rememberSaveableStateHolder()
                    if (open) pages.SaveableStateProvider("downloads") { DownloadsScreen(state, controller, focus) {} } } }
                // Nothing needs the user, so without the notice's group the page would open on playlists.
                onNodeWithText("Tube Song").assertExists()
                onNodeWithText("Mix").assertDoesNotExist()
                onNodeWithText("Playlists · 1").performClick()
                open = false
                waitForIdle()
                focus = DownloadsFocus(DownloadGroup.YOUTUBE, 2)
                open = true
                waitForIdle()
                onNodeWithText("Tube Song").assertExists()
                // Another notice switches the open page to its group.
                focus = DownloadsFocus(DownloadGroup.SOUNDCLOUD, 3)
                waitForIdle()
                onNodeWithText("Gate Song").assertExists()
                onNodeWithText("Tube Song").assertDoesNotExist()
            }
        } finally { runBlocking { controller.closeAndJoin() }; store.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun aDownloadedSongOpensInSongsOrJoinsAPlaylist() {
        val directory = Files.createTempDirectory("downloaded-song")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val library = MusicLibrary(store)
        val playlists = Playlists(store)
        val (gate, tube) = runBlocking {
            playlists.create("Evening", emptyList())
            library.importTrack(TrackMetadata("Gate Song", "DJ"), TrackSource("gate", SourceKind.LOCAL, "/music/gate.mp3")) to
                library.importTrack(TrackMetadata("Tube Song", "Band"), TrackSource("tube", SourceKind.LOCAL, "/music/tube.opus"))
        }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), playlists = playlists)
        val job = SoundCloudJob("j", SoundCloudTrack(1, "", "Gate Song", "DJ"), ScGateDestination.CLIENT, ScGateFormat.MP3_320, "http://x",
            state = SoundCloudJobState.COMPLETE, trackId = gate.id)
        // The song this download added was deleted since, so there is nothing to show.
        val deleted = SoundCloudJob("d", SoundCloudTrack(2, "", "Gone Song", "DJ"), ScGateDestination.CLIENT, ScGateFormat.MP3_320, "http://x",
            state = SoundCloudJobState.COMPLETE, trackId = "missing")
        val video = YouTubeJob("y", YouTubeTrack("v", "Tube Song", "Band"), YouTubeDestination.DEVICE, YouTubeJobState.COMPLETE, trackId = tube.id)
        try {
            // A phone's width, where the job's buttons still fit on one line and the menu stays on screen.
            runSkikoComposeUiTest(Size(360f, 760f)) {
                waitUntil(timeoutMillis = 3_000) { controller.state.value.tracks.size == 2 && controller.state.value.playlists.size == 1 }
                val state = controller.state.value.copy(soundCloudJobs = listOf(job, deleted), youTubeJobs = listOf(video))
                var shown: String? = null
                var focus by mutableStateOf(DownloadsFocus(DownloadGroup.SOUNDCLOUD, 1))
                setContent { MaterialTheme { DownloadsScreen(state, controller, focus, showInSongs = { shown = it }) {} } }
                onAllNodesWithContentDescription("Track options: Gone Song").assertCountEquals(0)
                onAllNodesWithContentDescription("Play: Gone Song").assertCountEquals(0)
                captureUiSnapshot("downloads-soundcloud")
                onNodeWithContentDescription("Track options: Gate Song").performClick()
                captureUiSnapshot("downloads-soundcloud-menu", onAllNodes(isRoot()).onFirst())
                onNodeWithText("Show in songs").performClick()
                waitForIdle()
                assertEquals(gate.id, shown)
                onNodeWithContentDescription("Track options: Gate Song").performClick()
                onNodeWithText("Add to playlist").performClick()
                onNodeWithContentDescription("Playlist membership: Evening").performClick()
                onNodeWithText("Apply").performClick()
                waitUntil(timeoutMillis = 3_000) { controller.state.value.playlists.single().trackIds == listOf(gate.id) }
                focus = DownloadsFocus(DownloadGroup.YOUTUBE, 2)
                waitForIdle()
                captureUiSnapshot("downloads-youtube")
                onNodeWithContentDescription("Track options: Tube Song").performClick()
                onNodeWithText("Show in songs").performClick()
                waitForIdle()
                assertEquals(tube.id, shown)
            }
        } finally { runBlocking { controller.closeAndJoin() }; store.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun showingASongTheFiltersHideSaysSoInsteadOfWaiting() {
        val directory = Files.createTempDirectory("hidden-song")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val library = MusicLibrary(store)
        val (hidden, favorite) = runBlocking {
            library.importTrack(TrackMetadata("Hidden Song", "DJ"), TrackSource("hidden", SourceKind.LOCAL, "/music/hidden.mp3")) to
                library.importTrack(TrackMetadata("Favorite Song", "DJ"), TrackSource("favorite", SourceKind.LOCAL, "/music/favorite.mp3"))
        }
        val streamed = runBlocking { library.importTrack(TrackMetadata("Streamed Song", "Band"), TrackSource("streamed", SourceKind.YOUTUBE, "video")) }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), preferences = MusicPreferences(store))
        val notices = java.util.concurrent.CopyOnWriteArrayList<ActionNotice>()
        val listening = CoroutineScope(Dispatchers.Default).launch(start = CoroutineStart.UNDISPATCHED) { controller.notices.collect { notices += it } }
        try {
            runComposeUiTest {
                waitUntil(timeoutMillis = 3_000) { controller.state.value.tracks.size == 3 }
                runBlocking { controller.setFavorite(listOf(favorite.id, streamed.id), true).join() }
                controller.updatePreferences { it.copy(libraryFilter = LibraryQuery(favoritesOnly = true)) }
                waitUntil(timeoutMillis = 3_000) { controller.state.value.preferences.libraryFilter.favoritesOnly &&
                    controller.state.value.tracks.filter { it.favorite }.size == 2 }
                // Marking the favorite announced itself.
                waitUntil(timeoutMillis = 3_000) { notices.any { it.message.key == "notice_added_to_favorites" } }
                notices.clear()
                var destination by mutableStateOf(LibraryDestination(LibraryTab.SONGS, null, 1, hidden.id))
                setContent { MaterialTheme { CompositionLocalProvider(LocalArtworkPicker provides ArtworkPicker { null },
                    LocalLibraryFocusHandled provides { destination = destination.copy(trackId = null) }) {
                    LibraryScreens(controller.state.value, controller, destination = destination)
                } } }
                waitUntil(timeoutMillis = 3_000) { destination.trackId == null && notices.isNotEmpty() }
                assertEquals(listOf("notice_song_hidden_by_filters"), notices.map { it.message.key })
                // A song the filters show is scrolled to without a notice.
                destination = LibraryDestination(LibraryTab.SONGS, null, 2, favorite.id)
                waitUntil(timeoutMillis = 3_000) { destination.trackId == null }
                onNodeWithText("Favorite Song").assertExists()
                // A favorite that only streams is never in Songs, so the filters are not to blame for it.
                destination = LibraryDestination(LibraryTab.SONGS, null, 3, streamed.id)
                waitForIdle()
                assertEquals(1, notices.size)
            }
        } finally { listening.cancel(); runBlocking { controller.closeAndJoin() }; store.close(); directory.toFile().deleteRecursively() }
    }
}
