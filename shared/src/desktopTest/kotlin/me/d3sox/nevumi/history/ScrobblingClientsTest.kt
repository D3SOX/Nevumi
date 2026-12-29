package me.d3sox.nevumi.history

import me.d3sox.nevumi.library.TrackMetadata
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.io.IOException
import java.security.MessageDigest
import kotlin.test.*

class ScrobblingClientsTest {
    private val listen = Listen("listen", "canonical", "play", 1_700_000_123_456,
        TrackMetadata("Song & night", "Artíst", "Album", durationMs = 180_000, trackNumber = 2,
            albumArtist = "Various", folder = "/private/music", recordingId = "189002e7-3285-4e2e-92a3-7f6c30d407a2"),
        listenedMs = 100_000, playedMs = 100_000, durationMs = 180_000, ended = true)

    @Test
    fun missingLastFmConfirmationsStayUncertainAndExplicitRejectionsAndRateLimitsRemainDistinct() = runBlocking {
        var payload = "{}"
        var status = HttpStatusCode.OK
        val http = HttpClient(MockEngine { respond(payload, status, jsonHeaders) })
        try {
            val client = LastFmClient(http, "fixture-key", "fixture-secret", "fixture-session")
            for (request in listOf<suspend () -> Unit>({ client.requestAuthorization(); Unit },
                { client.finishAuthorization("request-token"); Unit }, { client.submit(listen) }, { client.nowPlaying(listen) })) {
                val failure = assertFailsWith<ScrobbleException> { request() }
                assertEquals(ScrobbleFailure.UNCERTAIN, failure.failure)
                assertNull(failure.cause)
            }
            payload = """{"token":""}"""
            assertEquals(ScrobbleFailure.UNCERTAIN, assertFailsWith<ScrobbleException> { client.requestAuthorization() }.failure)
            payload = """{"session":{"name":"fixture","key":""}}"""
            assertEquals(ScrobbleFailure.UNCERTAIN, assertFailsWith<ScrobbleException> { client.finishAuthorization("token") }.failure)
            payload = """{"scrobbles":{"scrobble":{"ignoredMessage":{}}}}"""
            assertEquals(ScrobbleFailure.UNCERTAIN, assertFailsWith<ScrobbleException> { client.submit(listen) }.failure)
            payload = """{"scrobbles":{"scrobble":{"ignoredMessage":{"code":"5"}}}}"""
            assertEquals(ScrobbleFailure.REJECTED, assertFailsWith<ScrobbleException> { client.submit(listen) }.failure)
            payload = """{"error":29,"message":"private-secret"}"""
            val limited = assertFailsWith<ScrobbleException> { client.submit(listen) }
            assertEquals(ScrobbleFailure.RETRYABLE, limited.failure)
            assertFalse(limited.stackTraceToString().contains("private-secret"))
            status = HttpStatusCode.TooManyRequests
            assertEquals(ScrobbleFailure.RETRYABLE, assertFailsWith<ScrobbleException> { ListenBrainzClient(http, "fixture-token").submit(listen) }.failure)
        } finally { http.close() }
    }

    @Test
    fun unavailableServicesAreRetriedAndGatewayFailuresStayUncertain() = runBlocking {
        var status = HttpStatusCode.BadGateway
        val http = HttpClient(MockEngine { respond("<html>Bad gateway</html>", status) })
        try {
            for ((code, expected) in listOf(HttpStatusCode.BadGateway to ScrobbleFailure.UNCERTAIN,
                HttpStatusCode.ServiceUnavailable to ScrobbleFailure.RETRYABLE, HttpStatusCode.GatewayTimeout to ScrobbleFailure.UNCERTAIN,
                HttpStatusCode.InternalServerError to ScrobbleFailure.UNCERTAIN)) {
                status = code
                assertEquals(expected, assertFailsWith<ScrobbleException> { ListenBrainzClient(http, "fixture-token").submit(listen) }.failure, "$code")
                assertEquals(expected, assertFailsWith<ScrobbleException> {
                    LastFmClient(http, "fixture-key", "fixture-secret", "fixture-session").submit(listen)
                }.failure, "$code")
            }
        } finally { http.close() }
    }

