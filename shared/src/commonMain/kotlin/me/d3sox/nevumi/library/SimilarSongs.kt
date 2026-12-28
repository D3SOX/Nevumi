package me.d3sox.nevumi.library

import me.d3sox.nevumi.history.Listen
import me.d3sox.nevumi.playback.SoundProfile
import me.d3sox.nevumi.playback.SoundSpace
import me.d3sox.nevumi.playback.heardAs
import me.d3sox.nevumi.playlists.Playlist
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.random.Random

/** Who made songs, in a form in which different spellings are equal. */
internal class SongCredits(splitting: ArtistSplitting) {
    // Whether "A & B" are one act or two matters for a library's artist list, but not for finding what goes together.
    private val splitting = splitting.copy(separators = splitting.separators + listOf("&", "/", "，", "x", "vs.", "vs"), exceptions = emptyList())
    // Folding and splitting names is slow on phones, and most names occur many times.
    private val foldedTexts = HashMap<String, String>()

    fun fold(text: String) = foldedTexts.getOrPut(text) { folded(text) }

    /** A name made of symbols, such as "!!!", keeps them. */
    fun name(text: String) = fold(text).ifEmpty { text.trim().lowercase() }

    /** The artists [metadata] credits, the main one first; "X" is a name when nothing else is there. */
    fun names(metadata: TrackMetadata) = splitting.names(metadata).ifEmpty { listOf(metadata.artist) }.map(::name).filter { it.isNotEmpty() }

    /** Whether [artist], which may name several, holds one of the artists [metadata] credits. A song without an artist fits any. */
    fun match(metadata: TrackMetadata, artist: String): Boolean {
        val credited = names(metadata)
        return credited.isEmpty() || names(TrackMetadata("", artist)).any { it in credited }
    }
}

private fun folded(text: String) = foldedText(text).replace(" ", "")

private const val VERSIONS = "remix(?:ed)?|mix(?:ed)?|edit|version|extended|remaster(?:ed)?|live|instrumental|acoustic|vip|bootleg|rework|flip|refix|original|sped up|slowed(?: down)?|ver\\."
private const val NOTES = "dub|vocal|club|radio|mono|stereo|demo|explicit|clean|dirty|bonus|deluxe|anniversary|re-?recorded|cover|session|mashup|unplugged|" +
    "a ?cappella|karaoke|official|video|audio|lyrics?|visuali[sz]er|hd|hq|prod|produced|feat|ft|featuring"
/** Brackets that tell versions apart or name who else took part. Others belong to the title, as in "Song (Part 2)" or "Song (Reprise)". */
private val bracketed = Regex("""\s*[(\[](?![^)\]]*\b(?:part|pt|vol|volume)\b)(?:with\s[^)\]]*|[^)\]]*\b(?:$VERSIONS|$NOTES)(?![\p{L}\p{N}])[^)\]]*)[)\]]""",
    RegexOption.IGNORE_CASE)
private val featuring = Regex("""\s+(?:feat\.?|ft\.?|featuring)\s(?:(?!\s-\s).)*$""", RegexOption.IGNORE_CASE)
/** What follows a title without brackets, as in "Song Extended Mix". */
private val unbracketed = Regex("""\s+(?:(?:extended|original|radio|club)\s+(?:mix|edit|version)|extended)\s*$""", RegexOption.IGNORE_CASE)
/** What follows a title after a dash, as in "Song - 2011 Remaster" or "Song - Someone Remix". */
private val dashed = Regex("""\s+-\s+(?:(?:(?!\s-\s).)*\b)?(?:$VERSIONS)(?:\s+\d{4})?\s*$|\s+-\s+live\b.*$""", RegexOption.IGNORE_CASE)
private val remixer = Regex("""[(\[]([^)\]]+?)(?:'s|’s)?\s+(?:remix|edit|bootleg|vip|flip|rework|refix)\b[^)\]]*[)\]]""", RegexOption.IGNORE_CASE)
private val remixes = listOf("remix", "edit", "bootleg", "vip", "flip", "rework", "refix")
/** What stands for an artist in tags without being one, and what precedes "Mix" or "Edit" without naming who made it. */
private val nobody = setOf("", "-", "?", "variousartists", "various", "va", "unknown", "unknownartist", "compilation", "original", "originalmix", "extended", "radio", "club", "vip", "dub", "clean", "dirty")
private val vagueGenres = setOf("", "other", "unknown", "misc", "miscellaneous", "genre")

