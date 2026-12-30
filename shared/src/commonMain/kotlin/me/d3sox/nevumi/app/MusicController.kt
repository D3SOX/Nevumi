package me.d3sox.nevumi.app

import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.library.inLibrary
import me.d3sox.nevumi.history.Listen
import me.d3sox.nevumi.history.ListeningHistory
import me.d3sox.nevumi.history.Scrobbling
import me.d3sox.nevumi.history.ScrobblingStatus
import me.d3sox.nevumi.history.LastFmAuthorization
import me.d3sox.nevumi.library.MusicFileEdits
import me.d3sox.nevumi.library.LocalFileEdit
import me.d3sox.nevumi.library.TrackMetadata
import me.d3sox.nevumi.library.TagChanges
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.playback.PlaybackEngine
import me.d3sox.nevumi.playback.PlaybackStatus
import me.d3sox.nevumi.playback.RepeatMode
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.queue.QueueSnapshot
import me.d3sox.nevumi.queue.SavedQueue
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import me.d3sox.nevumi.navidrome.NavidromeConnection
import me.d3sox.nevumi.navidrome.ServerProfile
import me.d3sox.nevumi.library.LocalSources
import me.d3sox.nevumi.queue.QueueAction
import me.d3sox.nevumi.queue.QueueSection
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.d3sox.nevumi.downloads.OfflineMusic
import me.d3sox.nevumi.downloads.DownloadRecord
import me.d3sox.nevumi.downloads.DownloadNetwork
import me.d3sox.nevumi.downloads.DownloadBatch
import me.d3sox.nevumi.downloads.PlaylistDownloadProgress
import me.d3sox.nevumi.playlists.Playlist
import me.d3sox.nevumi.playlists.Playlists
import me.d3sox.nevumi.library.FileAudioAccess
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.settings.MusicSettings
import me.d3sox.nevumi.artwork.ArtworkLibrary
import me.d3sox.nevumi.navidrome.NavidromeChanges
import me.d3sox.nevumi.sftp.*
import me.d3sox.nevumi.soundcloud.*
import me.d3sox.nevumi.navidrome.ServerRefreshProgress
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import me.d3sox.nevumi.resources.*

data class AppState(
    val tracks: List<Track> = emptyList(),
    val queue: QueueSnapshot = QueueSnapshot(),
    val savedQueues: List<SavedQueue> = emptyList(),
    val playback: PlaybackStatus = PlaybackStatus(),
    val loading: Boolean = true,
    val libraryReady: Boolean = false,
    /** Startup has finished: the settings are reloaded and the details, such as playlists and saved queues, are loaded. */
    val started: Boolean = false,
    val error: String? = null,
    val playbackConfirmation: PlaybackConfirmation? = null,
    val server: ServerProfile? = null,
    val sftp: SftpConfiguration? = null,
    /** Uploads that started and have not finished, from this run of the app or an earlier one. */
    val serverUploads: List<PendingServerUpload> = emptyList(),
    /** The upload queue since the app started, with those that failed. */
    val uploads: List<ServerUpload> = emptyList(),
    /** Songs the running upload queue has uploaded; failed ones stay out, since a retry queues them again. */
    val finishedUploads: Int = 0,
    val downloads: Map<String, DownloadRecord> = emptyMap(),
    val excludedDownloads: Set<String> = emptySet(),
    val playlistDownloads: List<PlaylistDownloadProgress> = emptyList(),
    val downloadBatch: DownloadBatch = DownloadBatch(),
    val downloadNetwork: DownloadNetwork = DownloadNetwork(),
    val playlists: List<Playlist> = emptyList(),
    val preferences: MusicSettings = MusicSettings(),
    val artwork: Map<String, String> = emptyMap(),
    /** Songs whose covers are still being downloaded, which show as loading rather than missing. */
    val downloadingArtwork: Set<String> = emptySet(),
    val fileEdits: List<LocalFileEdit> = emptyList(),
    val listens: List<Listen> = emptyList(),
    val scrobbling: ScrobblingStatus = ScrobblingStatus(),
    /** What Spotify's data exports added to the listening history, or null without one. */
    val spotifyPlays: me.d3sox.nevumi.history.SpotifyPlays? = null,
    val importingSpotify: Boolean = false,
    /** Set once the user chose the export that [importingSpotify] waits for. */
    val readingSpotify: Boolean = false,
    val lastFmAuthorization: LastFmAuthorization? = null,
    val localScan: me.d3sox.nevumi.library.LocalScanProgress? = null,
    val serverRefresh: ServerRefreshProgress? = null,
    /** An automatic refresh, which [serverRefresh] leaves out, is adding the server's songs. */
    val importingLibrary: Boolean = false,
    val lastLocalScanCount: Int? = null,
    val sleepTimerEndsAt: Long? = null,
    /** The sleep timer pauses once the current song ends. */
    val sleepAfterSong: Boolean = false,
    val soundCloud: SoundCloudProfile? = null,
    val soundCloudJobs: List<SoundCloudJob> = emptyList(),
    val youTubeJobs: List<me.d3sox.nevumi.youtube.YouTubeJob> = emptyList(),
    val followedArtists: List<me.d3sox.nevumi.releases.FollowedArtist> = emptyList(),
    val releases: List<me.d3sox.nevumi.releases.ArtistRelease> = emptyList(),
    val releaseRefresh: ReleaseRefresh = ReleaseRefresh(),
) {
    /** Every song in any playlist; rows ask for membership, and scanning each playlist per row does not scale. */
    val playlistTrackIds: Set<String> by lazy { playlists.flatMapTo(HashSet()) { it.trackIds } }
    /** The [uploads] and those an earlier run of the app left unfinished, except for songs from YouTube, whose own downloads retry them. */
    val allUploads: List<ServerUpload> by lazy {
        uploads + serverUploads.filter { pending ->
            uploads.none { it.trackId == pending.trackId && (it.path == null || it.path == pending.relativePath) &&
                it.configurationId == pending.configurationId } &&
                youTubeJobs.none { it.trackId == pending.trackId && it.serverPath == pending.relativePath }
        }.map { pending ->
            ServerUpload(pending.id, pending.trackId, tracks.firstOrNull { it.id == pending.trackId }?.metadata?.title ?: pending.relativePath.substringAfterLast('/'),
                pending.configurationId, pending.relativePath, failure = "")
        }
    }
    /** Whether [track] has a file on this device that can go to the files of the connected music server and is not on its way there. */
    fun canUpload(track: Track): Boolean = sftp != null && sftp.serverId == server?.serverId &&
        uploads.none { it.trackId == track.id && it.failure == null } && track.sources.any { it.kind == SourceKind.LOCAL && it.available }
}

