package me.d3sox.nevumi.history

import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.request.forms.submitForm
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import me.d3sox.nevumi.navidrome.isUnreachableHost
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import okio.ByteString.Companion.encodeUtf8
import kotlin.uuid.Uuid

enum class ScrobbleFailure { AUTHORIZATION, RETRYABLE, REJECTED, UNCERTAIN }

class ScrobbleException(val failure: ScrobbleFailure, message: String) : Exception(message)

// Failing to resolve or reach the host means the request was never sent, so it is safe to retry later.
internal fun scrobbleFailure(error: Exception): ScrobbleException =
    if (error.isUnreachableHost()) ScrobbleException(ScrobbleFailure.RETRYABLE, "The scrobbling service could not be reached")
    else ScrobbleException(ScrobbleFailure.UNCERTAIN, "The scrobbling service did not confirm the request")

private suspend fun <T> scrobbleRequest(block: suspend () -> T): T = try { block() }
catch (cancelled: CancellationException) { throw cancelled }
catch (failure: ScrobbleException) { throw failure }
catch (error: Exception) { throw scrobbleFailure(error) }

private fun checkStatus(response: HttpResponse) {
    val code = response.status.value
    if (code in 200..299) return
    val failure = when (code) {
        401, 403 -> ScrobbleFailure.AUTHORIZATION
        // A service that is down (503) did not record the listen. A bad gateway (502) or gateway timeout (504) may come after the
        // service recorded it, like a read timeout, so those stay uncertain rather than risk a duplicate.
        429, 503 -> ScrobbleFailure.RETRYABLE
        in 400..499 -> ScrobbleFailure.REJECTED
        else -> ScrobbleFailure.UNCERTAIN
    }
    throw ScrobbleException(failure, "Scrobbling request failed: HTTP $code")
}

private fun requireMetadata(listen: Listen) {
    require(listen.metadata.artist.isNotBlank() && listen.metadata.title.isNotBlank()) { "Scrobbling needs an artist and song title" }
}

private fun recordingMbid(value: String): String? = try {
    Uuid.parse(value.trim()).takeUnless { it == Uuid.NIL }?.toString()
} catch (_: IllegalArgumentException) { null }

private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()

class ListenBrainzClient(private val http: HttpClient, private val token: String,
    private val baseUrl: String = "https://api.listenbrainz.org") {
    suspend fun validateToken(): String = scrobbleRequest {
        val response = http.get("${baseUrl.trimEnd('/')}/1/validate-token") { header(HttpHeaders.Authorization, "Token $token") }
        checkStatus(response)
        val result = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        if (result["valid"]?.jsonPrimitive?.booleanOrNull != true)
            throw ScrobbleException(ScrobbleFailure.AUTHORIZATION, "The ListenBrainz token is invalid")
        result.getValue("user_name").jsonPrimitive.content
    }

    /** How many plays [username] has. */
    suspend fun playCount(username: String): Int = scrobbleRequest { read(username, "listen-count").getValue("count").jsonPrimitive.int }

    /**
     * [username]'s plays that started before [until], in epoch seconds, newest first, until they reach [from]. ListenBrainz has no
     * numbered pages. A [page] after the first is only asked for when the one before held nothing but the last second, which it leaves out.
     */
    suspend fun plays(username: String, from: Long, until: Long, page: Int = 1): ServicePage = scrobbleRequest {
        val plays = read(username, "listens", "max_ts" to until - (page - 1), "count" to 1_000).getValue("listens").jsonArray.mapNotNull { listen ->
            val song = listen.jsonObject["track_metadata"] as? JsonObject ?: return@mapNotNull null
            ServicePlay(listen.jsonObject.getValue("listened_at").jsonPrimitive.long, song.text("artist_name"), song.text("track_name"), song.text("release_name"),
                (song["additional_info"] as? JsonObject)?.text("duration_ms")?.toLongOrNull() ?: 0)
        }
        val more = plays.isNotEmpty() && plays.minOf { it.at } > from
        ServicePage(plays.filter { it.artist.isNotEmpty() && it.title.isNotEmpty() }, if (more) page + 1 else page, plays.size)
    }

    private suspend fun read(username: String, what: String, vararg parameters: Pair<String, Number>): JsonObject {
        val response = http.get(baseUrl) {
            url { appendPathSegments("1", "user", username, what) }
            header(HttpHeaders.Authorization, "Token $token")
            for ((name, value) in parameters) parameter(name, value)
        }
        checkStatus(response)
        return Json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("payload").jsonObject
    }

    suspend fun submit(listen: Listen) = send(listen, nowPlaying = false)
    suspend fun nowPlaying(listen: Listen) = send(listen, nowPlaying = true)

    private suspend fun send(listen: Listen, nowPlaying: Boolean) {
        requireMetadata(listen)
        val payload = buildJsonObject {
            put("listen_type", if (nowPlaying) "playing_now" else "single")
            putJsonArray("payload") { add(buildJsonObject {
                if (!nowPlaying) put("listened_at", listen.startedAt / 1000)
                putJsonObject("track_metadata") {
                    put("artist_name", listen.metadata.artist); put("track_name", listen.metadata.title)
                    if (listen.metadata.album.isNotBlank()) put("release_name", listen.metadata.album)
                    putJsonObject("additional_info") {
                        put("submission_client", "Nevumi")
                        if (listen.durationMs > 0) put("duration_ms", listen.durationMs)
                        recordingMbid(listen.metadata.recordingId)?.let { put("recording_mbid", it) }
                    }
                }
            }) }
        }
        scrobbleRequest {
            val response = http.post("${baseUrl.trimEnd('/')}/1/submit-listens") {
                header(HttpHeaders.Authorization, "Token $token")
                contentType(ContentType.Application.Json); setBody(payload.toString())
            }
            checkStatus(response)
            val result = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            if (result["status"]?.jsonPrimitive?.content != "ok")
                throw ScrobbleException(ScrobbleFailure.UNCERTAIN, "ListenBrainz did not confirm the submission")
        }
    }
}

