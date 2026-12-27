package me.d3sox.nevumi.history

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.DecodeSequenceMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.okio.decodeBufferedSourceToSequence
import me.d3sox.nevumi.storage.MusicStore
import okio.BufferedSource
import okio.ByteString.Companion.encodeUtf8
import okio.Source
import okio.buffer
import kotlin.math.abs
import kotlin.time.Instant

/** How many plays the imported Spotify exports had, and when the [first] and [last] started, in epoch milliseconds. */
@Serializable
data class SpotifyPlays(val plays: Int, val first: Long, val last: Long)

/** The chosen file is no Spotify export, or one without listening history. */
internal class SpotifyExportException : Exception()

/**
 * Takes over plays from the data exports Spotify sends its users. Like those of scrobbling services they are kept apart from the
 * recorded listens, but they come with the time that was really listened.
 */
class SpotifyHistory internal constructor(private val store: MusicStore) {
    fun observe(): Flow<SpotifyPlays?> = store.database.records().observe(SUMMARY).distinctUntilChanged()
        .map { records -> records.firstOrNull()?.let { store.json.decodeFromString<SpotifyPlays>(it.value) } }

    /**
     * Adds the plays of an export, which is the ZIP file as Spotify sends it or one of the history files in it, and returns how many
     * were new. Exports may overlap.
     */
    suspend fun import(export: Source): Int = withContext(Dispatchers.IO) {
        val read = readSpotifyExport(export.buffer())
        store.transaction {
            val before = store.list<ServicePlays>(SERVICE_PLAYS).filter { it.profileId == PROFILE }.associateBy { it.span }
            val plays = distinctPlays(before.values.flatMap { it.plays } + read)
            if (plays.isEmpty()) return@transaction 0
            for ((span, inSpan) in plays.groupBy { it.at / SPAN_SECONDS }) if (inSpan != before[span]?.plays)
                store.put(key(span), SERVICE_PLAYS, ServicePlays(PROFILE, span, inSpan))
            // A more exact copy of a play can start in another span.
            for (span in before.keys - plays.mapTo(HashSet()) { it.at / SPAN_SECONDS }) store.database.records().delete(key(span))
            store.put(SUMMARY, SUMMARY, SpotifyPlays(plays.size, plays.first().at * 1_000, plays.last().at * 1_000))
            plays.size - before.values.sumOf { it.plays.size }
        }
    }

    suspend fun remove() = store.transaction {
        for (span in store.list<ServicePlays>(SERVICE_PLAYS)) if (span.profileId == PROFILE) store.database.records().delete(key(span.span))
        store.database.records().delete(SUMMARY)
    }

    private fun key(span: Long) = "spotify-plays:$span"

    private companion object {
        const val PROFILE = "spotify"
        const val SUMMARY = "spotify-history"
    }
}

/**
 * A play in any of Spotify's exports. The extended streaming history has the first names, and the account data, which only covers
 * the last year, has the others. Podcasts and audiobooks have no track name.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
private class SpotifyStream(
    /** When the play ended, in UTC; the account data leaves out the seconds, as in `2026-01-31 18:04`, so take the middle of the minute. */
    @SerialName("ts") @JsonNames("endTime") val end: String? = null,
    @SerialName("ms_played") @JsonNames("msPlayed") val playedMs: Long? = null,
    @SerialName("master_metadata_track_name") @JsonNames("trackName") val title: String? = null,
    @SerialName("master_metadata_album_artist_name") @JsonNames("artistName") val artist: String? = null,
    @SerialName("master_metadata_album_album_name") val album: String? = null,
    @SerialName("reason_end") val reason: String? = null) {
    val endedAt: Long? get() = end?.let { Instant.parseOrNull(if ('T' in it) it else it.replace(' ', 'T') + ":30Z") }?.toEpochMilliseconds()
}

/** Spotify itself counts a play from 30 seconds. Its exports also list every song that was only skipped past. */
internal const val LEAST_PLAYED_MS = 30_000L

