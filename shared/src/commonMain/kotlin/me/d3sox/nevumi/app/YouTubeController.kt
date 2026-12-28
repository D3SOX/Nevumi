package me.d3sox.nevumi.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path.Companion.toPath
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import me.d3sox.nevumi.artwork.ArtworkLibrary
import me.d3sox.nevumi.library.LocalFolderRules
import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.library.TrackMetadata
import me.d3sox.nevumi.library.TrackSource
import me.d3sox.nevumi.library.artistSplitting
import me.d3sox.nevumi.library.creditsAnyOf
import me.d3sox.nevumi.library.foldedText
import me.d3sox.nevumi.library.youTubeVideoId
import me.d3sox.nevumi.playlists.Playlist
import me.d3sox.nevumi.playlists.Playlists
import me.d3sox.nevumi.queue.QueueAction
import me.d3sox.nevumi.queue.QueueOrigin
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.notice_soundcloud_added
import me.d3sox.nevumi.resources.notice_soundcloud_check_tags
import me.d3sox.nevumi.resources.notice_soundcloud_downloading
import me.d3sox.nevumi.resources.notice_soundcloud_failed
import me.d3sox.nevumi.resources.notice_soundcloud_saved_outside
import me.d3sox.nevumi.resources.notice_youtube_downloading_songs
import me.d3sox.nevumi.resources.notice_youtube_playlist_removed
import me.d3sox.nevumi.resources.notice_youtube_playlist_saved
import me.d3sox.nevumi.soundcloud.ScGateTagChoice
import me.d3sox.nevumi.youtube.*

