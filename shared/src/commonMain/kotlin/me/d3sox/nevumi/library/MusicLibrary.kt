package me.d3sox.nevumi.library

import me.d3sox.nevumi.storage.MusicStore
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.measureTimedValue
import okio.ByteString.Companion.encodeUtf8
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.withLock
import kotlin.uuid.Uuid
import kotlin.math.abs
import me.d3sox.nevumi.queue.remapQueueTracks
import me.d3sox.nevumi.playlists.remapPlaylistTracks
import me.d3sox.nevumi.playlists.playlistedTrackIds
import me.d3sox.nevumi.downloads.remapDownloadedTrack
import me.d3sox.nevumi.downloads.DownloadStatus
import me.d3sox.nevumi.history.remapListeningHistory
import me.d3sox.nevumi.sftp.remapServerUploads
import me.d3sox.nevumi.history.Listen
import me.d3sox.nevumi.history.ListeningStatistics
import me.d3sox.nevumi.history.listeningStatistics

@Serializable
data class TrackMetadata(
    val title: String,
    val artist: String = "",
    val album: String = "",
    val durationMs: Long = 0,
    val genres: List<String> = emptyList(),
    val albumArtist: String = "",
    val trackNumber: Int = 0,
    val discNumber: Int = 1,
    val folder: String = "",
    val year: Int = 0,
    val recordingId: String = "",
    val releaseId: String = "",
    /** Each credited artist, when the tags or the server list several separately; [artist] stays the text to show. */
    val artists: List<String> = emptyList(),
) {
    /** Whether this song comes right after [previous] on the same album. */
    fun follows(previous: TrackMetadata): Boolean = album.isNotBlank() && album == previous.album && albumArtist == previous.albumArtist &&
        trackNumber > 0 && previous.trackNumber > 0 &&
        (if (discNumber == previous.discNumber) trackNumber == previous.trackNumber + 1 else discNumber == previous.discNumber + 1 && trackNumber == 1)
}

@Serializable
data class Track(val id: String, val metadata: TrackMetadata, val sources: List<TrackSource>, val favorite: Boolean = false,
    val addedAt: Long = 0, val rating: Int = 0)

val Track.recentAt: Long get() = sources.filter { it.kind == SourceKind.LOCAL && it.modifiedAt > 0 }
    .maxOfOrNull { it.modifiedAt } ?: addedAt

@Serializable
enum class LibrarySort { TITLE, ARTIST, ALBUM, RECENT, RATING, PLAY_COUNT, LAST_PLAYED }

@Serializable
data class LibraryQuery(val text: String = "", val album: String? = null, val artist: String? = null,
    val albumArtist: String? = null, val genre: String? = null, val favoritesOnly: Boolean = false,
    val sort: LibrarySort = LibrarySort.TITLE, val descending: Boolean = false,
    val sourceKind: SourceKind? = null, val folder: String? = null,
    val yearFrom: Int? = null, val yearTo: Int? = null,
    val durationFromMs: Long? = null, val durationToMs: Long? = null,
    val availableOnly: Boolean = false, val limit: Int? = null,
    val ratingFrom: Int? = null, val ratingTo: Int? = null,
    val playCountFrom: Int? = null, val playCountTo: Int? = null,
    val lastPlayedWithinDays: Int? = null, val notPlayedWithinDays: Int? = null,
    val notOnServer: Boolean = false, val notInPlaylist: Boolean = false) {
    init {
        require(limit == null || limit > 0) { "Song limit must be positive" }
        require(yearFrom == null || yearFrom >= 0) { "Year cannot be negative" }
        require(yearTo == null || yearTo >= 0) { "Year cannot be negative" }
        require(yearFrom == null || yearTo == null || yearFrom <= yearTo) { "Start year must precede end year" }
        require(durationFromMs == null || durationFromMs >= 0) { "Duration cannot be negative" }
        require(durationToMs == null || durationToMs >= 0) { "Duration cannot be negative" }
        require(durationFromMs == null || durationToMs == null || durationFromMs <= durationToMs) { "Minimum duration must not exceed maximum duration" }
        require(ratingFrom == null || ratingFrom in 0..5) { "Rating must be between zero and five" }
        require(ratingTo == null || ratingTo in 0..5) { "Rating must be between zero and five" }
        require(ratingFrom == null || ratingTo == null || ratingFrom <= ratingTo) { "Minimum rating must not exceed maximum rating" }
        require(playCountFrom == null || playCountFrom >= 0) { "Play count cannot be negative" }
        require(playCountTo == null || playCountTo >= 0) { "Play count cannot be negative" }
        require(playCountFrom == null || playCountTo == null || playCountFrom <= playCountTo) { "Minimum play count must not exceed maximum play count" }
        require(lastPlayedWithinDays == null || lastPlayedWithinDays > 0) { "Choose a positive number of days" }
        require(notPlayedWithinDays == null || notPlayedWithinDays > 0) { "Choose a positive number of days" }
    }
}