/** The song a recording is a version of, so that remixes, edits and remasters of one song count as one. */
internal fun workTitle(title: String): String = folded(plainTitle(title)).ifEmpty { folded(title).ifEmpty { title.lowercase() } }

private fun plainTitle(title: String) = title.replace(bracketed, "").replace(unbracketed, "").replace(dashed, "").replace(featuring, "").replace(unbracketed, "")

/**
 * Finds the songs of a library that go with one another. The strongest evidence is the listener's own: songs played together or kept in the same
 * playlists. Shared artists follow, and genres and sound fill in where nothing else is known; [sounds] go by [heardAs]. Everything stays on
 * this device.
 */
internal class SimilarSongs(private val tracks: List<Track>, playlists: List<Playlist>, sounds: Map<String, SoundProfile>,
    splitting: ArtistSplitting) {
    private val indices = HashMap<String, Int>(tracks.size * 2).also { for (index in tracks.indices) it[tracks[index].id] = index }
    private val names = SongNames(tracks, splitting)
    private val artists = names.artists
    private val genres = names.genres
    /** Rare genres say more than common ones, such as "Electronic". */
    private val rarity = genres.flatten().groupingBy { it }.eachCount().mapValues { ln(1 + tracks.size.toDouble() / it.value) }
    private val lists = playlists.filter { it.rule == null }.map { playlist -> playlist.trackIds.mapNotNull(indices::get).distinct() }.filter { it.size > 1 }
    /** In how many playlists each song is. */
    private val listed = IntArray(tracks.size).also { for (list in lists) for (index in list) it[index]++ }
    private val space = SoundSpace(buildMap { for (track in tracks) track.sources.firstNotNullOfOrNull { sounds[it.heardAs] }?.let { put(track.id, it) } })

    /** What [listens] tell about which songs go together; apart from the rest, as it changes with every song that plays. */
    fun playedTogether(listens: List<Listen>) = PlayedTogether(listens, indices)

    /**
     * [seedId] followed by up to [limit] - 1 songs like it, or nothing when no song is known to be. [random] varies songs that fit about equally
     * well, so the same one gives the same list.
     */
    fun radio(seedId: String, together: PlayedTogether, limit: Int, random: Random): List<Track> {
        val seed = indices[seedId] ?: return emptyList()
        val scores = scores(seed, together)
        // What the best songs for a list have, in which the seed's artist may only take a part.
        val (own, others) = tracks.indices.filter { scores[it] > 0 }.sortedByDescending { scores[it] }.partition { index -> artists[index].any { it in artists[seed] } }
        val best = (own.take(OWN) + others.take(BEST - OWN)).map { scores[it] }.average()
        // A list ends where little speaks for more songs, instead of being filled with any.
        val least = maxOf(LEAST, best * LEAST_SHARE)
        val longest = if (tracks[seed].metadata.durationMs > LONGEST_MS) Long.MAX_VALUE else LONGEST_MS
        val fitting = tracks.indices.filter { index ->
            val track = tracks[index]
            index != seed && scores[index] >= least && track.inLibrary && !track.isPodcastEpisode && track.sources.any { it.available } &&
                (track.metadata.durationMs <= 0 || track.metadata.durationMs in SHORTEST_MS..longest)
        }.map { it to scores[it] * (1 + random.nextDouble(-VARIATION, VARIATION)) }.sortedByDescending { it.second }.map { it.first }
        return if (fitting.isEmpty()) emptyList() else arrange(seed, fitting, limit) { scores[it] >= best * CLEAR_SHARE }.map(tracks::get)
    }

    private fun scores(seed: Int, together: PlayedTogether): DoubleArray {
        val total = DoubleArray(tracks.size)
        // Measured against the best matches, or against what counts as [strong], so that signals compare but weak ones stay weak.
        fun add(weight: Double, evidence: DoubleArray, strong: Double = 0.0, most: Double = 1.0) {
            evidence[seed] = 0.0
            val best = maxOf(evidence.sortedArrayDescending().take(BEST).average(), strong)
            if (best > 0) for (index in total.indices) total[index] += weight * minOf(evidence[index] / best, most)
        }
        add(1.5, sharedPlaylists(seed), strong = 0.2, most = 2.0)
        // What was played around a song once may be chance. How strong the matches are cannot be told from the numbers, which are smaller the more
        // often the song was played, since they are shares.
        val plays = together.plays(seed)
        if (plays > 0) add(plays / (plays + 1.0), together.with(seed), most = 2.0)
        add(0.5, sharedArtists(seed), strong = 1.0)
        add(0.3, sharedGenres(seed), strong = 0.5)
        add(0.3, similarSound(seed), strong = 1.0)
        val year = tracks[seed].metadata.year
        if (year > 0) for (index in total.indices) {
            val other = tracks[index].metadata.year
            total[index] *= if (other > 0) 0.9 + 0.1 * (1 - abs(year - other) / 15.0).coerceAtLeast(0.0) else 0.95
        }
        return total
    }

    /**
     * Songs in a short playlist belong together more closely than those in a collection of everything, and a song that is in many playlists says
     * less about each.
     */
    private fun sharedPlaylists(seed: Int) = DoubleArray(tracks.size).also { shared ->
        for (list in lists) if (seed in list) for (index in list) shared[index] += 1 / sqrt(list.size.toDouble())
        for (index in shared.indices) if (shared[index] > 0) shared[index] /= (1.0 + listed[index]).pow(LISTED_DAMPING)
    }

    private fun sharedArtists(seed: Int) = DoubleArray(tracks.size) { index ->
        when {
            artists[index].isEmpty() || artists[seed].isEmpty() -> 0.0
            artists[index].first() == artists[seed].first() -> 1.0
            artists[index].any { it in artists[seed] } -> 0.8
            else -> 0.0
        }
    }

    private fun sharedGenres(seed: Int): DoubleArray {
        val shared = DoubleArray(tracks.size)
        if (genres[seed].isEmpty()) return shared
        for (index in tracks.indices) {
            val common = genres[index].sumOf { if (it in genres[seed]) rarity.getValue(it) else 0.0 }
            if (common > 0) shared[index] = common / (genres[index] + genres[seed]).sumOf(rarity::getValue)
        }
        return shared
    }

    private fun similarSound(seed: Int) = DoubleArray(tracks.size).also { similar ->
        // An artist's songs mostly sound alike, and are found as the artist's. Where there are hundreds, they would leave no room for others.
        val closest = space.closest(tracks[seed].id, (space.size / 10).coerceIn(10, 300)) { id -> artists[indices.getValue(id)].none { it in artists[seed] } }
        for ((place, id) in closest.withIndex()) similar[indices.getValue(id)] = 1 - place.toDouble() / closest.size
    }

    /**
     * Puts [fitting] songs, the best first, in an order that keeps moving: an artist returns only after others, and neither one artist nor album
     * takes over. A song comes in one version. When too few songs are left, artists may return sooner and more often, first of all the one the
     * radio starts from.
     */
    private fun arrange(seed: Int, fitting: List<Int>, limit: Int, clear: (Int) -> Boolean): List<Int> {
        val arrangement = Arrangement(seed, fitting, names)
        val enough = minOf(limit, ENOUGH)
        arrangement.fill(enough, perArtist = 2, bySeed = OWN)
        arrangement.fill(enough, perArtist = 4, bySeed = OWN)
        arrangement.fill(enough, perArtist = 4, bySeed = 8)
        for (spacing in listOf(1, 0)) arrangement.fill(minOf(limit, SHORT), perArtist = limit, bySeed = limit, perAlbum = limit, spacing = spacing)
        // Only songs that clearly fit make the list longer than that.
        arrangement.left.retainAll(clear)
        arrangement.fill(limit, perArtist = 4, bySeed = OWN)
        return arrangement.order
    }

    private companion object {
        const val SHORTEST_MS = 45_000L
        /** Longer files are mixes or whole shows, which only go with others of their kind. */
        const val LONGEST_MS = 15 * 60_000L
        const val BEST = 20
        /** How many songs by the seed's artist a list should have. */
        const val OWN = 5
        /** The least evidence for a song, and the least share of what the best songs have; more after [ENOUGH] songs. */
        const val LEAST = 0.12
        const val LEAST_SHARE = 0.35
        const val CLEAR_SHARE = 0.6
        const val VARIATION = 0.02
        const val LISTED_DAMPING = 0.25
        /** A list shorter than this rather repeats artists. */
        const val SHORT = 15
        /** A list longer than this gets only songs that clearly fit. */
        const val ENOUGH = 25
    }
}

