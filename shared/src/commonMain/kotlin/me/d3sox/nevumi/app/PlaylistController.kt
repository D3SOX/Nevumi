package me.d3sox.nevumi.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.d3sox.nevumi.artwork.ArtworkLibrary
import me.d3sox.nevumi.downloads.OfflineMusic
import me.d3sox.nevumi.history.ListeningRecap
import me.d3sox.nevumi.history.playlistTrackIds
import me.d3sox.nevumi.library.LibraryQuery
import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.navidrome.NavidromeChanges
import me.d3sox.nevumi.navidrome.NavidromeClient
import me.d3sox.nevumi.navidrome.NavidromeConnection
import me.d3sox.nevumi.playlists.M3uPlaylists
import me.d3sox.nevumi.playlists.Playlist
import me.d3sox.nevumi.playlists.PlaylistServer
import me.d3sox.nevumi.playlists.PlaylistSort
import me.d3sox.nevumi.playlists.Playlists
import me.d3sox.nevumi.queue.QueueExportScope
import me.d3sox.nevumi.queue.QueueSnapshot
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.notice_added_to_playlist
import me.d3sox.nevumi.resources.notice_playlist_created
import me.d3sox.nevumi.resources.notice_playlist_updated
import me.d3sox.nevumi.resources.notice_playlists_updated
import me.d3sox.nevumi.ui.PlaylistDocument