/** [playlisted] holds the songs in any regular playlist, which [LibraryQuery.notInPlaylist] leaves out. */
fun filterTracks(tracks: List<Track>, query: LibraryQuery, statistics: Map<String, ListeningStatistics> = emptyMap(),
    now: Long = Clock.System.now().toEpochMilliseconds(), playlisted: Set<String> = emptySet()): List<Track> = tracks.filter { track ->
    val metadata = track.metadata
    (query.text.isEmpty() || listOf(metadata.title, metadata.artist, metadata.album, metadata.albumArtist).plus(metadata.genres)
        .any { it.contains(query.text, ignoreCase = true) }) &&
        (query.album == null || metadata.album.equals(query.album, ignoreCase = true)) &&
        (query.artist == null || metadata.artist.equals(query.artist, ignoreCase = true)) &&
        (query.albumArtist == null || metadata.albumArtist.ifBlank { metadata.artist }.equals(query.albumArtist, ignoreCase = true)) &&
        (query.genre == null || metadata.genres.any { it.equals(query.genre, ignoreCase = true) }) && (!query.favoritesOnly || track.favorite) &&
        (query.folder == null || metadata.folder == query.folder) &&
        (query.yearFrom == null || metadata.year >= query.yearFrom) &&
        (query.yearTo == null || metadata.year <= query.yearTo) &&
        (query.durationFromMs == null || metadata.durationMs >= query.durationFromMs) &&
        (query.durationToMs == null || metadata.durationMs <= query.durationToMs) &&
        (query.ratingFrom == null || track.rating >= query.ratingFrom) &&
        (query.ratingTo == null || track.rating <= query.ratingTo) &&
        (query.playCountFrom == null || (statistics[track.id]?.playCount ?: 0) >= query.playCountFrom) &&
        (query.playCountTo == null || (statistics[track.id]?.playCount ?: 0) <= query.playCountTo) &&
        (query.lastPlayedWithinDays == null || statistics[track.id]?.lastPlayedAt?.let { it >= now - query.lastPlayedWithinDays * 86_400_000L } == true) &&
        (query.notPlayedWithinDays == null || statistics[track.id]?.lastPlayedAt?.let { it < now - query.notPlayedWithinDays * 86_400_000L } != false) &&
        (!query.availableOnly || track.sources.any { it.available }) &&
        (query.sourceKind == null || track.sources.any { it.kind == query.sourceKind }) &&
        (!query.notOnServer || track.sources.none { it.kind == SourceKind.SERVER && it.available }) &&
        (!query.notInPlaylist || track.id !in playlisted)
}.let { matching ->
    // Derive each sort key once per song instead of on every comparison; large libraries make that the main cost.
    class Row(val track: Track, val title: String, val group: String, val rank: Long)
    val rows = matching.map { track ->
        val metadata = track.metadata
        Row(track, if (query.sort == LibrarySort.ALBUM || query.sort == LibrarySort.RECENT) "" else metadata.title.lowercase(), when (query.sort) {
            LibrarySort.ARTIST -> metadata.artist.lowercase()
            LibrarySort.ALBUM -> metadata.album.lowercase()
            else -> ""
        }, when (query.sort) {
            LibrarySort.RECENT -> track.recentAt
            LibrarySort.RATING -> track.rating.toLong()
            LibrarySort.PLAY_COUNT -> (statistics[track.id]?.playCount ?: 0).toLong()
            LibrarySort.LAST_PLAYED -> statistics[track.id]?.lastPlayedAt ?: Long.MIN_VALUE
            else -> 0
        })
    }
    val comparator = when (query.sort) {
        LibrarySort.TITLE -> compareBy<Row> { it.title }
        LibrarySort.ARTIST -> compareBy<Row> { it.group }.thenBy { it.title }
        LibrarySort.ALBUM -> compareBy<Row> { it.group }.thenBy { it.track.metadata.discNumber }.thenBy { it.track.metadata.trackNumber }
        LibrarySort.RECENT -> compareByDescending<Row> { it.rank }
        LibrarySort.RATING, LibrarySort.PLAY_COUNT, LibrarySort.LAST_PLAYED -> compareByDescending<Row> { it.rank }.thenBy { it.title }
    }.thenBy { it.track.id }
    rows.sortedWith(if (query.descending) comparator.reversed() else comparator).let { ordered ->
        (query.limit?.let { ordered.take(it) } ?: ordered).map { it.track }
    }
}

