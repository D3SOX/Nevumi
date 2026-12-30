package me.d3sox.nevumi.playback

import me.d3sox.nevumi.testing.*
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.LocalFiles
import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.queue.QueueAction
import me.d3sox.nevumi.storage.openMusicStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import me.d3sox.nevumi.downloads.*
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.navidrome.*
import me.d3sox.nevumi.playlists.Playlists
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.CompletableDeferred
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf

class QueuePlaybackTest {
    @Test
    fun startingPlaybackAndAddingSongsDoNotWaitForUnrelatedFileHistory() = withLibrary {
        val path = northernLight.toString()
        val song = library.importTrack(TrackMetadata("Ready to play"), TrackSource("local", SourceKind.LOCAL, path))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val files = me.d3sox.nevumi.library.LocalFileEdits(store, library, directory.resolve("backups").toString())
        val delayed = object : me.d3sox.nevumi.library.MusicFileEdits by files {
            override suspend fun history(): List<me.d3sox.nevumi.library.LocalFileEdit> {
                entered.complete(Unit); release.await(); return files.history()
            }
        }
        val player = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), fileEdits = delayed)
        try {
            withTimeout(3_000) { entered.await() }
            val starting = player.playTrack(song.id)
            withTimeout(3_000) { player.state.first { it.playback.entryId != null } }
            withTimeout(500) { player.enqueue(song.id, QueueAction.APPEND).join() }
            assertEquals(2, player.state.value.queue.entries.size)
            withTimeout(500) { starting.join() }
        } finally { release.complete(Unit); player.closeAndJoin() }
    }

    @Test
    fun undoingAnInsertionAfterItsSongStartsKeepsThatSongAndItsPlayhead() = withLibrary {
        val songs = LocalFiles(library).scan(fixtureMusic.toString())
        val player = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null")).closing()
        player.awaitStartup()
        player.playTrack(songs[0].id, songs.take(2).map { it.id }).join(); player.pause().join()
        val before = player.state.value.queue
        val notice = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { player.notices.first() }
        player.enqueue(listOf(songs[2].id, songs[1].id), QueueAction.PLAY_NEXT).join()
        val undo = kotlin.test.assertNotNull(notice.await().undo)
        player.skip(1).join(); player.pause().join(); player.seek(1_500).join()
        withTimeout(3_000) { player.state.first { it.playback.positionMs >= 1_500 } }
        val current = player.state.value.queue.entries[player.state.value.queue.currentIndex]
        undo().join()
        assertEquals(current.id, player.state.value.queue.currentEntryId, "Undo must not jump back to the previous song")
        assertEquals(listOf(before.entries[0], current, before.entries[1]), player.state.value.queue.entries)
        kotlin.test.assertTrue(player.state.value.playback.positionMs >= 1_450)
    }

    @Test
    fun skippingPastOnlyUnavailableSongsSaysWhyNothingPlays() = withLibrary {
        val music = Files.createDirectory(directory.resolve("music"))
        Files.copy(testAssets.resolve("fixture.flac"), music.resolve("song.flac"))
        val local = LocalFiles(library).scan(music.toString()).single()
        // No server is connected, so its song cannot play.
        val server = library.importTrack(TrackMetadata("Server song"), TrackSource("server:test:1", SourceKind.SERVER, "1"))
        val player = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null")).closing()
        player.awaitStartup()
        player.playTrack(local.id, listOf(local.id, server.id)).join(); player.pause().join()
        kotlin.test.assertNull(player.state.value.error)
        player.skip(1).join()
        assertEquals("No upcoming song has an available audio source", player.state.value.error)
        assertEquals(local.id, player.state.value.queue.currentTrackId)
    }

    @Test
    fun clearingTheQueueCanBeUndoneWithoutRewindingPlayback() = withLibrary {
        val songs = LocalFiles(library).scan(fixtureMusic.toString())
        val player = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null")).closing()
        player.awaitStartup()
        player.playTrack(songs.first().id, songs.map { it.id }).join(); player.pause().join()
        val before = player.state.value.queue
        val notice = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { player.notices.first() }
        player.clearQueue().join()
        assertEquals(1, player.state.value.queue.entries.size)
        val undo = kotlin.test.assertNotNull(notice.await().undo, "Queue clear confirmation must offer Undo")
        player.seek(1_500).join()
        withTimeout(3_000) { player.state.first { it.queue.positionMs >= 1_500 } }
        undo().join()
        assertEquals(before.entries, player.state.value.queue.entries)
        assertEquals(before.currentEntryId, player.state.value.queue.currentEntryId)
        kotlin.test.assertTrue(player.state.value.queue.positionMs >= 1_500, "Undo must preserve the current playhead")
    }

    @Test
    fun removingAnUpcomingSongIsVisibleBeforeTheAudioSourceFinishesResponding() = withLibrary {
        val path = northernLight.toString()
        val songs = listOf("Playing", "Remove me").map { library.importTrack(TrackMetadata(it), TrackSource(it, SourceKind.LOCAL, path)) }
        val delayed = AtomicBoolean(false)
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val player = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), sourceAccessible = { location ->
            if (delayed.get()) { entered.complete(Unit); release.await(5, TimeUnit.SECONDS) }
            FileAudioAccess.available(location)
        })
        try {
            player.awaitStartup()
            player.playTrack(songs[0].id, songs.map { it.id }).join()
            player.pause().join()
            val removed = player.state.value.queue.entries.last().id
            delayed.set(true)
            val removing = player.removeQueueEntry(removed)
            withTimeout(3_000) { entered.await() }
            withTimeout(200) { player.state.first { state -> state.queue.entries.none { it.id == removed } } }
            assertEquals(songs[0].id, player.state.value.queue.currentTrackId)
            release.countDown()
            removing.join()
            assertEquals(false, player.state.value.playback.playing)
        } finally { release.countDown(); player.closeAndJoin() }
    }

    @Test
    fun pausingDuringASlowTrackChangeKeepsTheNewSongPausedWhenItFinishesLoading() = withLibrary {
        val songs = listOf("First", "Next").map { title -> library.importTrack(TrackMetadata(title), TrackSource(title, SourceKind.LOCAL,
            northernLight.toString())) }
        val delayed = AtomicBoolean(false)
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val player = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), sourceAccessible = { location ->
            if (delayed.compareAndSet(true, false)) { entered.complete(Unit); release.await(5, TimeUnit.SECONDS) }
            FileAudioAccess.available(location)
        })
        try {
            player.awaitStartup()
            player.playTrack(songs[0].id, songs.map { it.id }).join()
            withTimeout(3_000) { player.state.first { it.playback.playing } }
            delayed.set(true)
            val loading = player.skip(1)
            withTimeout(3_000) { entered.await() }
            withTimeout(250) { player.pause().join() }
            release.countDown()
            loading.join()
            assertEquals(songs[1].id, player.state.value.playback.trackId)
            assertEquals(false, player.engine.status.value.playWhenReady)
            assertEquals(false, player.state.value.playback.playWhenReady)
        } finally { release.countDown(); player.closeAndJoin() }
    }

    @Test
    fun playAndPauseRespondImmediatelyWhileAQueueUpdateWaitsForFileAccess() = withLibrary {
        val track = library.importTrack(TrackMetadata("Local song"), TrackSource("local", SourceKind.LOCAL,
            northernLight.toString()))
        val delayed = AtomicBoolean(false)
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val player = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), sourceAccessible = { location ->
            if (delayed.get()) { entered.complete(Unit); release.await(5, TimeUnit.SECONDS) }
            FileAudioAccess.available(location)
        })
        try {
            player.awaitStartup()
            player.playTrack(track.id, listOf(track.id)).join()
            withTimeout(3_000) { player.state.first { it.playback.playing } }
            delayed.set(true)
            val update = player.enqueue(track.id, QueueAction.APPEND)
            withTimeout(3_000) { entered.await() }
            withTimeout(250) { player.pause().join() }
            assertEquals(false, player.state.value.playback.playWhenReady)
            withTimeout(250) { player.togglePlayback().join() }
            assertEquals(true, player.state.value.playback.playWhenReady)
            withTimeout(250) { player.togglePlayback().join() }
            assertEquals(false, player.state.value.playback.playWhenReady)
            release.countDown()
            update.join()
            assertEquals(false, player.engine.status.value.playWhenReady)
        } finally { release.countDown(); player.closeAndJoin() }
    }

    @Test
    fun startingASongDoesNotWaitForAnUnrelatedQueuedFileProvider() = withLibrary {
        val fixture = northernLight
        val slowFile = Files.copy(fixture, directory.resolve("slow-provider.flac"))
        val first = library.importTrack(TrackMetadata("Play immediately"), TrackSource("first", SourceKind.LOCAL, fixture.toString()))
        val later = library.importTrack(TrackMetadata("Provider responds later"), TrackSource("later", SourceKind.LOCAL, slowFile.toString()))
        val providerReady = CountDownLatch(1)
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), sourceAccessible = { path ->
            if (path == slowFile.toString()) providerReady.await(10, TimeUnit.SECONDS)
            Files.isReadable(Path.of(path))
        })
        try {
            controller.awaitStartup()
            controller.playTrack(first.id, listOf(first.id, later.id))
            val playing = withTimeout(2_000) { controller.state.first { it.playback.trackId == first.id && it.playback.playing } }
            assertEquals(listOf(first.id, later.id), playing.queue.entries.map { it.trackId })
        } finally { providerReady.countDown(); controller.closeAndJoin() }
    }

    @Test
    fun remainingSongRepeatsSurviveRestartAndFinishBeforeTheQueueContinues() = runBlocking {
        val directory = Files.createTempDirectory("repeat-count-restart")
        val database = directory.resolve("library.db").toString()
        var store = openMusicStore(database)
        var controller: MusicController? = null
        try {
            val library = MusicLibrary(store)
            val track = library.importTrack(TrackMetadata("Repeated song"), TrackSource("local", SourceKind.LOCAL,
                northernLight.toString()))
            val player = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"))
            controller = player
            player.awaitStartup()
            player.playTrack(track.id, listOf(track.id, track.id)).join()
            player.pause().join()
            player.setQueueRepeat(RepeatMode.ONE, playCount = 3).join()
            player.seek(2_000).join()
            player.togglePlayback().join()
            withTimeout(3_000) { player.state.first { it.playback.playing && it.playback.positionMs >= 1_950 } }
            withTimeout(4_000) { player.state.first { it.playback.playing && it.playback.positionMs in 50..1_900 && it.queue.repeatPlays == 2 } }
            player.pause().join()
            player.closeAndJoin()
            val before = player.queue.snapshot()
            store.close()
            store = openMusicStore(database)
            val restored = MusicController(MusicLibrary(store), PlaybackQueue(store), MpvPlaybackEngine("null"))
            controller = restored
            val after = withTimeout(3_000) { restored.state.first { it.playback.durationMs == 3_000L } }
            assertEquals(RepeatMode.ONE to 2, after.queue.repeatMode to after.queue.repeatPlays)
            assertEquals(before.entries, after.queue.entries)
            assertEquals(before.currentEntryId, after.playback.entryId)
            assertEquals(false, after.playback.playing)
            restored.seek(2_000).join()
            restored.togglePlayback().join()
            withTimeout(4_000) { restored.state.first { it.queue.repeatPlays == 1 && it.playback.playing && it.playback.positionMs in 50..1_900 } }
            restored.seek(2_000).join()
            val next = withTimeout(4_000) { restored.state.first { it.playback.entryId == before.entries[1].id && it.playback.playing } }
            assertEquals(RepeatMode.OFF to null, next.queue.repeatMode to next.queue.repeatPlays)
        } finally { controller?.closeAndJoin(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun playbackCanBePausedWhileTheServerCatalogueIsWaitingForANetworkResponse() = withLibrary {
        val refreshing = AtomicBoolean(false)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val http = HttpClient(MockEngine {
            if (refreshing.get()) { entered.complete(Unit); release.await() }
            respond("""{"subsonic-response":{"status":"ok","searchResult3":{}}}""",
                headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }).closing()
        val connection = NavidromeConnection(store, http, MemoryVault())
        val track = library.importTrack(TrackMetadata("Local song"), TrackSource("local", SourceKind.LOCAL,
            northernLight.toString()))
        var controller: MusicController? = null
        try {
            connection.connect("https://music.example", ServerCredentials("test", "test"))
            val player = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), connection)
            controller = player
            player.awaitStartup()
            player.playTrack(track.id, listOf(track.id)).join()
            withTimeout(3_000) { player.state.first { it.playback.playing } }
            refreshing.set(true)
            val refresh = player.refreshServer()
            withTimeout(3_000) { entered.await() }
            withTimeout(1_000) { player.pause().join() }
            assertEquals(false, player.engine.status.value.playWhenReady)
            release.complete(Unit)
            refresh.join()
            assertEquals(track.id, player.state.value.queue.currentTrackId)
        } finally {
            release.complete(Unit); controller?.closeAndJoin(); connection.disconnect()
        }
    }

    @Test
    fun delayedFileAccessDoesNotLetAnOldProgressEventUndoRapidQueueSelections() = withLibrary {
        val tracks = LocalFiles(library).scan(fixtureMusic.toString()).associateBy { it.metadata.title }
        val shouldDelay = AtomicBoolean(false)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), sourceAccessible = { path ->
            if (shouldDelay.compareAndSet(true, false)) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS)) { "File probe was not released" }
            }
            FileAudioAccess.available(path)
        })
        try {
            controller.awaitStartup()
            val first = tracks.getValue("Northern Light").id
            val second = tracks.getValue("Long Way Home").id
            val third = tracks.getValue("Night Walk").id
            controller.playTrack(first, listOf(first, second, third)).join()
            withTimeout(3_000) { controller.state.first { it.playback.playing && it.playback.positionMs >= 100 } }
            shouldDelay.set(true)
            val next = controller.skip(1)
            kotlin.test.assertTrue(entered.await(3, TimeUnit.SECONDS), "File probe did not start")
            delay(150)
            release.countDown()
            next.join()
            controller.skip(1).join()
            val selected = withTimeout(3_000) { controller.state.first { it.playback.trackId == third && it.playback.playing } }
            assertEquals(2, selected.queue.currentIndex)
        } finally { release.countDown(); controller.closeAndJoin() }
    }

    @Test
    fun twoRapidPlaybackTogglesResumeAudioWithoutWaitingForAProgressTick() = withLibrary {
        val tracks = LocalFiles(library).scan(fixtureMusic.toString())
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null")).closing()
        controller.awaitStartup()
        val track = tracks.first { it.metadata.title == "Northern Light" }
        controller.playTrack(track.id, listOf(track.id)).join()
        val playing = withTimeout(3_000) { controller.state.first { it.playback.playing && it.playback.positionMs >= 100 } }
        controller.togglePlayback().join()
        controller.togglePlayback().join()
        val resumed = withTimeout(3_000) { controller.state.first { it.playback.playing && it.playback.positionMs >= playing.playback.positionMs + 200 } }
        assertEquals(track.id, resumed.playback.trackId)
    }

    @Test
    fun pressingPlayAfterTheQueueFinishesRestartsTheCurrentOccurrenceAtTheBeginning() = withLibrary {
        val tracks = LocalFiles(library).scan(fixtureMusic.toString())
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null")).closing()
        controller.awaitStartup()
        val track = tracks.first { it.metadata.title == "Northern Light" }
        controller.playTrack(track.id, listOf(track.id)).join()
        withTimeout(3_000) { controller.state.first { it.playback.playing } }
        controller.seek(2_700).join()
        val finished = withTimeout(3_000) { controller.state.first { it.playback.ended } }
        controller.togglePlayback().join()
        val restarted = withTimeout(3_000) { controller.state.first { it.playback.playing && it.playback.positionMs < 2_500 } }
        assertEquals(finished.queue.currentEntryId, restarted.playback.entryId)
        assertEquals(track.id, restarted.playback.trackId)
    }

    @Test
    fun closingWhilePlayingSavesTheCurrentPlayheadBeforeTheDatabaseIsClosed() = runBlocking {
        val directory = Files.createTempDirectory("playing-close")
        val database = directory.resolve("library.db").toString()
        var store = openMusicStore(database)
        var controller: MusicController? = null
        try {
            val library = MusicLibrary(store)
            val tracks = LocalFiles(library).scan(fixtureMusic.toString())
            val player = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"))
            controller = player
            player.awaitStartup()
            val track = tracks.first { it.metadata.title == "Northern Light" }
            player.playTrack(track.id, listOf(track.id)).join()
            val playing = withTimeout(3_000) { player.state.first { it.playback.playing && it.playback.positionMs >= 400 } }
            player.closeAndJoin()
            val before = player.queue.snapshot()
            kotlin.test.assertTrue(before.positionMs in playing.playback.positionMs..<3_000, "Saved playhead: $before")
            store.close()
            store = openMusicStore(database)
            val restored = MusicController(MusicLibrary(store), PlaybackQueue(store), MpvPlaybackEngine("null"))
            controller = restored
            val after = withTimeout(3_000) { restored.state.first { it.playback.durationMs > 0 } }
            assertEquals(before.positionMs, after.playback.positionMs)
            assertEquals(before.currentEntryId, after.playback.entryId)
            assertEquals(false, after.playback.playing)
        } finally { controller?.closeAndJoin(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun skippingWhilePausedSelectsTheNextSongWithoutStartingPlayback() = withLibrary {
        val tracks = LocalFiles(library).scan(fixtureMusic.toString()).associateBy { it.metadata.title }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null")).closing()
        val first = tracks.getValue("Northern Light").id
        val next = tracks.getValue("Night Walk").id
        controller.awaitStartup()
        controller.playTrack(first, listOf(first, next)).join()
        withTimeout(3_000) { controller.state.first { it.playback.playing } }
        controller.togglePlayback().join()
        withTimeout(3_000) { controller.state.first { !it.playback.playing } }
        controller.skip(1).join()
        val selected = withTimeout(3_000) { controller.state.first { it.playback.trackId == next && it.playback.durationMs > 0 } }
        assertEquals(false, selected.playback.playing)
        assertEquals(next, selected.queue.currentTrackId)
    }

    @Test
    fun aLongRunOfUnplayableSongsDoesNotHideTheSongsAfterItFromTheDecoder() = withLibrary {
        val path = northernLight.toString()
        val current = library.importTrack(TrackMetadata("Playing"), TrackSource("local:playing", SourceKind.LOCAL, path))
        // More unplayable songs than the decoder's window holds, followed by one that plays.
        val missing = (1..150).map { library.importTrack(TrackMetadata("Missing $it"), TrackSource("local:missing:$it", SourceKind.LOCAL,
            directory.resolve("missing-$it.flac").toString())) }
        library.setSourceAvailability(missing.flatMap { track -> track.sources.map { it.id } }.toSet(), false)
        val after = library.importTrack(TrackMetadata("After the gap"), TrackSource("local:after", SourceKind.LOCAL, path))
        val decoder = MpvPlaybackEngine("null")
        val handed = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
        val engine = object : PlaybackEngine by decoder {
            override fun loadQueue(tracks: List<PlayableTrack>, startIndex: Int, positionMs: Long, play: Boolean) {
                handed += tracks.map { it.id }; decoder.loadQueue(tracks, startIndex, positionMs, play)
            }
            override fun updateQueue(tracks: List<PlayableTrack>) { handed += tracks.map { it.id }; decoder.updateQueue(tracks) }
        }
        val controller = MusicController(library, PlaybackQueue(store), engine).closing()
        controller.awaitStartup()
        controller.playTrack(current.id, listOf(current.id) + missing.map { it.id } + after.id).join()
        withTimeout(3_000) { controller.state.first { it.playback.trackId == current.id } }
        assertEquals(listOf(current.id, after.id), handed.last())
    }

    @Test
    fun addingASongKeepsThePlayingSongInTheDecoderWhileItsFileIsBrieflyUnreachable() = withLibrary {
        val path = northernLight.toString()
        val songs = listOf("Playing", "Added").map { library.importTrack(TrackMetadata(it), TrackSource("local:$it", SourceKind.LOCAL, path)) }
        val reachable = AtomicBoolean(true)
        val decoder = MpvPlaybackEngine("null")
        val handed = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
        val engine = object : PlaybackEngine by decoder {
            override fun updateQueue(tracks: List<PlayableTrack>) { handed += tracks.map { it.id }; decoder.updateQueue(tracks) }
        }
        val controller = MusicController(library, PlaybackQueue(store), engine, sourceAccessible = { reachable.get() && FileAudioAccess.available(it) }).closing()
        controller.awaitStartup()
        controller.playTrack(songs[0].id, listOf(songs[0].id)).join()
        withTimeout(3_000) { controller.state.first { it.playback.trackId == songs[0].id && it.playback.durationMs > 0 } }
        // A network share that stops answering for a moment must not take the playing song out of the decoder.
        reachable.set(false)
        controller.enqueue(songs[1].id, QueueAction.APPEND).join()
        assertEquals(listOf(songs[0].id, songs[1].id), handed.last())
        assertEquals(songs[0].id, controller.state.value.playback.trackId)
    }

    @Test
    fun aSongTheDecoderAdvancedToStaysInItWhileItsFileIsBrieflyUnreachable() = withLibrary {
        val path = northernLight.toString()
        val songs = listOf("First", "Advanced", "Added").map { library.importTrack(TrackMetadata(it), TrackSource("local:$it", SourceKind.LOCAL, path)) }
        val reachable = AtomicBoolean(true)
        val decoder = MpvPlaybackEngine("null")
        val handed = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
        val engine = object : PlaybackEngine by decoder {
            override fun updateQueue(tracks: List<PlayableTrack>) { handed += tracks.map { it.id }; decoder.updateQueue(tracks) }
        }
        val controller = MusicController(library, PlaybackQueue(store), engine, sourceAccessible = { reachable.get() && FileAudioAccess.available(it) }).closing()
        controller.awaitStartup()
        controller.playTrack(songs[0].id, songs.take(2).map { it.id }).join()
        // The decoder moves on by itself, without a queue edit that would resolve the next song as the current one.
        withTimeout(10_000) { controller.state.first { it.playback.trackId == songs[1].id && it.playback.durationMs > 0 } }
        reachable.set(false)
        controller.enqueue(songs[2].id, QueueAction.APPEND).join()
        assertTrue(songs[1].id in handed.last(), "The playing song left the decoder: ${handed.last()}")
        assertEquals(songs[1].id, controller.state.value.playback.trackId)
    }

    @Test
    fun repeatAllKeepsCyclingALongQueueWhoseFewPlayableSongsFitTheDecoder() = withLibrary {
        val path = northernLight.toString()
        val playable = (1..3).map { library.importTrack(TrackMetadata("Song $it"), TrackSource("local:song:$it", SourceKind.LOCAL, path)) }
        val missing = (1..150).map { library.importTrack(TrackMetadata("Missing $it"), TrackSource("local:missing:$it", SourceKind.LOCAL,
            directory.resolve("missing-$it.flac").toString())) }
        library.setSourceAvailability(missing.flatMap { track -> track.sources.map { it.id } }.toSet(), false)
        val decoder = MpvPlaybackEngine("null")
        val handed = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
        val repeats = java.util.concurrent.CopyOnWriteArrayList<RepeatMode>()
        val engine = object : PlaybackEngine by decoder {
            override fun loadQueue(tracks: List<PlayableTrack>, startIndex: Int, positionMs: Long, play: Boolean) {
                handed += tracks.map { it.id }; decoder.loadQueue(tracks, startIndex, positionMs, play)
            }
            override fun updateQueue(tracks: List<PlayableTrack>) { handed += tracks.map { it.id }; decoder.updateQueue(tracks) }
            override fun setRepeat(mode: RepeatMode, playCount: Int?) { repeats += mode; decoder.setRepeat(mode, playCount) }
        }
        val controller = MusicController(library, PlaybackQueue(store), engine).closing()
        controller.awaitStartup()
        // The middle song plays first, so a window starting at it would leave the first song only behind the decoder.
        val ids = listOf(playable[0].id) + missing.map { it.id } + playable[1].id + playable[2].id
        controller.playTrack(playable[1].id, ids).join()
        withTimeout(3_000) { controller.state.first { it.playback.trackId == playable[1].id } }
        controller.setQueueRepeat(RepeatMode.ALL).join()
        assertEquals(playable.map { it.id }, handed.last(), "Every playable song stays in queue order")
        assertEquals(RepeatMode.ALL, repeats.last(), "The decoder repeats the whole cycle itself")
    }

    @Test
    fun skippingPassesOverSongsWithoutAnAvailableSource() = withLibrary {
        val tracks = LocalFiles(library).scan(fixtureMusic.toString()).associateBy { it.metadata.title }
        val missing = library.importTrack(TrackMetadata("Removed file"), TrackSource("local:missing", SourceKind.LOCAL,
            directory.resolve("missing.flac").toString()))
        library.setSourceAvailability(setOf("local:missing"), false)
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null")).closing()
        val first = tracks.getValue("Northern Light").id
        val last = tracks.getValue("Night Walk").id
        controller.awaitStartup()
        controller.playTrack(first, listOf(first, missing.id, last)).join()
        withTimeout(3_000) { controller.state.first { it.playback.trackId == first && it.playback.playing } }
        controller.skip(1).join()
        val skipped = withTimeout(3_000) { controller.state.first { it.playback.trackId == last && it.playback.durationMs > 0 } }
        assertEquals(last, skipped.queue.currentTrackId)
        assertEquals(null, skipped.error)
        controller.skip(-1).join()
        val back = withTimeout(3_000) { controller.state.first { it.playback.trackId == first && it.playback.durationMs > 0 } }
        assertEquals(first, back.queue.currentTrackId)
        // With repeat all and nothing playable, skipping must not select an entry that cannot play.
        library.setSourceAvailability(tracks.values.flatMap { track -> track.sources.map { it.id } }.toSet(), false)
        controller.setQueueRepeat(me.d3sox.nevumi.playback.RepeatMode.ALL).join()
        controller.skip(1).join()
        val stuck = withTimeout(3_000) { controller.state.first { it.error != null } }
        assertEquals("No upcoming song has an available audio source", stuck.error)
        assertEquals(first, stuck.queue.currentTrackId)
    }

    @Test
    fun evictingAFutureQueuedDownloadFallsBackToStreamingWithoutInterruptingTheCurrentTrack() = withLibrary {
        val http = HttpClient(OkHttp).closing()
        val connection = NavidromeConnection(store, http, MemoryVault())
        var controller: MusicController? = null
        var offline: OfflineMusic? = null
        try {
            connection.connect(FIXTURE_NAVIDROME_URL, fixtureCredentials)
            val client = connection.client()!!
            val song = client.songs().first { it.metadata.title == "Northern Light" }
            val remote = library.importTrack(song.metadata, TrackSource("server:${client.serverId}:${song.id}", SourceKind.SERVER, song.id))
            val local = library.importTrack(TrackMetadata("Night Walk"), TrackSource("local", SourceKind.LOCAL,
                fixtureAlbum.resolve("03 Night Walk.wav").toString()))
            val cache = OfflineMusic(store, library, connection::client, directory.resolve("audio").toString(), Playlists(store))
            offline = cache
            cache.request(listOf(remote.id), owner = null)
            withTimeout(5_000) { cache.state.first { it[remote.id]?.status == DownloadStatus.COMPLETE } }
            val player = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), connection, offline = cache)
            controller = player
            player.awaitStartup()
            player.playTrack(local.id, listOf(local.id, remote.id)).join()
            withTimeout(3_000) { player.state.first { it.playback.trackId == local.id && it.playback.playing } }
            player.togglePlayback().join()
            withTimeout(3_000) { player.state.first { !it.playback.playing } }
            cache.emptyCache(store)
            withTimeout(3_000) { player.state.first { remote.id !in it.downloads } }
            assertEquals(local.id, player.state.value.playback.trackId)
            player.togglePlayback().join()
            val advanced = withTimeout(5_000) { player.state.first { it.playback.trackId == remote.id && it.playback.playing } }
            assertEquals(remote.id, advanced.queue.currentTrackId)
        } finally {
            controller?.closeAndJoin(); offline?.closeAndJoin(); connection.disconnect()
        }
    }

    @Test
    fun playingAServerSongKeepsItsFullAudioInTheRollingCacheAfterSkipping() = withLibrary {
        val http = HttpClient(OkHttp).closing()
        val connection = NavidromeConnection(store, http, MemoryVault())
        var controller: MusicController? = null
        var offline: OfflineMusic? = null
        try {
            connection.connect(FIXTURE_NAVIDROME_URL, fixtureCredentials)
            val client = connection.client()!!
            val song = client.songs().first { it.metadata.title == "Long Way Home" }
            val remote = library.importTrack(song.metadata, TrackSource("server:${client.serverId}:${song.id}", SourceKind.SERVER, song.id))
            val local = library.importTrack(TrackMetadata("Night Walk"), TrackSource("local", SourceKind.LOCAL,
                fixtureAlbum.resolve("03 Night Walk.wav").toString()))
            val cache = OfflineMusic(store, library, connection::client, directory.resolve("audio").toString(), Playlists(store))
            offline = cache
            val player = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), connection, offline = cache)
            controller = player
            player.awaitStartup()
            player.playTrack(remote.id).join()
            withTimeout(5_000) { player.state.first { it.playback.playing && it.playback.trackId == remote.id } }
            player.skip(1).join()
            withTimeout(3_000) { player.state.first { it.playback.playing && it.playback.trackId == local.id } }
            val downloaded = withTimeout(5_000) { cache.state.first { it[remote.id]?.status == DownloadStatus.COMPLETE } }.getValue(remote.id)
            assertEquals(song.sizeBytes, Files.size(Path.of(downloaded.path!!)))
            cache.emptyCache(store)
            assertEquals(false, library.findTrack(remote.id)!!.sources.any { it.kind == SourceKind.DOWNLOAD })
        } finally { controller?.closeAndJoin(); offline?.closeAndJoin(); connection.disconnect() }
    }

    @Test
    fun reopeningTheAppRestoresTheSameQueueOccurrenceAndPausedPlayhead() = runBlocking {
        val directory = Files.createTempDirectory("playback-recovery")
        val database = directory.resolve("library.db").toString()
        var store = openMusicStore(database)
        var controller: MusicController? = null
        try {
            val library = MusicLibrary(store)
            val tracks = LocalFiles(library).scan(fixtureMusic.toString())
            val first = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"))
            controller = first
            first.awaitStartup()
            first.playTrack(tracks.first { it.metadata.title == "Northern Light" }.id).join()
            withTimeout(3_000) { first.state.first { it.playback.playing } }
            first.togglePlayback().join()
            first.seek(1_400).join()
            val before = withTimeout(3_000) { first.state.first {
                !it.playback.playing && it.queue.positionMs in 1_390..1_410
            } }.queue
            first.close(); store.close()
            store = openMusicStore(database)
            val reopened = MusicController(MusicLibrary(store), PlaybackQueue(store), MpvPlaybackEngine("null"))
            controller = reopened
            val after = try { withTimeout(3_000) { reopened.state.first {
                it.playback.durationMs > 0 && it.playback.positionMs in 1_390..1_410
            } } } catch (error: Exception) {
                throw AssertionError("Restored playhead: ${reopened.state.value.playback}; saved: $before", error)
            }
            assertEquals(before.entries to before.currentEntryId, after.queue.entries to after.queue.currentEntryId)
            assertEquals(false, after.playback.playing)
        } finally { controller?.closeAndJoin(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun playNextChangesTheLivePlaylistAndPersistsTheAutomaticTransition() = withLibrary {
        val tracks = LocalFiles(library).scan(fixtureMusic.toString()).associateBy { it.metadata.title }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null")).closing()
        controller.awaitStartup()
        controller.playTrack(tracks.getValue("Long Way Home").id).join()
        controller.enqueue(tracks.getValue("Northern Light").id, QueueAction.PLAY_NEXT).join()
        val advanced = withTimeout(5_000) { controller.state.first {
            it.playback.trackId == tracks.getValue("Northern Light").id && it.playback.playing
        } }
        assertEquals(tracks.getValue("Northern Light").id, advanced.queue.currentTrackId)
        assertEquals(advanced.queue.currentEntryId, controller.queue.snapshot().currentEntryId)
    }
}
