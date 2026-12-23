package me.d3sox.nevumi.history

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import me.d3sox.nevumi.library.ArtistSplitting
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.library.TrackMetadata
import me.d3sox.nevumi.library.foldedText
import me.d3sox.nevumi.library.inLibrary

/** A play as Last.fm or ListenBrainz has it; [at] is when it started, in epoch seconds. Only ListenBrainz knows the length of some songs. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class ServicePlay(val at: Long, val artist: String, val title: String, val album: String = "",
    @EncodeDefault(EncodeDefault.Mode.NEVER) val durationMs: Long = 0)

/** The plays of one account in a span of 30 days, so that new ones rewrite one small record rather than all of them. */
@Serializable
internal data class ServicePlays(val profileId: String, val span: Long, val plays: List<ServicePlay>)

internal const val SERVICE_PLAYS = "lastfm-plays"
/** The origin of listens taken over from a scrobbling service. */
internal const val SERVICE_ORIGIN = "lastfm"

/** Whether this listen comes from Last.fm or ListenBrainz, which makes its listening time an estimate. */
val Listen.fromService: Boolean get() = originDeviceId == SERVICE_ORIGIN

/** How long a song is taken to be when neither the library nor the service knows. */
private const val TYPICAL_SONG_MS = 210_000L

/** Whether Nevumi scrobbles this recorded listen or still may. A song it stopped early it does not, so a play soon after is another one. */
internal val Listen.mayBeScrobbled: Boolean get() = qualified || !ended

/** What a scrobbler hears at least before it reports a song: half of it, or four minutes. */
private fun leastHeard(durationMs: Long) = minOf(durationMs / 2, 240_000)

/**
 * Plays of this listen's song that start closer together are one play, reported twice. Last.fm takes no songs of up to 30 seconds, so
 * even one of unknown length does not play again sooner.
 */
private val Listen.apart: Long get() = if (metadata.durationMs > 0) leastHeard(metadata.durationMs) else 30_000

// Streaming services add these to titles that files are tagged without.
private val titleExtras = Regex("""\s*[(\[][^)\]]*\b(feat|ft|featuring|remaster|remastered)\b[^)\]]*[)\]]|\s+-\s+[^-]*\bremaster(ed)?\b.*$""", RegexOption.IGNORE_CASE)

/** Names songs the same however their tags are written; each spelling is worked out once. */
private class SongKeys {
    private val known = HashMap<Pair<String, String>, String>()
    fun of(artist: String, title: String): String = known.getOrPut(artist to title) { "${fold(artist)}\u0000${fold(title.replace(titleExtras, ""))}" }
    // A name of symbols only, such as "!!!", folds to nothing.
    private fun fold(text: String) = foldedText(text).ifEmpty { text.trim().lowercase() }
}

/** Finds the library song that a play on a scrobbling service was of. */
private class ServiceMatcher(tracks: List<Track>, private val keys: SongKeys) {
    private val splitting = ArtistSplitting()
    private val songs = HashMap<String, MutableList<Track>>()
    private val found = HashMap<Triple<String, String, String>, Track?>()

    init {
        // Songs of the library come first, so they win over copies that only stream.
        for (track in tracks.sortedByDescending { it.inLibrary }) for (artist in artists(track.metadata))
            songs.getOrPut(keys.of(artist, track.metadata.title)) { mutableListOf() } += track
    }

    private fun artists(song: TrackMetadata) = (listOf(song.artist, song.albumArtist) + splitting.names(song)).filter { it.isNotBlank() }.distinct()

    fun find(play: ServicePlay): Track? = found.getOrPut(Triple(play.artist, play.title, play.album)) {
        val candidates = artists(TrackMetadata(play.title, play.artist)).firstNotNullOfOrNull { songs[keys.of(it, play.title)] }.orEmpty()
        candidates.firstOrNull { it.metadata.title.equals(play.title, ignoreCase = true) && foldedText(it.metadata.album) == foldedText(play.album) }
            ?: candidates.firstOrNull { it.metadata.title.equals(play.title, ignoreCase = true) } ?: candidates.firstOrNull()
    }
}

/**
 * Turns [plays] into listens, linked to the song in [tracks] they were of. The services only have their start, so each is taken to have
 * played in full unless the next one started before that.
 */
internal fun serviceListens(plays: List<ServicePlay>, tracks: List<Track>): List<Listen> {
    val keys = SongKeys()
    val matcher = ServiceMatcher(tracks, keys)
    val latest = HashMap<String, Long>()
    val listens = plays.sortedBy { it.at }.map { play ->
        val track = matcher.find(play)
        val known = track?.metadata?.durationMs?.takeIf { it > 0 } ?: play.durationMs
        val duration = if (known > 0) known else TYPICAL_SONG_MS
        Listen("$SERVICE_ORIGIN:${play.at}:${play.artist}:${play.title}", track?.id ?: "$SERVICE_ORIGIN:${keys.of(play.artist, play.title)}",
            "$SERVICE_ORIGIN:${play.at}", play.at * 1_000, (track?.metadata?.copy(folder = "") ?: TrackMetadata(play.title, play.artist, play.album)).copy(durationMs = known),
            listenedMs = duration, playedMs = duration, durationMs = duration, ended = true, originDeviceId = SERVICE_ORIGIN)
    }.filter { listen ->
        // Two scrobblers can have reported the same play; only then does the next play tell how long this one lasted.
        val repeated = latest[listen.trackId]?.let { listen.startedAt - it < listen.apart } == true
        if (!repeated) latest[listen.trackId] = listen.startedAt
        !repeated
    }
    return listens.mapIndexed { index, listen ->
        val gap = listens.getOrNull(index + 1)?.let { it.startedAt - listen.startedAt } ?: listen.durationMs
        if (gap >= listen.durationMs) listen else listen.copy(listenedMs = gap.coerceAtLeast(leastHeard(listen.durationMs)))
    }
}

/**
 * The listens of [lastFm] that [recorded] does not have already. Nevumi scrobbles with the second a song started, and other
 * scrobblers that saw the same play are a little off, but too close for the song to have played twice.
 */
internal fun newListens(lastFm: List<Listen>, recorded: List<Listen>): List<Listen> {
    val keys = SongKeys()
    val seconds = recorded.groupBy({ it.startedAt / 1_000 }, { it.metadata })
    val starts = HashMap<String, MutableList<Long>>()
    fun names(listen: Listen) = listOf(listen.trackId, keys.of(listen.metadata.artist, listen.metadata.title))
    for (listen in recorded) if (listen.mayBeScrobbled) for (name in names(listen)) starts.getOrPut(name) { mutableListOf() } += listen.startedAt
    for (times in starts.values) times.sort()
    // Last.fm corrects some names, so in the very same second either the artist or the title is enough.
    fun corrected(a: TrackMetadata, b: TrackMetadata) = keys.of(a.artist, "") == keys.of(b.artist, "") || keys.of("", a.title) == keys.of("", b.title)
    return lastFm.filterNot { listen ->
        seconds[listen.startedAt / 1_000]?.any { corrected(it, listen.metadata) } == true ||
            names(listen).any { starts[it]?.hasWithin(listen.startedAt, listen.apart) == true }
    }
}

/** Whether this sorted list has a time less than [distance] from [time]. */
private fun List<Long>.hasWithin(time: Long, distance: Long): Boolean {
    val next = binarySearch(time).let { if (it < 0) -it - 1 else it }
    return getOrNull(next)?.let { it - time < distance } == true || getOrNull(next - 1)?.let { time - it < distance } == true
}