    @Test
    fun topArtistsAreReadForTheUserAndPeriodIncludingASingleArtistChart() = runBlocking {
        var payload = ""
        var form: Parameters? = null
        val http = HttpClient(MockEngine { request -> form = parseQueryString(body(request.body)); respond(payload, headers = jsonHeaders) })
        try {
            val client = LastFmClient(http, "fixture-key", "fixture-secret")
            payload = """{"topartists":{"artist":[{"name":"Nova","mbid":"11111111-1111-4111-8111-111111111111","playcount":"42"},
                {"name":"Echo","mbid":"","playcount":"7"},{"name":" ","mbid":""}]}}"""
            assertEquals(listOf(LastFmArtist("Nova", "11111111-1111-4111-8111-111111111111", 42), LastFmArtist("Echo", "", 7)),
                client.topArtists("fixture", LastFmPeriod.QUARTER, 50))
            assertEquals(mapOf("method" to "user.getTopArtists", "user" to "fixture", "period" to "3month", "limit" to "50"),
                listOf("method", "user", "period", "limit").associateWith { form!![it] })
            payload = """{"topartists":{"artist":{"name":"Solo","playcount":"1"}}}"""
            assertEquals(listOf(LastFmArtist("Solo", "", 1)), client.topArtists("fixture", LastFmPeriod.OVERALL, 50))
        } finally { http.close() }
    }

    @Test
    fun recentPlaysLeaveOutTheSongPlayingNowAndReadASinglePlay() = runBlocking {
        var payload = ""
        var form: Parameters? = null
        val http = HttpClient(MockEngine { request -> form = parseQueryString(body(request.body)); respond(payload, headers = jsonHeaders) })
        try {
            val client = LastFmClient(http, "fixture-key", "fixture-secret", "fixture-session")
            payload = """{"recenttracks":{"track":[
                {"artist":{"mbid":"","#text":"Nova"},"name":"Now","album":{"mbid":"","#text":""},"@attr":{"nowplaying":"true"}},
                {"artist":{"mbid":"","#text":"Nova"},"name":"Dawn","album":{"mbid":"","#text":"First Light"},"date":{"uts":"1700000300","#text":"14 Nov 2023, 22:18"}},
                {"artist":{"mbid":"","#text":"Echo"},"name":"Dusk","album":{"mbid":"","#text":""},"date":{"uts":"1700000000","#text":"14 Nov 2023, 22:13"}}],
                "@attr":{"user":"fixture","totalPages":"3","page":"1","perPage":"200","total":"412"}}}"""
            assertEquals(ServicePage(listOf(ServicePlay(1_700_000_300, "Nova", "Dawn", "First Light"), ServicePlay(1_700_000_000, "Echo", "Dusk")), 3, 412),
                client.recentPlays("fixture", 5, 1_700_000_400))
            assertEquals(mapOf("method" to "user.getRecentTracks", "user" to "fixture", "from" to "5", "to" to "1700000400", "limit" to "200", "page" to "1", "sk" to "fixture-session"),
                listOf("method", "user", "from", "to", "limit", "page", "sk").associateWith { form!![it] })
            payload = """{"recenttracks":{"track":{"artist":{"name":"Solo"},"name":"Only","album":{"#text":""},"date":{"uts":"7"}},"@attr":{"totalPages":"1","total":"1"}}}"""
            assertEquals(listOf(ServicePlay(7, "Solo", "Only")), client.recentPlays("fixture", 0, 9).plays)
            payload = """{"recenttracks":{"track":[],"@attr":{"totalPages":"0","total":"0"}}}"""
            assertEquals(ServicePage(emptyList(), 0, 0), client.recentPlays("fixture", 0, 9))
            // Taken for the last page, a reply without counts would end an import early.
            payload = """{"recenttracks":{"track":[]}}"""
            assertEquals(ScrobbleFailure.UNCERTAIN, assertFailsWith<ScrobbleException> { client.recentPlays("fixture", 0, 9) }.failure)
            payload = """{"error":17,"message":"Login: User required to be logged in"}"""
            assertEquals("Last.fm hides your recent listening. Show it in your Last.fm privacy settings.",
                assertFailsWith<ScrobbleException> { client.recentPlays("fixture", 0, 9) }.message)
            payload = """{"error":33,"message":"Pro Required - The owner of this API key must have an active Pro subscription to call this method"}"""
            for (read in listOf<suspend () -> Any>({ client.recentPlays("fixture", 0, 9) }, { client.topArtists("fixture", LastFmPeriod.YEAR, 5) }))
                assertContains(assertFailsWith<ScrobbleException> { read() }.message.orEmpty(), "Last.fm Pro")
        } finally { http.close() }
    }

