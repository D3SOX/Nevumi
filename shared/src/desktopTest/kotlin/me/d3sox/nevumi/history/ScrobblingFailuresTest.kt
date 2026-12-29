package me.d3sox.nevumi.history

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.navidrome.NavidromeChanges
import me.d3sox.nevumi.navidrome.NavidromeConnection
import me.d3sox.nevumi.navidrome.ServerCredentials
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.playback.PlaybackStatus
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.security.CredentialVault
import me.d3sox.nevumi.storage.MusicStore
import me.d3sox.nevumi.storage.openMusicStore
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertEquals

class ScrobblingFailuresTest {
    private val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
    private val vault = object : CredentialVault {
        private val secrets = ConcurrentHashMap<String, String>()
        override suspend fun save(key: String, secret: String) { secrets[key] = secret }
        override suspend fun read(key: String) = secrets[key]
        override suspend fun delete(key: String) { secrets.remove(key) }
    }

    private suspend fun recordQualifiedListen(store: MusicStore, library: MusicLibrary) {
        val song = library.importTrack(TrackMetadata("Song", "Artist", durationMs = 180_000),
            TrackSource("local", SourceKind.LOCAL, "/private/song.flac"))
        var elapsed = 0L
        val history = ListeningHistory(store, library, wallClock = { 10_000 }, elapsedClock = { elapsed })
        val playing = PlaybackStatus(song.id, playing = true, durationMs = 180_000, playbackId = "play")
        history.record(playing); elapsed = 100_000; history.record(playing.copy(playing = false))
    }

