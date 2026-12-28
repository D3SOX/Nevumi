package me.d3sox.nevumi.app

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import me.d3sox.nevumi.library.ArtistSplitting
import me.d3sox.nevumi.library.PlayedTogether
import me.d3sox.nevumi.library.SimilarSongs
import me.d3sox.nevumi.library.SongCredits
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.library.TrackMetadata
import me.d3sox.nevumi.library.artistSplitting
import me.d3sox.nevumi.library.foldedText
import me.d3sox.nevumi.library.inLibrary
import me.d3sox.nevumi.library.workTitle
import me.d3sox.nevumi.library.youTubeVideoId
import me.d3sox.nevumi.navidrome.ServerDiscovery
import me.d3sox.nevumi.playback.SongSounds
import me.d3sox.nevumi.youtube.YouTubeTrack
import me.d3sox.nevumi.youtube.suggestedTags
import kotlin.random.Random

/** The most songs in a radio, with the one it starts from. */
private const val RADIO_SONGS = 50
/** What the source ID of a song streamed from YouTube starts with, before its video ID. */
internal const val YOUTUBE_SOURCE = "youtube:"

/**
 * A list of songs similar to [seed], which it begins with. [songs] are the IDs of tracks or of their sources, null before the first are found
 * and empty when there are none; [loading] tells that others will replace them. A streamed song goes by its source, as downloading it from the
 * radio replaces its track. [youTube] tells whether YouTube Music was asked for songs too, and [youTubeSilent] that it gave none.
 */
data class SongRadio(val seed: TrackMetadata?, val youTube: Boolean, val songs: List<String>? = null, val loading: Boolean = true,
    val youTubeSilent: Boolean = false) {
    /** Whether opening the radio again would find nothing new. */
    internal val done: Boolean get() = !songs.isNullOrEmpty() && !youTubeSilent

    fun tracks(library: List<Track>): List<Track> = songs?.let { find(it, library) }.orEmpty()

    internal companion object {
        /** The tracks that [ids] name by their own ID or a source's, in that order. */
        fun find(ids: List<String>, library: List<Track>): List<Track> {
            val wanted = ids.toSet()
            val found = HashMap<String, Track>()
            for (track in library) {
                if (track.id in wanted) found[track.id] = track
                for (source in track.sources) if (source.id in wanted) found[source.id] = track
            }
            return ids.mapNotNull(found::get).distinctBy { it.id }
        }
    }
}

/**
 * Makes radios of songs that go with a song, to browse before any of them plays. They come from the library itself, through [SimilarSongs], and
 * with the listener's consent from YouTube Music too.
 */