/** The names in the tags of [tracks], in a form in which different spellings are equal. */
private class SongNames(private val tracks: List<Track>, splitting: ArtistSplitting) {
    private val credits = SongCredits(splitting)
    private val credited = tracks.map { track -> names(track.metadata) }
    private val known = credited.flatten().toSet()
    // A title may also name who remixed it, but "(Speed Garage Edit)" names no one, so only artists that other songs credit count.
    val artists = tracks.mapIndexed { index, track ->
        val title = track.metadata.title
        if (remixes.none { title.contains(it, ignoreCase = true) }) credited[index]
        else (credited[index] + remixer.findAll(title).map { credits.name(it.groupValues[1]) }.filter(known::contains)).distinct()
    }
    val genres = tracks.map { track ->
        // Stores and servers write one genre in many ways, such as "UKG", "UK Garage" and "UKGarage", and join several with commas or slashes.
        track.metadata.genres.flatMap { it.split('/', ',', ';', '(', ')') }.map(credits::fold).filter { it !in vagueGenres }.mapTo(mutableSetOf()) { if (it == "ukg") "ukgarage" else it }
    }

    private fun names(metadata: TrackMetadata) = credits.names(metadata).filter { it !in nobody }

    fun album(index: Int) = tracks[index].metadata.album.takeIf { it.isNotBlank() }?.let { folded(it) + "\u0000" + artists[index].firstOrNull().orEmpty() }

