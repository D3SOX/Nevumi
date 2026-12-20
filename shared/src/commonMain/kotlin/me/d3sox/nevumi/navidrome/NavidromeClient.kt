package me.d3sox.nevumi.navidrome

import me.d3sox.nevumi.artwork.readArtwork
import me.d3sox.nevumi.library.TrackMetadata
import me.d3sox.nevumi.lyrics.Lyrics
import me.d3sox.nevumi.lyrics.classicLyrics
import me.d3sox.nevumi.lyrics.structuredLyrics
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.contentType
import io.ktor.http.ContentType
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.request.header
import io.ktor.client.request.delete
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.forms.submitForm
import io.ktor.http.Parameters
import io.ktor.client.statement.HttpResponse
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.http.encodeURLPathPart
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.fromHttpToGmtDate
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readAvailable
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.uuid.Uuid
import okio.ByteString.Companion.encodeUtf8
import io.ktor.http.URLBuilder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

data class ServerPlaylist(val id: String, val name: String, val songIds: List<String>, val changed: String,
    val owner: String, val description: String = "", val coverArt: String? = null, val created: String = "",
    /** Navidrome locks tracks in smart and file-synced playlists; their owner can still edit metadata. */
    val readOnly: Boolean = false)

/** A user's play queue as Subsonic clients share it. [changedBy] names the client that saved it, if the server says. */
@Serializable
data class ServerPlayQueue(val songIds: List<String>, val currentId: String, val positionMs: Long, val changedBy: String = "")

class ServerCredentials(val username: String, internal val password: String) {
    override fun toString(): String = "ServerCredentials(username=$username, password=[redacted])"
}

data class ServerSong(
    val id: String,
    val metadata: TrackMetadata,
    val format: String = "",
    val sizeBytes: Long = 0,
    val coverArt: String? = null,
    val favorite: Boolean = false,
    val rating: Int = 0,
    val filePath: String? = null,
    val fileLibraryId: Long? = null,
)

data class NavidromeMusicFile(val songId: String, val path: String, val libraryId: Long, val libraryName: String)
data class NavidromeMusicDirectory(val id: Long, val name: String)

class NavidromeException(val code: Int) : Exception(when (code) {
    40 -> "The music server rejected the username or password"
    50 -> "This account does not have permission for that action"
    41 -> "This account cannot use token authentication. Use a local music-server account"
    60 -> "The music server requires an active Subsonic license"
    70 -> "The requested music server item was not found"
    20, 30 -> "The music server does not support this API version"
    else -> "The music server rejected that request"
})

class NavidromeRequestException(message: String = "Could not complete the music server request. Check your connection and server address.", val httpStatus: Int? = null,
    /** The request never reached the server, so repeating it later is safe. */
    val unreachable: Boolean = false,
    /** The connection itself failed (unreachable host, timeout, TLS or socket error), so every request would fail the same way. */
    val connectionFailure: Boolean = unreachable) : Exception(message)

/** Resolution and connection failures happen before any request is sent. */
internal fun Throwable.isUnreachableHost(): Boolean = this::class.simpleName in setOf("UnknownHostException", "ConnectException",
    "NoRouteToHostException", "ConnectTimeoutException", "UnresolvedAddressException")

/** Ktor wraps a failure while reading a response body, such as a read timeout, in a ClosedByteChannelException. */
private fun Throwable.withCauses(): Sequence<Throwable> = generateSequence(this) { it.cause }.take(8)

/** Failures of the connection rather than of one request: nothing else will succeed against this server right now. */
internal fun Throwable.isConnectionFailure(): Boolean = isUnreachableHost() || withCauses().any { it::class.simpleName in setOf("SocketTimeoutException",
    "HttpRequestTimeoutException", "SocketException", "SSLException", "SSLHandshakeException", "SSLPeerUnverifiedException",
    "EOFException", "IOException", "ProtocolException", "StreamResetException", "ConnectionShutdownException") }

/** Requests with more parameters than this are sent as a form body instead of a URL; see NavidromeClient.request. */
private const val LONG_REQUEST_PARAMETERS = 50
private const val SLOW_SERVER = "The music server took too long to respond. Try again later."

private fun Throwable.isTimeout(): Boolean = withCauses().any { it::class.simpleName in setOf("SocketTimeoutException", "HttpRequestTimeoutException") }

/** Timeouts, dropped connections and gateway errors, which a busy server or its proxy often clears within seconds. */
private val NavidromeRequestException.transient: Boolean get() = connectionFailure && !unreachable || httpStatus in setOf(502, 503, 504)

/** Reads that change nothing on the server, so repeating one is safe; a library refresh depends on them. */
private val CATALOGUE_READS = setOf("search3", "getAlbum", "getAlbumList2", "getIndexes", "getMusicDirectory", "getPlaylists", "getPlaylist")

private class DownloadCallbackFailure(val failure: Exception) : Exception()

private suspend fun <T> serverRequest(block: suspend () -> T): T = try { block() }
    catch (cancelled: CancellationException) { throw cancelled }
    catch (local: DownloadCallbackFailure) { throw local.failure }
    catch (rejected: NavidromeException) { throw rejected }
    catch (safe: NavidromeRequestException) { throw safe }
    catch (error: Exception) {
        if (error.isTimeout()) throw NavidromeRequestException(SLOW_SERVER, connectionFailure = true)
        throw NavidromeRequestException(unreachable = error.isUnreachableHost(), connectionFailure = error.isConnectionFailure())
    }

private suspend fun downloadCallback(block: suspend () -> Unit) {
    try { block() }
    catch (cancelled: CancellationException) { throw cancelled }
    catch (error: Exception) { throw DownloadCallbackFailure(error) }
}

internal const val CONCURRENT_REQUESTS = 6

/**
 * Navidrome adds an image's content hash to its cover ID (`mf-<song>_<hash>`) only once a client has requested that cover,
 * so the ID a refresh downloads changes by the next one. The response's ETag starts with the same hash, followed by the
 * scaled size and encoding, so it names the ID that refresh will list. Other IDs and ETags are kept as they are.
 */
internal fun versionedCoverId(coverId: String, etag: String?): String {
    if ('_' in coverId) return coverId
    val hash = etag?.removePrefix("W/")?.trim('"')?.substringBefore('.') ?: return coverId
    return if (hash.matches(coverHash)) "${coverId}_$hash" else coverId
}

private val coverHash = Regex("[0-9a-f]{8,64}")

// Navidrome draws covers for half as many requests as it has CPU cores, at least two, and queues the rest for ten seconds.
// Behind a tunnel most of a request is spent in transit, so two downloads leave even a small server idle; four keep its two
// slots busy while each waiting request queues behind at most one other. Six made the last ones wait out the queue.
internal const val CONCURRENT_COVERS = 4