class MusicLibrary(private val store: MusicStore) {
    private val decoded = kotlinx.coroutines.sync.Mutex()
    private var loaded = false
    private var cachedRevision: Long? = null
    private var cachedDeletions: Long? = null
    private val cachedByKey = HashMap<String, Track>()
    private var cachedTracks = emptyList<Track>()
    /** Every track, re-read only after a write to a track record; the revision check costs one indexed row. */
    private suspend fun loadTracks(): List<Track> = decoded.withLock { loadTracksLocked() }

    /**
     * After the first read only the records written since the cached revision are read and decoded, and the keys only when
     * something was deleted. One favorite or rating used to reread and compare every track record of a large library.
     */
    private suspend fun loadTracksLocked(): List<Track> {
        val revision = store.revision("tracks")
        if (loaded && revision == cachedRevision) return cachedTracks
        val deletions = store.revision("deleted:tracks")
        val since = cachedRevision
        val records = store.database.records()
        val incremental = loaded && since != null
        // A read canceled halfway leaves the cache partly updated, so it counts as unloaded until the read completes.
        loaded = false
        if (incremental && since != null) {
            for (record in records.changedSince("tracks", since)) cachedByKey[record.key] = store.json.decodeFromString<Track>(record.value)
            if (deletions != cachedDeletions) cachedByKey.keys.retainAll(records.keys("tracks").toHashSet())
        } else {
            cachedByKey.clear()
            for (record in records.list("tracks")) cachedByKey[record.key] = store.json.decodeFromString<Track>(record.value)
        }
        cachedTracks = filterTracks(cachedByKey.values.toList(), LibraryQuery())
        cachedRevision = revision
        cachedDeletions = deletions
        // A transaction may roll back after this read, so its result is checked against the store again outside it.
        loaded = !store.inTransaction()
        return cachedTracks
    }
    internal suspend fun localFolderRules(): LocalFolderRules {
        val settings = store.read<me.d3sox.nevumi.settings.MusicSettings>("settings:music")
        return LocalFolderRules(settings?.includeFolders.orEmpty(), settings?.excludeFolders.orEmpty())
    }

    /**
     * The library after each change to a track, at most ten times a second while a scan writes continuously. A large library, which
     * takes longer to read and sort than a song takes to scan, comes less often, so that most of the time is left for the scan.
     */
    fun observe(): Flow<List<Track>> = store.database.records().observeRevision("tracks").distinctUntilChanged().conflate().transform {
        val (tracks, cost) = measureTimedValue { loadTracks() }
        emit(tracks)
        delay(maxOf(100.milliseconds, cost * 4))
    }

    internal suspend fun rememberLocalRoot(location: String) {
        store.put("library-root:${location.encodeUtf8().sha256().hex()}", "library-roots", LibraryRoot(location))
    }

    internal suspend fun localRoots(): List<String> = store.list<LibraryRoot>("library-roots").map { it.location }.sorted()

