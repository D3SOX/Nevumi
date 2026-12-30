package me.d3sox.nevumi.soundcloud

import me.d3sox.nevumi.app.orNull
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import io.ktor.http.encodeURLParameter
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.d3sox.nevumi.artwork.readArtwork
import me.d3sox.nevumi.navidrome.normalizeServerAddress
import kotlin.math.roundToInt
import kotlin.time.Instant

/**
 * Output formats Nevumi asks sc-gate-dl for; its original format may be AIFF or OGG, which the local scanner cannot index.
 * The server's `SC_GATE_DL_BITRATE` sets the MP3 and AAC bitrate, and MP3 or AAC downloads keep their own format.
 */
@Serializable
enum class ScGateFormat(val apiName: String, val label: String) { MP3_320("mp3-320", "MP3"), M4A_AAC("m4a-aac", "M4A (AAC)"), FLAC("flac", "FLAC") }

/** Where sc-gate-dl leaves the finished file: in the music server's library or for this device to download. */
@Serializable
enum class ScGateDestination(val apiName: String) { LIBRARY("library"), CLIENT("client") }

/** How sc-gate-dl runs the browser that handles download gates; only [HEADED] can be watched through its browser viewer. */
@Serializable
enum class ScGateBrowser(val apiName: String, val label: String) {
    HEADLESS("headless", "Headless"), XVFB("xvfb", "Hidden window (Xvfb)"), HEADED("headed", "Visible window")
}

/** What the SoundCloud listing offers: the creator's download, a download gate, or neither. */
@Serializable
enum class SoundCloudSource { DOWNLOAD, GATE, NONE }

/** How much of a track SoundCloud streams: all of it, a 30-second preview, or nothing. */
@Serializable
enum class SoundCloudPlayback { FULL, PREVIEW, NONE }

/**
 * [signInWarning] is sc-gate-dl's notice that it cannot sign in to SoundCloud, such as without Firefox. [streaming] tells that it
 * can stream tracks, and [feed] whether the listener's own account is signed in there; null means it is too old to show a feed.
 */
data class ScGateCapabilities(val search: Boolean, val libraryDestination: Boolean,
    val browserModes: List<ScGateBrowser> = emptyList(), val browserViewUrl: String? = null, val signInWarning: String? = null,
    val streaming: Boolean = false, val feed: Boolean? = null)

/** The listener's own SoundCloud account on sc-gate-dl; [account] is its name, and [error] says why its last sign-in failed. */
data class ScGateFeedLogin(val signedIn: Boolean, val account: String? = null, val signingIn: Boolean = false, val error: String? = null)

/** sc-gate-dl runs [version], which is older than its [latest] one. */
data class ScGateUpdate(val version: String, val latest: String)

/** Tags sc-gate-dl writes into a downloaded file. */
@Serializable
data class ScGateTags(val title: String = "", val artist: String = "", val album: String = "", val genre: String = "") {
    val blank: Boolean get() = listOf(title, artist, album, genre).all { it.isBlank() }
}

@Serializable
data class SoundCloudTrack(val id: Long, val url: String, val title: String, val artist: String,
    val artworkUrl: String? = null, val durationMs: Long = 0, val genre: String? = null, val source: SoundCloudSource = SoundCloudSource.NONE,
    val playback: SoundCloudPlayback = SoundCloudPlayback.NONE)

data class SoundCloudPage(val results: List<SoundCloudTrack>, val nextOffset: Int?)

/** A track of the listener's feed, posted at [postedAt] by its uploader or by [repostedBy]. */
data class SoundCloudFeedItem(val track: SoundCloudTrack, val postedAt: Long? = null, val repostedBy: String? = null)

data class SoundCloudFeedPage(val items: List<SoundCloudFeedItem>, val nextCursor: String?)

data class ScGateJobStart(val jobId: String, val needsGateLink: Boolean, val warning: String?)

@Serializable
data class BandcampChoice(val title: String, val url: String)

