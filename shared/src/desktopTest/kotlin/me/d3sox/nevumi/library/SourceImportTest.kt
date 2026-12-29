package me.d3sox.nevumi.library

import me.d3sox.nevumi.testing.*
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.system.DesktopSystem
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

class SourceImportTest {
    @Test
    fun folderChangesAppearWhileTheAppIsOpenWithoutMovingThePausedPlayhead() = withLibrary {
        org.junit.Assume.assumeTrue("SystemServicesTest covers the other systems", DesktopSystem.current == DesktopSystem.LINUX)
        val music = Files.createDirectory(directory.resolve("music"))
        val fixtures = fixtureAlbum
        Files.copy(fixtures.resolve("01 Northern Light.flac"), music.resolve("first.flac"))
        val track = LocalFiles(library).scan(music.toString()).single()
        val player = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), localSources = WatchingLocalFiles(library)).closing()
        player.playTrack(track.id, listOf(track.id)).join()
        player.pause().join()
        player.seek(1_000).join()
        withTimeout(3_000) { player.state.first { !it.playback.playing && it.playback.positionMs in 990..1100 } }
        val queue = player.queue.snapshot()
        Files.copy(fixtures.resolve("02 Long Way Home.mp3"), music.resolve("second.mp3"))
        val updated = withTimeout(5_000) { player.state.first { it.tracks.any { track -> track.metadata.title == "Long Way Home" } } }
        assertEquals(queue.entries, updated.queue.entries)
        assertEquals(queue.currentEntryId, updated.playback.entryId)
        assertEquals(false, updated.playback.playing)
        assertEquals(true, updated.playback.positionMs in 990..1100)
    }

    @Test
    fun aFavoriteChangedInTheLibraryAppearsInThePlayerWithoutReloading() = withLibrary {
        val track = library.importTrack(TrackMetadata("Favorite from another screen"),
            TrackSource("local-favorite", SourceKind.LOCAL, "/music/favorite.flac"))
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null")).closing()
        controller.awaitStartup()
        library.setFavorite(track.id, true)
        val updated = withTimeout(3_000) { controller.state.first { it.tracks.single().favorite } }
        assertEquals(track.id, updated.tracks.single().id)
    }

    @Test
    fun addingALocalFolderKeepsExistingServerMusicAndTheQueue() = withLibrary {
        val queue = PlaybackQueue(store)
        val remote = library.importTrack(TrackMetadata("Server original"), TrackSource("server-original", SourceKind.SERVER, "opaque"))
        queue.replace(listOf(remote.id))
        val controller = MusicController(library, queue, MpvPlaybackEngine("null"), localSources = LocalFiles(library)).closing()
        controller.importSource(fixtureMusic.toString()).join()

        assertEquals(setOf("Long Way Home", "Northern Light", "Night Walk", "Server original") to remote.id,
            controller.state.value.tracks.map { it.metadata.title }.toSet() to queue.snapshot().currentTrackId)
    }
}