    /** Remembers a song the user chose directly, so it stays in the library even where the folder rules leave its folder out. */
    internal suspend fun rememberChosenSong(location: String) {
        store.put("chosen-song:${location.encodeUtf8().sha256().hex()}", "chosen-songs", ChosenSong(location))
    }

    internal suspend fun chosenSongs(): Set<String> = store.list<ChosenSong>("chosen-songs").mapTo(mutableSetOf()) { it.location }

    internal suspend fun localIndexStamp(location: String): String? = store.read("local-index:$location")

    internal suspend fun saveLocalIndexStamp(location: String, stamp: String) {
        store.put("local-index:$location", "local-index", stamp)
    }

    internal suspend fun localFolderStamp(): String {
        val settings = store.read<me.d3sox.nevumi.settings.MusicSettings>("settings:music")
        return store.json.encodeToString(listOf(settings?.includeFolders.orEmpty(), settings?.excludeFolders.orEmpty(), listOf("$LOCAL_INDEX_FORMAT")))
    }

    internal fun observeLocalRoots(): Flow<List<String>> = store.database.records().observe("library-roots").distinctUntilChanged()
        .map { records -> records.map { store.json.decodeFromString<LibraryRoot>(it.value).location }.sorted() }


    suspend fun tracks(query: String = ""): List<Track> = tracks(LibraryQuery(text = query))
    suspend fun tracks(query: LibraryQuery): List<Track> {
        val history = query.sort in setOf(LibrarySort.PLAY_COUNT, LibrarySort.LAST_PLAYED) || query.playCountFrom != null ||
            query.playCountTo != null || query.lastPlayedWithinDays != null || query.notPlayedWithinDays != null
        val tracks = loadTracks()
        return if (query == LibraryQuery()) tracks else filterTracks(tracks, query,
            if (history) listeningStatistics(store.list<Listen>("listens")) else emptyMap(),
            playlisted = if (query.notInPlaylist) playlistedTrackIds(store.list("playlists")) else emptySet())
    }
    suspend fun importTrack(metadata: TrackMetadata, source: TrackSource, linkTo: String? = null): Track = store.transaction {
        val owner = store.read<SourceOwner>("source-owner:${source.id}")
        val existing = if (linkTo != null) requireNotNull(findTrack(linkTo)) { "Linked track is missing" } else
            owner?.let { findTrack(it.trackId) } ?: matchingTrack(metadata, source)
        val refreshed = existing == null || (source.kind != SourceKind.DOWNLOAD && existing.sources.any { it.id == source.id })
        val track = (existing ?: Track(Uuid.random().toString(), metadata, emptyList(), addedAt = Clock.System.now().toEpochMilliseconds())).copy(
            metadata = if (refreshed) metadata else requireNotNull(existing).metadata,
            sources = existing?.sources.orEmpty().filterNot { it.id == source.id } + source)
        store.put("track:${track.id}", "tracks", track)
        store.put("source-owner:${source.id}", "source-owners", SourceOwner(track.id))
        rememberRecording(track)
        track
    }

    // MusicBrainz recording id (lowercase) to track ids, so a first import does not scan the whole library per song.
    private var recordings: MutableMap<String, MutableSet<String>>? = null
    private suspend fun rememberRecording(track: Track) = decoded.withLock {
        val id = track.metadata.recordingId.takeIf { it.isNotBlank() }?.lowercase() ?: return@withLock
        recordings?.getOrPut(id) { mutableSetOf() }?.add(track.id)
    }
    private suspend fun recordingCandidates(recordingId: String): List<Track> {
        val ids = decoded.withLock {
            val index = recordings ?: HashMap<String, MutableSet<String>>().also { index ->
                for (track in loadTracksLocked()) {
                    track.metadata.recordingId.takeIf { it.isNotBlank() }?.let { index.getOrPut(it.lowercase()) { mutableSetOf() }.add(track.id) }
                }
                recordings = index
            }
            index[recordingId.lowercase()].orEmpty().toList()
        }
        return ids.mapNotNull { findTrack(it) }
    }