private val ZIP_START = "PK".encodeUtf8()
/** `Streaming_History_Audio_2024_3.json`, until 2023 `endsong_3.json`, and in the account data `StreamingHistory_music_0.json`. */
private val historyFile = Regex("""(^|.*/)(endsong|endvideo|streaming_?history)[^/]*\.json""", RegexOption.IGNORE_CASE)
private val exports = Json { ignoreUnknownKeys = true }

/** Reads the entries of a ZIP file one after another; [read] must not close the content it gets. */
internal expect fun readZip(zip: BufferedSource, read: (name: String, content: BufferedSource) -> Unit)

private fun readSpotifyExport(export: BufferedSource): List<ServicePlay> {
    val reader = SpotifyReader()
    var found = false
    try {
        if (export.rangeEquals(0, ZIP_START)) readZip(export) { name, content ->
            if (historyFile.matches(name)) { reader.read(content); found = true }
        } else { reader.read(export); found = true }
    } catch (_: SerializationException) { throw SpotifyExportException() }
    if (!found || !reader.recognized) throw SpotifyExportException()
    return reader.plays()
}

/** Gathers the plays of the files of one export, which are too large to hold as text. */
private class SpotifyReader {
    private class Song(val artist: String, val title: String, val album: String) { val lengths = mutableListOf<Long>() }
    private class Play(val song: Song, val at: Long, val playedMs: Long)
    private val songs = HashMap<Triple<String, String, String>, Song>()
    private val plays = mutableListOf<Play>()
    /** Whether any entry was a play, or there were no entries at all. */
    val recognized: Boolean get() = entries == 0 || streams > 0
    private var entries = 0
    private var streams = 0

    @OptIn(ExperimentalSerializationApi::class)
    fun read(file: BufferedSource) {
        for (stream in exports.decodeBufferedSourceToSequence(file, SpotifyStream.serializer(), DecodeSequenceMode.ARRAY_WRAPPED)) {
            entries++
            val end = stream.endedAt ?: continue
            val playedMs = stream.playedMs ?: continue
            streams++
            val title = stream.title?.takeIf { it.isNotBlank() } ?: continue
            val artist = stream.artist.orEmpty()
            // A play that began before 1970 belongs to a device without a set clock.
            if (playedMs < LEAST_PLAYED_MS || end < playedMs) continue
            val album = stream.album.orEmpty()
            val song = songs.getOrPut(Triple(artist, title, album)) { Song(artist, title, album) }
            if (stream.reason == "trackdone") song.lengths += playedMs
            plays += Play(song, (end - playedMs) / 1_000, playedMs)
        }
    }

    /** Spotify does not tell how long a song is, but most plays that reached its end took that long. */
    fun plays(): List<ServicePlay> {
        val lengths = songs.values.associateWith { song -> song.lengths.sorted().let { it.getOrNull(it.size / 2) ?: 0 } }
        return plays.map { ServicePlay(it.at, it.song.artist, it.song.title, it.song.album, lengths.getValue(it.song), it.playedMs) }
    }
}

/**
 * Every play of [plays] once, oldest first. The account data has the same plays as the extended history, but only to the minute and
 * without albums, so those with an album stay.
 */
private fun distinctPlays(plays: List<ServicePlay>): List<ServicePlay> {
    val kept = HashMap<Pair<String, Long>, MutableList<ServicePlay>>()
    for (play in plays.sortedByDescending { it.album.isNotEmpty() }) {
        val same = kept.getOrPut(play.title to play.listenedMs) { ArrayList(1) }
        // A song that ran exactly as long, to the millisecond, within the same minute did not play twice, unless it is so short that it
        // could. Exports round the end differently, so copies of a play can be a second or two apart.
        val once = minOf(60, play.listenedMs / 1_000 - 2)
        if (same.none { abs(it.at - play.at) <= if (it.album.isEmpty() == play.album.isEmpty()) once else 60 }) same += play
    }
    return kept.values.flatten().sortedBy { it.at }
}