    @Test
    fun invalidOptionalRecordingIdentifiersAreOmittedWithoutDroppingTheListen() = runBlocking {
        var metadata: JsonObject? = null
        var form: Parameters? = null
        val http = HttpClient(MockEngine { request ->
            if (request.url.encodedPath.endsWith("submit-listens")) {
                metadata = Json.parseToJsonElement(body(request.body)).jsonObject.getValue("payload").jsonArray.single()
                    .jsonObject.getValue("track_metadata").jsonObject
                respond("""{"status":"ok"}""", headers = jsonHeaders)
            } else {
                form = parseQueryString(body(request.body))
                respond("""{"scrobbles":{"scrobble":{"ignoredMessage":{"code":"0"}}}}""", headers = jsonHeaders)
            }
        })
        try {
            val invalid = listen.copy(metadata = listen.metadata.copy(recordingId = "not-an-mbid"))
            ListenBrainzClient(http, "fixture-token").submit(invalid)
            LastFmClient(http, "fixture-key", "fixture-secret", "fixture-session").submit(invalid)
            assertFalse(requireNotNull(metadata).getValue("additional_info").jsonObject.containsKey("recording_mbid"))
            assertEquals(listen.metadata.title, requireNotNull(metadata).getValue("track_name").jsonPrimitive.content)
            assertNull(requireNotNull(form)["mbid"])
            assertEquals(listen.metadata.title, requireNotNull(form)["track"])
        } finally { http.close() }
    }