class LastFmAuthorization(internal val token: String, val url: String) {
    override fun toString() = "LastFmAuthorization([redacted])"
}
class LastFmSession(val username: String, internal val key: String) {
    override fun toString() = "LastFmSession(username=$username, key=[redacted])"
}

/** The periods Last.fm ranks a user's top artists over. */
enum class LastFmPeriod(internal val value: String) { MONTH("1month"), QUARTER("3month"), HALF_YEAR("6month"), YEAR("12month"), OVERALL("overall") }

/** An artist from a Last.fm chart; [mbid] is blank when Last.fm does not know the artist's MusicBrainz ID. */
data class LastFmArtist(val name: String, val mbid: String, val plays: Int)

class LastFmClient(private val http: HttpClient, private val apiKey: String, private val sharedSecret: String,
    private val sessionKey: String? = null, private val endpoint: String = "https://ws.audioscrobbler.com/2.0/") {
    suspend fun requestAuthorization(): LastFmAuthorization = scrobbleRequest {
        val token = request("auth.getToken").getValue("token").jsonPrimitive.content
        check(token.isNotBlank())
        val address = URLBuilder("https://www.last.fm/api/auth/").apply {
            parameters.append("api_key", apiKey); parameters.append("token", token)
        }.buildString()
        LastFmAuthorization(token, address)
    }
    suspend fun finishAuthorization(token: String): LastFmSession = scrobbleRequest {
        val session = request("auth.getSession", mapOf("token" to token)).getValue("session").jsonObject
        val name = session.getValue("name").jsonPrimitive.content
        val key = session.getValue("key").jsonPrimitive.content
        check(name.isNotBlank() && key.isNotBlank())
        LastFmSession(name, key)
    }

    /** [username]'s most played artists over [period], most played first. */
    suspend fun topArtists(username: String, period: LastFmPeriod, limit: Int): List<LastFmArtist> = scrobbleRequest {
        val chart = request("user.getTopArtists", mapOf("user" to username, "period" to period.value, "limit" to limit.toString()))
            .getValue("topartists").jsonObject["artist"]
        // Last.fm's JSON turns a list of one into a bare object.
        val artists = (chart as? JsonArray)?.mapNotNull { it as? JsonObject } ?: listOfNotNull(chart as? JsonObject)
        artists.mapNotNull { artist ->
            fun text(key: String) = artist[key]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            LastFmArtist(text("name").ifBlank { return@mapNotNull null }, text("mbid"), text("playcount").toIntOrNull() ?: 0)
        }
    }

    /**
     * [page], counted from 1, of [username]'s plays that started from [from] until before [until], in epoch seconds, newest first. It is signed
     * with the user's session, because Last.fm keeps the plays of accounts that hide them for their owner.
     */
    suspend fun recentPlays(username: String, from: Long, until: Long, page: Int = 1): ServicePage = scrobbleRequest {
        val recent = request("user.getRecentTracks", mapOf("user" to username, "from" to from.toString(), "to" to until.toString(), "limit" to "200", "page" to page.toString(),
            "sk" to requireNotNull(sessionKey) { "Sign in to Last.fm" })).getValue("recenttracks").jsonObject
        fun JsonObject.name(key: String) = when (val value = this[key]) { is JsonObject -> value.text("#text").ifEmpty { value.text("name") }; else -> text(key) }
        // Last.fm's JSON turns a list of one into a bare object.
        val tracks = when (val track = recent["track"]) { is JsonArray -> track.mapNotNull { it as? JsonObject }; is JsonObject -> listOf(track); else -> emptyList() }
        // Without its counts a page could pass for the last one, so such a reply is a failure.
        val counts = recent.getValue("@attr").jsonObject
        ServicePage(tracks.mapNotNull { track ->
            // The song playing now is listed too, without a date, and becomes a play later.
            val at = (track["date"] as? JsonObject)?.text("uts")?.toLongOrNull() ?: return@mapNotNull null
            ServicePlay(at, track.name("artist"), track.text("name"), track.name("album")).takeIf { it.artist.isNotEmpty() && it.title.isNotEmpty() }
        }, counts.text("totalPages").toInt(), counts.text("total").toInt())
    }

    suspend fun submit(listen: Listen) {
        require(listen.durationMs > 30_000) { "Last.fm only scrobbles songs longer than 30 seconds" }
        send(listen, nowPlaying = false)
    }
    suspend fun nowPlaying(listen: Listen) = send(listen, nowPlaying = true)

    private suspend fun send(listen: Listen, nowPlaying: Boolean) {
        requireMetadata(listen)
        val metadata = listen.metadata
        val parameters = buildMap {
            put("sk", requireNotNull(sessionKey) { "Sign in to Last.fm" })
            put("artist", metadata.artist); put("track", metadata.title)
            if (metadata.album.isNotBlank()) put("album", metadata.album)
            if (metadata.albumArtist.isNotBlank()) put("albumArtist", metadata.albumArtist)
            if (metadata.trackNumber > 0) put("trackNumber", metadata.trackNumber.toString())
            recordingMbid(metadata.recordingId)?.let { put("mbid", it) }
            if (listen.durationMs > 0) put("duration", (listen.durationMs / 1000).toString())
            if (!nowPlaying) put("timestamp", (listen.startedAt / 1000).toString())
        }
        scrobbleRequest {
            val response = request(if (nowPlaying) "track.updateNowPlaying" else "track.scrobble", parameters)
            val ignored = if (nowPlaying) response.getValue("nowplaying").jsonObject["ignoredMessage"]?.jsonObject else
                response.getValue("scrobbles").jsonObject.getValue("scrobble").jsonObject["ignoredMessage"]?.jsonObject
            val code = requireNotNull(ignored?.get("code")?.jsonPrimitive?.intOrNull)
            if (code != 0) throw ScrobbleException(ScrobbleFailure.REJECTED, "Last.fm did not accept the song metadata or timestamp")
        }
    }

    private suspend fun request(method: String, values: Map<String, String> = emptyMap()): JsonObject = scrobbleRequest {
        val parameters = values + mapOf("api_key" to apiKey, "method" to method)
        val signature = (parameters.entries.sortedBy { it.key }.joinToString("") { it.key + it.value } + sharedSecret).encodeUtf8().md5().hex()
        val response = http.submitForm(endpoint, Parameters.build {
            parameters.forEach { (key, value) -> append(key, value) }
            append("api_sig", signature); append("format", "json")
        })
        // A body that cannot be read still leaves the status to classify the failure.
        val body = try { response.bodyAsText() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { checkStatus(response); throw error }
        val result = try { Json.parseToJsonElement(body) as? JsonObject } catch (_: SerializationException) { null }
        // Last.fm also sends its error codes with non-2xx statuses, so the code decides before the status does.
        (result?.get("error") as? JsonPrimitive)?.intOrNull?.let { code ->
            val failure = when (code) {
                4, 9, 10, 14, 15, 26 -> ScrobbleFailure.AUTHORIZATION
                11, 16, 29 -> ScrobbleFailure.RETRYABLE
                else -> ScrobbleFailure.REJECTED
            }
            throw ScrobbleException(failure, when (code) {
                14 -> "Authorize Nevumi in Last.fm, then complete sign-in."
                15 -> "Last.fm authorization expired. Start signing in again."
                9 -> "Reconnect your Last.fm account."
                10, 26 -> "Last.fm rejected the application API key."
                17 -> "Last.fm hides your recent listening. Show it in your Last.fm privacy settings."
                // Since December 2026 a key without Pro can only sign in and scrobble.
                33 -> "Last.fm only shares your plays if the owner of the API key has Last.fm Pro. Scrobbling works without it."
                else -> "Last.fm request failed: code $code"
            })
        }
        checkStatus(response)
        result ?: throw ScrobbleException(ScrobbleFailure.UNCERTAIN, "The scrobbling service did not confirm the request")
    }
}
