package me.d3sox.nevumi.backup

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.withContext
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.decodeStructure
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.okio.decodeFromBufferedSource
import kotlinx.serialization.json.okio.encodeToBufferedSink
import kotlinx.serialization.modules.SerializersModule
import me.d3sox.nevumi.history.Listen
import me.d3sox.nevumi.history.ListeningHistory
import me.d3sox.nevumi.history.Scrobbling
import me.d3sox.nevumi.history.ScrobblingService
import me.d3sox.nevumi.library.LibraryTab
import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.library.inLibrary
import me.d3sox.nevumi.library.TrackMetadata
import me.d3sox.nevumi.settings.HomeSectionId
import me.d3sox.nevumi.navidrome.NavidromeChanges
import me.d3sox.nevumi.navidrome.ServerProfile
import me.d3sox.nevumi.playback.AutoEqProfiles
import me.d3sox.nevumi.playlists.Playlist
import me.d3sox.nevumi.playlists.PlaylistSort
import me.d3sox.nevumi.playlists.Playlists
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.queue.SavedQueue
import me.d3sox.nevumi.queue.SavedQueueKind
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.settings.MusicSettings
import me.d3sox.nevumi.sftp.SftpConfiguration
import me.d3sox.nevumi.downloads.OfflineMusic
import me.d3sox.nevumi.downloads.TrackPins
import me.d3sox.nevumi.soundcloud.SoundCloudDownloads
import me.d3sox.nevumi.soundcloud.SoundCloudProfile
import me.d3sox.nevumi.storage.MusicStore
import me.d3sox.nevumi.sync.LibrarySync
import okio.Buffer
import okio.BufferedSink
import okio.ForwardingSource
import okio.Source
import okio.buffer
import okio.use
import kotlin.math.abs
import kotlin.time.Clock

/**
 * Writes the user's settings, playlists, saved queues, listening history, song flags, downloads and service profiles to one JSON
 * document and merges such a document back. A restore only adds and updates: it never removes anything.
 *
 * Years of listening history are too large to hold twice, so files are streamed and [history] should be the app's own instance,
 * which already holds the history.
 */
