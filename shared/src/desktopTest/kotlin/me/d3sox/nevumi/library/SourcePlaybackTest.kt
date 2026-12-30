package me.d3sox.nevumi.library

import me.d3sox.nevumi.testing.*
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.downloads.OfflineMusic
import me.d3sox.nevumi.downloads.DownloadStatus
import me.d3sox.nevumi.navidrome.NavidromeConnection
import me.d3sox.nevumi.navidrome.ServerCredentials
import me.d3sox.nevumi.navidrome.NavidromeClient
import me.d3sox.nevumi.playlists.Playlists
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp

class SourcePlaybackTest {
    @Test
    fun delayedLibraryUpdatesDoNotUndoNewFavoritesAndRatings()= withLibrary {
        val audio = northernLight
        val track = library.importTrack(TrackMetadata("Playing song"), TrackSource("local", SourceKind.LOCAL, audio.toString()))
        val other = library.importTrack(TrackMetadata("Another song"), TrackSource("other", SourceKind.LOCAL, audio.toString()))
        val recoveryStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseRecovery = kotlinx.coroutines.CompletableDeferred<Unit>()
        val files = LocalFileEdits(store, library, directory.resolve("backups").toString())
        val slowFiles = object : MusicFileEdits by files {
            override suspend fun recover() {
                recoveryStarted.complete(Unit)
                releaseRecovery.await()
            }
        }
        val loadingStarted = java.util.concurrent.CountDownLatch(1)
        val releaseLoading = java.util.concurrent.CountDownLatch(1)
        val decoder = MpvPlaybackEngine("null")
        val engine = object : me.d3sox.nevumi.playback.PlaybackEngine by decoder {
            override fun loadQueue(tracks: List<me.d3sox.nevumi.playback.PlayableTrack>, startIndex: Int,
                positionMs: Long, play: Boolean) {
                loadingStarted.countDown()
                check(releaseLoading.await(3, java.util.concurrent.TimeUnit.SECONDS))
                decoder.loadQueue(tracks, startIndex, positionMs, play)
            }
        }
        val controller = MusicController(library, PlaybackQueue(store), engine, fileEdits = slowFiles)
        try {
            withTimeout(3_000) { recoveryStarted.await() }
            val playing = controller.playTrack(track.id, listOf(track.id))
            check(loadingStarted.await(3, java.util.concurrent.TimeUnit.SECONDS))
            val favorite = controller.setFavorite(track.id, true)
            val rating = controller.setRating(track.id, 4)
            // Queue an observer snapshot behind the edits while the audio load holds the controller lock.
            library.importTrack(other.metadata.copy(title = "Updated song"), other.sources.single(), linkTo = other.id)
            kotlinx.coroutines.delay(300)
            val drained = controller.setRating(other.id, 1)
            releaseLoading.countDown()
            playing.join(); favorite.join(); rating.join(); drained.join()
            assertEquals(true, controller.state.value.tracks.first { it.id == track.id }.favorite)
            assertEquals(4, controller.state.value.tracks.first { it.id == track.id }.rating)
            assertEquals("Updated song", controller.state.value.tracks.first { it.id == other.id }.metadata.title)
        } finally {
            releaseLoading.countDown(); releaseRecovery.complete(Unit)
            controller.closeAndJoin()
        }
    }

    @Test
    fun startingMusicWhileFileRecoveryFinishesDoesNotReloadItPaused()= withLibrary {
        val audio = northernLight
        val track = library.importTrack(TrackMetadata("Startup song"), TrackSource("local", SourceKind.LOCAL, audio.toString()))
        val recoveryStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseRecovery = kotlinx.coroutines.CompletableDeferred<Unit>()
        val startupFinished = kotlinx.coroutines.CompletableDeferred<Unit>()
        val files = LocalFileEdits(store, library, directory.resolve("backups").toString())
        val slowFiles = object : MusicFileEdits by files {
            override suspend fun recover() {
                recoveryStarted.complete(Unit)
                releaseRecovery.await()
            }
            override suspend fun history(): List<LocalFileEdit> {
                startupFinished.complete(Unit)
                return files.history()
            }
        }
        val decoder = MpvPlaybackEngine("null")
        val loads = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val engine = object : me.d3sox.nevumi.playback.PlaybackEngine by decoder {
            override fun loadQueue(tracks: List<me.d3sox.nevumi.playback.PlayableTrack>, startIndex: Int,
                positionMs: Long, play: Boolean) {
                loads += play
                decoder.loadQueue(tracks, startIndex, positionMs, play)
            }
        }
        val sourceChecks = java.util.concurrent.atomic.AtomicInteger()
        val overlappingRestore = java.util.concurrent.CountDownLatch(1)
        val controller = MusicController(library, PlaybackQueue(store), engine, fileEdits = slowFiles,
            sourceAccessible = {
                if (sourceChecks.incrementAndGet() == 1) {
                    releaseRecovery.complete(Unit)
                    // A slow source lookup gives startup recovery time to finish during the play action.
                    overlappingRestore.await(1, java.util.concurrent.TimeUnit.SECONDS)
                } else overlappingRestore.countDown()
                true
            })
        try {
            withTimeout(3_000) { recoveryStarted.await() }
            controller.playTrack(track.id, listOf(track.id)).join()
            withTimeout(3_000) { startupFinished.await() }
            assertEquals(listOf(true), loads, "Startup must not reload the user's new queue paused")
            withTimeout(3_000) { controller.state.first { it.playback.playing } }
        } finally {
            releaseRecovery.complete(Unit)
            overlappingRestore.countDown()
            controller.closeAndJoin()
        }
    }