internal class ConfiguredClients(val redirecting: HttpClient, val direct: HttpClient) {
    fun close() { redirecting.close(); direct.close() }
}

@OptIn(ExperimentalAtomicApi::class)
private val configuredClients = AtomicReference(mapOf<Pair<HttpClient, Long>, ConfiguredClients>())

/**
 * The clients requests use, configured from [http]. They share its engine's connections and live until [http] closes, so a
 * refresh's thousands of requests set up none, and a replaced or probing [NavidromeClient] leaves nothing open behind.
 */
@OptIn(ExperimentalAtomicApi::class)
internal fun configuredClients(http: HttpClient, idleTimeoutMillis: Long): ConfiguredClients {
    val key = http to idleTimeoutMillis
    configuredClients.load()[key]?.let { return it }
    // OkHttp gives up on a response that takes more than ten seconds to start, long before a busy server answers.
    // Its socket timeout bounds each wait for data, from the first byte of the response to every later read of the body.
    fun configured(followRedirects: Boolean) = http.config {
        this.followRedirects = followRedirects
        install(HttpTimeout) { socketTimeoutMillis = idleTimeoutMillis }
    }
    val created = ConfiguredClients(configured(followRedirects = true), configured(followRedirects = false))
    while (true) {
        val current = configuredClients.load()
        current[key]?.let { created.close(); return it }
        if (configuredClients.compareAndSet(current, current + (key to created))) break
    }
    http.coroutineContext[Job]?.invokeOnCompletion {
        while (true) { val current = configuredClients.load(); if (configuredClients.compareAndSet(current, current - key)) break }
        created.close()
    }
    return created
}

/**
 * Requests go to [requestUrl], such as a tunnel relay, while [baseUrl] identifies the server.
 * A request fails once the server sends nothing for [idleTimeoutMillis], before the response starts or within its body, so a
 * large response that keeps arriving never times out; [requestDeadlineMillis] still ends one that trickles in forever.
 * Catalogue and cover reads that fail transiently are repeated after each of [retryDelaysMillis].
 */