data class PlaybackSeek(val entryId: String, val positionMs: Long)
data class PlaybackConfirmation(val title: String, val play: () -> kotlinx.coroutines.Job)
/** Where a notice's action leads; the download and upload destinations open the matching group of the transfers page. */
enum class ActionDestination { QUEUE, FAVORITES, PLAYLISTS, DOWNLOADS, PLAYLIST_DOWNLOADS, SOUNDCLOUD_DOWNLOADS, YOUTUBE_DOWNLOADS, UPLOADS }
/** A short confirmation of an action; [message] is formatted with [arguments] where it is shown. */
data class ActionNotice(val message: StringResource, val destination: ActionDestination? = null, val undo: (() -> kotlinx.coroutines.Job)? = null,
    val isRedo: Boolean = false, val arguments: List<Any> = emptyList(), val play: (() -> kotlinx.coroutines.Job)? = null,
    val duration: NoticeDuration = if (undo != null || play != null) NoticeDuration.LONG else NoticeDuration.SHORT)
/** How long a notice stays; background events the user may miss last longer, and those waiting on the user stay until dismissed. */
enum class NoticeDuration { SHORT, LONG, UNTIL_DISMISSED }
enum class FileEditTarget { LOCAL, SERVER }

/**
 * The app's entry point to its music: builds the domain controllers around one shared state. It forwards common calls to the
 * controller that owns them; screens reach the rest through that controller.
 */