    /** The same for all versions of a song by the same artist. */
    fun version(index: Int): String {
        val title = plainTitle(tracks[index].metadata.title).ifBlank { tracks[index].metadata.title }
        // Uploads often put the artist before the title, as in "Artist - Song", and other copies of the song do not.
        val uploaded = names(TrackMetadata("", title.substringBefore(" - ", ""))).any(known::contains)
        return workTitle(if (uploaded) title.substringAfter(" - ") else title) + "\u0000" + artists[index].firstOrNull().orEmpty()
    }
}

/** A list of songs that begins with [seed] and takes the first of those [left] that keep it varied. */
private class Arrangement(seed: Int, fitting: List<Int>, private val names: SongNames) {
    val order = mutableListOf(seed)
    val left = fitting.toMutableList()
    private val ofSeed = names.artists[seed]
    private val versions = mutableSetOf(names.version(seed))
    private val byArtist = HashMap<String, Int>()
    private val byAlbum = HashMap<String, Int>()

    /** Adds songs until there are [enough] or none fits, with at least [spacing] others between two by the same artist. */
    fun fill(enough: Int, perArtist: Int, bySeed: Int, perAlbum: Int = 2, spacing: Int = 3) {
        while (order.size < enough) {
            val recent = order.takeLast(spacing).flatMap(names.artists::get)
            fun room(artist: String) = artist !in recent && byArtist.getOrElse(artist) { 0 } < if (artist in ofSeed) bySeed else perArtist
            fun onAlbum(song: Int) = names.album(song)?.let(byAlbum::get) ?: 0
            val next = left.firstOrNull { song -> names.artists[song].all(::room) && onAlbum(song) < perAlbum } ?: return
            left -= next
            if (versions.add(names.version(next))) add(next)
        }
    }