/** [tags] are SoundCloud's, [fileTags] the ones a downloaded MP3 already has. */
data class ScGateJobStatus(val stage: String, val message: String, val percent: Int,
    val requiresAttention: Boolean = false, val bandcampTracks: List<BandcampChoice> = emptyList(),
    val libraryFilename: String? = null, val outputFilename: String? = null,
    val error: String? = null, val tags: ScGateTags? = null, val browserActive: Boolean = false, val fileTags: ScGateTags? = null,
    val hasCover: Boolean = false, val hasFileCover: Boolean = false, val losslessSource: Boolean? = null,
    val browserMode: ScGateBrowser? = null, val fileSize: Long? = null)

/**
 * The tags to finish a job with; [keepFileTags] keeps a downloaded MP3's own tags instead. The file also keeps its own
 * for an empty tag, unless [emptied] names it, such as "album".
 */
class ScGateTagChoice(val tags: ScGateTags, val keepFileTags: Boolean = false, val artistTitleName: Boolean = true,
    val cover: ByteArray? = null, val emptied: Set<String> = emptySet()) {
    /** What to send: sc-gate-dl removes an empty tag from the file, and leaves the file's own when it is missing. */
    internal val sent: Map<String, String> = mapOf("title" to tags.title, "artist" to tags.artist, "album" to tags.album, "genre" to tags.genre)
        .filter { (name, value) -> value.isNotBlank() || name in emptied }

    /** The tags the file ends up with when its own are [file], or null when those are unknown. */
    internal fun written(file: ScGateTags?): ScGateTags = when {
        file == null -> tags
        keepFileTags -> file
        else -> ScGateTags(sent["title"] ?: file.title, sent["artist"] ?: file.artist, sent["album"] ?: file.album, sent["genre"] ?: file.genre)
    }
}

/** sc-gate-dl's answer for some tags: the same ones without promo text, and the [fileName] they give as they are. */
data class ScGateTagPreview(val cleaned: ScGateTags, val fileName: String)

/**
 * [status] is the HTTP status; 404 for a job means sc-gate-dl restarted and forgot it. With [unknownRequest], sc-gate-dl is too old
 * for the request, which it answers with 404 without saying what it did not find.
 */
class ScGateException(message: String, val status: Int? = null, val unknownRequest: Boolean = false) : Exception(message)

private suspend fun <T> scGateRequest(block: suspend () -> T): T = try { block() }
    catch (cancelled: CancellationException) { throw cancelled }
    catch (rejected: ScGateException) { throw rejected }
    // kotlinx.serialization reports malformed or unexpected JSON as IllegalArgumentException.
    catch (_: IllegalArgumentException) { throw ScGateException("sc-gate-dl sent a response Nevumi could not read. Update sc-gate-dl.") }
    catch (_: Exception) { throw ScGateException("Could not reach sc-gate-dl. Check its address and your connection.") }

/** Talks to an sc-gate-dl server; requests go to [requestUrl], such as a tunnel relay. */
class ScGateClient(private val http: HttpClient, baseUrl: String, requestUrl: String = baseUrl) {
    val baseUrl: String = normalizeServerAddress(baseUrl)
    private val requestUrl = normalizeServerAddress(requestUrl)

    suspend fun capabilities(): ScGateCapabilities {
        val body = json(HttpMethod.Get, "/api/capabilities")
        val modes = (body["browserModes"] as? JsonArray).orEmpty().mapNotNull { mode ->
            ScGateBrowser.entries.firstOrNull { it.apiName == (mode as? JsonPrimitive)?.contentOrNull }
        }
        return ScGateCapabilities(body.boolean("search"), body.boolean("libraryDestination"), modes, body.text("browserViewUrl")?.takeIf { it.isNotBlank() },
            body.text("signInWarning")?.takeIf { it.isNotBlank() }, body.boolean("stream"), (body["feed"] as? JsonPrimitive)?.booleanOrNull)
    }

