package me.d3sox.nevumi.app

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.library.TrackMetadata
import me.d3sox.nevumi.library.TrackSource
import me.d3sox.nevumi.navidrome.NavidromeConnection
import me.d3sox.nevumi.navidrome.ServerCredentials
import me.d3sox.nevumi.navidrome.ServerDiscovery
import me.d3sox.nevumi.playback.AudioEffects
import me.d3sox.nevumi.playback.PlayableTrack
import me.d3sox.nevumi.playback.PlaybackEngine
import me.d3sox.nevumi.playback.PlaybackStatus
import me.d3sox.nevumi.playback.RepeatMode
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.queue.QueueEntry
import me.d3sox.nevumi.queue.QueueSnapshot
import me.d3sox.nevumi.security.CredentialVault
import me.d3sox.nevumi.storage.MusicStore
import me.d3sox.nevumi.storage.openMusicStore
import me.d3sox.nevumi.sync.LibrarySync
import me.d3sox.nevumi.sync.PairedDevices
import me.d3sox.nevumi.sync.PairedDevicesState
import me.d3sox.nevumi.sync.PlaybackReceiver
import me.d3sox.nevumi.sync.PlaybackTransfer
import java.nio.file.Files
import java.util.Collections
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PlaybackRecoveryTest {
    @Test fun aSyncedQueueWhoseSongCannotPlayHereEmptiesThePlayerAndLaterSyncsStillArrive() = withServer { server ->
        val devices = FakePairedDevices(LibrarySync(server.store, server.library))
        val player = server.player(devices)
        val songs = listOf("Playing", "Elsewhere", "Later").map { server.song(it) }
        val missing = server.library.importTrack(TrackMetadata("Missing"), TrackSource("missing", SourceKind.LOCAL, "/missing.flac"))
        player.state.first { state -> state.tracks.size == 4 }
        player.playTrack(songs[0].id, listOf(songs[0].id), 0).join()
        val queue = PlaybackQueue(server.store)

        // The sync takes away the playing song, and the one that follows is not on this device.
        queue.restore(QueueSnapshot(listOf(QueueEntry("gone", missing.id)), "gone"))
        devices.state.update { it.copy(receivedLibraries = 1) }
        withTimeout(5_000) { player.state.first { it.queue.currentEntryId == "gone" } }
        assertEquals("This track has no available audio source", withTimeout(5_000) { player.state.first { it.error != null } }.error)
        withTimeout(5_000) { while (server.engine.queue.value.isNotEmpty()) delay(10) }
        assertEquals(false, server.engine.status.value.playWhenReady)

        queue.restore(QueueSnapshot(listOf(QueueEntry("next", songs[2].id)), "next"))
        devices.state.update { it.copy(receivedLibraries = 2) }
        withTimeout(5_000) { player.state.first { it.queue.currentEntryId == "next" } }
    }

    @Test fun aQueuedSongThatFailedOncePlaysAgainWhenItIsChosen() = withServer { server ->
        val player = server.player()
        val songs = listOf("First", "Second").map { server.song(it) }
        player.state.first { state -> state.tracks.size == 2 }
        player.playTrack(songs[0].id, songs.map { it.id }, 0).join()
        val failing = player.state.value.queue.entries.first().id
        server.engine.status.update { it.copy(playing = false, error = "Network lost") }
        withTimeout(5_000) { player.state.first { it.error == "Network lost" } }
        player.skip(1).join()
        assertEquals(songs[1].id, server.engine.status.value.trackId)
        player.dismissError("Network lost")

        player.selectQueueEntry(failing).join()
        assertNull(player.state.value.error)
        assertEquals(songs[0].id, server.engine.status.value.trackId)
    }

    @Test fun aSlowLookupOfSimilarSongsDoesNotReplaceASongChosenMeanwhile() = withServer { server ->
        val player = server.player()
        val artist = server.song("Seed", "Artist")
        val similar = server.song("Similar")
        val chosen = server.song("Chosen")
        player.state.first { state -> state.tracks.size == 3 }
        val lookup = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        server.answers["search3"] = { """"searchResult3":{"artist":[{"id":"artist","name":"Artist"}]}""" }
        server.answers["getSimilarSongs2"] = {
            lookup.complete(Unit); answer.await()
            """"similarSongs2":{"song":[{"id":"Similar","title":"Similar"}]}"""
        }
        val playing = player.discoveryController.playSimilarToArtist(artist.metadata.artist)
        withTimeout(5_000) { lookup.await() }
        player.playTrack(chosen.id, listOf(chosen.id), 0).join()
        answer.complete(Unit)
        playing.join()
        assertEquals(chosen.id, player.state.value.queue.currentTrackId, "$similar replaced the song chosen later")
    }

    @Test fun aLibraryRefreshKeepsThePodcastCovers() = withServer { server ->
        val context = ControllerContext()
        val key = channelArtworkKey("server", "channel")
        context.update { it.copy(artwork = mapOf(key to "/covers/channel.jpg", "gone" to "/covers/gone.jpg")) }
        AppStateLoader(context, server.library, PlaybackQueue(server.store), null, null, null, null, null, null, null).refresh()
        assertEquals(mapOf(key to "/covers/channel.jpg"), context.state.value.artwork)
    }

    @Test fun anEpisodeThatFadesIntoTheNextOneStartsFromTheBeginningNextTime() = withServer { server ->
        val player = server.player()
        val serverId = server.connection.client()!!.serverId
        val episodes = listOf("one", "two").map { id -> server.library.importTrack(TrackMetadata(id, durationMs = 120_000),
            TrackSource("podcast:$serverId:$id", SourceKind.PODCAST, "stream-$id")) }
        player.state.first { state -> state.tracks.size == 2 }
        player.playTrack(episodes[0].id, episodes.map { it.id }, 0).join()
        server.engine.status.update { it.copy(playing = true, positionMs = 102_000, durationMs = 120_000) }
        withTimeout(5_000) { player.state.first { it.playback.positionMs == 102_000L } }
        val next = player.state.value.queue.entries[1]
        server.requests.clear()
        // A 12 second crossfade at 1.5x speed leaves the episode 18 seconds before its end.
        server.engine.status.update { PlaybackStatus(next.trackId, playing = true, durationMs = 120_000, entryId = next.id, fadingOut = it) }
        withTimeout(5_000) { while (server.requests.none { it.endsWith("Bookmark") }) delay(10) }
        assertEquals(listOf("deleteBookmark"), server.requests.filter { it.endsWith("Bookmark") })
    }
}