@OptIn(ExperimentalSerializationApi::class)
class MusicBackup(private val store: MusicStore, private val library: MusicLibrary = MusicLibrary(store),
    private val serverChanges: NavidromeChanges? = null, private val scrobbling: Scrobbling? = null,
    private val soundCloud: SoundCloudDownloads? = null, private val equalizer: AutoEqProfiles? = null,
    private val offline: OfflineMusic? = null,
    private val history: ListeningHistory = ListeningHistory(store, library),
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() }) {
    private val preferences = MusicPreferences(store)
    private val playlists = Playlists(store, library = library, history = history)
    private val queue = PlaybackQueue(store)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    val lastExportedAt = store.database.records().observeRevision("backup-metadata").map { store.read<Long>("backup:last-exported-at") }

    internal suspend fun recordSuccessfulExport() {
        store.put("backup:last-exported-at", "backup-metadata", clock())
    }

    /** Writes a backup of [sections] to [sink], song by song and listen by listen instead of through one text of the whole file. */
    suspend fun export(sink: BufferedSink, appVersion: String = "", sections: Set<BackupSection> = BackupSection.entries.toSet()) {
        require(sections.isNotEmpty()) { "Choose at least one backup section" }
        // One transaction, so a server import or device sync cannot add a playlist whose songs are missing from the song list read before it.
        val read = store.transaction { ExportRead(library.tracks(), playlists.all(), preferences.load(),
            if (BackupSection.LISTENING_HISTORY in sections) history.recorded() else emptyList(),
            if (BackupSection.SAVED_QUEUES in sections) queue.saved() else emptyList(),
            if (BackupSection.DOWNLOADS in sections) store.list<TrackPins>("pins").filter { MANUAL_DOWNLOAD in it.owners }.map { it.trackId }.toSet()
            else emptySet()) }
        val tracks = read.tracks.associateBy { it.id }
        // Android names local folders relative to its storage, like "Music/Sky", which looks like a server folder; a folder that
        // holds a song from this device is local however it is written.
        // A folder that also holds server songs is the server's, and stays valid on another device connected to it.
        fun folders(kind: SourceKind) = tracks.values.filter { track -> track.sources.any { it.kind == kind } }
            .mapNotNullTo(HashSet()) { it.metadata.folder.ifBlank { null } }
        val localFolders = folders(SourceKind.LOCAL) - folders(SourceKind.SERVER)
        fun isDeviceFolder(folder: String) = isDevicePath(folder) || folder in localFolders
        val storedPlaylists = read.playlists
        // Playlist IDs differ on every device, so a custom Playlists order names each playlist by its place in the backup.
        val playlistPositions = storedPlaylists.withIndex().associate { it.value.id to "$BACKUP_PLAYLIST${it.index}" }
        val storedSettings = read.settings
        val playlistOrder = if (BackupSection.PLAYLISTS in sections) storedSettings.collectionLayout(LibraryTab.PLAYLISTS).order
            .filterNot(::isDeviceFolder).map { playlistPositions[it] ?: it } else null
        // Folder rules name paths and permissions on this device, and scroll positions are transient.
        val settings = if (BackupSection.SETTINGS in sections) storedSettings.let { it.copy(includeFolders = emptyList(), excludeFolders = emptyList(), libraryPositions = emptyMap(),
            libraryFilter = it.libraryFilter.copy(folder = it.libraryFilter.folder?.takeUnless(::isDeviceFolder)),
            // A custom Folders order names local folders by their paths.
            collectionLayouts = it.collectionLayouts.mapValues { (tab, layout) ->
                val order = if (tab == LibraryTab.PLAYLISTS) playlistOrder.orEmpty() else layout.order.filterNot(::isDeviceFolder)
                layout.copy(order = order)
            }) }
            else null
        val listened = read.listens
        val downloads = BackupSection.DOWNLOADS in sections
        val playlists = if (BackupSection.PLAYLISTS in sections) storedPlaylists.map { playlist ->
            val rule = playlist.rule
            val autoDownload = downloads && playlist.autoDownload
            // A followed playlist's songs stream from YouTube Music, which gives them again.
            if (playlist.youTube != null) BackupPlaylist(playlist.name, description = playlist.description, shuffle = playlist.shuffle,
                sort = playlist.sort, descending = playlist.descending, youTube = playlist.youTube)
            // A rule on a local folder names a path on this device and matches nothing elsewhere, so it is kept as its current songs.
            else if (rule?.folder?.let(::isDeviceFolder) == true) BackupPlaylist(playlist.name, playlist.trackIds, null,
                playlist.description, playlist.shuffle, playlist.sort, playlist.descending, autoDownload = autoDownload)
            else BackupPlaylist(playlist.name, if (rule == null) playlist.trackIds else emptyList(), rule,
                playlist.description, playlist.shuffle, playlist.sort, playlist.descending, autoDownload = autoDownload)
        } else emptyList()
        val savedQueues = if (BackupSection.SAVED_QUEUES in sections) read.savedQueues.filter { it.kind != SavedQueueKind.RECOVERY }.map { saved ->
            // A queue played from a local folder is named after its path, which device sync also replaces.
            val folder = saved.snapshot.origin?.tab == LibraryTab.FOLDERS || isDeviceFolder(saved.snapshot.contextName)
            BackupSavedQueue(saved.name, saved.snapshot.copy(selectedSavedQueueId = null, origin = null,
                entries = saved.snapshot.entries.map { it.copy(origin = null) },
                contextName = if (folder) "Library" else saved.snapshot.contextName), saved.kind, saved.capturedAt)
        } else emptyList()
        val listens = if (BackupSection.LISTENING_HISTORY in sections) object : AbstractList<Listen>() {
            // Copied one at a time while the file is written, so a long history is not in memory twice.
            override val size get() = listened.size
            override fun get(index: Int) = listened[index].let { it.copy(importedAt = null, metadata = it.metadata.copy(folder = "")) }
        } else emptyList()
        val referenced = (tracks.values.filter { (BackupSection.FAVORITES in sections && it.favorite) ||
            (BackupSection.RATINGS in sections && it.rating != 0) }.map { it.id } + playlists.flatMap { it.trackKeys } +
            savedQueues.flatMap { saved -> saved.snapshot.entries.map { it.trackId } } + listened.map { it.trackId } + read.downloaded).toSet()
        val profiles = BackupSection.SERVICE_PROFILES in sections
        val document = BackupDocument(createdAt = clock(), appVersion = appVersion, settings = settings,
            playlistOrder = playlistOrder,
            tracks = referenced.mapNotNull { tracks[it] }.associate { it.id to it.toBackup().copy(
                favorite = BackupSection.FAVORITES in sections && it.favorite, rating = if (BackupSection.RATINGS in sections) it.rating else 0,
                downloaded = it.id in read.downloaded) },
            playlists = playlists, savedQueues = savedQueues, listens = listens,
            scrobblingProfiles = if (profiles) scrobbling?.profiles().orEmpty() else emptyList(),
            server = if (profiles) store.read<ServerProfile>("server:navidrome") else null,
            sftpProfiles = if (profiles) store.list<SftpConfiguration>("sftp-profiles") else emptyList(),
            // The other device learns again from sc-gate-dl whether it offers a browser viewer, as before profiles stopped storing its address.
            soundCloud = if (profiles) store.read<SoundCloudProfile>("soundcloud:profile")?.copy(browserViewer = false) else null,
            equalizerProfiles = if (BackupSection.EQUALIZER_PROFILES in sections) equalizer?.saved().orEmpty() else emptyList())
        withContext(Dispatchers.IO) { json.encodeToBufferedSink(document, sink) }
    }

    /** Copies the backup in [source]; throws [BackupFormatException] when it is not a backup this version can read. */
    suspend fun read(source: Source): BackupFile = withContext(Dispatchers.IO) {
        val file = BackupFile()
        // A newer version may store its data differently, so the version is checked before anything else is decoded. Checking while
        // copying also stops at the start of a large file of another kind.
        val header = file.sink().buffer().use { copy -> json.read(CopyingSource(source, copy), BackupHeader.serializer()) }
        if ((header.format as? JsonPrimitive)?.contentOrNull != BACKUP_FORMAT) throw BackupFormatException()
        val version = (header.version as? JsonPrimitive)?.intOrNull ?: throw BackupFormatException()
        if (version != BACKUP_VERSION) throw BackupFormatException(version)
        file
    }

    /** The sections [file] holds data for; throws [BackupFormatException] when its data is damaged. */
    suspend fun sections(file: BackupFile): Set<BackupSection> {
        var listens = false
        val document = decode(file) { listens = true }
        return document.sections() + if (listens) setOf(BackupSection.LISTENING_HISTORY) else emptySet()
    }

    /** Merges the data of [sections] from [file]; the backup's other data is left out. */
    suspend fun restore(file: BackupFile, sections: Set<BackupSection> = BackupSection.entries.toSet()): RestoreSummary {
        // Reads the listens too, so a damaged file is rejected before anything changes.
        val document = decode(file).only(sections)
        val matches = TrackMatcher(library.tracks())
        val local = document.tracks.mapNotNull { (key, track) -> matches.find(track)?.let { key to it } }.toMap()
        // A song missing here may be in several playlists, queues and listens; the summary counts it once.
        val unmatched = mutableSetOf<String>()
        fun localId(key: String): String? = local[key] ?: null.also { unmatched += key }

        val settings = document.settings?.let { restored ->
            // A backup from an older version may lack newer Home sections or sources; keep its order and add the missing ones.
            preferences.update { current -> restored.copy(includeFolders = current.includeFolders, excludeFolders = current.excludeFolders,
                libraryPositions = current.libraryPositions,
                collectionLayouts = if (document.playlistOrder != null) restored.collectionLayouts else restored.collectionLayouts +
                    (LibraryTab.PLAYLISTS to restored.collectionLayout(LibraryTab.PLAYLISTS).copy(order = current.collectionLayout(LibraryTab.PLAYLISTS).order)),
                homeSections = restored.homeSections.distinct() + HomeSectionId.entries.filterNot { it in restored.homeSections },
                sourcePriority = restored.sourcePriority.distinct().filter { it in SourceKind.prioritized } + SourceKind.prioritized.filterNot { it in restored.sourcePriority }) }
        } != null

        // The backup wins for the flags it sets; songs it leaves unflagged keep theirs.
        val current = library.tracks().associateBy { it.id }
        val favorites = mutableMapOf<String, Boolean>()
        val ratings = mutableMapOf<String, Int>()
        for ((key, track) in document.tracks.filter { it.value.favorite || it.value.rating != 0 }) {
            val id = localId(key) ?: continue
            val existing = current[id] ?: continue
            if (track.favorite && !existing.favorite) favorites[id] = true
            if (track.rating in 1..5 && track.rating != existing.rating) ratings[id] = track.rating
        }
        if (serverChanges != null) serverChanges.setFavorites(favorites) else library.setFavorites(favorites)
        for ((id, rating) in ratings) if (serverChanges != null) serverChanges.setRating(id, rating) else library.setRating(id, rating)

        var playlistsAdded = 0
        var playlistsMerged = 0
        var playlistsSkipped = 0
        var serverPlaylistsLackingSongs = 0
        var playlistDownloads = 0
        // Like a favorite, a backed-up automatic download turns the playlist's on, and one the backup lacks leaves it as it is.
        suspend fun restoreAutoDownload(backup: BackupPlaylist, playlist: Playlist) {
            if (backup.autoDownload && !playlist.autoDownload) { playlists.setAutoDownload(playlist.id, true); playlistDownloads++ }
        }
        val existingPlaylists = playlists.all()
        // Each compatible playlist already here stands in for one backed-up playlist of its name, so same-named playlists stay separate.
        // A smart playlist is compatible with the same rule. A server playlist is kept as the server has it, because adding to it
        // would push songs removed since the backup back to the server; the summary counts it when it lacks backed-up songs.
        val matched = mutableSetOf<String>()
        val restoredPlaylists = mutableMapOf<String, String>()
        for ((index, backup) in document.playlists.withIndex()) {
            val name = backup.name.trim().takeIf { it.isNotEmpty() } ?: continue
            backup.youTube?.let { link ->
                // Like other playlists, the backup wins for shuffle and order; YouTube Music keeps the name, description and songs.
                val followed = playlists.followed(link) ?: playlists.follow(link, name, backup.description, emptyList()).also { playlistsAdded++ }
                if (backup.shuffle != followed.shuffle) playlists.setShuffle(followed.id, backup.shuffle)
                if (backup.sort != followed.sort || backup.descending != followed.descending) playlists.setSort(followed.id, backup.sort, backup.descending)
                restoredPlaylists["$BACKUP_PLAYLIST$index"] = followed.id
                continue
            }
            val songs = if (backup.rule == null) backup.trackKeys.mapNotNull(::localId) else emptyList()
            // Among several candidates, the one with the same description and then the most shared songs is the same playlist.
            val existing = existingPlaylists.filter { playlist ->
                playlist.id !in matched && playlist.name.trim() == name && when {
                    backup.rule != null -> playlist.rule == backup.rule
                    playlist.rule != null || playlist.youTube != null -> false
                    else -> true
                }
            }.maxWithOrNull(compareBy<me.d3sox.nevumi.playlists.Playlist> { it.description == backup.description }
                .thenBy { candidate -> songs.count { it in candidate.trackIds } })
            if (existing != null) {
                matched += existing.id
                restoredPlaylists["$BACKUP_PLAYLIST$index"] = existing.id
                restoreAutoDownload(backup, existing)
                if (existing.server != null) {
                    if (!existing.trackIds.containsAll(songs)) serverPlaylistsLackingSongs++
                    continue
                }
                // The backup wins for the description, shuffle and order it sets, as it does for a playlist it creates.
                var changed = false
                if (backup.description.isNotBlank() && backup.description != existing.description) {
                    playlists.edit(existing.id, existing.name, backup.description); changed = true
                }
                if (backup.shuffle != existing.shuffle) { playlists.setShuffle(existing.id, backup.shuffle); changed = true }
                if (backup.sort != existing.sort || backup.descending != existing.descending) {
                    playlists.setSort(existing.id, backup.sort, backup.descending); changed = true
                }
                // Playlists may hold a song more than once, so only the occurrences the playlist lacks are added.
                val present = existing.trackIds.groupingBy { it }.eachCount().toMutableMap()
                val additions = songs.filter { id -> (present[id] ?: 0).let { count -> if (count > 0) { present[id] = count - 1; false } else true } }
                if (backup.rule == null && additions.isNotEmpty()) {
                    playlists.append(existing.id, additions); changed = true
                }
                if (changed) playlistsMerged++
                continue
            }
            // None of its songs are here, such as while the library is still being indexed; an empty copy would only stand in
            // the way of the playlist a later restore brings back.
            if (backup.rule == null && songs.isEmpty() && backup.trackKeys.isNotEmpty()) { playlistsSkipped++; continue }
            val created = if (backup.rule != null) playlists.createSmart(name, backup.rule) else playlists.create(name, songs)
            if (backup.description.isNotBlank()) playlists.edit(created.id, name, backup.description)
            if (backup.shuffle) playlists.setShuffle(created.id, true)
            if (backup.sort != PlaylistSort.CUSTOM || backup.descending) playlists.setSort(created.id, backup.sort, backup.descending)
            restoreAutoDownload(backup, created)
            restoredPlaylists["$BACKUP_PLAYLIST$index"] = created.id
            playlistsAdded++
        }
        // The restored custom Playlists order named playlists by their place in the backup; point it at the playlists here.
        document.playlistOrder?.let { order ->
            val mapped = order.mapNotNull { id ->
                if (id.startsWith(BACKUP_PLAYLIST)) restoredPlaylists[id] else id
            }
            preferences.update { restored ->
                val layout = restored.collectionLayout(LibraryTab.PLAYLISTS)
                if (layout.order == mapped) restored
                else restored.copy(collectionLayouts = restored.collectionLayouts + (LibraryTab.PLAYLISTS to layout.copy(order = mapped)))
            }
        }

        var savedQueues = 0
        val existingQueues = queue.saved()
        for (backup in document.savedQueues) {
            val entries = backup.snapshot.entries.mapNotNull { entry -> localId(entry.trackId)?.let { entry.copy(trackId = it, origin = null) } }
            // An edited or damaged file may repeat entry IDs, which the queue screens use as keys.
            if (entries.isEmpty() || backup.name.isBlank() || entries.distinctBy { it.id }.size != entries.size) continue
            val ids = entries.map { it.id }.toSet()
            val snapshot = backup.snapshot
            val currentKept = snapshot.currentEntryId in ids
            val restored = snapshot.copy(entries = entries,
                currentEntryId = if (currentKept) snapshot.currentEntryId else entries.first().id,
                positionMs = if (currentKept) snapshot.positionMs else 0,
                lastInsertedEntryId = snapshot.lastInsertedEntryId?.takeIf { it in ids },
                unshuffledEntryIds = snapshot.unshuffledEntryIds?.filter { it in ids }, origin = null, selectedSavedQueueId = null)
            val kind = if (backup.kind == SavedQueueKind.RECOVERY) SavedQueueKind.SNAPSHOT else backup.kind
            // Only an identical saved queue counts as restored; its position, sections and order matter as much as its songs.
            if (existingQueues.any { saved -> saved.name == backup.name.trim() && saved.kind == kind &&
                    saved.snapshot.copy(origin = null, selectedSavedQueueId = null, entries = saved.snapshot.entries.map { it.copy(origin = null) }) == restored }) continue
            queue.addSaved(backup.name, restored, kind, backup.capturedAt)
            savedQueues++
        }

        // Listens keep their song's tags, so songs no longer in the backup's library can still be matched.
        // They are read again here, once the songs are known, and saved as they are read.
        val listens = if (BackupSection.LISTENING_HISTORY in sections) history.import(channelFlow {
            decode(file) { trySendBlocking(it).getOrThrow() }
        }.mapNotNull { listen ->
            (local[listen.trackId] ?: matches.find(listen.metadata.toBackup()) ?: null.also { unmatched += listen.trackId })
                // An origin keeps restored listens from being scrobbled again; the import time shares them with paired devices.
                ?.let { listen.copy(trackId = it, originDeviceId = listen.originDeviceId ?: BACKUP_ORIGIN, importedAt = clock()) }
        }) else 0

        // Songs already on this device or already downloaded on their own need no download.
        val songDownloads = offline?.let { downloads ->
            val pinned = store.list<TrackPins>("pins").filter { MANUAL_DOWNLOAD in it.owners }.map { it.trackId }.toSet()
            val requested = document.tracks.filterValues { it.downloaded }.keys.mapNotNull(::localId).distinct().filter { id ->
                id !in pinned && current[id]?.sources?.none { it.kind == SourceKind.LOCAL && it.available } == true
            }
            if (requested.isNotEmpty()) downloads.request(requested)
            else if (playlistDownloads > 0) downloads.downloadPlaylists()
            requested.size
        } ?: 0

        val equalizerProfiles = equalizer?.let { profiles -> document.equalizerProfiles.count { profiles.restore(it) } } ?: 0

        val signIn = mutableListOf<SignInRequired>()
        var scrobblingProfiles = 0
        val existingScrobbling = scrobbling?.profiles().orEmpty().associateBy { it.id }
        for (profile in document.scrobblingProfiles) {
            val existing = existingScrobbling[profile.id]
            if (existing != null) {
                if (existing.enabled != profile.enabled) { scrobbling?.setEnabled(profile.id, profile.enabled); scrobblingProfiles++ }
            } else when (profile.service) {
                // Created again when the music server is connected.
                ScrobblingService.NAVIDROME -> Unit
                ScrobblingService.LISTENBRAINZ -> signIn += SignInRequired(BackupService.LISTENBRAINZ, profile.username)
                ScrobblingService.LASTFM -> signIn += SignInRequired(BackupService.LASTFM, profile.username)
            }
        }
        document.server?.takeIf { it != store.read<ServerProfile>("server:navidrome") }?.let {
            signIn += SignInRequired(BackupService.MUSIC_SERVER, "${it.username} · ${it.baseUrl}")
        }
        val sftp = store.list<SftpConfiguration>("sftp-profiles").map { it.id }.toSet()
        document.sftpProfiles.filter { it.id !in sftp }.forEach {
            signIn += SignInRequired(BackupService.SFTP, "${it.connection.username}@${it.connection.host}:${it.connection.port}")
        }
        val soundCloud = document.soundCloud?.let { soundCloud?.restore(it) } == true

        return RestoreSummary(settings, favorites.size, ratings.size, playlistsAdded, playlistsMerged, savedQueues, listens,
            equalizerProfiles, scrobblingProfiles, soundCloud, unmatched.size, signIn, playlistsSkipped,
            serverPlaylistsLackingSongs, playlistDownloads, songDownloads)
    }

    /** Reads [file] without its listens, which go to [onListen] one at a time. */
    private suspend fun decode(file: BackupFile, onListen: (Listen) -> Unit = {}): BackupDocument = withContext(Dispatchers.IO) {
        val streaming = Json(json) { serializersModule = SerializersModule { contextual(List::class) { ListenReader(onListen) } } }
        streaming.read(file.source(), BackupDocument.serializer())
    }

    private fun <T> Json.read(source: Source, type: DeserializationStrategy<T>): T =
        try { source.buffer().use { decodeFromBufferedSource(type, it) } }
        catch (_: IllegalArgumentException) { throw BackupFormatException() }
}

