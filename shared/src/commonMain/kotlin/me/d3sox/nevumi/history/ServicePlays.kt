package me.d3sox.nevumi.history

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import me.d3sox.nevumi.library.ArtistSplitting
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.library.TrackMetadata
import me.d3sox.nevumi.library.foldedText
import me.d3sox.nevumi.library.inLibrary

/**
 * A play as Last.fm, ListenBrainz or a Spotify export has it; [at] is when it started, in epoch seconds. Last.fm does not know
 * [durationMs], the length of the song, and only Spotify tells [listenedMs].
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class ServicePlay(val at: Long, val artist: String, val title: String, val album: String = "",
    @EncodeDefault(EncodeDefault.Mode.NEVER) val durationMs: Long = 0,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val listenedMs: Long = 0)

internal const val SPAN_SECONDS = 30 * 86_400L

/** The plays of one account in a span of 30 days, so that new ones rewrite one small record rather than all of them. */
@Serializable
internal data class ServicePlays(val profileId: String, val span: Long, val plays: List<ServicePlay>)

internal const val SERVICE_PLAYS = "lastfm-plays"
/** The origin of listens taken over from a scrobbling service. */
internal const val SERVICE_ORIGIN = "lastfm"
/** The origin of listens taken over from a Spotify export. */
internal const val SPOTIFY_ORIGIN = "spotify"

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

// Without one of these, titleExtras matches nothing. Regex searches of every title in a large library are slow on Android.
private val titleExtraWords = listOf("feat", "ft", "remaster")

/** Names songs the same however their tags are written; each spelling is worked out once. */
internal class SongKeys {
    private val known = HashMap<Pair<String, String>, String>()
    fun of(artist: String, title: String): String = known.getOrPut(artist to title) { "${fold(artist)}\u0000${fold(withoutExtras(title))}" }
    private fun withoutExtras(title: String) = if (titleExtraWords.any { title.contains(it, ignoreCase = true) }) title.replace(titleExtras, "") else title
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
 * Turns [plays] into listens, linked to the song in [tracks] they were of. Scrobbling services only have the start of a play, so each
 * is taken to have played in full unless the next one started before that. Of a play that Spotify also has, only Spotify's stays.
 */
internal fun serviceListens(plays: List<ServicePlay>, tracks: List<Track>): List<Listen> {
    val keys = SongKeys()
    val matcher = ServiceMatcher(tracks, keys)
    val (measured, estimated) = plays.sortedBy { it.at }.partition { it.listenedMs > 0 }
    val spotify = measured.map { play ->
        listen(play, SPOTIFY_ORIGIN, matcher, keys).let { it.copy(listenedMs = play.listenedMs, playedMs = play.listenedMs) }
    }
    return estimateListened(reportedOnce(newListens(estimated.map { listen(it, SERVICE_ORIGIN, matcher, keys) }, spotify)) + spotify)
}

/** [play] as if its song was played in full. */
private fun listen(play: ServicePlay, origin: String, matcher: ServiceMatcher, keys: SongKeys): Listen {
    val track = matcher.find(play)
    val known = track?.metadata?.durationMs?.takeIf { it > 0 } ?: play.durationMs
    val duration = if (known > 0) known else TYPICAL_SONG_MS
    return Listen("$origin:${play.at}:${play.artist}:${play.title}", track?.id ?: "$SERVICE_ORIGIN:${keys.of(play.artist, play.title)}",
        "$origin:${play.at}", play.at * 1_000, (track?.metadata?.copy(folder = "") ?: TrackMetadata(play.title, play.artist, play.album)).copy(durationMs = known),
        listenedMs = duration, playedMs = duration, durationMs = duration, ended = true, originDeviceId = origin)
}

/** [plays], which are in order, without those that a second scrobbler also reported. */
private fun reportedOnce(plays: List<Listen>): List<Listen> {
    val latest = HashMap<String, Long>()
    return plays.filter { listen ->
        val repeated = latest[listen.trackId]?.let { listen.startedAt - it < listen.apart } == true
        if (!repeated) latest[listen.trackId] = listen.startedAt
        !repeated
    }
}

/** [plays] in order. Without copies of the same play, the start of the next one tells how long a scrobbled one lasted. */
private fun estimateListened(plays: List<Listen>): List<Listen> {
    val listens = plays.sortedBy { it.startedAt }
    return listens.mapIndexed { index, listen ->
        val gap = listens.getOrNull(index + 1)?.let { it.startedAt - listen.startedAt } ?: listen.durationMs
        if (!listen.fromService || gap >= listen.durationMs) listen else listen.copy(listenedMs = gap.coerceAtLeast(leastHeard(listen.durationMs)))
    }
}

/**
 * Those of [listens], which come from other services, that [recorded] does not have already. Nevumi scrobbles with the second a song
 * started, and other scrobblers that saw the same play are a little off, but too close for the song to have played twice.
 */
internal fun newListens(listens: List<Listen>, recorded: List<Listen>): List<Listen> {
    val keys = SongKeys()
    val seconds = recorded.groupBy { it.startedAt / 1_000 }
    fun names(listen: Listen) = listOf(listen.trackId, keys.of(listen.metadata.artist, listen.metadata.title))
    val (heard, stopped) = recorded.partition { it.mayBeScrobbled }
    val starts = startsByName(heard, ::names)
    // Some services get their plays from Spotify, which also has songs that were stopped early. Those can play again soon after,
    // but not within 30 seconds, which is also how far off the times of the account data can be.
    val stoppedStarts = startsByName(stopped.filter { it.originDeviceId == SPOTIFY_ORIGIN }, ::names)
    // Last.fm corrects some names, so in the very same second either the artist or the title is enough.
    fun corrected(a: TrackMetadata, b: TrackMetadata) = keys.of(a.artist, "") == keys.of(b.artist, "") || keys.of("", a.title) == keys.of("", b.title)
    // A backup can hold the plays of another Spotify export, which rounds their times and credits their artists differently.
    fun measuredAlike(listen: Listen) = listen.originDeviceId == SPOTIFY_ORIGIN && (listen.startedAt / 1_000).let { it - 2..it + 2 }
        .any { second -> seconds[second]?.any { it.listenedMs == listen.listenedMs } == true }
    return listens.filterNot { listen ->
        seconds[listen.startedAt / 1_000]?.any { corrected(it.metadata, listen.metadata) } == true || measuredAlike(listen) ||
            names(listen).any { starts[it]?.hasWithin(listen.startedAt, listen.apart) == true ||
                stoppedStarts[it]?.hasWithin(listen.startedAt, minOf(listen.apart, LEAST_PLAYED_MS + 1_000)) == true }
    }
}

/** When [listens] started, in order, by each of their [names]. */
private fun startsByName(listens: List<Listen>, names: (Listen) -> List<String>): Map<String, List<Long>> {
    val starts = HashMap<String, MutableList<Long>>()
    for (listen in listens) for (name in names(listen)) starts.getOrPut(name) { mutableListOf() } += listen.startedAt
    for (times in starts.values) times.sort()
    return starts
}

/** Whether this sorted list has a time less than [distance] from [time]. */
private fun List<Long>.hasWithin(time: Long, distance: Long): Boolean {
    val next = binarySearch(time).let { if (it < 0) -it - 1 else it }
    return getOrNull(next)?.let { it - time < distance } == true || getOrNull(next - 1)?.let { time - it < distance } == true
}
