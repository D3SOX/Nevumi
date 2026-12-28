package me.d3sox.nevumi.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.d3sox.nevumi.artwork.ArtworkLibrary
import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.library.TrackMetadata
import me.d3sox.nevumi.library.TrackSource
import me.d3sox.nevumi.library.inLibrary

/** A song to stream from outside the library, such as from YouTube or SoundCloud. */
internal class StreamedSong(val metadata: TrackMetadata, val source: TrackSource, val artworkUrl: String?)

/**
 * Turns streamed songs into tracks the queue can hold, and saves their covers. [loadArtwork] fetches a cover from where the
 * songs come from.
 */
internal class StreamedSongs(private val context: ControllerContext, private val library: MusicLibrary, private val artwork: ArtworkLibrary?,
    private val loadArtwork: suspend (url: String) -> ByteArray) {
    // Songs reach the queue by ID, and a finished download removes one, so the two take turns.
    private val handover = Mutex()

    /**
     * Passes the song streaming [sourceId] to [link], which merges it into its saved copy [trackId]. A song streamed before its
     * download is a separate song, which the queue and Now Playing still hold, so linking moves those references to the saved one.
     */
    suspend fun linkTo(trackId: String, sourceId: String, link: suspend (streamedId: String) -> Unit) = handover.withLock {
        library.trackForSource(sourceId)?.takeIf { it.id != trackId && !it.inLibrary }?.let { link(it.id) }
    }

    /** The library songs that stream [songs], kept out of the library views; the same source always maps to the same song. */
    suspend fun import(songs: List<StreamedSong>): List<String> {
        val ids = songs.map { song ->
            // A song played before keeps its tags, which may be richer, such as after linking it to a local copy.
            (library.trackForSource(song.source.id) ?: library.importTrack(song.metadata, song.source)).id
        }
        // The queue looks songs up in the app state, which the library's own update reaches only a moment later.
        context.operations.withLock {
            val all = library.tracks()
            context.update { it.copy(tracks = all) }
        }
        return ids
    }

    /**
     * Saves the covers of songs that have none yet; songs of one album share a cover, which is fetched once. The songs show their
     * covers as loading from before [publish] puts them on screen, such as in the queue, until each download ends. [first]'s
     * cover is saved before [publish] runs. [publish] gets the songs' current IDs, as a download that finished meanwhile
     * replaced its song's.
     */
    suspend fun saveArtwork(songs: List<StreamedSong>, ids: List<String>, first: String? = null, publish: suspend (ids: List<String>) -> Unit) {
        suspend fun publishCurrent() = handover.withLock {
            publish(songs.zip(ids) { song, id -> library.trackForSource(song.source.id)?.id ?: id })
        }
        if (artwork == null) return publishCurrent()
        // Covers another action already downloads stay with it, so neither clears the other's loading state.
        val owned = linkedMapOf<String, StreamedSong>()
        context.update { state ->
            owned.clear()
            songs.zip(ids).forEach { (song, id) ->
                if (song.artworkUrl != null && state.artwork[id] == null && id !in state.downloadingArtwork) owned[id] = song
            }
            state.copy(downloadingArtwork = state.downloadingArtwork + owned.keys)
        }
        val fetched = mutableMapOf<String, ByteArray?>()
        suspend fun save(id: String) {
            val song = owned[id] ?: return
            val saved = saveCover(artwork, song, id) { url -> fetched.getOrPut(url) { cover(url) } }
            owned.remove(id)
            // The cover and the end of its download land together, so the song never shows as missing one in between.
            context.update { state -> state.copy(downloadingArtwork = state.downloadingArtwork - id,
                artwork = saved?.let { state.artwork + it } ?: state.artwork) }
        }
        try {
            first?.let { save(it) }
            publishCurrent()
            owned.keys.toList().forEach { save(it) }
        } finally {
            context.update { it.copy(downloadingArtwork = it.downloadingArtwork - owned.keys) }
        }
    }

    private suspend fun cover(url: String): ByteArray? = try { loadArtwork(url) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }

    /** The ID [song] has now and where its cover was saved, or null without one; the song then plays without a cover. */
    private suspend fun saveCover(artwork: ArtworkLibrary, song: StreamedSong, id: String, load: suspend (url: String) -> ByteArray?): Pair<String, String>? = try {
        song.artworkUrl?.let { load(it) }?.let { bytes -> handover.withLock {
            // A download that finished meanwhile replaced the song, whose own cover stays when it has one.
            val current = library.trackForSource(song.source.id)?.id ?: id
            if (current == id || artwork.path(current) == null) artwork.save(current, bytes)
            artwork.path(current)?.let { current to it }
        } }
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { null }
}