    @Test
    fun listenBrainzAuthenticatesInTheHeaderAndReceivesMetadataWithoutPrivatePaths() = runBlocking {
        val submissions = mutableListOf<JsonObject>()
        val http = HttpClient(MockEngine { request ->
            assertEquals("Token fixture-token", request.headers[HttpHeaders.Authorization])
            assertTrue(request.url.parameters.isEmpty())
            when (request.url.encodedPath) {
                "/1/validate-token" -> respond("""{"valid":true,"user_name":"fixture"}""", headers = jsonHeaders)
                "/1/submit-listens" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    submissions += Json.parseToJsonElement(body(request.body)).jsonObject
                    respond("""{"status":"ok"}""", headers = jsonHeaders)
                }
                else -> error("Unexpected endpoint")
            }
        })
        try {
            val client = ListenBrainzClient(http, "fixture-token", "https://listens.example.test")
            assertEquals("fixture", client.validateToken())
            client.submit(listen)
            client.nowPlaying(listen)
            assertEquals(listOf("single", "playing_now"), submissions.map { it.getValue("listen_type").jsonPrimitive.content })
            val saved = submissions.first().getValue("payload").jsonArray.single().jsonObject
            assertEquals(1_700_000_123L, saved.getValue("listened_at").jsonPrimitive.long)
            val metadata = saved.getValue("track_metadata").jsonObject
            assertEquals("Artíst", metadata.getValue("artist_name").jsonPrimitive.content)
            assertEquals("Song & night", metadata.getValue("track_name").jsonPrimitive.content)
            assertEquals("Album", metadata.getValue("release_name").jsonPrimitive.content)
            assertEquals(180_000, metadata.getValue("additional_info").jsonObject.getValue("duration_ms").jsonPrimitive.int)
            assertEquals(listen.metadata.recordingId, metadata.getValue("additional_info").jsonObject.getValue("recording_mbid").jsonPrimitive.content)
            assertFalse(submissions.last().getValue("payload").jsonArray.single().jsonObject.containsKey("listened_at"))
            assertFalse(submissions.toString().contains("/private"))
            assertFalse(submissions.toString().contains("canonical"))
            assertFalse(submissions.toString().contains("fixture-token"))
        } finally { http.close() }
    }

    @Test
    fun lastFmAuthorizationAndSubmissionsUseSignedUtf8FormsAndKeepSecretsOutOfUrls() = runBlocking {
        val forms = mutableListOf<Parameters>()
        val http = HttpClient(MockEngine { request ->
            assertEquals(HttpMethod.Post, request.method)
            assertTrue(request.url.parameters.isEmpty())
            val form = parseQueryString(body(request.body))
            val signed = form.entries().filter { it.key !in setOf("api_sig", "format", "callback") }
                .sortedBy { it.key }.joinToString("") { it.key + it.value.single() } + "fixture-secret"
            val expected = MessageDigest.getInstance("MD5").digest(signed.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            assertEquals(expected, form["api_sig"])
            forms += form
            respond(when (form["method"]) {
                "auth.getToken" -> """{"token":"request-token"}"""
                "auth.getSession" -> """{"session":{"name":"fixture","key":"fixture-session"}}"""
                "track.scrobble" -> """{"scrobbles":{"@attr":{"accepted":"1","ignored":"0"},"scrobble":{"ignoredMessage":{"code":"0","#text":""}}}}"""
                "track.updateNowPlaying" -> """{"nowplaying":{"ignoredMessage":{"code":"0","#text":""}}}"""
                else -> error("Unexpected method")
            }, headers = jsonHeaders)
        })
        try {
            val auth = LastFmClient(http, "fixture-key", "fixture-secret")
            val authorization = auth.requestAuthorization()
            val address = Url(authorization.url)
            assertEquals("www.last.fm", address.host)
            assertEquals("fixture-key", address.parameters["api_key"])
            assertEquals("request-token", address.parameters["token"])
            assertFalse(authorization.toString().contains("request-token"))
            val session = auth.finishAuthorization(authorization.token)
            assertEquals("fixture", session.username)
            assertFalse(session.toString().contains("fixture-session"))
            val client = LastFmClient(http, "fixture-key", "fixture-secret", session.key)
            client.submit(listen)
            client.nowPlaying(listen)
            val scrobble = forms.single { it["method"] == "track.scrobble" }
            assertEquals("Artíst", scrobble["artist"])
            assertEquals("Song & night", scrobble["track"])
            assertEquals("1700000123", scrobble["timestamp"])
            assertEquals("180", scrobble["duration"])
            assertEquals("2", scrobble["trackNumber"])
            assertEquals("fixture-session", scrobble["sk"])
            assertFalse(forms.toString().contains("/private"))
            assertFalse(forms.last().contains("timestamp"))
        } finally { http.close() }
    }

    @Test
    fun authenticationFailuresAndAmbiguousTransportFailuresAreDistinctAndRedacted() = runBlocking {
        val denied = HttpClient(MockEngine { respond("""{"error":9,"message":"Invalid session key"}""", headers = jsonHeaders) })
        val failed = HttpClient(MockEngine { throw IOException("Failure with secret=fixture-secret and token=fixture-token") })
        try {
            assertEquals(ScrobbleFailure.AUTHORIZATION, assertFailsWith<ScrobbleException> {
                LastFmClient(denied, "fixture-key", "fixture-secret", "invalid").submit(listen)
            }.failure)
            val forbidden = HttpClient(MockEngine { respond("""{"error":14,"message":"Unauthorized Token"}""", HttpStatusCode.Forbidden, jsonHeaders) })
            val unauthorized = try { assertFailsWith<ScrobbleException> { LastFmClient(forbidden, "fixture-key", "fixture-secret").finishAuthorization("token") } }
            finally { forbidden.close() }
            assertEquals(ScrobbleFailure.AUTHORIZATION, unauthorized.failure)
            assertEquals("Authorize Nevumi in Last.fm, then complete sign-in.", unauthorized.message)
            val error = assertFailsWith<ScrobbleException> { ListenBrainzClient(failed, "fixture-token").submit(listen) }
            assertEquals(ScrobbleFailure.UNCERTAIN, error.failure)
            assertFalse(error.toString().contains("fixture-secret"))
            assertFalse(error.toString().contains("fixture-token"))
            assertNull(error.cause)
        } finally { denied.close(); failed.close() }
    }

    @Test
    fun lastFmDoesNotSubmitShortSongs() = runBlocking {
        var requests = 0
        val http = HttpClient(MockEngine { requests++; respond("{}", headers = jsonHeaders) })
        try {
            val client = LastFmClient(http, "fixture-key", "fixture-secret", "fixture-session")
            assertFailsWith<IllegalArgumentException> { client.submit(listen.copy(durationMs = 30_000)) }
            assertEquals(0, requests)
        } finally { http.close() }
    }

    private fun body(content: OutgoingContent) = (content as OutgoingContent.ByteArrayContent).bytes().decodeToString()
    private val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

    @Test
    fun requestsThatNeverReachTheServiceAreRetriedInsteadOfLeftUncertain() = runBlocking {
        val unreachable = HttpClient(MockEngine { throw java.net.ConnectException("Connection refused") })
        val refused = assertFailsWith<ScrobbleException> { ListenBrainzClient(unreachable, "token", "https://listenbrainz.example").validateToken() }
        assertEquals(ScrobbleFailure.RETRYABLE, refused.failure)
        val unknownHost = HttpClient(MockEngine { throw java.net.UnknownHostException("listenbrainz.example") })
        assertEquals(ScrobbleFailure.RETRYABLE,
            assertFailsWith<ScrobbleException> { ListenBrainzClient(unknownHost, "token", "https://listenbrainz.example").validateToken() }.failure)
        val timedOut = HttpClient(MockEngine { throw java.net.SocketTimeoutException("Read timed out") })
        assertEquals(ScrobbleFailure.UNCERTAIN,
            assertFailsWith<ScrobbleException> { ListenBrainzClient(timedOut, "token", "https://listenbrainz.example").validateToken() }.failure)
        unreachable.close(); unknownHost.close(); timedOut.close()
    }
}