/** What tells a backup from other files and from backups of newer versions. */
@Serializable
private class BackupHeader(val format: JsonElement? = null, val version: JsonElement? = null)

/** Reads [source] and writes everything it reads to [copy] as well. */
private class CopyingSource(source: Source, private val copy: BufferedSink) : ForwardingSource(source) {
    override fun read(sink: Buffer, byteCount: Long): Long = super.read(sink, byteCount).also { count ->
        if (count > 0) {
            sink.copyTo(copy.buffer, sink.size - count, count)
            copy.emitCompleteSegments()
        }
    }
}

/** Reads [BackupDocument.listens] by handing each listen to [onListen], and leaves the list itself empty. */
private class ListenReader(private val onListen: (Listen) -> Unit) : KSerializer<List<Listen>> by ListSerializer(Listen.serializer()) {
    override fun deserialize(decoder: Decoder): List<Listen> = decoder.decodeStructure(descriptor) {
        while (true) {
            val index = decodeElementIndex(descriptor)
            if (index == CompositeDecoder.DECODE_DONE) break
            val listen = decodeSerializableElement(descriptor, index, Listen.serializer())
            // Found while opening the file, because a restore saves the listens after most other data.
            if (!listen.hasValidTimes) throw SerializationException("Invalid listening history")
            onListen(listen)
        }
        emptyList()
    }
}

