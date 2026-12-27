package me.d3sox.nevumi.sync

import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.library.TrackMetadata
import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.library.LibraryQuery
import me.d3sox.nevumi.library.AudioContentId
import me.d3sox.nevumi.library.FileAudioAccess
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.library.musicBrainzId
import me.d3sox.nevumi.playlists.Playlist
import me.d3sox.nevumi.queue.SavedQueue
import me.d3sox.nevumi.queue.QueueEntry
import me.d3sox.nevumi.queue.QueueSnapshot
import me.d3sox.nevumi.queue.SavedQueueKind
import me.d3sox.nevumi.queue.QueueSection
import me.d3sox.nevumi.queue.QueueOrigin
import me.d3sox.nevumi.library.LibraryTab
import me.d3sox.nevumi.playback.RepeatMode
import me.d3sox.nevumi.storage.MusicStore
import me.d3sox.nevumi.history.Listen
import kotlinx.serialization.Serializable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlin.uuid.Uuid
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.utf8Size

@Serializable
data class SyncTrack(val key: String, val metadata: TrackMetadata, val serverSourceIds: List<String> = emptyList(),
    val deviceKeys: Map<String, String> = emptyMap(), val contentIds: List<AudioContentId> = emptyList())

@Serializable
data class SyncRevision(val counter: Long, val deviceId: String) : Comparable<SyncRevision> {
    override fun compareTo(other: SyncRevision): Int = counter.compareTo(other.counter).takeIf { it != 0 }
        ?: deviceId.compareTo(other.deviceId)
}

@Serializable
data class SyncFavorite(val trackKey: String, val favorite: Boolean, val revision: SyncRevision)

@Serializable
data class SyncRating(val trackKey: String, val rating: Int, val revision: SyncRevision)

@Serializable
data class SyncPlaylist(val id: String, val name: String, val trackKeys: List<String>, val rule: LibraryQuery?, val revision: SyncRevision,
    val folderToken: String? = null, val deleted: Boolean = false, val seen: Map<String, Long> = emptyMap(),
    val description: String = "", val shuffle: Boolean = false,
    val sort: me.d3sox.nevumi.playlists.PlaylistSort = me.d3sox.nevumi.playlists.PlaylistSort.CUSTOM,
    val descending: Boolean = false)

@Serializable
data class SyncSavedQueue(val id: String, val name: String, val trackKeys: List<String>, val repeatMode: RepeatMode,
    val repeatPlays: Int?, val revision: SyncRevision, val deleted: Boolean = false,
    val unshuffledIndices: List<Int>? = null, val albumShuffled: Boolean = false,
    val kind: SavedQueueKind = SavedQueueKind.LIVE, val capturedAt: Long = 0,
    val sections: List<QueueSection> = trackKeys.map { QueueSection.CONTEXT },
    val contextName: String = "Library", val origin: QueueOrigin? = null, val lastInsertedIndex: Int? = null)

@Serializable
data class SyncUnmatched(val peerDeviceId: String, val track: SyncTrack)

@Serializable
data class SyncFolderRequest(val peerDeviceId: String, val playlistId: String, val playlistName: String, val folderToken: String)

@Serializable
private data class TrackMapping(val peerDeviceId: String, val remoteTrackKey: String, val localTrackId: String)

@Serializable
private data class FolderMapping(val token: String, val folder: String)

internal suspend fun remapPairedTracks(store: MusicStore, mapping: Map<String, String>) {
    if (mapping.isEmpty()) return
    val library = MusicLibrary(store)
    for ((from, to) in mapping) remapPairedState(store, requireNotNull(library.findTrack(to)), from, to)
    for (pair in store.list<TrackMapping>("sync-mappings")) mapping[pair.localTrackId]?.let { to ->
        store.put("sync:mapping:${pair.peerDeviceId}:${pair.remoteTrackKey}", "sync-mappings", pair.copy(localTrackId = to))
    }
    for (playlist in store.list<SyncPlaylist>("sync-playlists").filter { it.trackKeys.any { key -> key in mapping } })
        store.put("sync:playlist:${playlist.id}", "sync-playlists", playlist.copy(trackKeys = playlist.trackKeys.map { mapping[it] ?: it }))
    for (queue in store.list<SyncSavedQueue>("sync-saved-queues").filter { it.trackKeys.any { key -> key in mapping } })
        store.put("sync:saved-queue:${queue.id}", "sync-saved-queues", queue.copy(trackKeys = queue.trackKeys.map { mapping[it] ?: it }))
}

private suspend fun remapPairedState(store: MusicStore, track: Track, from: String, to: String) {
    val favorite = listOfNotNull(store.read<SyncFavorite>("sync:favorite:$from"), store.read<SyncFavorite>("sync:favorite:$to"))
        .filter { it.favorite == track.favorite }.maxByOrNull { it.revision }
    if (favorite != null) store.put("sync:favorite:$to", "sync-favorites", favorite.copy(trackKey = to))
    store.database.records().delete("sync:favorite:$from")
    val rating = listOfNotNull(store.read<SyncRating>("sync:rating:$from"), store.read<SyncRating>("sync:rating:$to"))
        .filter { it.rating == track.rating }.maxByOrNull { it.revision }
    if (rating != null) store.put("sync:rating:$to", "sync-ratings", rating.copy(trackKey = to))
    store.database.records().delete("sync:rating:$from")
}