/** Manages playlists: their songs and order, covers, server publishing, M3U files, smart rules and automatic downloads. */
class PlaylistController internal constructor(private val context: ControllerContext, private val server: ServerController,
    private val library: MusicLibrary, private val playlists: Playlists?, private val artwork: ArtworkLibrary?,
    private val navidrome: NavidromeConnection?, private val serverChanges: NavidromeChanges?, private val offline: OfflineMusic?) {
    val serverPlaylistPublishingAvailable: Boolean get() = serverChanges != null
    // Edits wait for a cover upload outside the operation lock, so a second edit of the playlist must not overtake the first.
    private val playlistEdits = kotlinx.coroutines.sync.Mutex()

    init {
        playlists?.let { collections -> context.scope.launch {
            collections.observe().collect { updated ->
                context.operations.withLock { context.update { it.copy(playlists = updated) } }
            }
        } }
    }

    fun createPlaylist(name: String, trackIds: List<String> = emptyList()) = context.action {
        createPlaylistWithUndo(name, trackIds)
    }
    suspend fun createQueuePlaylist(name: String, snapshot: QueueSnapshot, selection: QueueExportScope) = withContext(Dispatchers.Default) {
        context.operations.withLock {
            val ids = selection.trackIds(snapshot)
            require(ids.isNotEmpty()) { "Choose a queue section with songs" }
            ids.forEach { requireNotNull(library.findTrack(it)) { "A queue song is missing from the library" } }
            createPlaylistWithUndo(name, ids)
        }
    }
    private suspend fun createPlaylistWithUndo(name: String, trackIds: List<String>): Playlist {
        val collections = requireNotNull(playlists) { "Playlists are unavailable" }
        val created = collections.create(name, trackIds)
        refreshPlaylists()
        context.confirm(Res.string.notice_playlist_created, ActionDestination.PLAYLISTS, undo = { collections.delete(created.id); refreshPlaylists() },
            redo = { collections.restore(created); refreshPlaylists() })
        return created
    }
    /** Saves the playlist of [recap] with [cover], or updates the songs of the one already saved. */
    fun saveRecapPlaylist(recap: ListeningRecap, name: String, description: String, cover: ByteArray?) = context.action {
        val collections = requireNotNull(playlists) { "Playlists are unavailable" }
        val (before, saved) = collections.saveRecap(recap.year, name, description) { serverId -> recap.playlistTrackIds(library.tracks(), serverId) }
        val key = "playlist:${saved.id}"
        // Without its own cover the playlist shows one of its songs, so a cover that fails is no reason to report that the playlist did.
        suspend fun tryCover(change: suspend (ArtworkLibrary) -> Unit) {
            try { artwork?.let { change(it) } } catch (error: Exception) { rethrowCancellation(error) }
        }
        suspend fun saveCover() { if (cover != null) tryCover { it.save(key, cover) } }
        if (before == null) saveCover()
        refreshPlaylists()
        if (before != null) context.confirm(Res.string.notice_playlist_updated, ActionDestination.PLAYLISTS,
            undo = { collections.replaceTracks(saved.id, before.trackIds); refreshPlaylists() },
            redo = { collections.replaceTracks(saved.id, saved.trackIds); refreshPlaylists() })
        else context.confirm(Res.string.notice_playlist_created, ActionDestination.PLAYLISTS,
            undo = { collections.delete(saved.id); tryCover { it.remove(key) }; refreshPlaylists() },
            redo = { collections.restore(saved); saveCover(); refreshPlaylists() })
    }
    private suspend fun refreshPlaylists() {
        val updated = playlists?.all().orEmpty()
        context.update { it.copy(playlists = updated) }
    }
    fun publishPlaylist(id: String) = context.action {
        requireNotNull(serverChanges) { "Playlist synchronization is unavailable" }.publishPlaylist(id)
        refreshPlaylists()
    }
    suspend fun importM3u(document: PlaylistDocument) = withContext(Dispatchers.Default) {
        context.operations.withLock {
            val result = M3uPlaylists(library, requireNotNull(playlists)).import(document.name, document.text, document.baseLocation)
            refreshPlaylists()
            result
        }
    }
    suspend fun exportM3u(id: String) = withContext(Dispatchers.Default) {
        context.operations.withLock { M3uPlaylists(library, requireNotNull(playlists)).export(id) }
    }
    suspend fun exportQueueM3u(snapshot: QueueSnapshot, selection: QueueExportScope) = withContext(Dispatchers.Default) {
        context.operations.withLock { M3uPlaylists(library).exportTracks(selection.trackIds(snapshot)) }
    }
    fun createSmartPlaylist(name: String, rule: LibraryQuery) = context.action {
        requireNotNull(playlists) { "Playlists are unavailable" }.createSmart(name, rule)
        refreshPlaylists()
    }
    fun updatePlaylistRule(id: String, rule: LibraryQuery) = context.action {
        requireNotNull(playlists) { "Playlists are unavailable" }.updateRule(id, rule)
        refreshPlaylists()
    }
    fun addToPlaylist(playlistId: String, trackId: String) = addToPlaylist(playlistId, listOf(trackId))
    fun addToPlaylist(playlistId: String, trackIds: List<String>) = context.action {
        val collections = requireNotNull(playlists) { "Playlists are unavailable" }
        val before = requireNotNull(collections.get(playlistId)) { "Playlist is missing" }.trackIds
        collections.append(playlistId, trackIds)
        refreshPlaylists()
        val after = requireNotNull(collections.get(playlistId)).trackIds
        context.confirm(Res.string.notice_added_to_playlist, ActionDestination.PLAYLISTS, undo = { collections.replaceTracks(playlistId, before); refreshPlaylists() },
            redo = { collections.replaceTracks(playlistId, after); refreshPlaylists() })
    }
    fun managePlaylistMembership(trackIds: List<String>, choices: Map<String, Boolean>) = context.action {
        val collections = requireNotNull(playlists) { "Playlists are unavailable" }
        val before = choices.keys.associateWith { requireNotNull(collections.get(it)) { "Playlist is missing" }.trackIds }
        collections.updateMembership(trackIds, choices)
        refreshPlaylists()
        val after = choices.keys.associateWith { requireNotNull(collections.get(it)).trackIds }
        context.confirm(Res.string.notice_playlists_updated, ActionDestination.PLAYLISTS, undo = {
            before.forEach { (id, tracks) -> collections.replaceTracks(id, tracks) }; refreshPlaylists()
        }, redo = {
            after.forEach { (id, tracks) -> collections.replaceTracks(id, tracks) }; refreshPlaylists()
        })
    }
    fun setPlaylistShuffle(playlistId: String, enabled: Boolean) = context.action {
        requireNotNull(playlists) { "Playlists are unavailable" }.setShuffle(playlistId, enabled)
        refreshPlaylists()
    }
    fun setPlaylistSort(playlistId: String, sort: PlaylistSort, descending: Boolean) = context.action {
        requireNotNull(playlists) { "Playlists are unavailable" }.setSort(playlistId, sort, descending)
        refreshPlaylists()
    }
    fun editPlaylist(playlistId: String, name: String, description: String, cover: ByteArray? = null, removeCover: Boolean = false) =
        context.action(serialized = false) { playlistEdits.withLock { editPlaylistNow(playlistId, name, description, cover, removeCover) } }
    private suspend fun editPlaylistNow(playlistId: String, name: String, description: String, cover: ByteArray?, removeCover: Boolean) {
        require(name.isNotBlank()) { "Name the playlist" }
        val collections = requireNotNull(playlists) { "Playlists are unavailable" }
        val previous = context.operations.withLock {
            requireNotNull(collections.get(playlistId)) { "Playlist is missing" }.also { previous ->
                require(previous.server?.canEditMetadata(context.state.value.server) != false) { "Only the owner can edit this playlist" }
            }
        }
        val link = previous.server
        // Uploading a cover needs Navidrome's native API; other Subsonic servers keep the cover in the app instead.
        val client = if (link != null && (cover != null || removeCover)) serverPlaylistClient(link).takeIf { it.isNavidrome() } else null
        if (link != null && client != null) {
            // The server requests run outside the operation lock, which playback status updates also wait for.
            val oldCover = if (client.playlistImageUploaded(requireNotNull(link.id))) link.coverArt?.let { client.coverArt(it, size = null) } else null
            val oldLocalCover = artwork?.read("playlist:$playlistId")
            setServerPlaylistCover(playlistId, link, client, cover)
            context.operations.withLock {
                collections.edit(playlistId, name, description)
                refreshPlaylists()
            }
            context.confirm(Res.string.notice_playlist_updated, ActionDestination.PLAYLISTS, serializedUndo = false, undo = { playlistEdits.withLock {
                setServerPlaylistCover(playlistId, link, serverPlaylistClient(link), oldCover)
                context.operations.withLock {
                    collections.edit(playlistId, previous.name, previous.description)
                    oldLocalCover?.let { artwork?.save("playlist:$playlistId", it) }
                    refreshPlaylists()
                }
            } }, redo = { playlistEdits.withLock {
                setServerPlaylistCover(playlistId, link, serverPlaylistClient(link), cover)
                context.operations.withLock {
                    collections.edit(playlistId, name, description)
                    refreshPlaylists()
                }
            } })
            return
        }
        context.operations.withLock {
            val key = "playlist:$playlistId"
            val oldCover = if (cover != null || removeCover) artwork?.read(key) else null
            if (cover != null) requireNotNull(artwork) { "Artwork editing is unavailable" }.save(key, cover)
            else if (removeCover) artwork?.remove(key)
            collections.edit(playlistId, name, description)
            refreshPlaylists()
            context.confirm(Res.string.notice_playlist_updated, ActionDestination.PLAYLISTS, serializedUndo = false, undo = {
                playlistEdits.withLock { context.operations.withLock {
                    collections.edit(playlistId, previous.name, previous.description)
                    if (cover != null || removeCover) {
                        if (oldCover == null) artwork?.remove(key) else artwork?.save(key, oldCover)
                    }
                    refreshPlaylists()
                } }
            }, redo = {
                playlistEdits.withLock { context.operations.withLock {
                    collections.edit(playlistId, name, description)
                    if (cover != null) artwork?.save(key, cover) else if (removeCover) artwork?.remove(key)
                    refreshPlaylists()
                } }
            })
        }
    }
    private suspend fun serverPlaylistClient(link: PlaylistServer): NavidromeClient {
        requireNotNull(link.id) { "Wait for this playlist to sync before changing its cover" }
        navidrome?.profile()?.let { server.musicServerAccess(it.baseUrl) }
        return requireNotNull(navidrome?.client()?.takeIf { it.serverId == link.serverId }) { "Connect to the music server to change this playlist's cover" }
    }
    /** Uploads [cover] to the server, or removes the uploaded cover when it is null so Navidrome generates one again. */
    private suspend fun setServerPlaylistCover(playlistId: String, link: PlaylistServer, client: NavidromeClient, cover: ByteArray?) {
        val remoteId = requireNotNull(link.id)
        val key = "server-playlist-cover:$playlistId"
        if (cover != null) client.setPlaylistImage(remoteId, cover) else client.removePlaylistImage(remoteId)
        // Drop a cover kept only in the app once the server has the new one, so a failed request changes nothing.
        artwork?.remove("playlist:$playlistId")
        if (cover != null) artwork?.save(key, cover)
        else try { client.playlist(remoteId).coverArt?.let { artwork?.fetch(key, client, it) } ?: artwork?.remove(key) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { artwork?.remove(key) }
    }
    fun renamePlaylist(playlistId: String, name: String) = context.action {
        requireNotNull(playlists) { "Playlists are unavailable" }.rename(playlistId, name)
        refreshPlaylists()
    }
    fun removePlaylistTrack(playlistId: String, index: Int) = context.action {
        val collections = requireNotNull(playlists) { "Playlists are unavailable" }
        val collection = requireNotNull(collections.get(playlistId)) { "Playlist is missing" }
        require(index in collection.trackIds.indices) { "Playlist entry is missing" }
        collections.replaceTracks(playlistId, collection.trackIds.filterIndexed { position, _ -> position != index })
        refreshPlaylists()
    }
    fun movePlaylistTrack(playlistId: String, from: Int, to: Int) = context.action {
        requireNotNull(playlists) { "Playlists are unavailable" }.moveTrack(playlistId, from, to)
        refreshPlaylists()
    }
    fun deletePlaylist(playlistId: String) = context.action {
        requireNotNull(playlists) { "Playlists are unavailable" }.delete(playlistId)
        refreshPlaylists()
    }
    fun resolvePlaylistConflict(playlistId: String, keepLocal: Boolean) = context.action {
        requireNotNull(playlists) { "Playlists are unavailable" }.resolveConflict(playlistId, keepLocal)
        refreshPlaylists()
    }
    fun setPlaylistDownload(playlistId: String, enabled: Boolean) = context.action {
        requireNotNull(playlists) { "Playlists are unavailable" }.setAutoDownload(playlistId, enabled)
        refreshPlaylists()
        if (enabled) offline?.downloadPlaylists()
    }
}