    /** The update sc-gate-dl is missing, or null when it runs the latest version or cannot tell, like servers without this check. */
    suspend fun update(): ScGateUpdate? {
        val body = try { json(HttpMethod.Get, "/api/version") } catch (_: ScGateException) { return null }
        if (!body.boolean("outdated")) return null
        // Servers before version 1.0.0 only know their commits.
        return ScGateUpdate(body.text("version") ?: body.text("commit")?.take(7) ?: return null,
            body.text("latestVersion") ?: body.text("latestCommit")?.take(7) ?: return null)
    }

    suspend fun search(query: String, offset: Int = 0, limit: Int = 20): SoundCloudPage {
        require(query.isNotBlank()) { "Enter something to search for" }
        // The server queries SoundCloud through a rate-limited queue, so a search can wait several seconds.
        val body = json(HttpMethod.Get, "/api/search", timeoutMillis = 60_000) {
            parameter("q", query.trim()); parameter("offset", offset); parameter("limit", limit)
        }
        return scGateRequest { SoundCloudPage((body["results"] as? JsonArray).orEmpty().map { track(it.jsonObject) },
            body["nextOffset"]?.jsonPrimitive?.intOrNull) }
    }

    /** The feed of the account [feedLogin] names, newest first; [cursor] is an earlier page's [SoundCloudFeedPage.nextCursor]. */
    suspend fun feed(cursor: String? = null, limit: Int = 30): SoundCloudFeedPage {
        val body = json(HttpMethod.Get, "/api/feed", timeoutMillis = 60_000) {
            parameter("limit", limit); cursor?.let { parameter("cursor", it) }
        }
        return scGateRequest { SoundCloudFeedPage((body["results"] as? JsonArray).orEmpty().map { it.jsonObject }.map { item ->
            SoundCloudFeedItem(track(item), item.text("postedAt")?.let(Instant::parseOrNull)?.toEpochMilliseconds(),
                item.text("repostedBy")?.takeIf { it.isNotBlank() })
        }, body.text("nextCursor")) }
    }

    /** Where a player loads the audio of the track at [trackUrl]; sc-gate-dl fetches it, so this device never contacts SoundCloud. */
    fun streamUrl(trackUrl: String): String = "$requestUrl/api/stream?url=${trackUrl.encodeURLParameter()}"

    suspend fun feedLogin(): ScGateFeedLogin {
        val body = json(HttpMethod.Get, "/api/logins", timeoutMillis = 60_000)
        val last = (body["last"] as? JsonObject)?.takeIf { it.text("provider") == FEED_LOGIN && !it.boolean("ok") }
        return ScGateFeedLogin(body.text("feed") == "valid", body.text("feedAccount"), body.text("signingIn") == FEED_LOGIN, last?.text("message"))
    }

    /** Opens SoundCloud's sign-in in a browser on sc-gate-dl's machine; [feedLogin] tells how it goes. */
    suspend fun signInToFeed() { json(HttpMethod.Post, "/api/logins/$FEED_LOGIN") }

    /** A search result's cover, which sc-gate-dl fetches so this device never contacts SoundCloud. */
    suspend fun artwork(url: String): ByteArray = scGateRequest {
        request(HttpMethod.Get, "/api/artwork", timeoutMillis = 30_000, configure = { parameter("url", url) }) { it.artwork() }
    }

    /**
     * Creating a job resolves the gate and probes the download before answering, which takes up to a minute.
     * With [reviewTags], the downloaded file waits at the `waiting_metadata` stage until [finishTags].
     */
    suspend fun createJob(url: String, format: ScGateFormat, destination: ScGateDestination, browser: ScGateBrowser? = null,
        reviewTags: Boolean = false): ScGateJobStart {
        val body = json(HttpMethod.Post, "/api/job", timeoutMillis = 180_000, body = buildJsonObject {
            put("soundcloudUrl", url); put("outputFormat", format.apiName); put("destination", destination.apiName)
            browser?.let { put("browserMode", it.apiName) }
            if (reviewTags) put("reviewTags", true)
        })
        return ScGateJobStart(requireNotNull(body.text("jobId")) { "sc-gate-dl did not return a job" }, body.boolean("needsGateUrl"), body.text("soundcloudDownloadWarning"))
    }