@Serializable
data class SyncSnapshot(val version: Int = 1, val deviceId: String, val tracks: List<SyncTrack> = emptyList(),
    val favorites: List<SyncFavorite> = emptyList(), val ratings: List<SyncRating> = emptyList(), val listens: List<Listen> = emptyList(),
    val playlists: List<SyncPlaylist> = emptyList(), val savedQueues: List<SyncSavedQueue> = emptyList())

/** The most a device accepts in one sync message. */
internal const val MAX_SYNC_MESSAGE = 32 * 1024 * 1024
/** About how much of a larger library goes into each message. A phone holds a whole message in memory, decoded and as text. */
internal const val SYNC_PAGE = 8L * 1024 * 1024

/** A library that needs several messages, which versions up to 0.35 cannot exchange. */
internal class SyncTransferTooLarge : IllegalArgumentException("This library is too large to sync with the other device. Update Nevumi on both and try again.")

/** A part of the library that can be merged on its own; [more] tells that others follow. */
internal class SyncPage(val snapshot: SyncSnapshot, val more: Boolean)

class LibrarySync(private val store: MusicStore, private val library: MusicLibrary,
    private val serverChanges: me.d3sox.nevumi.navidrome.NavidromeChanges? = null,
    private val audioContentId: (String) -> AudioContentId? = FileAudioAccess::contentId) {
    private val work = Mutex()
    val unmatchedSongs = store.database.records().observe("sync-unmatched").distinctUntilChanged().map { records ->
        records.map { store.json.decodeFromString<SyncUnmatched>(it.value) }
    }
    val folderRequests = store.database.records().observe("sync-pending-folders").distinctUntilChanged().map { records ->
        records.map { store.json.decodeFromString<SyncFolderRequest>(it.value) }
    }
    suspend fun pendingFolders(): List<SyncFolderRequest> = store.list("sync-pending-folders")
    suspend fun mapFolder(folderToken: String, localFolder: String) = work.withLock {
        val snapshots = store.list<SyncSnapshot>("sync-received").filter { it.playlists.any { playlist -> playlist.folderToken == folderToken } }
        require(snapshots.isNotEmpty()) { "The shared folder rule is missing" }
        require(library.tracks().any { it.metadata.folder == localFolder }) { "Choose a folder in this library" }
        store.put("sync:folder:$folderToken", "sync-folder-mappings", FolderMapping(folderToken, localFolder))
        for (snapshot in snapshots) mergeSnapshot(snapshot)
    }
    suspend fun unmatched(): List<SyncUnmatched> = store.list("sync-unmatched")
    suspend fun mapTrack(peerDeviceId: String, remoteTrackKey: String, localTrackId: String) = work.withLock {
        requireNotNull(library.findTrack(localTrackId)) { "Choose a song in this library" }
        val snapshot = requireNotNull(store.read<SyncSnapshot>("sync:received:$peerDeviceId")) { "The peer has not shared its library" }
        require(snapshot.tracks.any { it.key == remoteTrackKey }) { "The peer song is missing" }
        store.put("sync:mapping:$peerDeviceId:$remoteTrackKey", "sync-mappings", TrackMapping(peerDeviceId, remoteTrackKey, localTrackId))
        mergeSnapshot(snapshot)
    }
    suspend fun deviceId(): String = store.transaction {
        store.read<String>("sync:device-id") ?: Uuid.random().toString().also { store.put("sync:device-id", "sync-settings", it) }
    }
    /** Everything [pages] shares, as one part of any size. */
    suspend fun snapshot(peerDeviceId: String? = null, syncedAt: Long? = null): SyncSnapshot = pages(peerDeviceId, syncedAt, Long.MAX_VALUE).next().snapshot

    /** Only these songs, for a peer to match before it takes over a queue with them. */
    suspend fun songs(peerDeviceId: String, trackIds: Set<String>): SyncSnapshot = work.withLock {
        val sharing = SharedSongs(peerDeviceId, library.tracks().filter { it.id in trackIds }.map { it.shared() })
        SyncSnapshot(deviceId = deviceId(), tracks = sharing.keys.mapNotNull { sharing.song(it) })
    }

    /**
     * The library in parts of about [limit] bytes. The first sync shares the whole listening history. Later ones, last completed
     * at [syncedAt], leave out finished listens the peer already has.
     */
    internal fun pages(peerDeviceId: String?, syncedAt: Long?, limit: Long = SYNC_PAGE) = Pages(peerDeviceId, syncedAt, limit)

    internal inner class Pages(private val peerDeviceId: String?, private val syncedAt: Long?, private val limit: Long) {
        private var device = ""
        private lateinit var songs: SharedSongs
        private val pending = ArrayDeque<Any>()
        private var savedQueues = emptyList<SyncSavedQueue>()
        /** The key of the last listen read, or null once all are. */
        private var lastListen: String? = ""

        /** The next part, which carries the songs it refers to. Other syncs may merge between two parts. */
        suspend fun next(): SyncPage = work.withLock {
            if (device.isEmpty()) start()
            val items = mutableListOf<Any>()
            val tracks = LinkedHashMap<String, SyncTrack>()
            var size = 0L
            while (true) {
                val item = peek() ?: break
                val added = trackKeys(item).distinct().filter { it !in tracks }.mapNotNull { songs.song(it) }
                size += encodedSize(item) + added.sumOf { encodedSize(it) }
                if (size > limit && items.isNotEmpty()) break
                items += pending.removeFirst()
                added.associateByTo(tracks) { it.key }
            }
            SyncPage(SyncSnapshot(deviceId = device, tracks = tracks.values.toList(), favorites = items.filterIsInstance<SyncFavorite>(),
                ratings = items.filterIsInstance<SyncRating>(), listens = items.filterIsInstance<Listen>(),
                playlists = items.filterIsInstance<SyncPlaylist>(), savedQueues = items.filterIsInstance<SyncSavedQueue>()), more = pending.isNotEmpty())
        }

        private suspend fun start() {
            val snapshot = createSnapshot()
            songs = SharedSongs(peerDeviceId, snapshot.tracks)
            pending.addAll(snapshot.favorites.filter { it.revision.counter > 0 })
            pending.addAll(snapshot.ratings.filter { it.revision.counter > 0 })
            pending.addAll(snapshot.playlists)
            // The player adopts a changed queue once the sync is complete, so queues come last.
            savedQueues = snapshot.savedQueues
            device = snapshot.deviceId
        }

        private suspend fun peek(): Any? {
            while (pending.isEmpty()) {
                val records = store.database.records().page("listens", lastListen ?: return null, 500)
                lastListen = records.lastOrNull()?.key
                for (record in records) {
                    val listen = store.json.decodeFromString<Listen>(record.value)
                    if (isNew(listen)) pending += listen.copy(metadata = listen.metadata.copy(folder = ""),
                        originDeviceId = listen.originDeviceId ?: device, importedAt = null)
                }
                if (records.isEmpty()) pending.addAll(savedQueues)
            }
            return pending.first()
        }

        // The margins cover listens that ended or arrived while the last sync ran, and a corrected clock. A long history that was
        // just received or restored would be sent again on every sync within its margin, so that one is shorter.
        private fun isNew(listen: Listen) = syncedAt == null || !listen.ended ||
            (listen.importedAt?.let { it >= syncedAt - DAY_MS } ?: (listen.startedAt >= syncedAt - 30 * DAY_MS))
    }

    /** Prepares songs for a peer. Reading a file to identify it takes long, so each is read once. */
    private inner class SharedSongs(private val peerDeviceId: String?, tracks: List<SyncTrack>) {
        private val tracks = tracks.associateBy { it.key }
        private val contentIds = mutableMapOf<String, AudioContentId?>()
        private var mappings: Map<String, TrackMapping>? = null
        val keys get() = tracks.keys
        suspend fun song(key: String): SyncTrack? {
            // A song may have been added since the first part.
            val track = tracks[key] ?: library.findTrack(key)?.shared() ?: return null
            val mapping = (mappings ?: store.list<TrackMapping>("sync-mappings").filter { it.peerDeviceId == peerDeviceId }
                .associateBy { it.localTrackId }.also { mappings = it })[key]
            return track.copy(deviceKeys = mapping?.let { mapOf(it.peerDeviceId to it.remoteTrackKey) }.orEmpty(),
                contentIds = if (mapping == null && identity(track.metadata) == null)
                    library.findTrack(key)?.let { contentIds(it, contentIds) }.orEmpty() else emptyList())
        }
    }

    private fun Track.shared() = SyncTrack(id, metadata.copy(folder = ""), sources.filter { it.kind == SourceKind.SERVER }.map { it.id }.sorted())

    private fun trackKeys(item: Any): List<String> = when (item) {
        is SyncFavorite -> listOf(item.trackKey)
        is SyncRating -> listOf(item.trackKey)
        is SyncPlaylist -> item.trackKeys
        is SyncSavedQueue -> item.trackKeys
        else -> listOf((item as Listen).trackId)
    }

    private fun encodedSize(item: Any): Long = when (item) {
        is SyncTrack -> store.json.encodeToString(item)
        is SyncFavorite -> store.json.encodeToString(item)
        is SyncRating -> store.json.encodeToString(item)
        is SyncPlaylist -> store.json.encodeToString(item)
        is SyncSavedQueue -> store.json.encodeToString(item)
        else -> store.json.encodeToString(item as Listen)
    }.utf8Size() + 1

    suspend fun remapPlayback(peerDeviceId: String, playback: PlaybackTransfer): PlaybackTransfer = work.withLock {
        val mappings = store.list<TrackMapping>("sync-mappings").filter { it.peerDeviceId == peerDeviceId }.associateBy { it.remoteTrackKey }
        val entries = playback.queue.entries.mapIndexedNotNull { index, entry ->
            val localId = mappings[entry.trackId]?.localTrackId
            require(localId != null || (entry.id != playback.queue.currentEntryId &&
                (index < playback.queue.currentIndex || entry.section != me.d3sox.nevumi.queue.QueueSection.MANUAL))) {
                "The current song or a manually queued song is missing on this device. Sync and match your libraries first."
            }
            localId?.let { entry.copy(trackId = it) }
        }
        playback.withAvailableEntries(entries)
    }

    private suspend fun contentIds(track: Track, cache: MutableMap<String, AudioContentId?>): List<AudioContentId> = withContext(Dispatchers.IO) {
        track.sources.filter { it.kind != SourceKind.SERVER && it.available }.mapNotNull { source ->
            cache.getOrPut(source.location) { audioContentId(source.location) }
        }.distinct()
    }

    /** Everything to share except the listening history, which [Pages] reads. */
    private suspend fun createSnapshot(): SyncSnapshot = store.transaction {
        val tracks = library.tracks()
        val device = deviceId()
        var counter = store.read<Long>("sync:clock") ?: 0
        val recorded = store.list<SyncFavorite>("sync-favorites").associateBy { it.trackKey }
        val favorites = tracks.map { track ->
            val previous = recorded[track.id]
            when {
                previous?.favorite == track.favorite -> previous
                previous == null && !track.favorite -> SyncFavorite(track.id, false, SyncRevision(0, device))
                else -> {
                    check(counter < Long.MAX_VALUE) { "Sync revision limit reached" }
                    SyncFavorite(track.id, track.favorite, SyncRevision(++counter, device)).also {
                        store.put("sync:favorite:${track.id}", "sync-favorites", it)
                    }
                }
            }
        }
        val recordedRatings = store.list<SyncRating>("sync-ratings").associateBy { it.trackKey }
        val ratings = tracks.map { track ->
            val previous = recordedRatings[track.id]
            when {
                previous?.rating == track.rating -> previous
                previous == null && track.rating == 0 -> SyncRating(track.id, 0, SyncRevision(0, device))
                else -> {
                    check(counter < Long.MAX_VALUE) { "Sync revision limit reached" }
                    SyncRating(track.id, track.rating, SyncRevision(++counter, device)).also {
                        store.put("sync:rating:${track.id}", "sync-ratings", it)
                    }
                }
            }
        }
        val recordedPlaylists = store.list<SyncPlaylist>("sync-playlists").associateBy { it.id }
        // Followed YouTube Music playlists stay on this device, whose songs stream from YouTube rather than from a shared library.
        val currentPlaylists = store.list<Playlist>("playlists").filter { it.server == null && it.youTube == null }
        val playlists = currentPlaylists.map { playlist ->
            val previous = recordedPlaylists[playlist.id]
            val folderToken = playlist.rule?.folder?.let { folder ->
                previous?.folderToken?.takeIf { store.read<FolderMapping>("sync:folder:$it")?.folder == folder }
                    ?: Uuid.random().toString().also { store.put("sync:folder:$it", "sync-folder-mappings", FolderMapping(it, folder)) }
            }
            val payload = SyncPlaylist(playlist.id, playlist.name, if (playlist.rule == null) playlist.trackIds else emptyList(),
                playlist.rule?.copy(folder = null), SyncRevision(0, device), folderToken, seen = previous?.seen.orEmpty(),
                description = playlist.description, shuffle = playlist.shuffle, sort = playlist.sort, descending = playlist.descending)
            if (previous != null && previous.copy(revision = payload.revision) == payload) previous
            else {
                check(counter < Long.MAX_VALUE) { "Sync revision limit reached" }
                payload.copy(revision = SyncRevision(++counter, device), seen = previous?.let { observed(it.seen, it.revision) }.orEmpty()).also {
                    store.put("sync:playlist:${playlist.id}", "sync-playlists", it)
                }
            }
        } + recordedPlaylists.values.filter { previous -> currentPlaylists.none { it.id == previous.id } }.map { previous ->
            if (previous.deleted) previous else {
                check(counter < Long.MAX_VALUE) { "Sync revision limit reached" }
                previous.copy(name = "", trackKeys = emptyList(), rule = null, folderToken = null, deleted = true,
                    revision = SyncRevision(++counter, device), seen = observed(previous.seen, previous.revision)).also {
                    store.put("sync:playlist:${it.id}", "sync-playlists", it)
                }
            }
        }
        val recordedQueues = store.list<SyncSavedQueue>("sync-saved-queues").associateBy { it.id }
        val currentQueues = store.list<SavedQueue>("saved-queues").filter { it.kind != SavedQueueKind.RECOVERY }
        val savedQueues = currentQueues.map { queue ->
            val indices = queue.snapshot.entries.withIndex().associate { it.value.id to it.index }
            val payload = SyncSavedQueue(queue.id, queue.name, queue.snapshot.entries.map { it.trackId },
                queue.snapshot.repeatMode, queue.snapshot.repeatPlays, SyncRevision(0, device),
                unshuffledIndices = queue.snapshot.unshuffledEntryIds?.mapNotNull { indices[it] }, albumShuffled = queue.snapshot.albumShuffled,
                kind = queue.kind, capturedAt = queue.capturedAt, sections = queue.snapshot.entries.map { it.section },
                contextName = if (queue.snapshot.origin?.tab == LibraryTab.FOLDERS) "Library" else queue.snapshot.contextName,
                origin = queue.snapshot.origin?.takeIf { it.tab != LibraryTab.FOLDERS }, lastInsertedIndex = indices[queue.snapshot.lastInsertedEntryId])
            val previous = recordedQueues[queue.id]
            if (previous != null && previous.copy(revision = payload.revision) == payload) previous
            else {
                check(counter < Long.MAX_VALUE) { "Sync revision limit reached" }
                payload.copy(revision = SyncRevision(++counter, device)).also {
                    store.put("sync:saved-queue:${queue.id}", "sync-saved-queues", it)
                }
            }
        } + recordedQueues.values.filter { previous -> currentQueues.none { it.id == previous.id } }.map { previous ->
            if (previous.deleted) previous else {
                check(counter < Long.MAX_VALUE) { "Sync revision limit reached" }
                previous.copy(name = "", trackKeys = emptyList(), repeatMode = RepeatMode.OFF, repeatPlays = null, deleted = true,
                    unshuffledIndices = null, albumShuffled = false, sections = emptyList(), contextName = "Library", origin = null, lastInsertedIndex = null,
                    revision = SyncRevision(++counter, device)).also {
                    store.put("sync:saved-queue:${it.id}", "sync-saved-queues", it)
                }
            }
        }
        store.put("sync:clock", "sync-settings", counter)
        SyncSnapshot(deviceId = device, tracks = tracks.map { it.shared() }, favorites = favorites, ratings = ratings, playlists = playlists, savedQueues = savedQueues)
    }

    suspend fun merge(snapshot: SyncSnapshot) = work.withLock { mergeSnapshot(snapshot) }

    /** Deletes what a removed device shared but this library has not merged. Song matches stay, so pairing it again reuses them. */
    suspend fun forgetPeer(peerDeviceId: String) = work.withLock { store.transaction {
        store.database.records().delete("sync:received:$peerDeviceId")
        for (previous in unmatched().filter { it.peerDeviceId == peerDeviceId })
            store.database.records().delete("sync:unmatched:$peerDeviceId:${previous.track.key}")
        for (previous in pendingFolders().filter { it.peerDeviceId == peerDeviceId })
            store.database.records().delete("sync:pending-folder:$peerDeviceId:${previous.playlistId}")
        for (track in waitingSongs(peerDeviceId)) store.database.records().delete(waitingListens(peerDeviceId, track))
    } }

    /**
     * Listens of a song wait for its match in a record of their own. Years of them, all in one record, would have to fit in memory
     * for every part of a sync.
     */
    private fun waitingListens(peerDeviceId: String, trackKey: String) = "sync:waiting-listens:$peerDeviceId:$trackKey"
    private suspend fun waitingSongs(peerDeviceId: String): Set<String> = waitingListens(peerDeviceId, "").let { prefix ->
        store.database.records().keys(WAITING_LISTENS).filter { it.startsWith(prefix) }.mapTo(HashSet()) { it.removePrefix(prefix) }
    }
    private fun List<Listen>.combined() = groupBy { it.id }.values.map { versions ->
        versions.reduce { previous, listen -> previous.copy(listenedMs = maxOf(previous.listenedMs, listen.listenedMs),
            playedMs = maxOf(previous.playedMs, listen.playedMs), ended = previous.ended || listen.ended) }
    }

    private suspend fun mergeSnapshot(incoming: SyncSnapshot) {
        require(incoming.version == 1) { "Unsupported sync protocol" }
        require(incoming.deviceId != deviceId()) { "Cannot synchronize this device with itself" }
        val retained = store.read<SyncSnapshot>("sync:received:${incoming.deviceId}")
        val merged = incoming.copy(
            tracks = (incoming.tracks + retained?.tracks.orEmpty()).distinctBy { it.key },
            favorites = (retained?.favorites.orEmpty() + incoming.favorites).groupBy { it.trackKey }.values.map { versions ->
                versions.maxBy { it.revision }
            },
            ratings = (retained?.ratings.orEmpty() + incoming.ratings).groupBy { it.trackKey }.values.map { versions ->
                versions.maxBy { it.revision }
            },
            playlists = (retained?.playlists.orEmpty() + incoming.playlists).groupBy { it.id }.values.map { versions ->
                versions.maxBy { it.revision }
            },
            savedQueues = (retained?.savedQueues.orEmpty() + incoming.savedQueues).groupBy { it.id }.values.map { versions ->
                versions.maxBy { it.revision }
            },
            // Versions up to 0.35 kept waiting listens here.
            listens = (retained?.listens.orEmpty() + incoming.listens).combined())
        val waiting = waitingSongs(incoming.deviceId)
        // Songs shared only for a playback transfer are dropped once nothing synced refers to them.
        val references = (merged.favorites.map { it.trackKey } + merged.ratings.map { it.trackKey } + merged.listens.map { it.trackId } +
            merged.playlists.flatMap { it.trackKeys } + merged.savedQueues.flatMap { it.trackKeys }).toSet() + waiting + incoming.tracks.map { it.key }
        val snapshot = merged.copy(tracks = merged.tracks.filter { it.key in references })
        val tracks = library.tracks()
        val ownDeviceId = deviceId()
        val tracksById = tracks.associateBy { it.id }
        val mappings = store.list<TrackMapping>("sync-mappings").filter { it.peerDeviceId == snapshot.deviceId }.associateBy { it.remoteTrackKey }
        val serverTracks = tracks.flatMap { track -> track.sources.filter { it.kind == SourceKind.SERVER }.map { it.id to track } }
            .groupBy({ it.first }, { it.second })
        val identifiedTracks = tracks.mapNotNull { track -> identity(track.metadata)?.let { it to track } }
            .groupBy({ it.first }, { it.second })
        val contentIds = mutableMapOf<String, AudioContentId?>()
        val matched = snapshot.tracks.associate { remote ->
            val serverMatches = remote.serverSourceIds.flatMap { serverTracks[it].orEmpty() }.distinctBy { it.id }
            val match = when {
                mappings[remote.key] != null -> tracksById[mappings.getValue(remote.key).localTrackId]
                remote.deviceKeys[ownDeviceId] != null -> tracksById[remote.deviceKeys.getValue(ownDeviceId)]
                serverMatches.size == 1 -> serverMatches.single()
                serverMatches.isNotEmpty() -> null
                else -> identity(remote.metadata)?.let { identifiedTracks[it] }.orEmpty()
                    .filter { abs(it.metadata.durationMs - remote.metadata.durationMs) <= 2_000 }.singleOrNull()
                    ?: if (remote.contentIds.isEmpty()) null else tracks.filter { track ->
                        abs(track.metadata.durationMs - remote.metadata.durationMs) <= 2_000 &&
                            track.sources.any { source -> source.kind != SourceKind.SERVER && source.available &&
                                (source.indexedSize == 0L || remote.contentIds.any { it.size == source.indexedSize }) } &&
                            contentIds(track, contentIds).any { it in remote.contentIds }
                    }.singleOrNull()
            }
            remote.key to match?.id
        }
        store.transaction {
            val local = createSnapshot()
            val favorites = local.favorites.associateBy { it.trackKey }.toMutableMap()
            val ratings = local.ratings.associateBy { it.trackKey }.toMutableMap()
            val playlists = local.playlists.associateBy { it.id }.toMutableMap()
            val savedQueues = local.savedQueues.associateBy { it.id }.toMutableMap()
            val revisions = snapshot.favorites.map { it.revision } + snapshot.ratings.map { it.revision } + snapshot.playlists.map { it.revision } +
                snapshot.savedQueues.map { it.revision }
            require(revisions.all { it.counter in 0 until Long.MAX_VALUE && it.deviceId.isNotBlank() } &&
                snapshot.ratings.all { it.rating in 0..5 }) {
                "Invalid sync revision"
            }
            val counter = maxOf(store.read<Long>("sync:clock") ?: 0, revisions.maxOfOrNull { it.counter } ?: 0)
            store.put("sync:clock", "sync-settings", counter)
            val suppressedListens = store.list<String>("listen-suppressed").toSet()
            val sharedListens = snapshot.listens.filter { it.id !in suppressedListens }.groupBy { it.trackId }
            store.put("sync:received:${snapshot.deviceId}", "sync-received", snapshot.copy(
                tracks = snapshot.tracks.map { it.copy(metadata = it.metadata.copy(folder = "")) },
                listens = emptyList()))
            for (previous in unmatched().filter { it.peerDeviceId == snapshot.deviceId })
                store.database.records().delete("sync:unmatched:${snapshot.deviceId}:${previous.track.key}")
            for (previous in pendingFolders().filter { it.peerDeviceId == snapshot.deviceId })
                store.database.records().delete("sync:pending-folder:${snapshot.deviceId}:${previous.playlistId}")
            for (remote in snapshot.tracks.filter { matched[it.key] == null })
                store.put("sync:unmatched:${snapshot.deviceId}:${remote.key}", "sync-unmatched",
                    SyncUnmatched(snapshot.deviceId, remote.copy(metadata = remote.metadata.copy(folder = ""))))
            for (remote in snapshot.tracks) matched[remote.key]?.let { localId ->
                store.put("sync:mapping:${snapshot.deviceId}:${remote.key}", "sync-mappings", TrackMapping(snapshot.deviceId, remote.key, localId))
            }
            for (favorite in snapshot.favorites) matched[favorite.trackKey]?.let { localId ->
                val previous = favorites[localId]
                if (previous != null && favorite.revision > previous.revision) {
                    if (previous.favorite != favorite.favorite) {
                        if (serverChanges != null) serverChanges.setFavorite(localId, favorite.favorite)
                        else library.setFavorite(localId, favorite.favorite)
                    }
                    val applied = favorite.copy(trackKey = localId)
                    store.put("sync:favorite:$localId", "sync-favorites", applied)
                    favorites[localId] = applied
                }
            }
            for (rating in snapshot.ratings) matched[rating.trackKey]?.let { localId ->
                val previous = ratings[localId]
                if (previous != null && rating.revision > previous.revision) {
                    if (previous.rating != rating.rating) {
                        if (serverChanges != null) serverChanges.setRating(localId, rating.rating)
                        else library.setRating(localId, rating.rating)
                    }
                    val applied = rating.copy(trackKey = localId)
                    store.put("sync:rating:$localId", "sync-ratings", applied)
                    ratings[localId] = applied
                }
            }
            for (track in sharedListens.keys + waiting) {
                val key = waitingListens(snapshot.deviceId, track)
                val shared = sharedListens[track].orEmpty()
                val listens = if (track in waiting) (store.read<List<Listen>>(key).orEmpty() + shared).combined() else shared
                val localId = matched[track]
                if (localId != null) {
                    importListens(listens, localId, snapshot.deviceId)
                    if (track in waiting) store.database.records().delete(key)
                } else if (shared.isNotEmpty()) store.put(key, WAITING_LISTENS, listens.map { it.copy(metadata = it.metadata.copy(folder = "")) })
            }
            suspend fun applyPlaylist(playlist: SyncPlaylist, localTrackKeys: List<String>): Boolean {
                val existing = store.read<Playlist>("playlist:${playlist.id}")
                if (existing?.server != null) return false
                if (playlist.deleted) {
                    store.database.records().delete("playlist:${playlist.id}")
                    store.put("sync:playlist:${playlist.id}", "sync-playlists", playlist)
                    playlists[playlist.id] = playlist
                    return true
                }
                val folder = playlist.folderToken?.let { store.read<FolderMapping>("sync:folder:$it")?.folder }
                if (playlist.folderToken != null && folder == null) {
                    store.put("sync:pending-folder:${snapshot.deviceId}:${playlist.id}", "sync-pending-folders",
                        SyncFolderRequest(snapshot.deviceId, playlist.id, playlist.name, playlist.folderToken))
                    return false
                }
                val localPlaylist = Playlist(playlist.id, playlist.name, localTrackKeys,
                    autoDownload = existing?.autoDownload ?: false, rule = playlist.rule?.copy(folder = folder),
                    description = playlist.description, shuffle = playlist.shuffle, sort = playlist.sort, descending = playlist.descending).let { local ->
                        val now = kotlin.time.Clock.System.now().toEpochMilliseconds()
                        val changed = existing == null || existing.name != local.name || existing.trackIds != local.trackIds ||
                            existing.rule != local.rule || existing.description != local.description
                        local.copy(createdAt = existing?.createdAt ?: now, updatedAt = if (changed) now else existing?.updatedAt ?: now,
                            playedAt = existing?.playedAt ?: 0)
                    }
                store.put("playlist:${playlist.id}", "playlists", localPlaylist)
                val applied = playlist.copy(trackKeys = if (playlist.rule == null) localPlaylist.trackIds else emptyList())
                store.put("sync:playlist:${playlist.id}", "sync-playlists", applied)
                playlists[playlist.id] = applied
                return true
            }
            for (playlist in snapshot.playlists) {
                val previous = playlists[playlist.id]
                if (previous?.revision == playlist.revision) continue
                val mappedTracks = playlist.trackKeys.map { matched[it] }
                if (mappedTracks.any { it == null } || playlist.rule?.folder != null) continue
                val concurrent = previous != null && previous.revision.deviceId != playlist.revision.deviceId &&
                    (previous.seen[playlist.revision.deviceId] ?: 0) < playlist.revision.counter &&
                    (playlist.seen[previous.revision.deviceId] ?: 0) < previous.revision.counter
                if (concurrent) {
                    val loser = if (playlist.revision > previous!!.revision) previous else playlist
                    val localKeys = if (loser === previous) previous.trackKeys else mappedTracks.filterNotNull()
                    if (!loser.deleted) applyPlaylist(loser.copy(
                        id = "${playlist.id}-conflict-${loser.revision.deviceId}-${loser.revision.counter}",
                        name = "${loser.name} (conflict copy)"), localKeys)
                }
                if (previous == null || playlist.revision > previous.revision) {
                    val winner = if (concurrent) playlist.copy(seen = observed(playlist.seen, previous!!.revision)) else playlist
                    applyPlaylist(winner, mappedTracks.filterNotNull())
                } else if (concurrent) {
                    val winner = previous.copy(seen = observed(previous.seen, playlist.revision))
                    store.put("sync:playlist:${winner.id}", "sync-playlists", winner)
                    playlists[winner.id] = winner
                }
            }
            for (queue in snapshot.savedQueues) {
                require(queue.kind != SavedQueueKind.RECOVERY && queue.capturedAt >= 0 && queue.sections.size == queue.trackKeys.size &&
                    (queue.lastInsertedIndex == null || queue.lastInsertedIndex in queue.trackKeys.indices)) { "Invalid shared queue snapshot" }
                val previous = savedQueues[queue.id]
                if (previous != null && queue.revision <= previous.revision) continue
                if (queue.deleted) {
                    store.database.records().delete("saved-queue:${queue.id}")
                    store.put("sync:saved-queue:${queue.id}", "sync-saved-queues", queue)
                    savedQueues[queue.id] = queue
                    continue
                }
                val mappedTracks = queue.trackKeys.map { matched[it] }
                if (mappedTracks.any { it == null }) continue
                require(queue.repeatPlays == null || queue.repeatMode == RepeatMode.ONE && queue.repeatPlays > 0) {
                    "Invalid queue repeat count"
                }
                require((!queue.albumShuffled || queue.unshuffledIndices != null) && queue.unshuffledIndices?.let { indices ->
                    indices.size == queue.trackKeys.size && indices.toSet() == queue.trackKeys.indices.toSet()
                } != false) { "Invalid saved queue shuffle order" }
                val existing = store.read<SavedQueue>("saved-queue:${queue.id}")?.snapshot
                val occurrences = existing?.entries.orEmpty().groupBy { it.trackId }.mapValues { it.value.toMutableList() }
                val entries = mappedTracks.filterNotNull().mapIndexed { index, trackId ->
                    (occurrences[trackId]?.takeIf { it.isNotEmpty() }?.removeAt(0) ?: QueueEntry(Uuid.random().toString(), trackId))
                        .copy(section = queue.sections[index])
                }
                val retainedCurrent = existing?.currentEntryId?.takeIf { id -> entries.any { it.id == id } }
                val localQueue = SavedQueue(queue.id, queue.name, QueueSnapshot(entries, currentEntryId = retainedCurrent ?: entries.firstOrNull()?.id,
                    positionMs = if (retainedCurrent != null) existing.positionMs else 0,
                    repeatMode = queue.repeatMode, repeatPlays = queue.repeatPlays,
                    unshuffledEntryIds = queue.unshuffledIndices?.map { entries[it].id }, albumShuffled = queue.albumShuffled,
                    contextName = queue.contextName, origin = queue.origin?.takeIf { it.tab != LibraryTab.FOLDERS },
                    lastInsertedEntryId = queue.lastInsertedIndex?.let { entries[it].id }), kind = queue.kind, capturedAt = queue.capturedAt)
                store.put("saved-queue:${queue.id}", "saved-queues", localQueue)
                for (record in store.database.records().list("queues")) {
                    val active = store.json.decodeFromString<QueueSnapshot>(record.value)
                    if (active.selectedSavedQueueId == queue.id) store.put(record.key, "queues",
                        localQueue.snapshot.copy(selectedSavedQueueId = queue.id.takeIf { queue.kind == SavedQueueKind.LIVE }))
                }
                val applied = queue.copy(trackKeys = entries.map { it.trackId })
                store.put("sync:saved-queue:${queue.id}", "sync-saved-queues", applied)
                savedQueues[queue.id] = applied
            }
        }
    }

    private suspend fun importListens(listens: List<Listen>, localId: String, peerDeviceId: String) {
        for (listen in listens) {
            require(listen.hasValidTimes) { "Invalid listening history" }
            val previous = store.read<Listen>("listen:${listen.id}")
            val imported = previous?.copy(listenedMs = maxOf(previous.listenedMs, listen.listenedMs),
                playedMs = maxOf(previous.playedMs, listen.playedMs), ended = previous.ended || listen.ended)
                ?: listen.copy(trackId = localId, metadata = listen.metadata.copy(folder = ""), originDeviceId = listen.originDeviceId ?: peerDeviceId)
            // Progress relayed from the origin must reach other peers too, so it counts as newly arrived.
            if (imported != previous) store.put("listen:${listen.id}", "listens",
                imported.copy(importedAt = kotlin.time.Clock.System.now().toEpochMilliseconds()))
        }
    }

    internal companion object {
        const val WAITING_LISTENS = "sync-waiting-listens"
        private const val DAY_MS = 24L * 60 * 60 * 1_000
        /** A song's identity across devices from its MusicBrainz tags, or null when they are incomplete. */
        fun identity(metadata: TrackMetadata): String? {
            if (!metadata.recordingId.matches(musicBrainzId) || !metadata.releaseId.matches(musicBrainzId) || metadata.trackNumber <= 0 ||
                metadata.discNumber <= 0 || metadata.durationMs <= 0) return null
            return listOf(metadata.recordingId.lowercase(), metadata.releaseId.lowercase(), metadata.discNumber, metadata.trackNumber).joinToString(":")
        }
    }

    private fun observed(seen: Map<String, Long>, revision: SyncRevision): Map<String, Long> =
        seen + (revision.deviceId to maxOf(seen[revision.deviceId] ?: 0, revision.counter))
}