/** Searches and streams YouTube on this device, and follows its downloads until the songs join the library. */
class YouTubeController internal constructor(private val context: ControllerContext, private val library: MusicLibrary,
    private val libraryController: LibraryController, private val queueController: QueueController, private val artwork: ArtworkLibrary?,
    private val source: YouTubeSource?, private val downloads: YouTubeDownloads?, private val playlists: Playlists?) {
    val youTubeAvailable: Boolean get() = source != null
    val youTubeDeviceDownloads: Boolean get() = downloads?.deviceDownloads == true
    val youTubeServerUploads: Boolean get() = downloads?.serverUploads == true
    private val streamed = StreamedSongs(context, library, artwork) { source().artwork(largeArtwork(it)) }

    init {
        downloads?.let { service -> context.scope.launch {
            var previous: Map<String, YouTubeJobState>? = null
            service.jobs.collect { jobs ->
                if (jobs == null) return@collect
                context.update { it.copy(youTubeJobs = jobs) }
                // Jobs stored before this launch only announce later changes.
                val before = previous
                previous = jobs.associate { it.id to it.state }
                if (before != null) jobs.filter { before[it.id] != it.state }.forEach { job ->
                    val message = when (job.state) {
                        YouTubeJobState.NEEDS_TAGS -> Res.string.notice_soundcloud_check_tags
                        YouTubeJobState.FAILED -> Res.string.notice_soundcloud_failed
                        else -> null
                    }
                    if (message != null) context.mutableNotices.tryEmit(ActionNotice(message, ActionDestination.YOUTUBE_DOWNLOADS, arguments = listOf(job.tags.title),
                        duration = NoticeDuration.UNTIL_DISMISSED))
                }
            }
        } }
        downloads?.let { service -> context.scope.launch {
            service.completed.collect { job ->
                val trackId = job.trackId
                if (trackId != null) streamed.linkTo(trackId, YOUTUBE_SOURCE + job.track.videoId) { libraryController.linkTracks(trackId, it).join() }
                context.mutableNotices.tryEmit(if (trackId != null) ActionNotice(Res.string.notice_soundcloud_added, arguments = listOf(job.tags.title),
                    play = { queueController.playTrack(trackId, listOf(trackId), 0, "YouTube") })
                    else ActionNotice(Res.string.notice_soundcloud_saved_outside, ActionDestination.YOUTUBE_DOWNLOADS, arguments = listOf(job.tags.title),
                        duration = NoticeDuration.LONG))
            }
        } }
    }


    /** Deletes the streamed songs that nothing refers to any more, such as videos of a list that was queued once, with their covers. */
    internal suspend fun removeUnusedTracks() = library.removeUnusedStreamedTracks().forEach { artwork?.remove(it) }

    private fun source() = requireNotNull(source) { "YouTube is unavailable" }
    private fun downloads() = requireNotNull(downloads) { "YouTube downloads are unavailable" }
    private fun playlists() = requireNotNull(playlists) { "Playlists are unavailable" }
    private fun requireEnabled() = check(context.state.value.preferences.youTube) { "Turn on YouTube in Settings first" }

    suspend fun searchYouTube(query: String, kind: YouTubeSearchKind, continuation: YouTubeContinuation? = null): YouTubePage {
        requireEnabled()
        return source().search(query, kind, continuation)
    }

    suspend fun searchYouTubeAll(query: String): List<YouTubeSearchSection> {
        requireEnabled()
        return source().searchAll(query)
    }

    suspend fun youTubeArtwork(url: String): ByteArray = source().artwork(url)

    /** The YouTube Music page of [videoId]'s artist or album, by [kind], or null after showing why it could not be found. */
    suspend fun youTubePage(videoId: String, kind: YouTubeCollectionKind): YouTubeCollection? {
        val name = if (kind == YouTubeCollectionKind.ALBUM) "album" else "artist"
        return try {
            requireEnabled()
            source().page(videoId, kind) ?: throw YouTubeException("YouTube names no $name for this video", retryable = false)
        } catch (error: Exception) {
            rethrowCancellation(error)
            context.update { it.copy(error = error.message ?: "YouTube could not find the $name") }
            null
        }
    }

    suspend fun browseYouTube(link: YouTubeLink): YouTubeBrowsePage {
        requireEnabled()
        return source().browse(link)
    }

    /**
     * YouTube Music's radio for the song [metadata] describes, or for [videoId] when that is known, beginning with the song itself. Empty while
     * YouTube is turned off or out of reach, or when it does not have the song.
     */
    internal suspend fun radio(metadata: TrackMetadata?, videoId: String?): List<YouTubeTrack> {
        val source = source?.takeIf { context.state.value.preferences.youTube } ?: return emptyList()
        return try { (videoId ?: metadata?.let { findSong(source, it) })?.let { source.radio(it) }.orEmpty() }
            catch (error: Exception) { rethrowCancellation(error); emptyList() }
    }

    /** The video ID of a song on YouTube Music. A result that is another song gives none, as its radio would play other music. */
    private suspend fun findSong(source: YouTubeSource, metadata: TrackMetadata): String? {
        val splitting = context.state.value.preferences.artistSplitting()
        val artist = splitting.names(metadata).firstOrNull().orEmpty()
        val title = foldedText(metadata.title)
        return source.search("$artist ${metadata.title}".trim()).results.filterIsInstance<YouTubeTrack>().firstOrNull { result ->
            val found = foldedText(result.title)
            // One of them may name more, such as a featured artist or a remaster.
            title.isNotEmpty() && found.isNotEmpty() && ("$found ".startsWith("$title ") || "$title ".startsWith("$found ")) &&
                splitting.creditsAnyOf(metadata, result.artist)
        }?.videoId
    }

    /** Lets the app show and queue [tracks], which stay out of the library, before [publish] lists them; their covers follow afterwards. */
    internal suspend fun stream(tracks: List<YouTubeTrack>, publish: () -> Unit) = saveArtwork(tracks, libraryTracks(tracks)) { publish() }

    suspend fun browseYouTubeMore(continuation: YouTubeContinuation): YouTubePage {
        requireEnabled()
        return source().browseMore(continuation)
    }

    /**
     * Plays [track] on its own, or with [action] adds it to the queue. Its audio is looked up first, so an unavailable video says why.
     * [page] is the YouTube Music page it was picked on.
     */
    fun playYouTube(track: YouTubeTrack, action: QueueAction? = null, page: YouTubeCollection? = null): kotlinx.coroutines.Job {
        // Numbered when tapped, so the order of the taps decides, not the order the lookups finish in.
        val request = if (action == null) ++context.playRequests else 0
        return context.action(serialized = false) {
            requireEnabled()
            source().audio(track.videoId)
            val imported = libraryTracks(listOf(track))
            saveArtwork(listOf(track), imported, first = imported.single()) { ids ->
                // Looking a video up takes a moment. The queue checks the request when it plays, so anything chosen before then wins.
                if (action == null) queueController.playTrack(ids.single(), ids, 0, "YouTube", origin = origin(page), request = request).join()
                else queueController.enqueue(ids, action, origin(page)).join()
            }
        }
    }

    private fun origin(page: YouTubeCollection?) = QueueOrigin(youTube = page)

    /** Numbers a play choice when it is made, for a play that starts only after its songs load; any later choice wins over it. */
    fun reservePlayRequest(): Long = ++context.playRequests

    /**
     * Plays [tracks], such as an album, starting at [index], or shuffled from any of them. Only the first song's audio is looked up
     * before it plays; the others are looked up when the player reaches them.
     */
    fun playYouTube(tracks: List<YouTubeTrack>, index: Int, name: String, shuffle: Boolean = false,
        request: Long = reservePlayRequest(), page: YouTubeCollection? = null): kotlinx.coroutines.Job {
        return context.action(serialized = false) {
            requireEnabled()
            require(tracks.isNotEmpty()) { "There is nothing to play" }
            val ids = libraryTracks(tracks)
            val start = if (shuffle) queueController.shuffleStart(ids) else index.coerceIn(tracks.indices)
            source().audio(tracks[start].videoId)
            // The other covers follow while the first song plays.
            saveArtwork(tracks, ids, first = ids[start]) { current ->
                queueController.playTrack(current[start], current, start, name, shuffleContext = shuffle, origin = origin(page), request = request).join()
            }
        }
    }

    /** Adds [tracks], such as an album, to the queue with [action]; their audio is looked up when the player reaches them. */
    fun enqueueYouTube(tracks: List<YouTubeTrack>, action: QueueAction, page: YouTubeCollection? = null) = context.action(serialized = false) {
        requireEnabled()
        require(tracks.isNotEmpty()) { "There is nothing to add" }
        saveArtwork(tracks, libraryTracks(tracks)) { ids -> queueController.enqueue(ids, action, origin(page)).join() }
    }

    /** The songs of a page that its play button plays, with the page's name, and the [page] itself. */
    private data class CollectionTracks(val name: String, val tracks: List<YouTubeTrack>, val page: YouTubeBrowsePage)

    /** The songs of [collection]'s page that its play button plays. A list that continues, such as a long playlist, gives up to 1,000 songs. */
    private suspend fun collectionTracks(collection: YouTubeCollection): CollectionTracks {
        val page = source().browse(collection.link)
        val index = page.shelves.indexOfFirst { shelf -> shelf.layout == YouTubeShelfLayout.ROWS && shelf.items.any { it is YouTubeTrack } }
        require(index >= 0) { "There is nothing to play" }
        val items = page.shelves[index].items.toMutableList()
        // Only the last list or grid continues.
        if (index == page.shelves.indexOfLast { it.layout != YouTubeShelfLayout.CAROUSEL }) {
            var next = page.next
            while (next != null && items.size < 1_000) {
                val more = source().browseMore(next)
                val shown = items.map { it.key }.toSet()
                items += more.results.filter { it.key !in shown }
                next = more.next
            }
        }
        val name = if (collection.kind == YouTubeCollectionKind.LIST) collection.title else page.title.ifEmpty { collection.title }
        return CollectionTracks(name, items.filterIsInstance<YouTubeTrack>().take(1_000), page)
    }

    /** Plays the songs of [collection], such as an album shown as a card, loading its page first. */
    fun playYouTube(collection: YouTubeCollection, shuffle: Boolean = false): kotlinx.coroutines.Job {
        val request = reservePlayRequest()
        return context.action(serialized = false) {
            requireEnabled()
            val (name, tracks) = collectionTracks(collection)
            playYouTube(tracks, 0, name, shuffle, request, collection).join()
        }
    }

    fun enqueueYouTube(collection: YouTubeCollection, action: QueueAction) = context.action(serialized = false) {
        requireEnabled()
        enqueueYouTube(collectionTracks(collection).tracks, action, collection).join()
    }

    fun downloadFromYouTube(collection: YouTubeCollection, destination: YouTubeDestination, reviewTags: Boolean) = context.action(serialized = false) {
        requireEnabled()
        val (name, tracks) = collectionTracks(collection)
        downloadFromYouTube(tracks, name, destination, reviewTags).join()
    }

    /**
     * Saves the YouTube Music playlist [collection] to the Playlists tab, where it keeps following the playlist's songs on YouTube Music.
     * A playlist saved before is brought up to date instead.
     */
    fun followYouTubePlaylist(collection: YouTubeCollection) = context.action(serialized = false) {
        require(collection.kind == YouTubeCollectionKind.PLAYLIST) { "Only YouTube Music playlists can be saved" }
        val collections = playlists()
        val before = collections.followed(collection.link)
        val playlist = saveFollowed(collection.link, collection.title)
        refreshes.withLock { refreshed[playlist.id] = now() }
        if (before == null) context.confirm(Res.string.notice_youtube_playlist_saved, ActionDestination.PLAYLISTS, arguments = listOf(playlist.name),
            undo = { collections.delete(playlist.id); publishPlaylists() },
            redo = { collections.restore(playlist); publishPlaylists() })
    }

    /** Removes a followed YouTube Music playlist from the library; its songs stay on YouTube Music. */
    fun unfollowYouTubePlaylist(playlistId: String) = context.action(serialized = false) {
        val collections = playlists()
        val playlist = requireNotNull(collections.get(playlistId)) { "Playlist is missing" }
        require(playlist.youTube != null) { "This playlist does not follow YouTube Music" }
        collections.delete(playlistId)
        publishPlaylists()
        context.confirm(Res.string.notice_youtube_playlist_removed, ActionDestination.PLAYLISTS, arguments = listOf(playlist.name),
            undo = { collections.restore(playlist); publishPlaylists() }, redo = { collections.delete(playlistId); publishPlaylists() })
    }

    // When each followed playlist was last brought up to date in this session, so opening it again soon reuses its songs.
    private val refreshed = mutableMapOf<String, Long>()
    private val refreshes = kotlinx.coroutines.sync.Mutex()
    private fun now() = kotlin.time.Clock.System.now().toEpochMilliseconds()

    /**
     * Brings a followed playlist up to date with YouTube Music, at most every few minutes. Without a connection it keeps the songs it had;
     * only a playlist YouTube no longer offers, such as one made private, says why.
     */
    fun refreshYouTubePlaylist(playlistId: String) = context.scope.launch {
        if (source == null || !context.state.value.preferences.youTube) return@launch
        val now = now()
        // Claimed before loading, so opening the playlist again while it loads starts no second request.
        val recent = refreshes.withLock {
            (refreshed[playlistId]?.let { now - it in 0..<10 * 60_000L } == true).also { if (!it) refreshed[playlistId] = now }
        }
        if (recent) return@launch
        try {
            val playlist = playlists().get(playlistId) ?: return@launch
            saveFollowed(playlist.youTube ?: return@launch, playlist.name, playlistId)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            // A failed update is tried again the next time the playlist opens.
            refreshes.withLock { refreshed.remove(playlistId) }
            if (error is YouTubeException && !error.retryable) context.update { it.copy(error = error.message ?: "YouTube Music no longer offers this playlist") }
        }
    }

    /**
     * Loads the playlist at [link] and saves it with its songs and cover; the songs' own covers follow afterwards. With [playlistId] it only
     * updates that playlist, so one removed while it loaded stays removed.
     */
    private suspend fun saveFollowed(link: YouTubeLink, title: String, playlistId: String? = null): Playlist {
        requireEnabled()
        val (name, tracks, page) = collectionTracks(YouTubeCollection(link, YouTubeCollectionKind.PLAYLIST, title))
        lateinit var saved: Playlist
        coroutineScope {
            saveArtwork(tracks, libraryTracks(tracks)) { ids ->
                saved = if (playlistId != null) playlists().updateFollowed(playlistId, name, page.description, ids)
                    else playlists().follow(link, name, page.description, ids)
                publishPlaylists()
                // Loads beside the songs' covers, as other songs wait to play until the playlist is published.
                page.artworkUrl?.let { url -> launch { saveCover(saved.id, url) } }
            }
        }
        return saved
    }

    /** Saves a followed playlist's cover once; YouTube Music rarely changes it, so later updates keep it. */
    private suspend fun saveCover(playlistId: String, url: String) {
        val key = "playlist:$playlistId"
        if (artwork == null || context.state.value.artwork[key] != null) return
        try {
            artwork.save(key, source().artwork(largeArtwork(url)))
            val path = artwork.path(key) ?: return
            context.update { it.copy(artwork = it.artwork + (key to path)) }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { /* The playlist shows its first song's cover instead. */ }
    }

    private suspend fun publishPlaylists() {
        val all = playlists().all()
        context.update { it.copy(playlists = all) }
    }

    private fun YouTubeTrack.streamed(): StreamedSong {
        val (title, artist) = suggestedTags()
        return StreamedSong(TrackMetadata(title, artist, durationMs = durationMs), TrackSource(YOUTUBE_SOURCE + videoId, SourceKind.YOUTUBE, videoId), artworkUrl)
    }

    private suspend fun libraryTracks(tracks: List<YouTubeTrack>): List<String> = streamed.import(tracks.map { it.streamed() })

    private suspend fun saveArtwork(tracks: List<YouTubeTrack>, ids: List<String>, first: String? = null, publish: suspend (ids: List<String>) -> Unit) =
        streamed.saveArtwork(tracks.map { it.streamed() }, ids, first, publish)

    fun downloadFromYouTube(track: YouTubeTrack, destination: YouTubeDestination, reviewTags: Boolean) =
        downloadFromYouTube(listOf(track), null, destination, reviewTags)
    /** Downloads each of [tracks], such as an album called [name] or songs picked from a list, with one notice for all of them. */
    fun downloadFromYouTube(tracks: List<YouTubeTrack>, name: String?, destination: YouTubeDestination, reviewTags: Boolean) =
        context.action(serialized = false) {
            requireEnabled()
            require(tracks.isNotEmpty()) { "There is nothing to download" }
            val title = name ?: tracks.singleOrNull()?.suggestedTags()?.first
            if (title != null) context.confirm(Res.string.notice_soundcloud_downloading, ActionDestination.YOUTUBE_DOWNLOADS, arguments = listOf(title))
            else context.confirm(Res.string.notice_youtube_downloading_songs, ActionDestination.YOUTUBE_DOWNLOADS, arguments = listOf(tracks.size))
            tracks.forEach { downloads().download(it, destination, reviewTags) }
        }
    /** Saves a song streamed from YouTube, such as the one playing, with the tags and cover it plays with. */
    fun downloadFromYouTube(trackId: String, destination: YouTubeDestination, reviewTags: Boolean) = context.action(serialized = false) {
        requireEnabled()
        val track = requireNotNull(context.state.value.tracks.firstOrNull { it.id == trackId }) { "The song is no longer in the library" }
        val videoId = requireNotNull(track.youTubeVideoId) { "This song does not stream from YouTube" }
        val cover = artwork?.path(trackId)?.let { path ->
            withContext(Dispatchers.IO) { runCatching { FileSystem.SYSTEM.read(path.toPath()) { readByteArray() } }.getOrNull() }
        }
        // The song already carries the suggested tags, or the user's own edits, so they are kept as they are.
        val video = YouTubeTrack(videoId, track.metadata.title, track.metadata.artist, track.metadata.durationMs, song = true)
        context.confirm(Res.string.notice_soundcloud_downloading, ActionDestination.YOUTUBE_DOWNLOADS, arguments = listOf(video.title))
        downloads().download(video, destination, reviewTags, cover)
    }
    suspend fun youTubeCover(id: String): ByteArray? = downloads().cover(id)
    suspend fun finishYouTubeTags(id: String, choice: ScGateTagChoice) = downloads().finishTags(id, choice)
    fun cancelYouTubeDownload(id: String) = context.action(serialized = false) { downloads().cancel(id) }
    fun retryYouTubeDownload(id: String) = context.action(serialized = false) { downloads().retry(id) }
    fun dismissYouTubeDownload(id: String) = context.action(serialized = false) { downloads().dismiss(id) }
    /** Adds the folder a finished download was saved to, so the song joins the library. */
    fun addYouTubeFolder(id: String) = context.action(serialized = false) {
        val folder = requireNotNull(context.state.value.youTubeJobs.firstOrNull { it.id == id }?.excludedFolder) { "The download is no longer listed" }
        val rules = LocalFolderRules(context.state.value.preferences.includeFolders, context.state.value.preferences.excludeFolders)
        rules.excludedParent(folder)?.let { parent ->
            error("Your excluded folder $parent also hides $folder. Remove that exclusion in Settings › Local music to add your downloads.")
        }
        val allowed = rules.allowing(folder)
        libraryController.updateLocalFolders(allowed.included, allowed.excluded).join()
        downloads().importSaved(id)
    }
}