class MusicController(val library: MusicLibrary, val queue: PlaybackQueue, val engine: PlaybackEngine,
    private val navidrome: NavidromeConnection? = null,
    private val localSources: LocalSources? = null,
    private val offline: OfflineMusic? = null,
    private val playlists: Playlists? = null,
    private val sourceAccessible: (String) -> Boolean = FileAudioAccess::available,
    private val preferences: MusicPreferences? = null,
    private val artwork: ArtworkLibrary? = null,
    private val serverChanges: NavidromeChanges = NavidromeChanges(library.store, library, artwork) { navidrome?.client() },
    private val fileEdits: MusicFileEdits? = null,
    private val listeningHistory: ListeningHistory? = null,
    private val scrobbling: Scrobbling? = null,
    val equalizerProfiles: me.d3sox.nevumi.playback.AutoEqProfiles? = null,
    private val serverFiles: me.d3sox.nevumi.sftp.ServerFiles? = null,
    val pairedDevices: me.d3sox.nevumi.sync.PairedDevices? = null,
    val tunnel: me.d3sox.nevumi.tunnel.Tunnel? = null,
    private val networkAccess: suspend (String) -> Unit = {},
    private val soundCloud: SoundCloudDownloads? = null,
    private val youTube: me.d3sox.nevumi.youtube.YouTubeSource? = null,
    private val youTubeDownloads: me.d3sox.nevumi.youtube.YouTubeDownloads? = null,
    discovery: me.d3sox.nevumi.navidrome.ServerDiscovery? = null,
    backup: me.d3sox.nevumi.backup.MusicBackup? = null,
    lyrics: me.d3sox.nevumi.lyrics.LyricsLibrary? = null,
    releases: me.d3sox.nevumi.releases.ArtistReleases? = null,
    releaseNotifier: ReleaseNotifier? = null,
    private val waveforms: me.d3sox.nevumi.playback.AudioWaveforms? = null,
    val sounds: me.d3sox.nevumi.playback.SongSounds? = null) : AutoCloseable {
    private val context = ControllerContext()
    private val loader = AppStateLoader(context, library, queue, preferences, navidrome, playlists, fileEdits, serverFiles, listeningHistory, artwork)
    val playbackController = PlaybackController(context, library, queue, engine, navidrome, sourceAccessible, preferences, offline,
        listeningHistory, scrobbling, pairedDevices, youTube, soundCloud)
    val fileEditController = FileEditController(context, loader, library, fileEdits, serverFiles, preferences)
    val libraryController = LibraryController(context, loader, playbackController, fileEditController, library, queue, engine, localSources,
        offline, preferences, artwork, serverChanges, fileEdits, listeningHistory)
    val queueController = QueueController(context, playbackController, library, queue, engine, playlists, pairedDevices) { track ->
        track.sources.filter { it.available && !it.kind.streams }.sortedBy { state.value.preferences.sourcePriority.indexOf(it.kind) }
            .firstNotNullOfOrNull { waveforms?.rhythm(it) }
    }
    val serverController = ServerController(context, loader, playbackController, libraryController, library, navidrome,
        serverFiles, serverChanges, artwork, offline, tunnel, scrobbling, networkAccess)
    val uploadController = UploadController(context, loader, library, fileEditController, serverFiles)
    val historyController = HistoryController(context, listeningHistory, scrobbling)
    val spotifyController = SpotifyController(context, listeningHistory?.spotify)
    val playlistController = PlaylistController(context, serverController, library, playlists, artwork, navidrome, serverChanges, offline)
    val downloadController = DownloadController(context, loader, playbackController, library, offline)
    val soundCloudController = SoundCloudController(context, serverController, library, libraryController, queueController, artwork, soundCloud)
    val youTubeController = YouTubeController(context, library, libraryController, queueController, artwork, youTube, youTubeDownloads, playlists)
    val discoveryController = DiscoveryController(context, queueController, discovery)
    val songRadioController = SongRadioController(context, youTubeController, discovery, sounds)
    val backupController = BackupController(context, libraryController, backup)
    val lyricsController = LyricsController(context, lyrics)
    val serverQueueController = ServerQueueController(context, playbackController, queue, engine, navidrome)
    val releasesController = ReleasesController(context, libraryController, releases, discovery, releaseNotifier, scrobbling)
    val serverMediaController = ServerMediaController(context, library, queueController, playbackController, artwork, navidrome)
    private val longSongResume = LongSongResume(context, library, playbackController)
    /** The waveform preparation of the open window, for platforms that keep it running while no window is visible. */
    val waveformPreparation = kotlinx.coroutines.flow.MutableStateFlow<me.d3sox.nevumi.playback.PreparedAudioWaveforms?>(null)
    private val shutdown = Mutex()
    private var shutdownFinished = false
    val state = context.state
    val seeks = context.seeks
    val notices = context.notices

    init {
        context.action(serialized = false) {
            context.operations.withLock { loader.refreshLibrary() }
            var recoveryError: String? = null
            suspend fun recover(block: suspend () -> Unit) {
                try { block() }
                catch (error: Exception) { rethrowCancellation(error); if (recoveryError == null) recoveryError = error.message ?: "File recovery failed" }
            }
            recover { fileEditController.recover(FileEditTarget.LOCAL) }
            recover { fileEditController.recover(FileEditTarget.SERVER) }
            recover { pairedDevices?.start() }
            recover { historyController.loadPendingLastFmAuthorization() }
            context.operations.withLock {
                recover { playbackController.applyPreferences() }
                // An unavailable last song must not stop the rest of startup; the next play retries the load.
                recover { playbackController.loadPersistedQueue() }
                recover { youTubeController.removeUnusedTracks() }
                loader.refreshLibrary()
            }
            loader.refreshDetails(loading = false)
            context.update { it.copy(loading = it.serverRefresh?.running == true, error = recoveryError ?: it.error, started = true) }
            serverQueueController.start()
            releasesController.start()
            // Outstanding scans and removing the trashed files of expired deletions can wait for the server, so they follow startup.
            try {
                fileEditController.repeatScans()
                fileEditController.trimFileHistory()
                // The app is in use by now, so reloading everything here could undo a change made meanwhile, such as a new playlist.
                context.operations.withLock { loader.refreshFileHistory() }
            } catch (error: Exception) {
                rethrowCancellation(error)
                context.update { it.copy(error = it.error ?: error.message ?: "File recovery failed") }
            }
        }
    }

    // Library
    suspend fun refresh(loading: Boolean = false) = libraryController.refresh(loading)
    fun reload() = libraryController.reload()
    fun linkTracks(keepId: String, otherId: String) = libraryController.linkTracks(keepId, otherId)
    suspend fun linkSameFiles() = libraryController.linkSameFiles()
    fun updatePreferences(change: (MusicSettings) -> MusicSettings) = libraryController.updatePreferences(change)
    fun rememberLibraryTab(tab: me.d3sox.nevumi.library.LibraryTab) = libraryController.rememberLibraryTab(tab)
    fun rememberLibraryPosition(key: String, position: me.d3sox.nevumi.settings.LibraryPosition) = libraryController.rememberLibraryPosition(key, position)
    fun libraryPosition(key: String): me.d3sox.nevumi.settings.LibraryPosition? = libraryController.libraryPosition(key)
    fun setFavorite(trackId: String, favorite: Boolean) = libraryController.setFavorite(trackId, favorite)
    fun setFavorite(trackIds: List<String>, favorite: Boolean) = libraryController.setFavorite(trackIds, favorite)
    fun setRating(trackId: String, rating: Int) = libraryController.setRating(trackId, rating)
    fun clearRatings() = libraryController.clearRatings()
    fun rescanLocalMusic() = libraryController.rescanLocalMusic()
    fun updateLocalFolders(included: List<String>, excluded: List<String>) = libraryController.updateLocalFolders(included, excluded)
    fun importSource(location: String) = libraryController.importSource(location)
    /** Adds [folders] to the library, then plays [songs], which may live outside it. */
    fun addMusic(folders: List<String>, songs: List<String>): kotlinx.coroutines.Job {
        // Folders alone play nothing, so they do not replace what was asked to play before.
        val request = if (songs.isEmpty()) null else context.reservePlayRequest()
        return context.action(serialized = false) {
            val ids = libraryController.addMusic(folders, songs)
            if (ids.isNotEmpty()) queueController.playTrack(ids.first(), ids, 0, getString(Res.string.drop_queue_name), request = request).join()
        }
    }
    /** Adds a song another app opened in Nevumi to the library, like a dropped song, and plays it. */
    fun openSong(uri: String): kotlinx.coroutines.Job {
        val request = context.reservePlayRequest()
        return context.action(serialized = false) {
            val ids = libraryController.addMusic(emptyList(), listOf(libraryController.openedSong(uri)))
            if (ids.isEmpty()) error(getString(Res.string.open_unsupported))
            queueController.playTrack(ids.first(), ids, 0, getString(Res.string.open_queue_name), request = request).join()
        }
    }
    /** Shuffles every song in the library, once startup has loaded it. */
    fun shuffleLibrary(): kotlinx.coroutines.Job {
        val request = context.reservePlayRequest()
        return context.action(serialized = false) {
            val ids = state.first { it.started && it.libraryReady }.tracks.filter { it.inLibrary }.map { it.id }
            if (ids.isEmpty()) return@action
            val index = shuffleStart(ids)
            queueController.playTrack(ids[index], ids, index, getString(Res.string.songs), shuffleContext = true, request = request)
        }
    }
    /** Continues the queue, once startup has restored it. */
    fun resumeQueue() = context.action(serialized = false) {
        if (state.first { it.started }.queue.currentEntryId != null) play()
    }
    fun dismissError(error: String) = context.dismissError(error)
    fun showError(error: String) = context.update { it.copy(error = error) }
    /** Tells the user that the library filters hide a song they asked to see. */
    fun announceHiddenSong() = context.confirm(Res.string.notice_song_hidden_by_filters)

    // File editing
    fun editableCopies(track: Track): Set<FileEditTarget> = fileEditController.editableCopies(track)
    fun hasReadOnlyServerCopy(track: Track) = fileEditController.hasReadOnlyServerCopy(track)
    fun prepareServerFileEdit(track: Track) = fileEditController.prepareServerFileEdit(track)
    suspend fun musicFileName(trackId: String, target: FileEditTarget = FileEditTarget.LOCAL) = fileEditController.musicFileName(trackId, target)
    suspend fun fileTags(trackId: String): TrackMetadata = fileEditController.fileTags(trackId)
    fun editTags(trackId: String, metadata: TrackMetadata) = fileEditController.editTags(trackId, metadata)
    fun editTags(trackIds: List<String>, changes: TagChanges) = fileEditController.editTags(trackIds, changes)
    fun undoableEdit(track: Track) = fileEditController.undoableEdit(track)
    fun undoFileEdit(editId: String) = fileEditController.undoFileEdit(editId)
    fun replaceArtwork(trackId: String, bytes: ByteArray) = fileEditController.replaceArtwork(trackId, bytes)
    fun renameFile(trackId: String, name: String, target: FileEditTarget = FileEditTarget.LOCAL) = fileEditController.renameFile(trackId, name, target)
    fun deleteFile(trackId: String, target: FileEditTarget = FileEditTarget.LOCAL) = fileEditController.deleteFile(trackId, target)
    fun restoreOriginalFile(editId: String) = fileEditController.restoreOriginalFile(editId)
    fun applyFileEdit(editId: String) = fileEditController.applyFileEdit(editId)
    fun discardFileEdit(editId: String) = fileEditController.discardFileEdit(editId)

    // Server, server files and the tunnel
    suspend fun serverMusicDirectories() = serverController.serverMusicDirectories()
    suspend fun connectServerFiles(profile: SftpProfile, libraryId: Long, authentication: SftpAuthentication) = serverController.connectServerFiles(profile, libraryId, authentication)
    suspend fun disconnectServerFiles() = serverController.disconnectServerFiles()
    suspend fun tailscaleStatus() = serverController.tailscaleStatus()
    suspend fun signInToTailscale(controlUrl: String, authKey: String?): me.d3sox.nevumi.tunnel.TailscaleStatus = serverController.signInToTailscale(controlUrl, authKey)
    suspend fun signOutOfTailscale() = serverController.signOutOfTailscale()
    suspend fun tunnelRoutes() = serverController.tunnelRoutes()
    suspend fun updateTunnelRoutes(routes: me.d3sox.nevumi.tunnel.TunnelRoutes) = serverController.updateTunnelRoutes(routes)
    fun connectServer(address: String, username: String, password: String) = serverController.connectServer(address, username, password)
    fun refreshServer() = serverController.refreshServer()
    fun checkServerLibrary() = serverController.checkServerLibrary()
    fun cancelServerRefresh() = serverController.cancelServerRefresh()
    fun dismissServerRefresh() = serverController.dismissServerRefresh()
    fun disconnectServer() = serverController.disconnectServer()
    fun checkServerQueue() = serverQueueController.checkServerQueue()

    // SoundCloud
    suspend fun testSoundCloud(address: String): ScGateCapabilities = soundCloudController.testSoundCloud(address)
    suspend fun soundCloudServerUpdate(address: String): ScGateUpdate? = soundCloudController.soundCloudServerUpdate(address)
    suspend fun connectSoundCloud(address: String, format: ScGateFormat, destination: SoundCloudDestination, browser: ScGateBrowser? = null,
        reviewTags: Boolean = false): SoundCloudProfile = soundCloudController.connectSoundCloud(address, format, destination, browser, reviewTags)
    fun updateSoundCloud(format: ScGateFormat, destination: SoundCloudDestination, browser: ScGateBrowser?, reviewTags: Boolean) =
        soundCloudController.updateSoundCloud(format, destination, browser, reviewTags)
    suspend fun disconnectSoundCloud() = soundCloudController.disconnectSoundCloud()
    suspend fun searchSoundCloud(query: String, offset: Int = 0): SoundCloudPage = soundCloudController.searchSoundCloud(query, offset)
    suspend fun soundCloudArtwork(url: String): ByteArray = soundCloudController.soundCloudArtwork(url)
    fun downloadFromSoundCloud(track: SoundCloudTrack, destination: ScGateDestination, keepOffline: Boolean = false, reviewTags: Boolean? = null) =
        soundCloudController.downloadFromSoundCloud(track, destination, keepOffline, reviewTags)
    fun submitSoundCloudLink(id: String, link: String) = soundCloudController.submitSoundCloudLink(id, link)
    fun useSoundCloudStream(id: String) = soundCloudController.useSoundCloudStream(id)
    fun chooseSoundCloudTrack(id: String, url: String) = soundCloudController.chooseSoundCloudTrack(id, url)
    suspend fun soundCloudCover(id: String, fromFile: Boolean): ByteArray = soundCloudController.soundCloudCover(id, fromFile)
    suspend fun previewSoundCloudTags(id: String, choice: ScGateTagChoice) = soundCloudController.previewSoundCloudTags(id, choice)
    suspend fun finishSoundCloudTags(id: String, choice: ScGateTagChoice) = soundCloudController.finishSoundCloudTags(id, choice)
    suspend fun soundCloudBrowserView(id: String): String = soundCloudController.soundCloudBrowserView(id)
    fun cancelSoundCloudDownload(id: String) = soundCloudController.cancelSoundCloudDownload(id)
    fun retrySoundCloudDownload(id: String, browser: ScGateBrowser? = null) = soundCloudController.retrySoundCloudDownload(id, browser)
    fun dismissSoundCloudDownload(id: String) = soundCloudController.dismissSoundCloudDownload(id)
    fun addSoundCloudFolder(id: String) = soundCloudController.addSoundCloudFolder(id)

    // YouTube
    suspend fun searchYouTube(query: String, kind: me.d3sox.nevumi.youtube.YouTubeSearchKind,
        continuation: me.d3sox.nevumi.youtube.YouTubeContinuation? = null) = youTubeController.searchYouTube(query, kind, continuation)
    suspend fun searchYouTubeAll(query: String) = youTubeController.searchYouTubeAll(query)
    suspend fun youTubeArtwork(url: String): ByteArray = youTubeController.youTubeArtwork(url)
    fun playYouTube(track: me.d3sox.nevumi.youtube.YouTubeTrack, action: QueueAction? = null, page: me.d3sox.nevumi.youtube.YouTubeCollection? = null) =
        youTubeController.playYouTube(track, action, page)
    fun playYouTube(tracks: List<me.d3sox.nevumi.youtube.YouTubeTrack>, index: Int, name: String, shuffle: Boolean = false,
        request: Long = context.reservePlayRequest(), page: me.d3sox.nevumi.youtube.YouTubeCollection? = null) =
        youTubeController.playYouTube(tracks, index, name, shuffle, request, page)
    fun enqueueYouTube(tracks: List<me.d3sox.nevumi.youtube.YouTubeTrack>, action: QueueAction, page: me.d3sox.nevumi.youtube.YouTubeCollection? = null) =
        youTubeController.enqueueYouTube(tracks, action, page)
    fun reservePlayRequest() = context.reservePlayRequest()
    fun playYouTube(collection: me.d3sox.nevumi.youtube.YouTubeCollection, shuffle: Boolean = false) = youTubeController.playYouTube(collection, shuffle)
    fun enqueueYouTube(collection: me.d3sox.nevumi.youtube.YouTubeCollection, action: QueueAction) = youTubeController.enqueueYouTube(collection, action)
    fun downloadFromYouTube(collection: me.d3sox.nevumi.youtube.YouTubeCollection, destination: me.d3sox.nevumi.youtube.YouTubeDestination,
        reviewTags: Boolean) = youTubeController.downloadFromYouTube(collection, destination, reviewTags)
    fun downloadFromYouTube(trackId: String, destination: me.d3sox.nevumi.youtube.YouTubeDestination, reviewTags: Boolean) =
        youTubeController.downloadFromYouTube(trackId, destination, reviewTags)
    suspend fun youTubePage(videoId: String, kind: me.d3sox.nevumi.youtube.YouTubeCollectionKind) = youTubeController.youTubePage(videoId, kind)
    suspend fun browseYouTube(link: me.d3sox.nevumi.youtube.YouTubeLink) = youTubeController.browseYouTube(link)
    suspend fun browseYouTubeMore(continuation: me.d3sox.nevumi.youtube.YouTubeContinuation) = youTubeController.browseYouTubeMore(continuation)
    fun downloadFromYouTube(track: me.d3sox.nevumi.youtube.YouTubeTrack, destination: me.d3sox.nevumi.youtube.YouTubeDestination, reviewTags: Boolean) =
        youTubeController.downloadFromYouTube(track, destination, reviewTags)
    fun downloadFromYouTube(tracks: List<me.d3sox.nevumi.youtube.YouTubeTrack>, name: String?, destination: me.d3sox.nevumi.youtube.YouTubeDestination,
        reviewTags: Boolean) = youTubeController.downloadFromYouTube(tracks, name, destination, reviewTags)
    suspend fun youTubeCover(id: String): ByteArray? = youTubeController.youTubeCover(id)
    suspend fun finishYouTubeTags(id: String, choice: ScGateTagChoice) = youTubeController.finishYouTubeTags(id, choice)
    fun cancelYouTubeDownload(id: String) = youTubeController.cancelYouTubeDownload(id)
    fun retryYouTubeDownload(id: String) = youTubeController.retryYouTubeDownload(id)
    fun dismissYouTubeDownload(id: String) = youTubeController.dismissYouTubeDownload(id)
    fun addYouTubeFolder(id: String) = youTubeController.addYouTubeFolder(id)
    fun followYouTubePlaylist(collection: me.d3sox.nevumi.youtube.YouTubeCollection) = youTubeController.followYouTubePlaylist(collection)
    fun unfollowYouTubePlaylist(playlistId: String) = youTubeController.unfollowYouTubePlaylist(playlistId)
    fun refreshYouTubePlaylist(playlistId: String) = youTubeController.refreshYouTubePlaylist(playlistId)

    // Listening history and scrobbling
    fun clearListeningHistory() = historyController.clearListeningHistory()
    suspend fun connectListenBrainz(token: String, address: String = "https://api.listenbrainz.org") = historyController.connectListenBrainz(token, address)
    suspend fun startLastFmSignIn(apiKey: String, sharedSecret: String): LastFmAuthorization = historyController.startLastFmSignIn(apiKey, sharedSecret)
    suspend fun completeLastFmSignIn() = historyController.completeLastFmSignIn()
    suspend fun cancelLastFmSignIn() = historyController.cancelLastFmSignIn()
    fun setScrobblingEnabled(id: String, enabled: Boolean) = historyController.setScrobblingEnabled(id, enabled)
    /** Adds the plays of the Last.fm or ListenBrainz account [profileId] to the listening history and keeps them up to date, or removes them again. */
    fun includeServiceHistory(profileId: String, included: Boolean) = context.action(serialized = false) {
        historyController.serviceHistory?.let { if (included) it.include(profileId) else it.remove(profileId) }
    }
    fun retryScrobbleSubmission(id: String) = historyController.retryScrobbleSubmission(id)
    fun discardScrobbleSubmission(id: String) = historyController.discardScrobbleSubmission(id)
    fun disconnectScrobbling(id: String) = historyController.disconnectScrobbling(id)

    // Downloads
    fun downloadTracks(trackIds: List<String>) = downloadController.downloadTracks(trackIds)
    fun removeDownload(trackId: String) = downloadController.removeDownload(trackId)
    fun setDownloadsPaused(paused: Boolean) = downloadController.setDownloadsPaused(paused)
    fun retryDownloads() = downloadController.retryDownloads()

    // Playlists
    fun createPlaylist(name: String, trackIds: List<String> = emptyList()) = playlistController.createPlaylist(name, trackIds)
    fun saveRecapPlaylist(recap: me.d3sox.nevumi.history.ListeningRecap, name: String, description: String, cover: ByteArray?) =
        playlistController.saveRecapPlaylist(recap, name, description, cover)
    suspend fun createQueuePlaylist(name: String, snapshot: QueueSnapshot, selection: me.d3sox.nevumi.queue.QueueExportScope) = playlistController.createQueuePlaylist(name, snapshot, selection)
    fun publishPlaylist(id: String) = playlistController.publishPlaylist(id)
    suspend fun importM3u(document: me.d3sox.nevumi.ui.PlaylistDocument) = playlistController.importM3u(document)
    suspend fun exportM3u(id: String) = playlistController.exportM3u(id)
    suspend fun exportQueueM3u(snapshot: QueueSnapshot, selection: me.d3sox.nevumi.queue.QueueExportScope) = playlistController.exportQueueM3u(snapshot, selection)
    fun createSmartPlaylist(name: String, rule: me.d3sox.nevumi.library.LibraryQuery) = playlistController.createSmartPlaylist(name, rule)
    fun updatePlaylistRule(id: String, rule: me.d3sox.nevumi.library.LibraryQuery) = playlistController.updatePlaylistRule(id, rule)
    fun managePlaylistMembership(trackIds: List<String>, choices: Map<String, Boolean>) = playlistController.managePlaylistMembership(trackIds, choices)
    fun setPlaylistShuffle(playlistId: String, enabled: Boolean) = playlistController.setPlaylistShuffle(playlistId, enabled)
    fun setPlaylistSort(playlistId: String, sort: me.d3sox.nevumi.playlists.PlaylistSort, descending: Boolean) = playlistController.setPlaylistSort(playlistId, sort, descending)
    fun editPlaylist(playlistId: String, name: String, description: String, cover: ByteArray? = null, removeCover: Boolean = false) =
        playlistController.editPlaylist(playlistId, name, description, cover, removeCover)
    fun removePlaylistTrack(playlistId: String, index: Int) = playlistController.removePlaylistTrack(playlistId, index)
    fun movePlaylistTrack(playlistId: String, from: Int, to: Int) = playlistController.movePlaylistTrack(playlistId, from, to)
    fun deletePlaylist(playlistId: String) = playlistController.deletePlaylist(playlistId)
    fun resolvePlaylistConflict(playlistId: String, keepLocal: Boolean) = playlistController.resolvePlaylistConflict(playlistId, keepLocal)
    fun setPlaylistDownload(playlistId: String, enabled: Boolean) = playlistController.setPlaylistDownload(playlistId, enabled)

    // Playback
    fun play() = playbackController.play()
    fun pause() = playbackController.pause()
    fun togglePlayback() = playbackController.togglePlayback()
    fun stop() = playbackController.stop()
    fun seek(positionMs: Long) = playbackController.seek(positionMs)
    fun seekCurrentEntry(entryId: String, positionMs: Long) = playbackController.seekCurrentEntry(entryId, positionMs)
    fun skip(direction: Int, restartPrevious: Boolean = true) = playbackController.skip(direction, restartPrevious)
    fun setVolume(volume: Double) = playbackController.setVolume(volume)
    fun setSpeed(speed: Double) = playbackController.setSpeed(speed)
    fun setPitch(pitch: Double) = playbackController.setPitch(pitch)
    fun setSleepTimer(minutes: Int?) = playbackController.setSleepTimer(minutes)
    fun extendSleepTimer(minutes: Int) = playbackController.extendSleepTimer(minutes)
    fun setSleepAfterSong() = playbackController.setSleepAfterSong()
    fun transferPlayback(deviceId: String): kotlinx.coroutines.Job = playbackController.transferPlayback(deviceId)

    // Queue
    fun playTrack(trackId: String, contextTrackIds: List<String>? = null, contextIndex: Int? = null, contextName: String = "Library", shuffleContext: Boolean = false,
        origin: me.d3sox.nevumi.queue.QueueOrigin = me.d3sox.nevumi.queue.QueueOrigin(), preserveManualQueue: Boolean = false,
        confirmed: Boolean = false): kotlinx.coroutines.Job =
        queueController.playTrack(trackId, contextTrackIds, contextIndex, contextName, shuffleContext, origin, preserveManualQueue, confirmed)
    fun playInterlude(trackIds: List<String>, name: String) = queueController.playInterlude(trackIds, name)
    fun endInterlude() = queueController.endInterlude()
    fun selectQueueEntry(entryId: String) = queueController.selectQueueEntry(entryId)
    fun saveQueue(name: String, kind: me.d3sox.nevumi.queue.SavedQueueKind = me.d3sox.nevumi.queue.SavedQueueKind.LIVE) = queueController.saveQueue(name, kind)
    fun overwriteSavedQueue(id: String) = queueController.overwriteSavedQueue(id)
    fun detachSavedQueue() = queueController.detachSavedQueue()
    fun startEmptyQueue() = queueController.startEmptyQueue()
    fun setQueueShuffled(enabled: Boolean) = queueController.setQueueShuffled(enabled)
    fun shuffleStart(trackIds: List<String>) = queueController.shuffleStart(trackIds)
    fun setQueueRepeat(mode: RepeatMode, playCount: Int? = null) = queueController.setQueueRepeat(mode, playCount)
    fun sortQueueForMixing(section: QueueSection) = queueController.sortQueueForMixing(section)
    fun cancelPlaybackConfirmation() = queueController.cancelPlaybackConfirmation()
    fun acceptPlaybackConfirmation() = queueController.acceptPlaybackConfirmation()
    fun loadSavedQueue(id: String, confirmed: Boolean = false): kotlinx.coroutines.Job = queueController.loadSavedQueue(id, confirmed)
    fun removeSavedQueue(id: String) = queueController.removeSavedQueue(id)
    fun renameSavedQueue(id: String, name: String) = queueController.renameSavedQueue(id, name)
    fun duplicateSavedQueue(id: String, name: String) = queueController.duplicateSavedQueue(id, name)
    fun convertSavedQueue(id: String, kind: me.d3sox.nevumi.queue.SavedQueueKind) = queueController.convertSavedQueue(id, kind)
    fun removeQueueEntry(entryId: String) = queueController.removeQueueEntry(entryId)
    fun moveQueueEntry(entryId: String, destination: Int, section: me.d3sox.nevumi.queue.QueueSection? = null) = queueController.moveQueueEntry(entryId, destination, section)
    fun clearQueue(selection: me.d3sox.nevumi.queue.QueueClear = me.d3sox.nevumi.queue.QueueClear.ALL) = queueController.clearQueue(selection)
    fun moveQueueEntryToSection(entryId: String, section: me.d3sox.nevumi.queue.QueueSection) = queueController.moveQueueEntryToSection(entryId, section)
    fun enqueue(trackId: String, operation: QueueAction, origin: me.d3sox.nevumi.queue.QueueOrigin? = null) = queueController.enqueue(listOf(trackId), operation, origin)
    fun enqueue(trackIds: List<String>, operation: QueueAction, origin: me.d3sox.nevumi.queue.QueueOrigin? = null) = queueController.enqueue(trackIds, operation, origin)

    override fun close() { context.scope.cancel(); pairedDevices?.close(); serverChanges.close(); offline?.close(); scrobbling?.close(); soundCloud?.close(); youTubeDownloads?.close(); engine.close() }

    suspend fun closeAndJoin() = withContext(NonCancellable) {
        shutdown.withLock {
            if (shutdownFinished) return@withLock
            try {
                if (context.supervisor.isActive) engine.pause()
                context.scope.cancel()
                pairedDevices?.closeAndJoin()
                serverChanges.closeAndJoin()
                offline?.closeAndJoin()
                scrobbling?.closeAndJoin()
                soundCloud?.closeAndJoin()
                youTubeDownloads?.closeAndJoin()
                context.supervisor.join()
                val playback = engine.status.value
                listeningHistory?.record(playback.copy(playing = false), enabled = state.value.preferences.recordListeningHistory)
                listeningHistory?.let { history -> context.update { it.copy(listens = history.all()) } }
                scrobbling?.enqueueEligible()
                if (playback.entryId != null && playback.entryId == queue.snapshot().currentEntryId)
                    queue.setPosition(playback.positionMs)
                try { longSongResume.saveOnClose(playback) } catch (_: Exception) { }
            } finally {
                engine.close()
                shutdownFinished = true
            }
        }
    }
}
