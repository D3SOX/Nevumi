package me.d3sox.nevumi.history

import me.d3sox.nevumi.testing.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.navidrome.NavidromeChanges
import me.d3sox.nevumi.navidrome.NavidromeConnection
import me.d3sox.nevumi.navidrome.ServerCredentials
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.playback.PlaybackStatus
import me.d3sox.nevumi.queue.PlaybackQueue
import kotlin.test.Test
import kotlin.test.assertEquals

class ScrobblingFailuresTest {
    private val vault = MemoryVault()

    @Test
    fun aMissingSavedLoginAsksToReconnectTheAccount() = withLibrary {
        val http = HttpClient(MockEngine { error("Nothing can be sent without a login: ${it.url}") }).closing()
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
    }

    @Test
    fun signingInToTheMusicServerAgainSendsTheListensItRejected() = withLibrary {
        val rejected = java.util.concurrent.atomic.AtomicBoolean(false)
        val http = HttpClient(MockEngine { request ->
            respond(if (rejected.get() && request.url.encodedPath.endsWith("scrobble.view")) """{"subsonic-response":{"status":"failed","error":{"code":40}}}"""
                else """{"subsonic-response":{"status":"ok"}}""", headers = jsonHeaders)
        }).closing()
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
    }

    @Test
    fun unreadableLastFmCredentialsDoNotStopTheWorkerWhileASongPlays() = withLibrary {
        val http = listenBrainzHttp().closing()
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
    }

    @Test
    fun anUnavailableServiceKeepsTheListenPendingForARetry() = withLibrary {
        var status = HttpStatusCode.ServiceUnavailable
        val http = listenBrainzHttp { respond("""{"status":"ok"}""", status, jsonHeaders) }.closing()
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
    }
}