    suspend fun job(id: String): ScGateJobStatus = scGateRequest {
        val body = json(HttpMethod.Get, "/api/job/$id")
        val progress = body["progress"]?.jsonObject ?: JsonObject(emptyMap())
        ScGateJobStatus(progress.text("stage").orEmpty(), progress.text("message").orEmpty(),
            // Download progress arrives as a fraction of a percent, such as 42.7.
            (progress["percent"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() }?.roundToInt() ?: 0,
            progress.boolean("requiresAttention"),
            (progress["bandcampAlbumTracks"] as? JsonArray).orEmpty().map {
                BandcampChoice(it.jsonObject.text("title").orEmpty(), it.jsonObject.text("url").orEmpty())
            }, body.text("libraryFilename"), body.text("outputFilename"),
            body.text("error"), tags(body["defaultMetadata"]), progress.boolean("browserActive"), tags(body["existingMetadata"]),
            body.boolean("hasArtwork"), body.boolean("hasExistingArtwork"), (body["sourceIsLossless"] as? JsonPrimitive)?.booleanOrNull,
            ScGateBrowser.entries.firstOrNull { it.apiName == body.text("browserMode") }, body.long("fileSize"))
    }

    /** The cover sc-gate-dl found for the job, or with [fromFile] the one the downloaded MP3 already has. */
    suspend fun cover(id: String, fromFile: Boolean = false): ByteArray = scGateRequest {
        request(HttpMethod.Get, "/api/job/$id/${if (fromFile) "existing-artwork" else "artwork"}", timeoutMillis = 30_000) { it.artwork() }
    }

    /** What sc-gate-dl would make of the tags, without changing the job, or null when it is older than version 2.1.0. */
    suspend fun previewTags(id: String, choice: ScGateTagChoice): ScGateTagPreview? = scGateRequest {
        val body = try { json(HttpMethod.Post, "/api/job/$id/metadata/preview", body = buildJsonObject {
            choice.sent.forEach { (name, value) -> put(name, value) }
            put("nameAsArtistTitle", choice.artistTitleName)
        }) } catch (failure: ScGateException) { if (failure.unknownRequest) return@scGateRequest null else throw failure }
        ScGateTagPreview(requireNotNull(tags(body["cleanedMetadata"])), requireNotNull(body.text("filename")))
    }

    /** Tags the file of a job waiting at `waiting_metadata`; sc-gate-dl then saves it where the job's destination says. */
    suspend fun finishTags(id: String, choice: ScGateTagChoice) {
        val cover = choice.cover
        val body = if (cover == null || choice.keepFileTags) TextContent(buildJsonObject {
            choice.sent.forEach { (name, value) -> put(name, value) }
            put("preserveMetadata", choice.keepFileTags); put("nameAsArtistTitle", choice.artistTitleName)
        }.toString(), ContentType.Application.Json)
        else MultiPartFormDataContent(formData {
            choice.sent.forEach { (name, value) -> append(name, value) }
            append("nameAsArtistTitle", choice.artistTitleName.toString())
            val png = cover.size > 8 && cover[0] == 0x89.toByte() && cover[1] == 'P'.code.toByte()
            append("artwork", cover, Headers.build {
                append(HttpHeaders.ContentType, if (png) "image/png" else "image/jpeg")
                append(HttpHeaders.ContentDisposition, "filename=\"cover.${if (png) "png" else "jpg"}\"")
            })
        })
        scGateRequest { request(HttpMethod.Post, "/api/job/$id/metadata", timeoutMillis = 120_000, body = body) { } }
    }

    /** A gate link, or the SoundCloud track itself to download its stream. */
    suspend fun setGateLink(id: String, link: String) {
        json(HttpMethod.Post, "/api/job/$id/gate", body = buildJsonObject { put("gateUrl", link) })
    }

    /** Starts or restarts a job, with [browser] instead of the browser mode it was created with. */
    suspend fun start(id: String, browser: ScGateBrowser? = null) {
        json(HttpMethod.Post, "/api/job/$id/start", body = buildJsonObject { browser?.let { put("browserMode", it.apiName) } })
    }

    suspend fun chooseBandcampTrack(id: String, trackUrl: String) {
        json(HttpMethod.Post, "/api/job/$id/bandcamp-track", body = buildJsonObject { put("trackUrl", trackUrl) })
    }

    suspend fun cancel(id: String) { json(HttpMethod.Post, "/api/job/$id/cancel", timeoutMillis = 30_000) }

    /** Streams the finished file; the server may delete it after one complete transfer. */
    suspend fun download(id: String, onChunk: suspend (ByteArray) -> Unit): Long = scGateRequest {
        request(HttpMethod.Get, "/api/job/$id/file", timeoutMillis = null) { response ->
            val channel = response.bodyAsChannel()
            val buffer = ByteArray(64 * 1024)
            var received = 0L
            while (true) {
                val count = channel.readAvailable(buffer)
                if (count == -1) break
                if (count > 0) { onChunk(buffer.copyOf(count)); received += count }
            }
            response.headers["Content-Length"]?.toLongOrNull()?.let {
                if (received != it) throw ScGateException("The download from sc-gate-dl was interrupted")
            }
            received
        }
    }

    // The server answered, so an oversized cover must not read as a connection failure.
    private suspend fun HttpResponse.artwork(): ByteArray = try { readArtwork() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: IllegalStateException) { throw ScGateException("The artwork from sc-gate-dl is larger than 10 MiB") }

    private suspend fun json(method: HttpMethod, path: String, timeoutMillis: Long = 30_000, body: JsonObject? = null,
        configure: HttpRequestBuilder.() -> Unit = {}): JsonObject = scGateRequest {
        request(method, path, timeoutMillis, body?.let { TextContent(it.toString(), ContentType.Application.Json) }, configure) { response ->
            val text = response.bodyAsText()
            if (text.isBlank()) JsonObject(emptyMap()) else Json.parseToJsonElement(text).jsonObject
        }
    }

    // Without HttpTimeout, OkHttp gives up on a response that takes more than ten seconds to start.
    private suspend fun <T> request(method: HttpMethod, path: String, timeoutMillis: Long?, body: OutgoingContent? = null,
        configure: HttpRequestBuilder.() -> Unit = {}, read: suspend (HttpResponse) -> T): T = http.config { install(HttpTimeout) }.use { client ->
        client.prepareRequest("$requestUrl$path") {
            this.method = method
            timeout {
                socketTimeoutMillis = timeoutMillis ?: 60_000
                requestTimeoutMillis = timeoutMillis ?: HttpTimeoutConfig.INFINITE_TIMEOUT_MS
            }
            if (body != null) setBody(body)
            configure()
        }.execute { response ->
            if (response.status.value !in 200..299) {
                val message = orNull { Json.parseToJsonElement(response.bodyAsText()).jsonObject.text("error") }
                throw ScGateException(message ?: "sc-gate-dl request failed: HTTP ${response.status.value}", response.status.value,
                    unknownRequest = message == null && response.status == HttpStatusCode.NotFound)
            }
            read(response)
        }
    }
}

private const val FEED_LOGIN = "feed"

private fun track(result: JsonObject) = SoundCloudTrack(requireNotNull(result.long("id")), result.text("url").orEmpty(), result.text("title").orEmpty(),
    result.text("artist").orEmpty(), result.text("artworkUrl"),
    result.long("durationMs") ?: 0, result.text("genre")?.takeIf { it.isNotBlank() },
    when (result.text("source")) { "download" -> SoundCloudSource.DOWNLOAD; "gate" -> SoundCloudSource.GATE; else -> SoundCloudSource.NONE },
    when (result.text("playback")) { "full" -> SoundCloudPlayback.FULL; "preview" -> SoundCloudPlayback.PREVIEW; else -> SoundCloudPlayback.NONE })

private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
private fun tags(element: JsonElement?): ScGateTags? = (element as? JsonObject)?.let {
    ScGateTags(it.text("title").orEmpty(), it.text("artist").orEmpty(), it.text("album").orEmpty(), it.text("genre").orEmpty())
}
private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
private fun JsonObject.boolean(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull == true