private class ServerFixture(val store: MusicStore, val library: MusicLibrary, val connection: NavidromeConnection,
    /** The body of a server answer by endpoint; other requests get an empty one. */
    val answers: MutableMap<String, suspend () -> String>, val requests: MutableList<String>) {
    val engine = StagedEngine()
    val players = mutableListOf<MusicController>()
    suspend fun player(devices: PairedDevices? = null) = MusicController(library, PlaybackQueue(store), engine, connection, pairedDevices = devices,
        discovery = ServerDiscovery(store, connection::client)).also { player ->
        players += player
        withTimeout(5_000) { player.state.first { it.started } }
    }
    suspend fun song(title: String, artist: String = "Someone"): Track = library.importTrack(TrackMetadata(title, artist),
        TrackSource("server:${connection.client()!!.serverId}:$title", SourceKind.SERVER, title))
}

private fun withServer(block: suspend (ServerFixture) -> Unit) = runBlocking {
    val directory = Files.createTempDirectory("playback-recovery")
    val store = openMusicStore(directory.resolve("library.db").toString())
    val answers = java.util.concurrent.ConcurrentHashMap<String, suspend () -> String>()
    val requests = Collections.synchronizedList(mutableListOf<String>())
    val http = HttpClient(MockEngine { request ->
        val endpoint = request.url.encodedPath.substringAfterLast('/').removeSuffix(".view")
        requests += endpoint
        val body = answers[endpoint]?.invoke().orEmpty()
        respond("""{"subsonic-response":{"status":"ok"${if (body.isEmpty()) "" else ",$body"}}}""",
            headers = headersOf(HttpHeaders.ContentType, "application/json"))
    })
    val connection = NavidromeConnection(store, http, object : CredentialVault {
        private var password: String? = null
        override suspend fun save(key: String, secret: String) { password = secret }
        override suspend fun read(key: String) = password
        override suspend fun delete(key: String) { password = null }
    })
    connection.connect("https://music.example.test", ServerCredentials("fixture", "test"))
    val fixture = ServerFixture(store, MusicLibrary(store), connection, answers, requests)
    try { block(fixture) }
    finally { fixture.players.forEach { it.closeAndJoin() }; http.close(); store.close(); directory.toFile().deleteRecursively() }
}

/** Plays nothing and keeps the queue it was given, so a test decides what the player reports. */
private class StagedEngine : PlaybackEngine {
    override val status = MutableStateFlow(PlaybackStatus())
    val queue = MutableStateFlow<List<PlayableTrack>>(emptyList())
    override fun load(track: PlayableTrack, positionMs: Long, play: Boolean) = loadQueue(listOf(track), 0, positionMs, play)
    override fun loadQueue(tracks: List<PlayableTrack>, startIndex: Int, positionMs: Long, play: Boolean) {
        val track = tracks[startIndex]
        queue.value = tracks
        status.value = PlaybackStatus(track.id, play, positionMs, 180_000, entryId = track.entryId, sourceId = track.sourceId,
            playWhenReady = play, playbackId = UUID.randomUUID().toString())
    }
    override fun updateQueue(tracks: List<PlayableTrack>) { queue.value = tracks }
    override fun play() = status.update { it.copy(playing = true, playWhenReady = true) }
    override fun pause() = status.update { it.copy(playing = false, playWhenReady = false) }
    override fun seek(positionMs: Long) = status.update { it.copy(positionMs = positionMs) }
    override fun setVolume(volume: Double) {}
    override fun setSpeed(speed: Double) {}
    override fun setPitch(pitch: Double) {}
    override suspend fun setAudioEffects(effects: AudioEffects) {}
    override fun setRepeat(mode: RepeatMode, playCount: Int?) = status.update { it.copy(repeatMode = mode, repeatPlays = playCount) }
    override fun close() {}
}

private class FakePairedDevices(override val library: LibrarySync) : PairedDevices {
    override val state = MutableStateFlow(PairedDevicesState())
    override val localAddresses = emptyList<String>()
    override suspend fun start() {}
    override fun setPlaybackReceiver(receiver: PlaybackReceiver) {}
    override fun close() {}
    override suspend fun closeAndJoin() {}
    override suspend fun createInvitation(host: String) = error("Unused")
    override suspend fun cancelInvitation() = error("Unused")
    override suspend fun pair(invitation: String) = error("Unused")
    override suspend fun synchronize(deviceId: String) = error("Unused")
    override suspend fun preparePlayback(deviceId: String, playback: PlaybackTransfer) = error("Unused")
    override suspend fun activatePlaybackTransfer(deviceId: String, transferId: String, positionMs: Long, playWhenReady: Boolean) = error("Unused")
    override suspend fun returnPlayback(deviceId: String, transferId: String) = error("Unused")
    override suspend fun cancelPlaybackTransfer(deviceId: String, transferId: String) = error("Unused")
    override suspend fun forget(deviceId: String) = error("Unused")
}