class SongRadioController internal constructor(private val context: ControllerContext, private val youTube: YouTubeController,
    private val discovery: ServerDiscovery?, private val sounds: SongSounds?) {
    private val opening = Mutex()
    private val learning = Mutex()
    private val library = Kept<SimilarSongs>()
    private val together = Kept<PlayedTogether>()
    private val mutableRadios = MutableStateFlow(emptyMap<String, SongRadio>())
    /** The song radios opened since the app started, by the song they start from. They keep their songs, so one can be left and opened again. */
    val radios: StateFlow<Map<String, SongRadio>> = mutableRadios.asStateFlow()

    /** Finds the songs of the radio that starts from [seedId], a track's ID or the ID of one of its sources, and puts it in [radios]. */
    fun open(seedId: String): Job = context.scope.launch {
        // Right after the app starts, neither the settings nor the songs are loaded yet.
        val app = context.state.first { it.started }
        val seed = SongRadio.find(listOf(seedId), app.tracks).singleOrNull()
        // One at a time, so that after the setting changed, the last one to get here goes by the new one.
        val opened = opening.withLock {
            val asksYouTube = context.state.value.asksYouTube(seedId)
            // Asking YouTube or no longer doing so changes what a radio finds, and one that found nothing is tried again.
            val before = mutableRadios.value[seedId]
            if (before?.youTube == asksYouTube && (before.loading || before.done)) return@launch
            SongRadio(seed?.metadata, asksYouTube, before?.songs?.ifEmpty { null }).also { opened -> mutableRadios.update { it + (seedId to opened) } }
        }
        fun publish(radio: SongRadio) = mutableRadios.update { if (it[seedId] === opened) it + (seedId to radio.copy(loading = false)) else it }
        try { find(opened, seedId, seed, ::publish) }
        catch (error: Exception) {
            publish(opened.copy(songs = opened.songs.orEmpty()))
            rethrowCancellation(error)
        }
    }

    private suspend fun find(opened: SongRadio, seedId: String, seed: Track?, publish: (SongRadio) -> Unit) = coroutineScope {
        val videos = async {
            if (!opened.youTube) emptyList() else withTimeoutOrNull(PATIENCE_MS) { whileYouTubeMayBeAsked(seedId) {
                youTube.radio(seed?.metadata, seed?.youTubeVideoId ?: seedId.removePrefix(YOUTUBE_SOURCE).takeIf { it != seedId })
            } }.orEmpty()
        }
        val own = seed?.let { fromLibrary(it) }.orEmpty()
        val found = videos.await()
        if (found.isEmpty() || whileYouTubeMayBeAsked(seedId) { mix(opened, seed, own, found, publish) } == null)
            publish(opened.copy(songs = own.map { it.radioId }, youTubeSilent = opened.youTube))
    }

    private fun AppState.asksYouTube(seedId: String) = preferences.youTube &&
        (preferences.youTubeRadio || streamsFromYouTube(seedId, SongRadio.find(listOf(seedId), tracks).singleOrNull()))

    /**
     * What [ask] gives, or null when the listener turns YouTube off for radios meanwhile, which stops it. Saving the streamed song that the radio
     * starts from does not, so the covers of the songs it already shows still load.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun <T : Any> whileYouTubeMayBeAsked(seedId: String, ask: suspend () -> T): T? =
        context.state.distinctUntilChangedBy { it.preferences.youTube to it.preferences.youTubeRadio }
            .mapLatest { state -> if (state.asksYouTube(seedId)) ask() else null }.first()

    /** Downloading a streamed song replaces its track, but keeps its source. */
    private val Track.radioId get() = if (inLibrary) id else sources.firstOrNull()?.id ?: id

    /** Songs from the library that go with [seed], after it, or nothing when none are known to. */
    private suspend fun fromLibrary(seed: Track): List<Track> {
        // The song itself may not have been listened to yet, which takes a moment.
        if (sounds?.profiles().orEmpty().isNotEmpty()) seed.sources.firstOrNull { it.available && !it.kind.streams }
            ?.let { withTimeoutOrNull(SEED_PATIENCE_MS) { sounds?.prepare(it, seed.metadata.durationMs) } }
        val app = context.state.value
        // The same list all day, so that a radio opened again after a restart is still the one that was played.
        val day = kotlin.time.Clock.System.now().toEpochMilliseconds() / 86_400_000
        val radio = learning.withLock {
            // Reading a large library takes a moment, so what was learned is kept until something in it changes.
            val library = library.of(app.tracks, app.playlists, sounds?.profiles().orEmpty(), app.preferences.artistSplitting()) {
                SimilarSongs(app.tracks, app.playlists, sounds?.profiles().orEmpty(), app.preferences.artistSplitting())
            }
            val together = together.of(library, app.listens) { library.playedTogether(app.listens) }
            library.radio(seed.id, together, RADIO_SONGS, Random(seed.id.hashCode() xor day.toInt()))
        }
        if (radio.size >= SHORT_RADIO) return radio
        val works = radio.ifEmpty { listOf(seed) }.toMutableList()
        for (song in fromServer(seed, app.tracks)) if (works.none { it.id == song.id || workTitle(it.metadata.title) == workTitle(song.metadata.title) &&
            it.metadata.artist.equals(song.metadata.artist, ignoreCase = true) }) works += song
        return if (works.size > 1) works.take(RADIO_SONGS) else emptyList()
    }

    /** What the music server suggests for [seed], for libraries that say little about their songs themselves. */
    private suspend fun fromServer(seed: Track, tracks: List<Track>): List<Track> {
        val serverId = discovery?.serverId() ?: return emptyList()
        val songId = seed.sources.firstNotNullOfOrNull { it.serverSongId(serverId) } ?: return emptyList()
        val suggested = withTimeoutOrNull(PATIENCE_MS) { discovery.similarToSong(songId) }.orEmpty().ifEmpty { return emptyList() }
        val onServer = librarySongs(tracks, serverId)
        return suggested.mapNotNull { onServer[it.id] }
    }

    /**
     * Hands [publish] a radio that alternates between the library's [own] songs and those of YouTube Music's radio, [videos]. The library's own
     * copy plays where it has one, and a song that both found comes once.
     */
    private suspend fun mix(opened: SongRadio, seed: Track?, own: List<Track>, videos: List<YouTubeTrack>, publish: (SongRadio) -> Unit) {
        val credits = SongCredits(context.state.value.preferences.artistSplitting())
        val owned = ownedCopies(videos, credits)
        fun id(video: YouTubeTrack) = owned[video] ?: (YOUTUBE_SOURCE + video.videoId)
        fun key(title: String, artist: String) = workTitle(title) to credits.names(TrackMetadata(title, artist)).firstOrNull()
        // YouTube Music may begin with another edition of the song than the one the radio was opened from.
        val first = seed?.radioId ?: id(videos.first())
        val (title, artist) = videos.first().suggestedTags()
        val known = seed?.metadata ?: TrackMetadata(title, artist)
        val shown = mutableSetOf(key(known.title, known.artist), key(title, artist))
        val local = ArrayDeque(own.filter { it.id != seed?.id }.map { it.id to key(it.metadata.title, it.metadata.artist) })
        val streamed = ArrayDeque(videos.drop(1).map { video -> id(video) to video.suggestedTags().let { key(it.first, it.second) } })
        val songs = mutableListOf(first)
        while (songs.size < RADIO_SONGS && (local.isNotEmpty() || streamed.isNotEmpty())) {
            val turn = if (songs.size % 2 == 1) local.ifEmpty { streamed } else streamed.ifEmpty { local }
            val (song, work) = turn.removeFirst()
            if (song !in songs && shown.add(work)) songs += song
        }
        val used = songs.toSet()
        youTube.stream(videos.filter { it !in owned && YOUTUBE_SOURCE + it.videoId in used }) { publish(opened.copy(seed = known, songs = songs)) }
    }

    /** The library's own copy of each of [videos] it has, which plays instead of the stream. */
    private fun ownedCopies(videos: List<YouTubeTrack>, credits: SongCredits): Map<YouTubeTrack, String> {
        val titles = videos.mapTo(HashSet()) { foldedText(it.suggestedTags().first) }
        val library = context.state.value.tracks.filter { track -> track.inLibrary && track.sources.any { it.available } }
            .groupBy { foldedText(it.metadata.title) }.filterKeys { it.isNotEmpty() && it in titles }
        return buildMap {
            for (video in videos) {
                val (title, artist) = video.suggestedTags()
                library[foldedText(title)]?.firstOrNull { credits.match(it.metadata, artist) }?.let { put(video, it.id) }
            }
        }
    }

    companion object {
        /** YouTube already knows a song that streams from it, and the library can tell little about one, so its radio asks YouTube without the setting. */
        internal fun streamsFromYouTube(seedId: String, seed: Track?) = if (seed == null) seedId.startsWith(YOUTUBE_SOURCE) else !seed.inLibrary && seed.youTubeVideoId != null
        /** A shorter radio is filled up with the music server's suggestions. */
        private const val SHORT_RADIO = 25
        /** How long the page may wait for a server or YouTube. */
        private const val PATIENCE_MS = 4_000L
        private const val SEED_PATIENCE_MS = 2_000L
    }
}

/** The last thing made, for as long as it would be made from the same. */
private class Kept<T : Any> {
    private var from = emptyList<Any>()
    private var made: T? = null

    suspend fun of(vararg from: Any, make: suspend () -> T): T {
        // Comparing whole libraries would take long, and lists that did not change stay the same object.
        val same = this.from.size == from.size && from.indices.all { this.from[it] === from[it] || from[it] is ArtistSplitting && this.from[it] == from[it] }
        return made?.takeIf { same } ?: make().also { made = it; this.from = from.asList() }
    }
}