    private suspend fun matchingTrack(metadata: TrackMetadata, source: TrackSource): Track? {
        val counterpart = when (source.kind) {
            SourceKind.LOCAL -> SourceKind.SERVER
            SourceKind.SERVER -> SourceKind.LOCAL
            SourceKind.DOWNLOAD, SourceKind.YOUTUBE, SourceKind.SOUNDCLOUD, SourceKind.RADIO, SourceKind.PODCAST -> return null
        }
        fun identified(value: TrackMetadata) = value.recordingId.matches(musicBrainzId) && value.releaseId.matches(musicBrainzId) &&
            value.trackNumber > 0 && value.discNumber > 0 && value.durationMs > 0
        if (!identified(metadata)) return null
        return recordingCandidates(metadata.recordingId).singleOrNull { track ->
            val other = track.metadata
            track.sources.any { it.kind == counterpart } && identified(other) &&
                metadata.recordingId.equals(other.recordingId, ignoreCase = true) &&
                metadata.releaseId.equals(other.releaseId, ignoreCase = true) &&
                metadata.discNumber == other.discNumber && metadata.trackNumber == other.trackNumber &&
                abs(metadata.durationMs - other.durationMs) <= 2_000
        }
    }

    // A server song with the byte size, title, artist and length of a separate local song is the same file uploaded to the server.
    // Returns (server track, local track) pairs of available copies; a file with several possible copies on either side stays separate.
    // Songs tagged with different albums or MusicBrainz ids are distinct editions and stay separate too.
    internal suspend fun sameFileCopies(): List<Pair<String, String>> {
        val tracks = tracks()
        fun differs(a: String, b: String) = a.isNotBlank() && b.isNotBlank() && !a.trim().equals(b.trim(), ignoreCase = true)
        fun conflicting(a: TrackMetadata, b: TrackMetadata) = differs(a.album, b.album) ||
            differs(a.recordingId, b.recordingId) || differs(a.releaseId, b.releaseId)
        fun files(kind: SourceKind, other: SourceKind) = tracks.filter { track -> track.sources.none { it.kind == other } }
            .filter { it.metadata.durationMs > 0 }
            .mapNotNull { track -> track.sources.firstOrNull { it.kind == kind && it.available && it.indexedSize > 0 }?.let {
                Triple(it.indexedSize, track.metadata.title.trim().lowercase(), track.metadata.artist.trim().lowercase()) to track } }
            .groupBy({ it.first }, { it.second })
        val local = files(SourceKind.LOCAL, SourceKind.SERVER)
        return files(SourceKind.SERVER, SourceKind.LOCAL).mapNotNull { (file, servers) ->
            val server = servers.singleOrNull() ?: return@mapNotNull null
            val copy = local[file]?.singleOrNull() ?: return@mapNotNull null
            if (abs(server.metadata.durationMs - copy.metadata.durationMs) <= 2_000 && !conflicting(server.metadata, copy.metadata))
                server.id to copy.id else null
        }
    }

    suspend fun setFavorite(trackId: String, favorite: Boolean) = store.transaction {
        val track = requireNotNull(findTrack(trackId)) { "Track is missing" }
        store.put("track:$trackId", "tracks", track.copy(favorite = favorite))
    }

    suspend fun setFavorites(values: Map<String, Boolean>) {
        // Bound write locks while notifying observers once per batch, rather than once per song.
        for (batch in values.entries.chunked(100)) store.transaction {
            batch.forEach { (id, favorite) -> setFavorite(id, favorite) }
        }
    }

    suspend fun setRating(trackId: String, rating: Int) = store.transaction {
        require(rating in 0..5) { "Choose a rating from one to five stars, or zero to clear it" }
        val track = requireNotNull(findTrack(trackId)) { "Track is missing" }
        store.put("track:$trackId", "tracks", track.copy(rating = rating))
    }

    suspend fun findTrack(id: String): Track? = store.read("track:$id")

