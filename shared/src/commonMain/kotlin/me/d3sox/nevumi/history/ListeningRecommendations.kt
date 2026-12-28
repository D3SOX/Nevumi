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
/** [traits] are what makes the song similar to others in the list: its artists and, when it is there for its genre, that genre. */
private class Candidate(val recommendation: ListeningRecommendation, val traits: Set<Trait>, val affinity: Double, val plays: Int, val shuffle: Int)

fun listeningRecommendations(listens: List<Listen>, tracks: List<Track>, limit: Int = 20,
    now: Long = Clock.System.now().toEpochMilliseconds(), splitting: ArtistSplitting = ArtistSplitting()): List<ListeningRecommendation> {
    require(limit > 0) { "Recommendation limit must be positive" }
    val artists = linkedMapOf<String, Preference>()
    val genres = linkedMapOf<String, Preference>()
    val qualified = listens.filter { it.qualified && it.startedAt <= now }
    // Years of listens repeat the same songs, so each song's tags are only split once.
    for ((metadata, weight) in qualified.groupingBy { it.metadata }.fold(0.0) { sum, listen -> sum + 0.5.pow((now - listen.startedAt) / DAY_MS / HALF_LIFE_DAYS) }) {
        for (artist in splitting.names(metadata)) artists.getOrPut(artist.lowercase()) { Preference(artist) }.weight += weight
        for (genre in joinSplitGenres(metadata.genres).map(String::trim).filter(String::isNotEmpty).distinctBy { it.lowercase() })
            genres.getOrPut(genre.lowercase()) { Preference(genre) }.weight += weight
    }
    val statistics = listeningStatistics(qualified)
    val recently = now - 7 * DAY_MS
    val (unheard, heard) = tracks.filter { it.sources.any { source -> source.available } }.mapNotNull { track ->
        val previous = statistics[track.id]
        if (previous != null && previous.lastPlayedAt >= recently) return@mapNotNull null
        val names = splitting.names(track.metadata)
        val artist = names.mapNotNull { artists[it.lowercase()] }.maxByOrNull { it.weight }
        val matchingGenres = joinSplitGenres(track.metadata.genres).map(String::trim).distinctBy { it.lowercase() }.mapNotNull { genres[it.lowercase()] }
        val recommendation = artist?.let { ListeningRecommendation(track, ListeningRecommendation.Reason.ARTIST, it.name) }
            ?: matchingGenres.maxByOrNull { it.weight }?.let { ListeningRecommendation(track, ListeningRecommendation.Reason.GENRE, it.name) }
            ?: return@mapNotNull null
        // The root keeps an artist played ten times as much as others from taking ten times as many places.
        val affinity = sqrt(artist?.weight ?: 0.0) * 3 + sqrt(matchingGenres.sumOf { it.weight })
        val traits = (names.map { Trait(ListeningRecommendation.Reason.ARTIST, it.lowercase()) } + Trait(recommendation.reason, recommendation.name.lowercase())).toSet()
        // Songs that fit equally well take turns from day to day, but keep their order within one.
        Candidate(recommendation, traits, affinity, previous?.playCount ?: 0, Random(track.id.hashCode() * 31 + (now / DAY_MS).toInt()).nextInt())
    }.partition { it.plays == 0 }
    val keys = SongKeys()
    fun song(metadata: TrackMetadata) = keys.of(splitting.names(metadata).firstOrNull().orEmpty(), metadata.title)
    // Other copies of a song, such as on another album, are the same song to the listener.
    val songs = qualified.filter { it.startedAt >= recently }.map { it.metadata }.distinct().mapTo(HashSet(), ::song)
    return pickVaried(listOf(unheard, heard), limit) { songs.add(song(it.track.metadata)) }
}

/** Picks the best of [tiers], the first one first, ranking a song lower the more of its [Candidate.traits] were picked before. */
private fun pickVaried(tiers: List<List<Candidate>>, limit: Int, accept: (ListeningRecommendation) -> Boolean): List<ListeningRecommendation> {
    val picked = mutableListOf<Candidate>()
    val uses = HashMap<Trait, Int>()
    for (tier in tiers) {
        // Songs with the same traits are ranked lower together, so only the best of each group has to be compared.
        val groups = tier.sortedWith(compareByDescending<Candidate> { it.affinity }.thenBy { it.plays }.thenBy { it.shuffle })
            .groupBy { it.traits }.values.mapTo(mutableListOf()) { ArrayDeque(it) }
        while (picked.size < limit && groups.isNotEmpty()) {
            val previous = picked.takeLast(SPACING).flatMapTo(HashSet()) { it.traits }
            val group = groups.filter { group -> group.first().traits.none { it in previous } }.ifEmpty { groups }
                .maxBy { group -> group.first().let { it.affinity / (1 + it.traits.sumOf { trait -> uses[trait] ?: 0 }) } }
            val next = group.removeFirst()
            if (group.isEmpty()) groups.removeAll { it === group }
            if (!accept(next.recommendation)) continue
            picked += next
            for (trait in next.traits) uses[trait] = (uses[trait] ?: 0) + 1
        }
    }
    return picked.map { it.recommendation }
}