/** What an export reads in one transaction; [downloaded] holds the songs downloaded on their own. */
private class ExportRead(val tracks: List<Track>, val playlists: List<Playlist>, val settings: MusicSettings, val listens: List<Listen>,
    val savedQueues: List<SavedQueue>, val downloaded: Set<String>)

/** The pin owner of a song downloaded on its own rather than through a playlist. */
private const val MANUAL_DOWNLOAD = "manual"

/** Prefixes a playlist's place in the backup inside a backed-up custom Playlists order. */
private const val BACKUP_PLAYLIST = "backup-playlist:"

/** The origin of listens restored from a backup, which were already scrobbled where they were played. */
private const val BACKUP_ORIGIN = "backup"

/** Local folders are absolute paths, Windows drive or network share paths, or content URIs; server folders are relative to the music library. */
private fun isDevicePath(folder: String) = folder.startsWith("/") || folder.startsWith("\\\\") || "://" in folder ||
    Regex("^[A-Za-z]:").containsMatchIn(folder)

private fun Track.toBackup() = metadata.toBackup().copy(serverSources = sources.filter { it.kind == SourceKind.SERVER }.map { it.id },
    favorite = favorite, rating = rating)

private fun TrackMetadata.toBackup() = BackupTrack(title, artist, album, durationMs, LibrarySync.identity(this))