    /** Where a long song was left, kept on this device only: backups and paired devices leave these out. */
    suspend fun songPosition(trackId: String): Long? = store.read<SongPosition>("song-position:$trackId")?.positionMs
    /**
     * Remembers [positionMs] for [trackId], or forgets it for null. A song removed meanwhile, such as one linked into another, gets
     * no new position, and neither does one saved for [generation] after [forgetSongPositions] started a new one.
     */
    suspend fun rememberSongPosition(trackId: String, positionMs: Long?, generation: Long = songPositionGeneration) = store.transaction {
        if (positionMs == null) store.database.records().delete("song-position:$trackId")
        else if (generation == songPositionGeneration && findTrack(trackId) != null)
            store.put("song-position:$trackId", "song-positions", SongPosition(trackId, positionMs))
    }
    suspend fun forgetSongPositions() = store.transaction {
        songPositionGeneration++
        store.database.records().deleteKind("song-positions")
    }
    /** Counts [forgetSongPositions] calls, so a position read before one is not saved after it. */
    @kotlin.concurrent.Volatile var songPositionGeneration = 0L
        private set
    /** Changes with every song write, so callers can skip work over an unchanged library. */
    internal suspend fun revision(): Long = store.revision("tracks")
    internal suspend fun trackForSource(sourceId: String): Track? =
        store.read<SourceOwner>("source-owner:$sourceId")?.let { findTrack(it.trackId) }

    /**
     * Deletes the songs that only stream from YouTube or SoundCloud, which the library views leave out, when no other record refers to them,
     * and returns their IDs. Playing or queueing such a list keeps a song for each of its entries, which would otherwise pile up.
     * Any record naming a song keeps it, such as a queue, playlist, listen or download, so new kinds of reference need no change here.
     * Reading every record takes a moment in a large library while such songs pile up slowly, so this runs at most once a week.
     */
    internal suspend fun removeUnusedStreamedTracks(now: Long = Clock.System.now().toEpochMilliseconds()): Set<String> = store.transaction {
        if (now - (store.read<Long>("youtube-cleanup") ?: 0) in 0..<7 * 24 * 3_600_000L) return@transaction emptySet()
        store.put("youtube-cleanup", "maintenance", now)
        // A favorite or rating is kept in the song itself. A play or a saved playlist imports its songs a moment before it refers to them,
        // so songs from the last day wait for a later cleanup.
        // Radio stations and podcast episodes that were played are kept outside the library the same way.
        val candidates = loadTracks().filter { track -> !track.inLibrary && !track.favorite && track.rating == 0 &&
            now - track.addedAt >= 24 * 3_600_000L }
        if (candidates.isEmpty()) return@transaction emptySet()
        val referenced = HashSet<String>()
        // Collecting every ID in a record is much faster than searching it for each song; other IDs are searched for directly.
        val unusual = candidates.map { it.id }.filterNot(TRACK_ID::matches)
        for (kind in store.database.records().kinds() - setOf("tracks", "source-owners")) {
            for (record in store.database.records().list(kind)) {
                collectTrackIds(record.key, referenced)
                collectTrackIds(record.value, referenced)
                unusual.filterTo(referenced) { it in record.key || it in record.value }
            }
        }
        val unused = candidates.filter { it.id !in referenced }
        for (track in unused) {
            store.database.records().delete("track:${track.id}")
            track.sources.forEach { source ->
                if (store.read<SourceOwner>("source-owner:${source.id}")?.trackId == track.id) store.database.records().delete("source-owner:${source.id}")
            }
        }
        unused.mapTo(HashSet()) { it.id }
    }

    private val copyEdits = MutableStateFlow(emptyList<Set<String>>())
    /**
     * Runs [block], which edits the copies of [trackIds] one after another, once no other one is at work on these songs, so a save and an
     * undo can't each change a different copy. When a later copy fails it has to find the edits of the earlier ones, so until it ends
     * these songs can't be linked, which could change their ID, and the undo limits leave their edits alone.
     */
    internal suspend fun <T> editingCopies(trackIds: Set<String>, block: suspend () -> T): T {
        do { val others = copyEdits.first { edits -> edits.none { it.any(trackIds::contains) } } }
        while (!copyEdits.compareAndSet(others, others.plusElement(trackIds)))
        try {
            // Links that didn't see these songs above finish first.
            store.transaction { }
            return block()
        } finally { copyEdits.update { it.minusElement(trackIds) } }
    }
    internal fun isEditingCopies(trackId: String): Boolean = copyEdits.value.any { trackId in it }