    @Test
    fun connectingAnotherServerKeepsOldSongIdsFromReplacingTheLocalCopy() = withLibrary {
        val http = HttpClient(OkHttp).closing()
        val connection = NavidromeConnection(store, http, MemoryVault())
        var controller: MusicController? = null
        try {
            connection.connect(FIXTURE_NAVIDROME_URL, fixtureCredentials)
            val client = connection.client()!!
            val song = client.songs().single { it.metadata.title == "Northern Light" }
            val original = northernLight
            val local = directory.resolve("local.flac")
            val process = ProcessBuilder("ffmpeg", "-v", "error", "-i", original.toString(), "-t", "1", local.toString())
                .redirectErrorStream(true).start()
            val output = process.inputStream.readAllBytes().decodeToString()
            check(process.waitFor() == 0) { output }
            val track = library.importTrack(song.metadata, TrackSource("local", SourceKind.LOCAL, local.toString()))
            val previous = NavidromeClient(http, "https://previous.example", ServerCredentials("test", "test"))
            library.importTrack(song.metadata, TrackSource("server:${previous.serverId}:${song.id}", SourceKind.SERVER, song.id), linkTo = track.id)
            val preferences = MusicPreferences(store)
            preferences.update { it.copy(sourcePriority = listOf(SourceKind.SERVER, SourceKind.LOCAL, SourceKind.DOWNLOAD)) }
            val player = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), connection, preferences = preferences)
            controller = player
            player.awaitStartup()
            player.playTrack(track.id, listOf(track.id)).join()
            val playing = withTimeout(3_000) { player.state.first { it.playback.playing && it.playback.durationMs > 0 } }
            assertEquals("local", playing.playback.sourceId)
            assertEquals(1_000L, playing.playback.durationMs)
        } finally {
            controller?.closeAndJoin(); connection.disconnect()
        }
    }

    @Test
    fun changingSourcePriorityUpdatesTheNextSongWithoutReplacingThePlayingOccurrence() = withLibrary {
        val full = northernLight
        val short = directory.resolve("short.flac")
        val process = ProcessBuilder("ffmpeg", "-v", "error", "-i", full.toString(), "-t", "1", short.toString())
            .redirectErrorStream(true).start()
        val output = process.inputStream.readAllBytes().decodeToString()
        check(process.waitFor() == 0) { output }
        val first = library.importTrack(TrackMetadata("First"), TrackSource("first-local", SourceKind.LOCAL, full.toString()))
        val next = library.importTrack(TrackMetadata("Next"), TrackSource("next-local", SourceKind.LOCAL, short.toString()))
        library.importTrack(next.metadata, TrackSource("next-download", SourceKind.DOWNLOAD, full.toString()), linkTo = next.id)
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), preferences = MusicPreferences(store)).closing()
        controller.awaitStartup()
        controller.playTrack(first.id, listOf(first.id, next.id)).join()
        val playing = withTimeout(3_000) { controller.state.first { it.playback.playing && it.playback.durationMs > 0 } }
        controller.pause().join()
        controller.updatePreferences { it.copy(sourcePriority = listOf(SourceKind.DOWNLOAD, SourceKind.LOCAL, SourceKind.SERVER)) }.join()
        assertEquals(playing.playback.entryId, controller.engine.status.value.entryId)
        assertEquals("first-local", controller.engine.status.value.sourceId)
        controller.seek(2_700).join()
        controller.play().join()
        val advanced = withTimeout(3_000) { controller.state.first { it.playback.trackId == next.id && it.playback.playing && it.playback.durationMs > 0 } }
        assertEquals(3_000L, advanced.playback.durationMs)
        assertEquals("next-download", advanced.playback.sourceId)
    }

    @Test
    fun pressingPlayAfterRepairingAFailedFileRetriesTheSameQueueOccurrence() = withLibrary {
        val path = directory.resolve("repaired.flac")
        Files.writeString(path, "This is not FLAC audio")
        val track = library.importTrack(TrackMetadata("Northern Light"), TrackSource("local", SourceKind.LOCAL, path.toString()))
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null")).closing()
        controller.awaitStartup()
        controller.playTrack(track.id, listOf(track.id)).join()
        val failed = withTimeout(3_000) { controller.state.first { it.error != null } }
        Files.copy(northernLight, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        controller.togglePlayback().join()
        val recovered = withTimeout(3_000) { controller.state.first { it.playback.playing && it.playback.durationMs == 3_000L } }
        assertEquals(failed.queue.currentEntryId, recovered.playback.entryId)
        assertEquals(track.id, recovered.playback.trackId)
        assertEquals(null, recovered.error)
    }

    @Test
    fun streamingAfterALocalDecodeFailureStillCachesTheFullServerSong() = withLibrary {
        val http = HttpClient(OkHttp).closing()
        val connection = NavidromeConnection(store, http, MemoryVault())
        var controller: MusicController? = null
        var offline: OfflineMusic? = null
        try {
            connection.connect(FIXTURE_NAVIDROME_URL, fixtureCredentials)
            val client = connection.client()!!
            val song = client.songs().first { it.metadata.title == "Northern Light" }
            val corrupt = directory.resolve("corrupt.flac")
            Files.writeString(corrupt, "This is not FLAC audio")
            val original = library.importTrack(song.metadata, TrackSource("local", SourceKind.LOCAL, corrupt.toString()))
            val serverSource = "server:${client.serverId}:${song.id}"
            library.importTrack(song.metadata, TrackSource(serverSource, SourceKind.SERVER, song.id), linkTo = original.id)
            val cache = OfflineMusic(store, library, connection::client, directory.resolve("audio").toString(), Playlists(store))
            offline = cache
            val player = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), connection, offline = cache)
            controller = player
            player.awaitStartup()
            player.playTrack(original.id, listOf(original.id)).join()
            val streamed = withTimeout(3_000) { player.state.first { it.playback.playing && it.playback.sourceId == serverSource } }
            val downloaded = withTimeout(5_000) { cache.state.first { it[original.id]?.status == DownloadStatus.COMPLETE } }.getValue(original.id)
            assertEquals(song.sizeBytes, Files.size(Path.of(downloaded.path!!)))
            assertEquals(original.id, streamed.playback.trackId)
        } finally {
            controller?.closeAndJoin(); offline?.closeAndJoin(); connection.disconnect()
        }
    }

    @Test
    fun aCorruptLocalFileFallsBackToItsDownloadedCopyWithoutChangingTheQueueOccurrence() = withLibrary {
        val corrupt = directory.resolve("corrupt.flac")
        Files.writeString(corrupt, "This is not FLAC audio")
        val original = library.importTrack(TrackMetadata("Northern Light"), TrackSource("local", SourceKind.LOCAL, corrupt.toString()))
        library.importTrack(original.metadata, TrackSource("download", SourceKind.DOWNLOAD,
            northernLight.toString()), linkTo = original.id)
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null")).closing()
        controller.awaitStartup()
        controller.playTrack(original.id, listOf(original.id)).join()
        val entryId = controller.queue.snapshot().currentEntryId
        val playing = withTimeout(3_000) { controller.state.first { it.playback.playing && it.playback.durationMs == 3_000L } }
        assertEquals(original.id, playing.playback.trackId)
        assertEquals(entryId, playing.playback.entryId)
        assertEquals(1, playing.queue.entries.size)
        assertEquals(null, playing.error)
        assertEquals(true, library.findTrack(original.id)!!.sources.first { it.kind == SourceKind.LOCAL }.available)
    }

    @Test
    fun aSavedDownloadFirstPriorityOverridesAnAvailableLocalVariant() = withLibrary {
        val audio = northernLight
        val shortLocal = directory.resolve("short.flac")
        val process = ProcessBuilder("ffmpeg", "-v", "error", "-i", audio.toString(), "-t", "1", shortLocal.toString())
            .redirectErrorStream(true).start()
        val output = process.inputStream.readAllBytes().decodeToString()
        check(process.waitFor() == 0) { output }
        val original = library.importTrack(TrackMetadata("Northern Light"), TrackSource("local", SourceKind.LOCAL, shortLocal.toString()))
        library.importTrack(original.metadata, TrackSource("download", SourceKind.DOWNLOAD, audio.toString()), linkTo = original.id)
        MusicPreferences(store).update { it.copy(sourcePriority = listOf(SourceKind.DOWNLOAD, SourceKind.LOCAL, SourceKind.SERVER)) }
        reopen()
        val player = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), preferences = MusicPreferences(store)).closing()
        player.awaitStartup()
        player.playTrack(original.id).join()
        val playing = withTimeout(3_000) { player.state.first { it.playback.playing && it.playback.durationMs > 0 } }
        assertEquals(3_000L, playing.playback.durationMs)
    }

    @Test
    fun aMissingLocalFileFallsBackToTheDownloadedVariantOfTheSameTrack() = withLibrary {
        val original = library.importTrack(TrackMetadata("Northern Light"),
            TrackSource("local", SourceKind.LOCAL, directory.resolve("missing.flac").toString()))
        library.importTrack(original.metadata, TrackSource("download", SourceKind.DOWNLOAD,
            northernLight.toString()), linkTo = original.id)
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null")).closing()
        controller.awaitStartup()
        controller.playTrack(original.id).join()
        val playing = withTimeout(3_000) { controller.state.first { it.playback.playing && it.playback.durationMs == 3_000L } }
        assertEquals(original.id, playing.playback.trackId)
    }
}
