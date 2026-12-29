package me.d3sox.nevumi.navidrome

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import me.d3sox.nevumi.library.TrackMetadata
import me.d3sox.nevumi.library.joinSplitGenres

// Reading the song catalogue, with fallbacks for servers without OpenSubsonic's empty search.

private fun recordingId(song: JsonObject) = song["musicBrainzId"]?.jsonPrimitive?.content.orEmpty().takeIf {
    song["mediaType"]?.jsonPrimitive?.content == "song"
}.orEmpty()

private suspend fun NavidromeClient.albumRelease(albumId: String) =
    request("getAlbum", listOf("id" to albumId)).getValue("album").jsonObject["musicBrainzId"]?.jsonPrimitive?.content.orEmpty()

internal fun missingReleases(songs: List<JsonObject>, releases: Map<String, String>) = songs.filter { recordingId(it).isNotBlank() }
    .mapNotNull { it["albumId"]?.jsonPrimitive?.content?.takeIf { id -> id.isNotBlank() && id !in releases } }.distinct()

/**
 * Reads the release ids of all albums from album list pages of 500, so a tagged library needs a handful of requests instead
 * of one per album. Albums the list leaves without a release field, as on servers that omit it, are looked up one at a time.
 */
internal suspend fun NavidromeClient.albumListReleases(releases: MutableMap<String, String>) {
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
internal suspend fun NavidromeClient.loadReleases(songs: List<JsonObject>, releases: MutableMap<String, String>) {
    val albumIds = missingReleases(songs, releases)
    if (albumIds.isEmpty()) return
    val limit = Semaphore(CONCURRENT_REQUESTS)
    coroutineScope { albumIds.map { id -> async { limit.withPermit { id to albumRelease(id) } } }.awaitAll() }
        .forEach { (id, release) -> releases[id] = release }
}

internal suspend fun NavidromeClient.parseSong(song: JsonObject, releases: MutableMap<String, String>): ServerSong {
        val recordingId = recordingId(song)
        val albumId = song["albumId"]?.jsonPrimitive?.content.orEmpty()
        val releaseId = if (recordingId.isNotBlank() && albumId.isNotBlank()) releases.getOrPut(albumId) { albumRelease(albumId) } else ""
        val genres = joinSplitGenres(song["genres"]?.jsonArray.orEmpty().mapNotNull {
            it.jsonObject["name"]?.jsonPrimitive?.content?.takeIf(String::isNotBlank)
        }).distinct().ifEmpty { song["genre"]?.jsonPrimitive?.content?.takeIf(String::isNotBlank)?.let(::listOf).orEmpty() }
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
internal suspend fun NavidromeClient.optionalCatalogueRequest(endpoint: String, parameters: List<Pair<String, String>> = emptyList()): JsonObject? =
    try { request(endpoint, parameters) }
    catch (error: NavidromeException) { if (error.code in setOf(0, 10, 70)) null else throw error }
    catch (error: NavidromeRequestException) { if (error.httpStatus in setOf(404, 501)) null else throw error }

// Only the first page can show that an endpoint is unsupported. A later failure must not end the catalogue early, or the
// songs after it would be marked unavailable.
internal suspend fun NavidromeClient.catalogueRequest(offset: Int, endpoint: String, parameters: List<Pair<String, String>>): JsonObject? =
    if (offset == 0) optionalCatalogueRequest(endpoint, parameters) else request(endpoint, parameters)

internal suspend fun NavidromeClient.catalogueFallback(releases: MutableMap<String, String>, onProgress: (ServerRefreshProgress) -> Unit): List<ServerSong> {
    val songs = linkedMapOf<String, ServerSong>()
    val albums = mutableSetOf<String>()
    var offset = 0
    while (true) {
        val page = catalogueRequest(offset, "getAlbumList2", listOf("type" to "alphabeticalByName",
            "size" to "500", "offset" to offset.toString()))
            ?.get("albumList2")?.jsonObject?.get("album")?.jsonArray.orEmpty()
        if (page.isEmpty()) break
        val fresh = page.map { it.jsonObject.getValue("id").jsonPrimitive.content }.filter { albums.add(it) }
        if (fresh.isEmpty()) throw NavidromeRequestException("Server returned a repeated album catalogue page")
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
