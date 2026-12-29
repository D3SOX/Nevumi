package me.d3sox.nevumi.navidrome

import io.ktor.client.statement.HttpResponse
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.decodeStructure
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.okio.decodeFromBufferedSource
import me.d3sox.nevumi.artwork.readBuffer

/**
 * Reads a response with a playlist or play queue, keeping only the ID of each song. Servers send every tag of every song, which
 * for a playlist of several thousand takes more memory than Android leaves an app next to its library.
 */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
internal suspend fun readSongList(response: HttpResponse): JsonObject =
    songListJson.decodeFromBufferedSource(SongListResponse, response.readBuffer())

private val songListJson = Json { ignoreUnknownKeys = true }

@Serializable
private class ListedSong(val id: JsonPrimitive)

private object ListedSongs : DeserializationStrategy<JsonElement> {
    private val songs = ListSerializer(ListedSong.serializer())
    override val descriptor = songs.descriptor
    override fun deserialize(decoder: Decoder) = JsonArray(songs.deserialize(decoder).map { JsonObject(mapOf("id" to it.id)) })
}

/** The response as [JsonObject], with its songs as [ListedSongs]. */
private object SongListResponse : DeserializationStrategy<JsonObject> {
    override val descriptor = MapSerializer(String.serializer(), JsonElement.serializer()).descriptor
    override fun deserialize(decoder: Decoder): JsonObject = decoder.decodeStructure(descriptor) {
        val fields = LinkedHashMap<String, JsonElement>()
        while (true) {
            val index = decodeElementIndex(descriptor)
            if (index == CompositeDecoder.DECODE_DONE) break
            val name = decodeStringElement(descriptor, index)
            fields[name] = decodeSerializableElement(descriptor, decodeElementIndex(descriptor), when (name) {
                "subsonic-response", "playlist", "playQueue" -> SongListResponse
                "entry" -> ListedSongs
                else -> JsonElement.serializer()
            })
        }
        JsonObject(fields)
    }
}