    suspend fun linkTracks(keepId: String, otherId: String): Track = store.transaction {
        require(keepId != otherId) { "Choose another song to link" }
        // A station or episode linked into a song would make that song live or an episode, hiding seeking and library controls.
        require(listOf(keepId, otherId).none { id -> findTrack(id)?.let { it.isRadio || it.isPodcastEpisode } == true }) {
            "Stations and podcast episodes cannot be linked to songs"
        }
        merge(keepId, otherId, store.list("file-edits")).also { remapReferences(mapOf(otherId to keepId)) }
    }

    /**
     * Links (keep, other) pairs, such as local files and their uploaded server copies. Queues, playlists, the listening history
     * and the other collections are rewritten once per batch instead of once per pair. Pairs whose songs are gone, or busy
     * with a download or a file edit, are skipped for a later pass.
     */
    internal suspend fun linkTracks(pairs: List<Pair<String, String>>): List<Track> {
        val linked = mutableListOf<Track>()
        for (batch in pairs.chunked(200)) store.transaction {
            val edits = store.list<LocalFileEdit>("file-edits")
            val mapping = LinkedHashMap<String, String>()
            for ((keepId, otherId) in batch) {
                // A song merged away, or kept, earlier in the batch would leave references pointing at a removed song.
                if (keepId == otherId || keepId in mapping || otherId in mapping || otherId in mapping.values ||
                    findTrack(keepId) == null || findTrack(otherId) == null) continue
                linked += try { merge(keepId, otherId, edits) } catch (_: IllegalStateException) { continue }
                mapping[otherId] = keepId
            }
            remapReferences(mapping)
        }
        return linked
    }

    private suspend fun remapReferences(mapping: Map<String, String>) {
        remapQueueTracks(store, mapping)
        remapPlaylistTracks(store, mapping)
        remapListeningHistory(store, mapping)
        remapServerUploads(store, mapping)
        me.d3sox.nevumi.sync.remapPairedTracks(store, mapping)
        for ((from, to) in mapping) {
            val position = songPosition(from) ?: continue
            rememberSongPosition(from, null)
            if (songPosition(to) == null) rememberSongPosition(to, position)
        }
    }

    /** Merges [otherId] into [keepId]; the caller remaps the references to [otherId] in the same transaction. */
    private suspend fun merge(keepId: String, otherId: String, edits: List<LocalFileEdit>): Track {
        val keep = requireNotNull(findTrack(keepId)) { "Track is missing" }
        val other = requireNotNull(findTrack(otherId)) { "Track is missing" }
        val fileEdits = edits.filter { it.trackId == keepId || it.trackId == otherId }
        check(!isEditingCopies(keepId) && !isEditingCopies(otherId) && fileEdits.none { it.writing }) { "Finish or recover the file edit before linking these songs" }
        val downloaded = remapDownloadedTrack(store, otherId, keepId)
        val sources = (keep.sources + other.sources).distinctBy { it.id }
        val linked = keep.copy(sources = sources.filterNot { it.kind == SourceKind.DOWNLOAD } +
            if (downloaded?.status == DownloadStatus.COMPLETE && downloaded.path != null)
                listOf(TrackSource("download:$keepId", SourceKind.DOWNLOAD, downloaded.path,
                    indexedSize = sources.firstOrNull { it.kind == SourceKind.DOWNLOAD && it.location == downloaded.path }?.indexedSize ?: 0)) else emptyList(), favorite = keep.favorite || other.favorite,
            addedAt = minOf(keep.addedAt, other.addedAt), rating = keep.rating.takeIf { it > 0 } ?: other.rating)
        store.put("track:$keepId", "tracks", linked)
        linked.sources.forEach { source -> store.put("source-owner:${source.id}", "source-owners", SourceOwner(keepId)) }
        sources.filter { it.kind == SourceKind.DOWNLOAD && it.id != "download:$keepId" }.forEach {
            store.database.records().delete("source-owner:${it.id}")
        }
        fileEdits.filter { it.trackId == otherId }.forEach { edit ->
            store.put("file-edit:${edit.id}", "file-edits", edit.copy(trackId = keepId))
        }
        store.database.records().delete("track:$otherId")
        return linked
    }