/** Finds a backup's song in this library by its MusicBrainz identity, then its server song, then its tags and length. */
private class TrackMatcher(tracks: List<Track>) {
    private val identities = tracks.mapNotNull { track -> LibrarySync.identity(track.metadata)?.let { it to track } }.groupBy({ it.first }, { it.second })
    private val servers = tracks.flatMap { track -> track.sources.filter { it.kind == SourceKind.SERVER }.map { it.id to track } }
        .groupBy({ it.first }, { it.second })
    // A song that only streams from YouTube can share its tags with a library copy, so it only matches when no library song has them.
    private val tags = tracks.filter { it.inLibrary }.groupBy { tagKey(it.metadata.title, it.metadata.artist, it.metadata.album) }
    private val streamedTags = tracks.filterNot { it.inLibrary }.groupBy { tagKey(it.metadata.title, it.metadata.artist, it.metadata.album) }

    fun find(track: BackupTrack): String? {
        fun List<Track>.closest() = filter { it.metadata.durationMs <= 0 || track.durationMs <= 0 ||
            abs(it.metadata.durationMs - track.durationMs) <= 2_000 }.distinctBy { it.id }.singleOrNull()
        return (track.identity?.let { identities[it] }?.closest()
            ?: track.serverSources.flatMap { servers[it].orEmpty() }.distinctBy { it.id }.singleOrNull()
            ?: tagKey(track.title, track.artist, track.album).let { key -> tags[key]?.closest() ?: if (key in tags) null else streamedTags[key]?.closest() })?.id
    }

    private fun tagKey(vararg values: String) = values.joinToString("\u0000") { it.trim().lowercase() }
}
