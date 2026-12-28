package me.d3sox.nevumi.history

import me.d3sox.nevumi.library.ArtistSplitting
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.library.TrackMetadata
import me.d3sox.nevumi.library.joinSplitGenres
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.time.Clock

/** Recommended because the listener plays the artist or genre [name]; the UI phrases the reason. */
data class ListeningRecommendation(val track: Track, val reason: Reason, val name: String) {
    enum class Reason { ARTIST, GENRE }
}

private const val DAY_MS = 86_400_000L
/** After this long a play counts half, so what the listener played a lot years ago gives way to what they play now. */
private const val HALF_LIFE_DAYS = 90.0
/** How many songs come between two of the same artist, as long as there are others. */
private const val SPACING = 3

private data class Trait(val reason: ListeningRecommendation.Reason, val name: String)
private class Preference(val name: String, var weight: Double = 0.0)
private class Played(var count: Int = 0, var lastAt: Long = 0)
/** [traits] are what makes the song similar to others in the list: its artists and, when it is there for its genre, that genre. */
private class Candidate(val recommendation: ListeningRecommendation, val song: String, val traits: Set<Trait>, val affinity: Double, val plays: Int, val shuffle: Int)

/** What [listens] tell about the listener: the artists and genres they play, by lowercase name, and the songs they know. */
private class Taste(listens: List<Listen>, now: Long, private val splitting: ArtistSplitting) {
    val artists = HashMap<String, Preference>()
    val genres = HashMap<String, Preference>()
    private val keys = SongKeys()
    private val songs = HashMap<String, Played>()
    private val statistics: Map<String, ListeningStatistics>

    init {
        val qualified = listens.filter { it.qualified && it.startedAt <= now }
        statistics = listeningStatistics(qualified)
        // Years of listens repeat the same songs, so each song's tags are only split once.
        for ((metadata, plays) in qualified.groupBy { it.metadata }) {
            val weight = plays.sumOf { 0.5.pow((now - it.startedAt) / DAY_MS / HALF_LIFE_DAYS) }
            for (artist in splitting.names(metadata)) artists.getOrPut(artist.lowercase()) { Preference(artist) }.weight += weight
            for (genre in joinSplitGenres(metadata.genres).map(String::trim).filter(String::isNotEmpty).distinctBy { it.lowercase() })
                genres.getOrPut(genre.lowercase()) { Preference(genre) }.weight += weight
            val song = songs.getOrPut(song(metadata)) { Played() }
            song.count += plays.size
            song.lastAt = maxOf(song.lastAt, plays.maxOf { it.startedAt })
        }
    }

    /** The same for every copy of a song, such as on another album, since they are the same song to the listener. */
    fun song(metadata: TrackMetadata) = keys.of(splitting.names(metadata).firstOrNull().orEmpty(), metadata.title)

    /** The plays of [track]'s [song]. Those under tags the track no longer has are only found by its ID. */
    fun played(track: Track, song: String): Played {
        val own = statistics[track.id]
        val copies = songs[song]
        return Played(maxOf(own?.playCount ?: 0, copies?.count ?: 0), maxOf(own?.lastPlayedAt ?: 0, copies?.lastAt ?: 0))
    }
}

fun listeningRecommendations(listens: List<Listen>, tracks: List<Track>, limit: Int = 20,
    now: Long = Clock.System.now().toEpochMilliseconds(), splitting: ArtistSplitting = ArtistSplitting()): List<ListeningRecommendation> {
    require(limit > 0) { "Recommendation limit must be positive" }
    val taste = Taste(listens, now, splitting)
    val recently = now - 7 * DAY_MS
    val (unheard, heard) = tracks.filter { it.sources.any { source -> source.available } }.mapNotNull { track ->
        val song = taste.song(track.metadata)
        val played = taste.played(track, song)
        if (played.lastAt >= recently) return@mapNotNull null
        val names = splitting.names(track.metadata)
        val artist = names.mapNotNull { taste.artists[it.lowercase()] }.maxByOrNull { it.weight }
        val matchingGenres = joinSplitGenres(track.metadata.genres).map(String::trim).distinctBy { it.lowercase() }.mapNotNull { taste.genres[it.lowercase()] }
        val recommendation = artist?.let { ListeningRecommendation(track, ListeningRecommendation.Reason.ARTIST, it.name) }
            ?: matchingGenres.maxByOrNull { it.weight }?.let { ListeningRecommendation(track, ListeningRecommendation.Reason.GENRE, it.name) }
            ?: return@mapNotNull null
        // The root keeps an artist played ten times as much as others from taking ten times as many places.
        val affinity = sqrt(artist?.weight ?: 0.0) * 3 + sqrt(matchingGenres.sumOf { it.weight })
        val traits = (names.map { Trait(ListeningRecommendation.Reason.ARTIST, it.lowercase()) } + Trait(recommendation.reason, recommendation.name.lowercase())).toSet()
        // Songs that fit equally well take turns from day to day, but keep their order within one.
        Candidate(recommendation, song, traits, affinity, played.count, Random(track.id.hashCode() * 31 + (now / DAY_MS).toInt()).nextInt())
    }.partition { it.plays == 0 }
    return pickVaried(listOf(unheard, heard), limit)
}

/** Picks the best of [tiers], the first one first, ranking a song lower the more of its [Candidate.traits] were picked before. */
private fun pickVaried(tiers: List<List<Candidate>>, limit: Int): List<ListeningRecommendation> {
    val picked = mutableListOf<Candidate>()
    val songs = HashSet<String>()
    val uses = HashMap<Trait, Int>()
    for (tier in tiers) {
        // Songs with the same traits are ranked lower together, so only the best of each group has to be compared.
        val groups = tier.sortedWith(compareByDescending<Candidate> { it.affinity }.thenBy { it.plays }.thenBy { it.shuffle })
            .groupBy { it.traits }.values.mapTo(mutableListOf()) { ArrayDeque(it) }
        while (picked.size < limit && groups.isNotEmpty()) {
            fun apart(spacing: Int, vararg reasons: ListeningRecommendation.Reason): List<ArrayDeque<Candidate>> {
                val previous = picked.takeLast(spacing).flatMapTo(HashSet()) { it.traits }
                return groups.filter { group -> group.first().traits.none { it.reason in reasons && it in previous } }
            }
            // Songs that all share a genre still leave room between those of one artist, and a few artists still take turns.
            val group = apart(SPACING, ListeningRecommendation.Reason.ARTIST, ListeningRecommendation.Reason.GENRE)
                .ifEmpty { (SPACING downTo 1).map { apart(it, ListeningRecommendation.Reason.ARTIST) }.firstOrNull { it.isNotEmpty() } ?: groups }
                .maxBy { group -> group.first().let { it.affinity / (1 + it.traits.sumOf { trait -> uses[trait] ?: 0 }) } }
            val next = group.removeFirst()
            if (group.isEmpty()) groups.removeAll { it === group }
            if (!songs.add(next.song)) continue
            picked += next
            for (trait in next.traits) uses[trait] = (uses[trait] ?: 0) + 1
        }
    }
    return picked.map { it.recommendation }
}