    private fun add(song: Int) {
        order += song
        for (artist in names.artists[song]) byArtist[artist] = byArtist.getOrElse(artist) { 0 } + 1
        names.album(song)?.let { byAlbum[it] = byAlbum.getOrElse(it) { 0 } + 1 }
    }
}

/** Which songs were played shortly before or after one another. */
internal class PlayedTogether(listens: List<Listen>, private val indices: Map<String, Int>) {
    /** Song indices in the order they played; [GAP] separates sessions and stands for songs that are gone. */
    private val played: IntArray
    /** Where in [played] each song occurs: the places of song n are at starts[n] until starts[n + 1]. */
    private val starts = IntArray(indices.size + 1)
    private val places: IntArray

    init {
        val order = ArrayList<Int>(listens.size + 16)
        var before: Listen? = null
        for (listen in listens.filter { it.qualified }.sortedBy { it.startedAt }) {
            if (before != null && listen.startedAt - before.startedAt > SESSION_GAP_MS) repeat(REACH) { order += GAP }
            val index = indices[listen.trackId] ?: GAP
            if (index == GAP || order.lastOrNull() != index) order += index
            before = listen
        }
        played = order.toIntArray()
        for (index in played) if (index != GAP) starts[index + 1]++
        for (index in 1 until starts.size) starts[index] += starts[index - 1]
        val next = starts.copyOf()
        places = IntArray(starts.last())
        for (place in played.indices) if (played[place] != GAP) places[next[played[place]]++] = place
    }

    fun plays(song: Int) = starts[song + 1] - starts[song]

    private fun around(song: Int, action: (Int) -> Unit) {
        for (at in starts[song] until starts[song + 1]) {
            val place = places[at]
            for (other in maxOf(0, place - REACH)..minOf(played.size - 1, place + REACH)) if (played[other] != GAP && played[other] != song) action(played[other])
        }
    }

    private fun shares(song: Int): Map<Int, Double> {
        val counts = HashMap<Int, Int>()
        around(song) { counts[it] = (counts[it] ?: 0) + 1 }
        val sum = counts.values.sum().toDouble()
        return counts.mapValues { it.value / sum * it.value / (it.value + CHANCE) }
    }

    /**
     * How often each song was played near [song], and less so, near the songs that were, which reaches songs that are rarely played. Songs that are
     * played all the time are near everything, so their share counts for less. Shuffling a big playlist puts any two of its songs near each other
     * now and then, so what stands out counts more.
     */
    fun with(song: Int): DoubleArray {
        val near = DoubleArray(starts.size - 1)
        val direct = shares(song)
        for ((other, share) in direct) near[other] += share
        for ((other, share) in direct.entries.sortedByDescending { it.value }.take(NEIGHBORS))
            for ((further, part) in shares(other)) near[further] += share * part / 2
        for (index in near.indices) if (near[index] > 0) near[index] =
            (near[index] / (1.0 + 2 * REACH * (starts[index + 1] - starts[index])).pow(FAVORITES_DAMPING)).pow(CLEARNESS)
        return near
    }

    private companion object {
        const val GAP = -1
        const val REACH = 5
        const val NEIGHBORS = 100
        const val FAVORITES_DAMPING = 0.35
        const val CLEARNESS = 1.5
        /** Songs that were near each other this often may as well have been so by chance. */
        const val CHANCE = 1.0
        const val SESSION_GAP_MS = 30 * 60_000L
    }
}