    internal suspend fun reserveLocalMove(trackId: String, location: String) = store.transaction {
        requireNotNull(findTrack(trackId)) { "Track is missing" }
        val key = "source-owner:local:$location"
        val owner = store.read<SourceOwner>(key)
        check(owner == null || owner.trackId == trackId) { "Another song uses that file name" }
        store.put(key, "source-owners", SourceOwner(trackId))
    }

    internal suspend fun releaseLocalMove(location: String, trackId: String) = store.transaction {
        val key = "source-owner:local:$location"
        if (store.read<SourceOwner>(key)?.trackId == trackId) store.database.records().delete(key)
    }

    internal suspend fun relocateLocalSource(trackId: String, sourceId: String, location: String) = store.transaction {
        val track = requireNotNull(findTrack(trackId)) { "Track is missing" }
        val source = requireNotNull(track.sources.firstOrNull { it.kind == SourceKind.LOCAL && (it.id == sourceId || it.location == location) }) { "Local source is missing" }
        val moved = source.copy(id = "local:$location", location = location, available = true)
        store.put("track:$trackId", "tracks", track.copy(sources = track.sources.filterNot { it.id == sourceId || it.id == moved.id } + moved))
        if (sourceId != moved.id) store.database.records().delete("source-owner:$sourceId")
        store.put("source-owner:${moved.id}", "source-owners", SourceOwner(trackId))
    }

    internal suspend fun relocateServerFile(trackId: String, sourceId: String, serverId: String, libraryId: Long,
        from: String, to: String) = store.transaction {
        val track = requireNotNull(findTrack(trackId)) { "Track is missing" }
        val source = requireNotNull(track.sources.firstOrNull { it.kind == SourceKind.SERVER && it.id.startsWith("server:$serverId:") &&
            it.fileLibraryId == libraryId && (it.id == sourceId || it.filePath == from || it.filePath == to) }) { "Server source is missing" }
        store.put("track:$trackId", "tracks", track.copy(sources = track.sources.map {
            if (it.id == source.id) it.copy(filePath = to, available = true) else it
        }))
    }

    internal suspend fun setSourceAvailability(sourceIds: Set<String>, available: Boolean) = store.transaction {
        if (sourceIds.isEmpty()) return@transaction
        tracks().forEach { track ->
            val sources = track.sources.map { if (it.id in sourceIds) it.copy(available = available) else it }
            if (sources != track.sources) store.put("track:${track.id}", "tracks", track.copy(sources = sources))
        }
    }

    internal suspend fun removeSource(trackId: String, sourceId: String) = store.transaction {
        val track = findTrack(trackId) ?: return@transaction
        store.put("track:$trackId", "tracks", track.copy(sources = track.sources.filterNot { it.id == sourceId }))
        if (store.read<SourceOwner>("source-owner:$sourceId")?.trackId == trackId)
            store.database.records().delete("source-owner:$sourceId")
    }
}

@Serializable
private data class LibraryRoot(val location: String)

@Serializable
private data class ChosenSong(val location: String)

@Serializable
private data class SourceOwner(val trackId: String)

@Serializable
private data class SongPosition(val trackId: String, val positionMs: Long)

internal val musicBrainzId = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
// Song IDs are random UUIDs, which Kotlin writes in lowercase.
private val TRACK_ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

/**
 * Adds every song ID in [text] to [ids], like [TRACK_ID]'s findAll. Android's regex engine copies the whole text for each match
 * findAll returns, so a record of a few megabytes with thousands of IDs kept the weekly cleanup busy for minutes.
 */
internal fun collectTrackIds(text: String, ids: MutableSet<String>) {
    var start = 0
    while (start + 36 <= text.length) {
        if (text.isTrackIdAt(start)) { ids += text.substring(start, start + 36); start += 36 } else start++
    }
}

private fun String.isTrackIdAt(start: Int): Boolean {
    for (offset in 0 until 36) {
        val char = this[start + offset]
        val valid = if (offset == 8 || offset == 13 || offset == 18 || offset == 23) char == '-' else char in '0'..'9' || char in 'a'..'f'
        if (!valid) return false
    }
    return true
}