class NavidromeClient(
    private val http: HttpClient,
    baseUrl: String,
    private val credentials: ServerCredentials,
    requestUrl: String = baseUrl,
    private val idleTimeoutMillis: Long = 30_000,
    private val requestDeadlineMillis: Long = 5 * 60_000,
    private val retryDelaysMillis: List<Long> = listOf(2_000, 8_000),
    /** The [ServerProfile.identity] this server kept from an earlier address. */
    identity: String? = null,
) {
    private val baseUrl = normalizeServerAddress(requestUrl)
    val serverId: String = ServerProfile(normalizeServerAddress(baseUrl), credentials.username, identity).serverId
    val username: String get() = credentials.username
    private val nativeAccess = Mutex()
    private var nativeToken: String? = null

    private val configured by lazy { configuredClients(http, idleTimeoutMillis) }
    private fun client(followRedirects: Boolean = true) = if (followRedirects) configured.redirecting else configured.direct

    private suspend fun <T : Any> timedRequest(block: suspend () -> T): T =
        withTimeoutOrNull(requestDeadlineMillis) { block() }
            ?: throw NavidromeRequestException(SLOW_SERVER, connectionFailure = true)

    /**
     * Repeats a read that failed transiently, since a briefly stalled server often answers the next attempt.
     * Other failures, such as a rejected account or an unreachable host, would fail every attempt and are not repeated.
     */
    private suspend fun <T> retried(block: suspend () -> T): T {
        for (pause in retryDelaysMillis) {
            try { return block() }
            catch (failure: NavidromeRequestException) { if (!failure.transient) throw failure }
            delay(pause)
        }
        return block()
    }

    private fun checkResponse(response: HttpResponse) {
        if (response.status.value !in 200..299) throw NavidromeRequestException(
            if (response.status.value == 429) "The music server is busy (HTTP 429). Try refreshing later."
            else "Music server request failed: HTTP ${response.status.value}", response.status.value)
    }

    suspend fun musicDirectories(): List<NavidromeMusicDirectory> = serverRequest {
        request("getMusicFolders")["musicFolders"]?.jsonObject?.get("musicFolder")?.jsonArray.orEmpty().map { item ->
            val directory = item.jsonObject
            NavidromeMusicDirectory(requireNotNull(directory["id"]?.jsonPrimitive?.longOrNull), directory.getValue("name").jsonPrimitive.content)
        }
    }

    /** Checks the address and credentials with a single request. */
    suspend fun ping() { request("ping") }

    /**
     * Asks the server to index new or changed files; a full scan re-reads every file and is rarely needed.
     * [folder], a library ID and path, limits the scan to that folder where the server supports it, which is much faster.
     */
    suspend fun rescan(fullScan: Boolean = false, folder: Pair<Long, String>? = null) {
        val started = request("startScan", buildList {
            if (fullScan) add("fullScan" to "true")
            folder?.let { (library, path) -> add("target" to "$library:$path") }
        })["scanStatus"]?.jsonObject
        fun JsonObject.scanning() = get("scanning")?.jsonPrimitive?.booleanOrNull == true
        fun JsonObject.lastScan() = get("lastScan")?.jsonPrimitive?.contentOrNull
        // Navidrome starts the scan in the background, so its answer can still say it is not scanning. Until the scan shows up,
        // or a newer last scan shows it already finished, a status without a scan proves nothing.
        var seen = started == null || started.scanning()
        val finished = kotlinx.coroutines.withTimeoutOrNull(120_000) {
            val waitingSince = kotlin.time.TimeSource.Monotonic.markNow()
            while (true) {
                val status = request("getScanStatus")["scanStatus"]?.jsonObject
                if (status?.scanning() == true) seen = true
                else if (seen || status == null || status.lastScan() != started?.lastScan() || waitingSince.elapsedNow().inWholeSeconds >= 10) break
                kotlinx.coroutines.delay(250)
            }
        }
        if (finished == null) throw NavidromeRequestException("The music server scan did not finish in time. Refresh the library later.")
    }

    /** Looks up one song without downloading the catalogue; pass the same [releases] map to reuse album lookups across songs. */
    suspend fun song(id: String, releases: MutableMap<String, String> = mutableMapOf()): ServerSong = serverRequest {
        parseSong(request("getSong", listOf("id" to id)).getValue("song").jsonObject, releases)
    }

    private suspend fun playlistSummaries(): List<JsonObject> = request("getPlaylists")["playlists"]
        ?.jsonObject?.get("playlist")?.jsonArray.orEmpty().map { it.jsonObject }

    /** Downloads every playlist, or with [name] only the playlists the server's list gives that name. */
    suspend fun playlists(name: String? = null): List<ServerPlaylist> = serverRequest {
        val limit = Semaphore(CONCURRENT_REQUESTS)
        val summaries = playlistSummaries().filter { name == null || it["name"]?.jsonPrimitive?.content == name }
        coroutineScope { summaries.map { summary -> async { limit.withPermit { playlist(summary.getValue("id").jsonPrimitive.content) } } }.awaitAll() }
    }

    /** Maps each playlist ID to its last change time with a single request. */
    suspend fun playlistVersions(): Map<String, String> = serverRequest {
        playlistSummaries().associate { it.getValue("id").jsonPrimitive.content to it["changed"]?.jsonPrimitive?.content.orEmpty() }
    }

    suspend fun playlist(id: String): ServerPlaylist = serverRequest {
        parsePlaylist(request("getPlaylist", listOf("id" to id)).getValue("playlist").jsonObject)
    }

    suspend fun savePlaylist(name: String, songIds: List<String>, id: String? = null, description: String? = null): ServerPlaylist {
        require(name.isNotBlank()) { "Name the playlist" }
        return serverRequest {
            val previousIds = if (id == null) playlistSummaries().map { it.getValue("id").jsonPrimitive.content }.toSet() else emptySet()
            val parameters = if (id == null) listOf("name" to name.trim()) else listOf("playlistId" to id)
            val response = request("createPlaylist", parameters + songIds.map { "songId" to it })
            val createdId = response["playlist"]?.jsonObject?.get("id")?.jsonPrimitive?.content ?: id
                ?: playlistSummaries().filter {
                    it.getValue("id").jsonPrimitive.content !in previousIds &&
                        it["name"]?.jsonPrimitive?.content == name.trim() &&
                        it["owner"]?.jsonPrimitive?.content.orEmpty() in setOf("", username)
                }.singleOrNull()?.get("id")?.jsonPrimitive?.content
                ?: throw NavidromeRequestException("The server created the playlist but did not identify it. Refresh playlists before trying again.")
            if (id != null || description != null) request("updatePlaylist", buildList {
                add("playlistId" to createdId); add("name" to name.trim())
                if (description != null) add("comment" to description)
            })
            playlist(createdId)
        }
    }

    suspend fun deletePlaylist(id: String) { request("deletePlaylist", listOf("id" to id)) }

    suspend fun updatePlaylistDetails(id: String, name: String, description: String): ServerPlaylist = serverRequest {
        require(name.isNotBlank()) { "Name the playlist" }
        request("updatePlaylist", listOf("playlistId" to id, "name" to name.trim(), "comment" to description))
        playlist(id)
    }

    suspend fun setRating(songId: String, rating: Int) {
        require(rating in 0..5) { "Choose a rating from one to five stars, or zero to clear it" }
        request("setRating", listOf("id" to songId, "rating" to rating.toString()))
    }

    suspend fun scrobble(songId: String, startedAt: Long, submission: Boolean) {
        require(startedAt >= 0) { "The listening timestamp cannot be negative" }
        request("scrobble", listOf("id" to songId, "time" to startedAt.toString(), "submission" to submission.toString()))
    }

    /** Null when no client has saved a queue, or the saved queue has no current song. */
    suspend fun playQueue(): ServerPlayQueue? = serverRequest {
        val queue = try { request("getPlayQueue")["playQueue"]?.jsonObject } catch (missing: NavidromeException) {
            if (missing.code == 70) null else throw missing
        } ?: return@serverRequest null
        val songIds = queue["entry"]?.jsonArray.orEmpty().map { it.jsonObject.getValue("id").jsonPrimitive.content }
        val current = queue["current"]?.jsonPrimitive?.content?.takeIf { it in songIds } ?: return@serverRequest null
        ServerPlayQueue(songIds, current, queue["position"]?.jsonPrimitive?.content?.toLongOrNull()?.coerceAtLeast(0) ?: 0,
            queue["changedBy"]?.jsonPrimitive?.content.orEmpty())
    }

    suspend fun savePlayQueue(queue: ServerPlayQueue) {
        require(queue.currentId in queue.songIds && queue.positionMs >= 0) { "The current song must be in the queue" }
        request("savePlayQueue", queue.songIds.map { "id" to it } + listOf("current" to queue.currentId, "position" to queue.positionMs.toString()))
    }

    private fun parsePlaylist(playlist: JsonObject): ServerPlaylist = ServerPlaylist(
        playlist.getValue("id").jsonPrimitive.content, playlist.getValue("name").jsonPrimitive.content,
        playlist["entry"]?.jsonArray.orEmpty().map { it.jsonObject.getValue("id").jsonPrimitive.content },
        playlist["changed"]?.jsonPrimitive?.content.orEmpty(), playlist["owner"]?.jsonPrimitive?.content.orEmpty(), playlist["comment"]?.jsonPrimitive?.content.orEmpty(),
        playlist["coverArt"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }, playlist["created"]?.jsonPrimitive?.content.orEmpty(),
        playlist["readonly"]?.jsonPrimitive?.booleanOrNull == true)

    /**
     * Requests with many song IDs, such as saving a large playlist, would exceed the URL limits of common reverse proxies,
     * so they go as a form body (OpenSubsonic's formPost). A server that rejects the body gets the long URL instead.
     */
    private suspend fun request(endpoint: String, parameters: List<Pair<String, String>> = emptyList()): JsonObject =
        if (endpoint in CATALOGUE_READS) retried { send(endpoint, parameters) } else send(endpoint, parameters)

    private suspend fun send(endpoint: String, parameters: List<Pair<String, String>>): JsonObject {
        if (parameters.size <= LONG_REQUEST_PARAMETERS) return request(endpoint, parameters, form = false)
        return try { request(endpoint, parameters, form = true) }
        // A redirect is not followed for a form, and a server without formPost may reject it; the URL is followed and accepted.
        catch (unsupported: NavidromeRequestException) {
            if (unsupported.httpStatus in 300..499) request(endpoint, parameters, form = false) else throw unsupported
        }
        catch (missing: NavidromeException) { if (missing.code == 10) request(endpoint, parameters, form = false) else throw missing }
    }

    private suspend fun request(endpoint: String, parameters: List<Pair<String, String>>, form: Boolean): JsonObject = serverRequest { timedRequest {
        val salt = Uuid.random().toString()
        val address = "${baseUrl.trimEnd('/')}/rest/$endpoint.view"
        val access = listOf("u" to credentials.username, "t" to passwordToken(credentials.password, salt), "s" to salt,
            "v" to "1.13.0", "c" to "Nevumi", "f" to "json")
        // Access stays in the URL, so a server that ignores the form still answers in JSON, with error 10 for the missing fields.
        val response = client().let { http ->
            if (form) http.submitForm(address, Parameters.build { parameters.forEach { (key, value) -> append(key, value) } }) {
                access.forEach { (key, value) -> url.parameters.append(key, value) }
            }
            else http.get(address) { (access + parameters).forEach { (key, value) -> url.parameters.append(key, value) } }
        }
        checkResponse(response)
        val envelope = Json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("subsonic-response").jsonObject
        if (envelope["status"]?.jsonPrimitive?.content != "ok") {
            val error = envelope["error"]?.jsonObject
            throw NavidromeException(error?.get("code")?.jsonPrimitive?.intOrNull ?: 0)
        }
        envelope
    } }

    /** Lyrics from OpenSubsonic `getLyricsBySongId`, or the classic `getLyrics` by artist and title on servers without it. */
    suspend fun lyrics(songId: String, artist: String, title: String): Lyrics? {
        val structured = try { request("getLyricsBySongId", listOf("id" to songId)) }
            catch (_: NavidromeException) { null }
            catch (unsupported: NavidromeRequestException) { if (unsupported.httpStatus in 400..499) null else throw unsupported }
        structured?.let(::structuredLyrics)?.let { return it }
        if (artist.isBlank() || title.isBlank()) return null
        return classicLyrics(request("getLyrics", listOf("artist" to artist, "title" to title)))
    }

    suspend fun setFavorite(songId: String, favorite: Boolean) {
        request(if (favorite) "star" else "unstar", listOf("id" to songId))
    }

    /** Downloads a cover scaled to [size] pixels, or the original image when [size] is null. */
    suspend fun coverArt(coverId: String, size: Int? = 1024): ByteArray = versionedCoverArt(coverId, size).first

    /** Downloads a cover like [coverArt], along with the ID the server lists that image under; see [versionedCoverId]. */
    internal suspend fun versionedCoverArt(coverId: String, size: Int? = 1024): Pair<ByteArray, String> = retried { serverRequest { timedRequest {
        val salt = Uuid.random().toString()
        client().prepareGet("${baseUrl.trimEnd('/')}/rest/getCoverArt.view") {
            parameter("u", credentials.username)
            parameter("t", passwordToken(credentials.password, salt))
            parameter("s", salt)
            parameter("v", "1.13.0")
            parameter("c", "Nevumi")
            parameter("f", "json")
            parameter("id", coverId)
            size?.let { parameter("size", it.toString()) }
        }.execute { response ->
            checkResponse(response)
            check(response.headers[HttpHeaders.ContentType]?.startsWith("image/") == true) {
                "Server returned no artwork"
            }
            response.readArtwork("Server artwork is too large") to versionedCoverId(coverId, response.headers[HttpHeaders.ETag])
        }
    } } }

    // One salt per client keeps a song's URL stable, so queue updates can tell an unchanged stream from a new route.
    private val streamSalt = Uuid.random().toString()
    /** A [maxBitRate] above 0 kbit/s lets the server transcode songs above it to its default format; 0 streams the original file. */
    fun streamUrl(songId: String, maxBitRate: Int = 0): String {
        val salt = streamSalt
        return URLBuilder("${baseUrl.trimEnd('/')}/rest/stream.view").apply {
            parameters.append("u", credentials.username)
            parameters.append("t", passwordToken(credentials.password, salt))
            parameters.append("s", salt)
            parameters.append("v", "1.13.0")
            parameters.append("c", "Nevumi")
            parameters.append("f", "json")
            parameters.append("id", songId)
            if (maxBitRate > 0) {
                parameters.append("maxBitRate", maxBitRate.toString())
                // Navidrome sends a length for transcoded streams only when asked, and players need one to seek.
                parameters.append("estimateContentLength", "true")
            } else {
                parameters.append("format", "raw")
                parameters.append("maxBitRate", "0")
            }
        }.buildString()
    }
    private suspend fun nativeSession(nativeHttp: HttpClient): String {
        nativeToken?.let { return it }
        val login = nativeHttp.post("$baseUrl/auth/login") {
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("username", credentials.username); put("password", credentials.password) }.toString())
        }
        if (login.status.value == 401) throw NavidromeException(40)
        if (login.status.value !in 200..299) throw NavidromeRequestException("Navidrome file access failed: HTTP ${login.status.value}")
        return Json.parseToJsonElement(login.bodyAsText()).jsonObject.getValue("token").jsonPrimitive.content.also { nativeToken = it }
    }

    private suspend fun nativeRequest(send: suspend HttpClient.(token: String) -> HttpResponse): HttpResponse = nativeAccess.withLock {
        client(followRedirects = false).let { nativeHttp ->
            var response = nativeHttp.send(nativeSession(nativeHttp))
            if (response.status.value == 401) {
                response.bodyAsText()
                nativeToken = null
                response = nativeHttp.send(nativeSession(nativeHttp))
            }
            when (response.status.value) {
                in 200..299 -> response
                403 -> throw NavidromeException(50)
                404, 405 -> throw NavidromeRequestException("This music server can't change playlist covers. Navidrome 0.61 or newer is required.")
                else -> throw NavidromeRequestException("Navidrome rejected the playlist cover: HTTP ${response.status.value}")
            }
        }
    }

    suspend fun playlistImageUploaded(id: String): Boolean = serverRequest {
        val playlist = Json.parseToJsonElement(nativeRequest { token ->
            get("$baseUrl/api/playlist/${id.encodeURLPathPart()}") { header("x-nd-authorization", "Bearer $token") }
        }.bodyAsText()).jsonObject
        playlist["uploadedImage"]?.jsonPrimitive?.content.orEmpty().isNotBlank()
    }

    suspend fun setPlaylistImage(id: String, image: ByteArray) = serverRequest {
        nativeRequest { token ->
            post("$baseUrl/api/playlist/${id.encodeURLPathPart()}/image") {
                header("x-nd-authorization", "Bearer $token")
                setBody(MultiPartFormDataContent(formData {
                    append("image", image, Headers.build { append(HttpHeaders.ContentDisposition, "filename=\"cover\"") })
                }))
            }
        }.bodyAsText()
        Unit
    }

    suspend fun removePlaylistImage(id: String) = serverRequest {
        nativeRequest { token -> delete("$baseUrl/api/playlist/${id.encodeURLPathPart()}/image") { header("x-nd-authorization", "Bearer $token") } }.bodyAsText()
        Unit
    }

    // A refresh asks this before reading files and covers; unlike ping, which checks a new connection, it is repeated.
    suspend fun isNavidrome(): Boolean = retried { request("ping") }["type"]?.jsonPrimitive?.content == "navidrome"

    /** Looks up one song's music file without downloading the file catalogue; null once the server no longer has the song. */
    suspend fun musicFile(songId: String): NavidromeMusicFile? = serverRequest {
        nativeAccess.withLock {
            client(followRedirects = false).let { nativeHttp ->
                val body = timedRequest {
                    val response = nativeGet(nativeHttp, "$baseUrl/api/song/${songId.encodeURLPathPart()}")
                    when (response.status.value) {
                        404 -> ""
                        in 200..299 -> response.bodyAsText()
                        else -> throw NavidromeRequestException("Navidrome file access failed: HTTP ${response.status.value}")
                    }
                }
                // Navidrome keeps a deleted file's song, marked missing, until its library is cleaned up.
                body.takeIf { it.isNotEmpty() }?.let { Json.parseToJsonElement(it).jsonObject }
                    ?.takeUnless { it["missing"]?.jsonPrimitive?.booleanOrNull == true }?.let(::parseMusicFile)
            }
        }
    }

    /** Finds the song of the music file at [path] in [libraryId] without downloading the file catalogue; null when none matches. */
    suspend fun musicFileAt(libraryId: Long, path: String): NavidromeMusicFile? = serverRequest {
        nativeAccess.withLock {
            client(followRedirects = false).let { nativeHttp ->
                val body = timedRequest {
                    // Navidrome matches the path as a prefix, so the exact file is picked from the results.
                    val response = nativeGet(nativeHttp, "$baseUrl/api/song") {
                        parameter("path", path); parameter("_start", 0); parameter("_end", 100)
                    }
                    // Without the lookup the caller refreshes the library instead.
                    if (response.status.value == 404) return@timedRequest ""
                    if (response.status.value !in 200..299) throw NavidromeRequestException("Navidrome file access failed: HTTP ${response.status.value}",
                        response.status.value)
                    response.bodyAsText()
                }.ifEmpty { return@withLock null }
                Json.parseToJsonElement(body).jsonArray.map { it.jsonObject }
                    .filter { it["missing"]?.jsonPrimitive?.booleanOrNull != true }
                    .map(::parseMusicFile).singleOrNull { it.path == path && it.libraryId == libraryId }
            }
        }
    }

    private fun parseMusicFile(song: JsonObject) = NavidromeMusicFile(song.getValue("id").jsonPrimitive.content,
        song.getValue("path").jsonPrimitive.content, requireNotNull(song["libraryId"]?.jsonPrimitive?.longOrNull),
        song["libraryName"]?.jsonPrimitive?.content.orEmpty())

    // Signs in again once when the native API session expired.
    private suspend fun nativeGet(nativeHttp: HttpClient, url: String, parameters: HttpRequestBuilder.() -> Unit = {}): HttpResponse {
        suspend fun send(): HttpResponse {
            val token = nativeSession(nativeHttp)
            return nativeHttp.get(url) { header("x-nd-authorization", "Bearer $token"); parameters() }
        }
        val response = send()
        if (response.status.value != 401) return response
        response.bodyAsText()
        nativeToken = null
        return send()
    }

    suspend fun musicFiles(onProgress: (ServerRefreshProgress) -> Unit = {}): List<NavidromeMusicFile> = serverRequest {
        onProgress(ServerRefreshProgress(ServerRefreshStage.FILES))
        if (!isNavidrome())
            throw NavidromeRequestException("Remote file editing requires Navidrome's file catalogue. Other Subsonic servers support streaming and library actions.")
        nativeAccess.withLock {
            client(followRedirects = false).let { nativeHttp ->
                val files = mutableListOf<NavidromeMusicFile>()
                val seen = mutableSetOf<String>()
                var offset = 0
                while (true) {
                    val body = retried { serverRequest { timedRequest {
                        val response = nativeGet(nativeHttp, "$baseUrl/api/song") {
                            parameter("_start", offset); parameter("_end", offset + 500)
                            parameter("_sort", "id"); parameter("_order", "ASC")
                        }
                        if (response.status.value !in 200..299) throw NavidromeRequestException("Navidrome file access failed: HTTP ${response.status.value}",
                            response.status.value)
                        response.bodyAsText()
                    } } }
                    val entries = Json.parseToJsonElement(body).jsonArray.map { parseMusicFile(it.jsonObject) }
                    if (entries.isEmpty()) break
                    val fresh = entries.filter { seen.add(it.songId) }
                    check(fresh.isNotEmpty()) { "Navidrome returned a repeated file catalogue page" }
                    files += fresh
                    onProgress(ServerRefreshProgress(ServerRefreshStage.FILES, files.size))
                    offset += entries.size
                }
                files
            }
        }
    }

    suspend fun songs(includeFilePaths: Boolean = false, onProgress: (ServerRefreshProgress) -> Unit = {}): List<ServerSong> = serverRequest {
        onProgress(ServerRefreshProgress(ServerRefreshStage.SONGS))
        val songs = mutableListOf<ServerSong>()
        val seen = mutableSetOf<String>()
        val releases = mutableMapOf<String, String>()
        var albumListRead = false
        var offset = 0
        while (true) {
            val envelope = catalogueRequest(offset, "search3", listOf("query" to "", "artistCount" to "0", "albumCount" to "0",
                "songCount" to "500", "songOffset" to offset.toString()))
            val result = envelope?.get("searchResult3")?.jsonObject.orEmpty()
            val entries = result["song"]?.jsonArray.orEmpty().map { it.jsonObject }
            if (!albumListRead && missingReleases(entries, releases).isNotEmpty()) { albumListReleases(releases); albumListRead = true }
            loadReleases(entries, releases)
            val page = entries.map { parseSong(it, releases) }
            if (page.isEmpty()) {
                if (songs.isEmpty()) songs += catalogueFallback(releases, onProgress)
                break
            }
            val fresh = page.filter { seen.add(it.id) }
            check(fresh.isNotEmpty()) { "Server returned a repeated catalogue page" }
            songs += fresh
            onProgress(ServerRefreshProgress(ServerRefreshStage.SONGS, songs.size))
            offset += page.size
        }
        if (!includeFilePaths) songs else {
            val files = musicFiles(onProgress).associateBy { it.songId }
            // A song scanned between both reads has no file entry yet; it stays playable and becomes editable on the next refresh.
            songs.map { song -> files[song.id]?.let { song.copy(filePath = it.path, fileLibraryId = it.libraryId) } ?: song }
        }
    }


    private fun recordingId(song: JsonObject) = song["musicBrainzId"]?.jsonPrimitive?.content.orEmpty().takeIf {
        song["mediaType"]?.jsonPrimitive?.content == "song"
    }.orEmpty()

    private suspend fun albumRelease(albumId: String) =
        request("getAlbum", listOf("id" to albumId)).getValue("album").jsonObject["musicBrainzId"]?.jsonPrimitive?.content.orEmpty()

    private fun missingReleases(songs: List<JsonObject>, releases: Map<String, String>) = songs.filter { recordingId(it).isNotBlank() }
        .mapNotNull { it["albumId"]?.jsonPrimitive?.content?.takeIf { id -> id.isNotBlank() && id !in releases } }.distinct()

    /**
     * Reads the release ids of all albums from album list pages of 500, so a tagged library needs a handful of requests instead
     * of one per album. Albums the list leaves without a release field, as on servers that omit it, are looked up one at a time.
     */
    private suspend fun albumListReleases(releases: MutableMap<String, String>) {
        val seen = mutableSetOf<String>()
        var offset = 0
        while (true) {
            val page = try {
                optionalCatalogueRequest("getAlbumList2", listOf("type" to "alphabeticalByName", "size" to "500", "offset" to offset.toString()))
                    ?.get("albumList2")?.jsonObject?.get("album")?.jsonArray.orEmpty()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { return }
            var fresh = false
            for (entry in page) {
                val album = entry as? JsonObject ?: continue
                val id = album["id"]?.jsonPrimitive?.contentOrNull ?: continue
                if (seen.add(id)) fresh = true
                // A blank id may only be missing from the list, so the album is looked up on its own.
                val release = (album["musicBrainzId"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
                releases.getOrPut(id) { release }
            }
            // A server that ignores the offset repeats its first page; the albums still missing are looked up one at a time.
            if (page.size < 500 || !fresh) return
            offset += page.size
        }
    }

    /** Fetches the release ids of a page's albums a few at a time instead of one album per song in sequence. */
    private suspend fun loadReleases(songs: List<JsonObject>, releases: MutableMap<String, String>) {
        val albumIds = missingReleases(songs, releases)
        if (albumIds.isEmpty()) return
        val limit = Semaphore(CONCURRENT_REQUESTS)
        coroutineScope { albumIds.map { id -> async { limit.withPermit { id to albumRelease(id) } } }.awaitAll() }
            .forEach { (id, release) -> releases[id] = release }
    }

    private suspend fun parseSong(song: JsonObject, releases: MutableMap<String, String>): ServerSong {
            val recordingId = recordingId(song)
            val albumId = song["albumId"]?.jsonPrimitive?.content.orEmpty()
            val releaseId = if (recordingId.isNotBlank() && albumId.isNotBlank()) releases.getOrPut(albumId) { albumRelease(albumId) } else ""
            val genres = song["genres"]?.jsonArray.orEmpty().mapNotNull {
                it.jsonObject["name"]?.jsonPrimitive?.content?.takeIf(String::isNotBlank)
            }.distinct().ifEmpty { song["genre"]?.jsonPrimitive?.content?.takeIf(String::isNotBlank)?.let(::listOf).orEmpty() }
            return ServerSong(song.getValue("id").jsonPrimitive.content,
                TrackMetadata(song["title"]?.jsonPrimitive?.content ?: song["name"]?.jsonPrimitive?.content.orEmpty(),
                    song["artist"]?.jsonPrimitive?.content.orEmpty(),
                    song["album"]?.jsonPrimitive?.content.orEmpty(),
                    durationMs = (song["duration"]?.jsonPrimitive?.longOrNull ?: 0) * 1_000,
                    genres = genres,
                    albumArtist = song["albumArtists"]?.jsonArray.orEmpty().mapNotNull {
                        it.jsonObject["name"]?.jsonPrimitive?.content
                    }.joinToString(", ").ifBlank { song["albumArtist"]?.jsonPrimitive?.content.orEmpty() }
                        .ifBlank { song["artist"]?.jsonPrimitive?.content.orEmpty() },
                    trackNumber = song["track"]?.jsonPrimitive?.intOrNull ?: 0,
                    discNumber = (song["discNumber"]?.jsonPrimitive?.intOrNull ?: 1).coerceAtLeast(1),
                    year = song["year"]?.jsonPrimitive?.intOrNull?.takeIf { it in 1..9999 } ?: 0,
                    recordingId = recordingId,
                    releaseId = releaseId,
                    folder = song["path"]?.jsonPrimitive?.content.orEmpty().replace('\\', '/')
                        .substringBeforeLast('/', ""),
                    // OpenSubsonic servers such as Navidrome list each credited artist.
                    artists = song["artists"]?.jsonArray.orEmpty().mapNotNull {
                        it.jsonObject["name"]?.jsonPrimitive?.content?.trim()?.takeIf(String::isNotEmpty)
                    }.distinct().takeIf { it.size > 1 }.orEmpty()),
                format = song["suffix"]?.jsonPrimitive?.content.orEmpty(),
                sizeBytes = song["size"]?.jsonPrimitive?.longOrNull ?: 0,
                coverArt = song["coverArt"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
                favorite = song["starred"]?.jsonPrimitive?.content?.let { it.isNotBlank() && it != "null" } == true,
                rating = song["userRating"]?.jsonPrimitive?.intOrNull?.takeIf { it in 0..5 } ?: 0)
    }

    // Empty search is an OpenSubsonic extension. Classic servers need album or directory browsing.
    private suspend fun optionalCatalogueRequest(endpoint: String, parameters: List<Pair<String, String>> = emptyList()): JsonObject? =
        try { request(endpoint, parameters) }
        catch (error: NavidromeException) { if (error.code in setOf(0, 10, 70)) null else throw error }
        catch (error: NavidromeRequestException) { if (error.httpStatus in setOf(404, 501)) null else throw error }

    // Only the first page can show that an endpoint is unsupported. A later failure must not end the catalogue early, or the
    // songs after it would be marked unavailable.
    private suspend fun catalogueRequest(offset: Int, endpoint: String, parameters: List<Pair<String, String>>): JsonObject? =
        if (offset == 0) optionalCatalogueRequest(endpoint, parameters) else request(endpoint, parameters)

    private suspend fun catalogueFallback(releases: MutableMap<String, String>, onProgress: (ServerRefreshProgress) -> Unit): List<ServerSong> {
        val songs = linkedMapOf<String, ServerSong>()
        val albums = mutableSetOf<String>()
        var offset = 0
        while (true) {
            val page = catalogueRequest(offset, "getAlbumList2", listOf("type" to "alphabeticalByName",
                "size" to "500", "offset" to offset.toString()))
                ?.get("albumList2")?.jsonObject?.get("album")?.jsonArray.orEmpty()
            if (page.isEmpty()) break
            val fresh = page.map { it.jsonObject.getValue("id").jsonPrimitive.content }.filter { albums.add(it) }
            check(fresh.isNotEmpty()) { "Server returned a repeated album catalogue page" }
            for (id in fresh) {
                val album = request("getAlbum", listOf("id" to id)).getValue("album").jsonObject
                releases[id] = album["musicBrainzId"]?.jsonPrimitive?.content.orEmpty()
                for (entry in album["song"]?.jsonArray.orEmpty()) {
                    val song = parseSong(entry.jsonObject, releases)
                    songs[song.id] = song
                }
                onProgress(ServerRefreshProgress(ServerRefreshStage.SONGS, songs.size))
            }
            offset += page.size
        }
        if (songs.isNotEmpty()) return songs.values.toList()
        val indexes = request("getIndexes")["indexes"]?.jsonObject ?: return emptyList()
        val directories = ArrayDeque<String>()
        val visited = mutableSetOf<String>()
        fun addDirectory(entry: JsonObject) { entry["id"]?.jsonPrimitive?.content?.let { if (visited.add(it)) directories.addLast(it) } }
        suspend fun addFiles(entries: List<JsonObject>) {
            for (entry in entries) {
                if (entry["isDir"]?.jsonPrimitive?.booleanOrNull == true) addDirectory(entry)
                else if (entry["isVideo"]?.jsonPrimitive?.booleanOrNull != true && entry["type"]?.jsonPrimitive?.content != "video") {
                    val song = parseSong(entry, releases)
                    songs[song.id] = song
                }
            }
            onProgress(ServerRefreshProgress(ServerRefreshStage.SONGS, songs.size))
        }
        for (index in indexes["index"]?.jsonArray.orEmpty())
            index.jsonObject["artist"]?.jsonArray.orEmpty().forEach { addDirectory(it.jsonObject) }
        indexes["shortcut"]?.jsonArray.orEmpty().forEach { addDirectory(it.jsonObject) }
        addFiles(indexes["child"]?.jsonArray.orEmpty().map { it.jsonObject })
        while (directories.isNotEmpty()) {
            val directory = request("getMusicDirectory", listOf("id" to directories.removeFirst())).getValue("directory").jsonObject
            addFiles(directory["child"]?.jsonArray.orEmpty().map { it.jsonObject })
        }
        return songs.values.toList()
    }

    suspend fun downloadSong(songId: String, offset: Long = 0, ifRange: String? = null,
        onValidator: suspend (String?) -> Unit = {},
        onStart: suspend (Long) -> Unit = {}, onChunk: suspend (ByteArray) -> Unit): Long = serverRequest {
        client().let { http ->
            // A partial the server cannot extend, such as one already at full size, restarts the file.
            downloadSong(http, songId, offset, ifRange, onValidator, onStart, onChunk)
                ?: downloadSong(http, songId, 0, null, onValidator, onStart, onChunk)
                ?: error("Audio request failed: HTTP 416")
        }
    }

    /** Returns null when the server cannot serve the requested byte [offset]. */
    private suspend fun downloadSong(http: HttpClient, songId: String, offset: Long, ifRange: String?,
        onValidator: suspend (String?) -> Unit, onStart: suspend (Long) -> Unit, onChunk: suspend (ByteArray) -> Unit): Long? {
        val salt = Uuid.random().toString()
        return http.prepareGet("${baseUrl.trimEnd('/')}/rest/download.view") {
            parameter("u", credentials.username)
            parameter("t", passwordToken(credentials.password, salt))
            parameter("s", salt)
            parameter("v", "1.13.0")
            parameter("c", "Nevumi")
            parameter("f", "json")
            parameter("id", songId)
            if (offset > 0) {
                header(HttpHeaders.Range, "bytes=$offset-")
                if (ifRange != null) header(HttpHeaders.IfRange, ifRange)
            }
        }.execute { response ->
            if (response.headers[HttpHeaders.ContentType]?.startsWith("application/json") == true) {
                val envelope = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                    .getValue("subsonic-response").jsonObject
                val error = envelope["error"]?.jsonObject
                throw NavidromeException(error?.get("code")?.jsonPrimitive?.intOrNull ?: 0)
            }
            if (offset > 0 && response.status == HttpStatusCode.RequestedRangeNotSatisfiable) return@execute null
            check(response.status.value in 200..299) { "Audio request failed: HTTP ${response.status.value}" }
            val start = if (response.status.value == 206) {
                val range = response.headers[HttpHeaders.ContentRange].orEmpty()
                Regex("bytes (\\d+)-\\d+/\\d+").matchEntire(range)?.groupValues?.get(1)?.toLong()
                    ?: error("Invalid audio resume response")
            } else 0L
            check(start == 0L || start == offset) { "Server resumed at the wrong byte" }
            val etag = response.headers[HttpHeaders.ETag]
            val validator = if (etag != null) etag.takeIf { it.startsWith('"') && it.endsWith('"') }
            else response.headers[HttpHeaders.LastModified]?.takeIf { modified ->
                runCatching {
                    val date = requireNotNull(response.headers[HttpHeaders.Date])
                    date.fromHttpToGmtDate().timestamp - modified.fromHttpToGmtDate().timestamp >= 1_000
                }.getOrDefault(false)
            }
            if (start > 0 && ifRange != null && validator != null)
                check(validator == ifRange) { "Server returned a different audio version while resuming" }
            downloadCallback { onValidator(validator) }
            downloadCallback { onStart(start) }
            val channel = response.bodyAsChannel()
            val buffer = ByteArray(32 * 1024)
            var received = 0L
            while (true) {
                val count = channel.readAvailable(buffer)
                if (count == -1) break
                if (count > 0) {
                    downloadCallback { onChunk(buffer.copyOf(count)) }
                    received += count
                }
            }
            received
        }
    }

    // Internet radio, podcasts and shares are optional too: each list is null when the server does not offer it.

    suspend fun radioStations(): List<RadioStation>? = serverRequest {
        optionalCatalogueRequest("getInternetRadioStations")?.let(::parseRadioStations)
    }

    suspend fun createRadioStation(name: String, streamUrl: String, homepageUrl: String = "") {
        request("createInternetRadioStation", radioParameters(name, streamUrl, homepageUrl))
    }

    suspend fun updateRadioStation(id: String, name: String, streamUrl: String, homepageUrl: String = "") {
        request("updateInternetRadioStation", listOf("id" to id) + radioParameters(name, streamUrl, homepageUrl))
    }

    suspend fun deleteRadioStation(id: String) { request("deleteInternetRadioStation", listOf("id" to id)) }

    private fun radioParameters(name: String, streamUrl: String, homepageUrl: String): List<Pair<String, String>> {
        fun web(address: String) = address.startsWith("http://", ignoreCase = true) || address.startsWith("https://", ignoreCase = true)
        require(name.isNotBlank()) { "Name the station" }
        require(web(streamUrl.trim())) { "Enter the stream's HTTP or HTTPS address" }
        require(homepageUrl.isBlank() || web(homepageUrl.trim())) { "Enter the homepage's HTTP or HTTPS address" }
        return buildList {
            add("streamUrl" to streamUrl.trim()); add("name" to name.trim())
            if (homepageUrl.isNotBlank()) add("homepageUrl" to homepageUrl.trim())
        }
    }

    /** Every podcast channel with its episodes, newest first. */
    suspend fun podcasts(): List<PodcastChannel>? = serverRequest {
        optionalCatalogueRequest("getPodcasts", listOf("includeEpisodes" to "true"))?.let(::parsePodcasts)
    }

    suspend fun newestPodcasts(count: Int = 20, channels: List<PodcastChannel> = emptyList()): List<PodcastEpisode>? = serverRequest {
        optionalCatalogueRequest("getNewestPodcasts", listOf("count" to count.toString()))?.let { parseNewestPodcasts(it, channels) }
    }

    /** Subscribes to the podcast feed at [url]; the server reads the feed and lists its episodes. */
    suspend fun subscribePodcast(url: String) {
        require(url.trim().startsWith("http://", ignoreCase = true) || url.trim().startsWith("https://", ignoreCase = true)) {
            "Enter the feed's HTTP or HTTPS address"
        }
        request("createPodcastChannel", listOf("url" to url.trim()))
    }

    suspend fun deletePodcastChannel(id: String) { request("deletePodcastChannel", listOf("id" to id)) }

    /** Asks the server to check every channel for new episodes. */
    suspend fun refreshPodcasts() { request("refreshPodcasts") }

    /** Asks the server to download an episode, which it streams once the download completes. */
    suspend fun downloadPodcastEpisode(id: String) { request("downloadPodcastEpisode", listOf("id" to id)) }

    suspend fun deletePodcastEpisode(id: String) { request("deletePodcastEpisode", listOf("id" to id)) }

    /** The account's share links; null where the server cannot share, such as Navidrome with sharing turned off. */
    suspend fun shares(): List<ServerShare>? = serverRequest { optionalCatalogueRequest("getShares")?.let(::parseShares) }

    /** Creates a public link to [ids], which are songs, or a single album or playlist. */
    suspend fun createShare(ids: List<String>, description: String = ""): ServerShare = serverRequest {
        require(ids.isNotEmpty()) { "Choose something to share" }
        val response = request("createShare", ids.map { "id" to it } + listOfNotNull(description.takeIf { it.isNotBlank() }?.let { "description" to it }))
        parseShares(response).firstOrNull() ?: throw NavidromeRequestException("The music server created no share link")
    }

    suspend fun deleteShare(id: String) { request("deleteShare", listOf("id" to id)) }

    /** Saved playback positions by song or episode stream ID, which servers keep so any client can resume. */
    suspend fun bookmarks(): Map<String, Long>? = serverRequest {
        optionalCatalogueRequest("getBookmarks")?.let(::parseBookmarks)
    }

    suspend fun saveBookmark(id: String, positionMs: Long) {
        require(positionMs >= 0) { "The position cannot be negative" }
        request("createBookmark", listOf("id" to id, "position" to positionMs.toString()))
    }

    suspend fun deleteBookmark(id: String) {
        // A bookmark that is already gone is just as deleted.
        try { request("deleteBookmark", listOf("id" to id)) } catch (missing: NavidromeException) { if (missing.code != 70) throw missing }
    }

    /** What this account may do; servers that do not answer are assumed to allow everything they offer. */
    suspend fun roles(): ServerRoles = serverRequest {
        // Some servers only let administrators look up accounts.
        try { optionalCatalogueRequest("getUser", listOf("username" to username))?.let(::parseRoles) ?: ServerRoles() }
        catch (_: NavidromeException) { ServerRoles() }
    }

    // Discovery: these endpoints are optional, so each returns null when the server does not offer it.

    /** Finds the server's ID for the artist named [name], falling back to the artist of one of their songs, [songId]. */
    suspend fun artistId(name: String, songId: String? = null): String? = serverRequest {
        optionalCatalogueRequest("search3", listOf("query" to name, "artistCount" to "20", "albumCount" to "0", "songCount" to "0"))
            ?.get("searchResult3")?.jsonObject?.get("artist")?.jsonArray.orEmpty().map { it.jsonObject }
            .firstOrNull { it.text("name").equals(name.trim(), ignoreCase = true) }?.text("id")?.ifBlank { null }
            ?: songId?.let { optionalCatalogueRequest("getSong", listOf("id" to it))?.get("song")?.jsonObject?.text("artistId")?.ifBlank { null } }
    }

    suspend fun artistInfo(artistId: String): ServerArtistInfo? = serverRequest {
        optionalCatalogueRequest("getArtistInfo2", listOf("id" to artistId))?.get("artistInfo2")?.jsonObject?.let(::parseArtistInfo)
    }

    suspend fun similarSongs(songId: String, count: Int = 50): List<ServerSong>? =
        discoveredSongs("getSimilarSongs", "similarSongs", listOf("id" to songId, "count" to count.toString()))

    suspend fun similarSongsByArtist(artistId: String, count: Int = 50): List<ServerSong>? =
        discoveredSongs("getSimilarSongs2", "similarSongs2", listOf("id" to artistId, "count" to count.toString()))

    suspend fun topSongs(artistName: String, count: Int = 10): List<ServerSong>? =
        discoveredSongs("getTopSongs", "topSongs", listOf("artist" to artistName, "count" to count.toString()))

    private suspend fun discoveredSongs(endpoint: String, container: String, parameters: List<Pair<String, String>>): List<ServerSong>? = serverRequest {
        optionalCatalogueRequest(endpoint, parameters)?.let { envelope ->
            val entries = envelope[container]?.jsonObject?.get("song")?.jsonArray.orEmpty().map { it.jsonObject }
            // Discovery needs only each song's identity and tags, so it skips the album requests that look up release IDs.
            val releases = entries.associate { it.text("albumId") to "" }.toMutableMap()
            entries.map { parseSong(it, releases) }
        }
    }
}

internal expect fun passwordToken(password: String, salt: String): String