    @Test
    fun unreadableLastFmCredentialsNeedASignInAndDoNotStopOtherSubmissions() = runBlocking {
        val directory = Files.createTempDirectory("scrobbling-unreadable-credentials")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val http = HttpClient(MockEngine { request ->
            if (request.url.encodedPath.endsWith("validate-token")) respond("""{"valid":true,"user_name":"fixture"}""", headers = jsonHeaders)
            else respond("""{"status":"ok"}""", headers = jsonHeaders)
        })
        try {
            val library = MusicLibrary(store)
            val scrobbling = Scrobbling(store, library, http, vault, now = { 1_000 })
            val listenBrainz = scrobbling.connectListenBrainz("fixture-token")
            val lastFm = ScrobblingProfile("lastfm", ScrobblingService.LASTFM, "fixture", "https://ws.audioscrobbler.com/2.0/", 0)
            store.put("scrobbling-profile:${lastFm.id}", "scrobbling-profiles", lastFm)
            vault.save("scrobbling:${lastFm.id}", "not credentials")
            recordQualifiedListen(store, library)
            scrobbling.enqueueEligible()
            scrobbling.runPending()
            val states = scrobbling.submissions().associate { it.profileId to it.state }
            assertEquals(mapOf(listenBrainz.id to ScrobbleState.CONFIRMED, lastFm.id to ScrobbleState.AUTHORIZATION), states)
            scrobbling.closeAndJoin()
        } finally { http.close(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun aMissingSavedLoginAsksToReconnectTheAccount() = runBlocking {
        val directory = Files.createTempDirectory("scrobbling-missing-credentials")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val http = HttpClient(MockEngine { error("Nothing can be sent without a login: ${it.url}") })
        try {
            val library = MusicLibrary(store)
            val scrobbling = Scrobbling(store, library, http, vault, now = { 1_000 })
            for ((service, address) in listOf(ScrobblingService.LISTENBRAINZ to "https://api.listenbrainz.org",
                ScrobblingService.LASTFM to "https://ws.audioscrobbler.com/2.0/"))
                store.put("scrobbling-profile:$service", "scrobbling-profiles", ScrobblingProfile(service.name, service, "fixture", address, 0))
            recordQualifiedListen(store, library)
            scrobbling.enqueueEligible()
            scrobbling.runPending()
            assertEquals(mapOf("LISTENBRAINZ" to "Reconnect your ListenBrainz account.", "LASTFM" to "Reconnect your Last.fm account."),
                scrobbling.submissions().filter { it.state == ScrobbleState.AUTHORIZATION }.associate { it.profileId to it.error })
            scrobbling.closeAndJoin()
        } finally { http.close(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun signingInToTheMusicServerAgainSendsTheListensItRejected() = runBlocking {
        val directory = Files.createTempDirectory("scrobbling-changed-password")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val rejected = java.util.concurrent.atomic.AtomicBoolean(false)
        val http = HttpClient(MockEngine { request ->
            respond(if (rejected.get() && request.url.encodedPath.endsWith("scrobble.view")) """{"subsonic-response":{"status":"failed","error":{"code":40}}}"""
                else """{"subsonic-response":{"status":"ok"}}""", headers = jsonHeaders)
        })
        try {
            val library = MusicLibrary(store)
            val connection = NavidromeConnection(store, http, vault)
            connection.connect("https://music.example.test", ServerCredentials("fixture", "old"))
            val song = library.importTrack(TrackMetadata("Song", "Artist", durationMs = 180_000),
                TrackSource("server:${connection.client()!!.serverId}:song", SourceKind.SERVER, "song"))
            val scrobbling = Scrobbling(store, library, http, vault, navidrome = connection::client, now = { 1_000 })
            scrobbling.configureNavidrome()
            var elapsed = 0L
            val history = ListeningHistory(store, library, wallClock = { 10_000 }, elapsedClock = { elapsed })
            val playing = PlaybackStatus(song.id, playing = true, durationMs = 180_000, playbackId = "play")
            history.record(playing); elapsed = 100_000; history.record(playing.copy(playing = false))
            rejected.set(true)
            scrobbling.enqueueEligible()
            scrobbling.runPending()
            assertEquals(ScrobbleState.AUTHORIZATION, scrobbling.submissions().single().state)

            rejected.set(false)
            val player = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), connection, scrobbling = scrobbling,
                serverChanges = NavidromeChanges(store, library, client = connection::client))
            try {
                player.connectServer("https://music.example.test", "fixture", "new").join()
                withTimeout(5_000) { while (scrobbling.submissions().single().state != ScrobbleState.CONFIRMED) delay(20) }
            } finally { player.closeAndJoin() }
        } finally { http.close(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun unreadableLastFmCredentialsDoNotStopTheWorkerWhileASongPlays() = runBlocking {
        val directory = Files.createTempDirectory("scrobbling-unreadable-now-playing")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val http = HttpClient(MockEngine { request ->
            if (request.url.encodedPath.endsWith("validate-token")) respond("""{"valid":true,"user_name":"fixture"}""", headers = jsonHeaders)
            else respond("""{"status":"ok"}""", headers = jsonHeaders)
        })
        try {
            val library = MusicLibrary(store)
            val scrobbling = Scrobbling(store, library, http, vault, now = { 1_000 })
            val listenBrainz = scrobbling.connectListenBrainz("fixture-token")
            val lastFm = ScrobblingProfile("lastfm", ScrobblingService.LASTFM, "fixture", "https://ws.audioscrobbler.com/2.0/", 0)
            store.put("scrobbling-profile:${lastFm.id}", "scrobbling-profiles", lastFm)
            vault.save("scrobbling:${lastFm.id}", "not credentials")
            recordQualifiedListen(store, library)
            // Now Playing reads the Last.fm credentials before the worker submits anything.
            scrobbling.onPlayback(PlaybackStatus(library.tracks().single().id, playing = true, playWhenReady = true, durationMs = 180_000,
                playbackId = "now"))
            scrobbling.start()
            val expected = mapOf(listenBrainz.id to ScrobbleState.CONFIRMED, lastFm.id to ScrobbleState.AUTHORIZATION)
            withTimeout(5_000) { while (scrobbling.submissions().associate { it.profileId to it.state } != expected) delay(20) }
            scrobbling.closeAndJoin()
        } finally { http.close(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun anUnavailableServiceKeepsTheListenPendingForARetry() = runBlocking {
        val directory = Files.createTempDirectory("scrobbling-unavailable-service")
        val store = openMusicStore(directory.resolve("library.db").toString())
        var status = HttpStatusCode.ServiceUnavailable
        val http = HttpClient(MockEngine { request ->
            if (request.url.encodedPath.endsWith("validate-token")) respond("""{"valid":true,"user_name":"fixture"}""", headers = jsonHeaders)
            else respond("""{"status":"ok"}""", status, jsonHeaders)
        })
        try {
            val library = MusicLibrary(store)
            var clock = 1_000L
            val scrobbling = Scrobbling(store, library, http, vault, now = { clock })
            scrobbling.connectListenBrainz("fixture-token")
            recordQualifiedListen(store, library)
            scrobbling.enqueueEligible()
            scrobbling.runPending()
            assertEquals(ScrobbleState.PENDING, scrobbling.submissions().single().state)
            status = HttpStatusCode.OK
            clock += 60_000
            scrobbling.runPending()
            assertEquals(ScrobbleState.CONFIRMED, scrobbling.submissions().single().state)
            scrobbling.closeAndJoin()
        } finally { http.close(); store.close(); directory.toFile().deleteRecursively() }
    }
}
