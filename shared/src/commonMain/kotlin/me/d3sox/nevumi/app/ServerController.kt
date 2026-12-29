package me.d3sox.nevumi.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.d3sox.nevumi.resources.*
import me.d3sox.nevumi.artwork.ArtworkLibrary
import me.d3sox.nevumi.downloads.OfflineMusic
import me.d3sox.nevumi.history.Scrobbling
import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.library.TrackSource
import me.d3sox.nevumi.navidrome.ImportedLibrary
import me.d3sox.nevumi.navidrome.NavidromeChanges
import me.d3sox.nevumi.navidrome.NavidromeClient
import me.d3sox.nevumi.navidrome.NavidromeConnection
import me.d3sox.nevumi.navidrome.CONCURRENT_COVERS
import me.d3sox.nevumi.navidrome.NavidromeRequestException
import me.d3sox.nevumi.navidrome.NavidromeException
import me.d3sox.nevumi.navidrome.ServerCredentials
import me.d3sox.nevumi.navidrome.ServerProfile
import me.d3sox.nevumi.navidrome.ServerRefreshProgress
import me.d3sox.nevumi.navidrome.ServerRefreshStage
import me.d3sox.nevumi.navidrome.ServerSong
import me.d3sox.nevumi.navidrome.SkippedItems
import me.d3sox.nevumi.navidrome.serverUnavailable
import me.d3sox.nevumi.playback.PlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.sftp.ServerFiles
import me.d3sox.nevumi.sftp.SftpAuthentication
import me.d3sox.nevumi.sftp.SftpProfile
import me.d3sox.nevumi.tunnel.TailscaleStatus
import me.d3sox.nevumi.tunnel.Tunnel
import me.d3sox.nevumi.tunnel.TunnelRoutes
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** Connects the music server and its files: imports, uploads, the Tailscale tunnel and new stream URLs when the routes change. */
class ServerController internal constructor(private val context: ControllerContext, private val loader: AppStateLoader,
    private val playback: PlaybackController, private val libraryController: LibraryController, private val library: MusicLibrary,
    private val queue: PlaybackQueue, private val engine: PlaybackEngine, private val navidrome: NavidromeConnection?,
    private val serverFiles: ServerFiles?, private val serverChanges: NavidromeChanges?, private val artwork: ArtworkLibrary?,
    private val offline: OfflineMusic?, private val tunnel: Tunnel?, private val scrobbling: Scrobbling?,
    private val networkAccess: suspend (String) -> Unit) {
    val serverFilesAvailable: Boolean get() = serverFiles != null
    private val serverImports = Mutex()
    private val serverRefreshJob = MutableStateFlow<Job?>(null)
    /** The running [checkServerLibrary] import, which a refresh the user starts takes over from. */
    private val automaticRefresh = MutableStateFlow<Job?>(null)
    private var libraryCheckedAt: TimeMark? = null

    init {
        // Subscribe before the first sync so its notices are not lost.
        serverChanges?.let { changes -> context.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            changes.discardedEdits.collect { name ->
                context.mutableNotices.tryEmit(ActionNotice(Res.string.notice_playlist_edit_discarded, ActionDestination.PLAYLISTS,
                    arguments = listOf(name), duration = NoticeDuration.LONG))
            }
        } }
        serverChanges?.start()
        // Warming up can wait up to 30 seconds inside Tailscale, which cancelling cannot interrupt, so closing does not wait for it.
        serverFiles?.let { files -> CoroutineScope(Dispatchers.Default).launch { files.warmUp() } }
    }

    suspend fun serverMusicDirectories() = requireNotNull(serverFiles) { "Server file editing is unavailable" }.libraries()
    suspend fun connectServerFiles(profile: SftpProfile, libraryId: Long, authentication: SftpAuthentication) {
        reachAccess(profile.host, tunnel?.routes()?.serverFiles == true)
        requireNotNull(serverFiles) { "Server file editing is unavailable" }.connect(profile, libraryId, authentication)
        context.operations.withLock { loader.refresh() }
    }
    suspend fun tailscaleStatus() = requireNotNull(tunnel) { "Tailscale is unavailable" }.status()
    suspend fun signInToTailscale(controlUrl: String, authKey: String?): TailscaleStatus {
        if (controlUrl.isNotEmpty()) networkAccess(controlUrl)
        return requireNotNull(tunnel) { "Tailscale is unavailable" }.signIn(controlUrl, authKey).also { reloadStreams() }
    }
    suspend fun signOutOfTailscale() {
        requireNotNull(tunnel) { "Tailscale is unavailable" }.signOut()
        reloadStreams()
    }
    suspend fun tunnelRoutes() = tunnel?.routes() ?: TunnelRoutes()
    suspend fun updateTunnelRoutes(routes: TunnelRoutes) {
        val tunnel = requireNotNull(tunnel) { "Tailscale is unavailable" }
        val previous = tunnel.routes()
        if (routes.musicServer && !previous.musicServer || routes.serverFiles && !previous.serverFiles || routes.scGate && !previous.scGate)
            reachAccess("", tunneled = true)
        tunnel.updateRoutes(routes)
        reloadStreams()
    }
    /**
     * Stream URLs depend on the music server, sc-gate-dl and the relays to them, so the loaded queue gets new ones when one changes.
     * Failures go to the app state, because the route change they follow is already saved.
     */
    internal suspend fun reloadStreams() = context.operations.withLock {
        try {
            if (playback.queueLoaded) engine.updateQueue(playback.playableQueue(queue.snapshot()))
            loader.refresh()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { context.update { it.copy(error = failure.message ?: "Playback could not switch connections") } }
    }
    /** Tailscale learns peer endpoints internally. A blank address asks for local network access, so peers on the LAN connect directly. */
    internal suspend fun reachAccess(address: String, tunneled: Boolean) = networkAccess(if (tunneled) "" else address)
    internal suspend fun musicServerAccess(address: String) = reachAccess(address, tunnel?.routes()?.musicServer == true)
    internal suspend fun scGateAccess(address: String) = reachAccess(address, tunnel?.routes()?.scGate == true)
    suspend fun disconnectServerFiles() {
        requireNotNull(serverFiles) { "Server file editing is unavailable" }.disconnect()
        context.operations.withLock { loader.refresh() }
    }
    fun uploadTrack(trackId: String, relativePath: String) = context.action(serialized = false) {
        context.update { it.copy(error = null) }
        uploading { requireNotNull(serverFiles) { "Server uploads are unavailable" }.upload(trackId, relativePath) }
    }
    fun retryServerUpload(id: String) = context.action(serialized = false) {
        context.update { it.copy(error = null) }
        uploading { requireNotNull(serverFiles) { "Server uploads are unavailable" }.retryUpload(id) }
    }
    private suspend fun uploading(block: suspend () -> Unit) {
        context.update { it.copy(activeUploads = it.activeUploads + 1) }
        try { block() }
        finally {
            context.update { it.copy(activeUploads = it.activeUploads - 1) }
            context.operations.withLock { loader.refresh() }
        }
    }
    fun discardServerUpload(id: String) = context.action(serialized = false) {
        context.update { it.copy(error = null) }
        try { requireNotNull(serverFiles) { "Server uploads are unavailable" }.discardUpload(id) }
        finally { context.operations.withLock { loader.refresh() } }
    }

    fun connectServer(address: String, username: String, password: String) = serverRefreshAction {
        val connection = requireNotNull(navidrome) { "Server setup is unavailable" }
        musicServerAccess(address)
        connection.connect(address, ServerCredentials(username, password))
        val client = requireNotNull(connection.client())
        scrobbling?.serverSignedIn(client)
        importServer(client)
    }

    fun refreshServer() = serverRefreshAction {
        navidrome?.profile()?.let { musicServerAccess(it.baseUrl) }
        val client = requireNotNull(navidrome?.client()) { "Connect to the music server first" }
        findNewFiles(client)
        importServer(client).also { offline?.retry() }
    }

    /** Asks the server to look for new files first, since many servers only do so once a day. */
    private suspend fun findNewFiles(client: NavidromeClient) {
        context.update { it.copy(serverRefresh = ServerRefreshProgress(ServerRefreshStage.SCANNING)) }
        try { client.rescan() }
        catch (cancelled: CancellationException) { throw cancelled }
        // Most accounts without administrator rights may not start a scan; the refresh still imports what the server knows.
        catch (_: NavidromeException) { }
        catch (failure: NavidromeRequestException) { if (failure.unreachable) throw failure }
    }

    /**
     * Imports the library again when the server scanned it since the last import, or once a day for what no scan shows, such as
     * favorites set in another app. The app calls this while it is in the foreground; at most one check runs per interval.
     * It stays out of sight and a failure only leaves the work to the next check.
     */
    fun checkServerLibrary(): Job = context.scope.launch {
        context.state.first { it.started }
        if (navidrome == null || libraryCheckedAt?.let { it.elapsedNow() < LIBRARY_CHECK_INTERVAL } == true) return@launch
        if (serverRefreshJob.value != null || !serverImports.tryLock()) return@launch
        libraryCheckedAt = TimeSource.Monotonic.markNow()
        automaticRefresh.value = currentCoroutineContext()[Job]
        try {
            val client = navidrome.client() ?: return@launch
            val version = client.libraryVersion() ?: return@launch
            val imported = navidrome.importedLibrary(client.serverId)
            if (imported?.version == version && now() - imported.at in 0..<LIBRARY_MAX_AGE_MS) return@launch
            try { importServer(client, automatic = true) }
            finally { context.action { loader.refresh() } }
            context.update { if (it.serverRefresh?.stage == ServerRefreshStage.FAILED) it.copy(serverRefresh = null) else it }
            offline?.retry()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { /* The next check tries again. */ }
        finally { automaticRefresh.value = null; serverImports.unlock() }
    }

    private fun now() = Clock.System.now().toEpochMilliseconds()

    fun cancelServerRefresh() { serverRefreshJob.value?.cancel() }

    fun dismissServerRefresh() {
        context.update { if (it.serverRefresh?.running == true) it else it.copy(serverRefresh = null) }
    }

    /** Runs a server import, which returns its completed progress. */
    private fun serverRefreshAction(block: suspend () -> ServerRefreshProgress) = context.action(serialized = false) {
        // Claimed first, so no automatic refresh starts from here on; one started by the user before this one goes on instead.
        if (!serverRefreshJob.compareAndSet(null, currentCoroutineContext()[Job])) return@action
        // Shown before an automatic import stops, so no backup starts between the two with songs that are not matched yet.
        context.update { it.copy(loading = true, error = null, serverRefresh = ServerRefreshProgress(ServerRefreshStage.CONNECTING)) }
        var result = ServerRefreshProgress(ServerRefreshStage.CANCELLED)
        try { takeOverImports() } catch (cancelled: CancellationException) {
            context.update { it.copy(loading = false, serverRefresh = result) }
            serverRefreshJob.value = null
            throw cancelled
        }
        try {
            val complete = block()
            context.operations.withLock { loader.refresh() }
            result = complete
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val partial = when (context.state.value.serverRefresh?.stage) {
                ServerRefreshStage.PLAYLISTS -> "Songs are saved. Playlists could not finish. "
                ServerRefreshStage.ARTWORK -> "Songs are saved. Artwork could not finish. "
                ServerRefreshStage.MATCHING -> "Songs are saved. Matching could not finish. "
                else -> ""
            }
            result = ServerRefreshProgress(ServerRefreshStage.FAILED, message = partial + (error.message ?: "Refresh failed. Try again later."))
        } finally {
            context.update { it.copy(loading = false, serverRefresh = result) }
            serverRefreshJob.value = null
            serverImports.unlock()
            // Cancellation must not wait for an unrelated operation holding the UI lock.
            if (result.stage != ServerRefreshStage.COMPLETE) context.action { loader.refresh() }
        }
    }

    /** Locks [serverImports], stopping the import that holds it. */
    private suspend fun takeOverImports() {
        val own = currentCoroutineContext()[Job]
        while (!serverImports.tryLock()) {
            automaticRefresh.value?.cancelAndJoin()
            serverRefreshJob.value?.takeIf { it != own }?.cancelAndJoin()
            // The import may be just about to register itself, or a disconnect holds the lock.
            delay(10)
        }
    }

    fun disconnectServer() = context.action(serialized = false) {
        context.update { it.copy(loading = true, error = null, serverRefresh = null) }
        val connection = requireNotNull(navidrome) { "Server setup is unavailable" }
        val profile = connection.profile() ?: return@action context.operations.withLock { loader.refresh() }
        // An import holds a client of this connection and would mark its songs available again after this.
        takeOverImports()
        try { disconnect(connection, profile) } finally { serverImports.unlock() }
    }

    private suspend fun disconnect(connection: NavidromeConnection, profile: ServerProfile) {
        if (serverFiles?.configuration()?.serverId == profile.serverId) serverFiles.disconnect()
        // Disconnecting first lets background imports see that the connection is gone before their next batch.
        connection.disconnect()
        library.setSourceAvailability(library.tracks().flatMap { track -> track.sources.filter {
            it.kind == SourceKind.SERVER && it.id.startsWith("server:${profile.serverId}:")
        }.map { it.id } }.toSet(), false)
        context.operations.withLock {
            if (playback.queueLoaded) engine.updateQueue(playback.playableQueue(queue.snapshot()))
            loader.refresh()
        }
    }

    private suspend fun importServer(client: NavidromeClient, automatic: Boolean = false) =
        ServerImport(client, automatic).let { if (automatic) awayFromBackups(it::run) else it.run() }

    /**
     * Waits for a running backup or restore, which hold the operation lock, and keeps another from starting before [import] is done.
     * That includes matching, because a restore could not tell which of two copies of a song an entry means.
     */
    private suspend fun <T> awayFromBackups(import: suspend () -> T): T {
        context.operations.withLock { context.update { it.copy(importingLibrary = true) } }
        try { return import() } finally { context.update { it.copy(importingLibrary = false) } }
    }

    /** One import of the server's library; an [automatic] one does not report its progress. */
    private inner class ServerImport(private val client: NavidromeClient, private val automatic: Boolean) {
        private val skipped = SkippedItems()
        private fun progress(value: ServerRefreshProgress) { if (!automatic) context.update {
            it.copy(serverRefresh = value.copy(skippedPlaylists = skipped.playlists, skippedCovers = skipped.covers))
        } }

        suspend fun run(): ServerRefreshProgress {
            // Read before the catalogue, so a scan that finishes meanwhile counts as new.
            val version = try { client.libraryVersion() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            val catalogue = importSongs()
            artwork?.let { importCovers(it, catalogue) }
            progress(ServerRefreshProgress(ServerRefreshStage.MATCHING))
            libraryController.linkSameFiles()
            if (version != null) navidrome?.rememberImportedLibrary(client.serverId, ImportedLibrary(version, now()))
            return ServerRefreshProgress(ServerRefreshStage.COMPLETE, processed = catalogue.size,
                skippedPlaylists = skipped.playlists, skippedCovers = skipped.covers)
        }

        private suspend fun importSongs(): List<Pair<Track, ServerSong>> {
            val paths = serverFiles?.configuration()?.serverId == client.serverId
            return serverChanges?.refreshLibrary(client, includeFilePaths = paths, onProgress = ::progress, skipped = skipped)
                ?: client.songs(includeFilePaths = paths, onProgress = ::progress).let { songs ->
                    progress(ServerRefreshProgress(ServerRefreshStage.IMPORTING, total = songs.size))
                    songs.mapIndexed { index, song ->
                        library.importTrack(song.metadata, TrackSource("server:${client.serverId}:${song.id}", SourceKind.SERVER, song.id,
                            filePath = song.filePath, fileLibraryId = song.fileLibraryId, indexedSize = song.sizeBytes)).also {
                            progress(ServerRefreshProgress(ServerRefreshStage.IMPORTING, index + 1, songs.size))
                        } to song
                    }
                }
        }

        private suspend fun importCovers(artwork: ArtworkLibrary, catalogue: List<Pair<Track, ServerSong>>) {
            progress(ServerRefreshProgress(ServerRefreshStage.ARTWORK))
            // Songs of an album share one cover; download it once instead of once per song.
            val listed = catalogue.mapNotNull { (track, song) -> song.coverArt?.let { it to track.id } }.groupBy({ it.first }, { it.second })
            val versioned = versionsCovers()
            // Songs without a cover come first, so they show one long before a large library finishes refreshing.
            val present = artwork.paths(listed.values.flatten()).keys
            val covers = if (automatic && !versioned) listed.mapValues { (_, trackIds) -> trackIds.filter { it !in present } }.filterValues { it.isNotEmpty() }
                else listed
            progress(ServerRefreshProgress(ServerRefreshStage.ARTWORK, total = covers.size))
            val pending = Channel<Pair<String, List<String>>>(Channel.UNLIMITED)
            covers.entries.sortedBy { (_, trackIds) -> trackIds.all { it in present } }.forEach { pending.trySend(it.key to it.value) }
            pending.close()
            val counting = Mutex()
            var checked = 0
            var downloads = 0
            coroutineScope { repeat(CONCURRENT_COVERS) { launch {
                for ((coverId, trackIds) in pending) {
                    var downloaded = false
                    try {
                        downloaded = if (versioned) artwork.fetchChanged(trackIds, client, coverId)
                            else { artwork.fetch(trackIds, client, coverId); true }
                        skipped.delivered()
                    }
                    catch (cancelled: CancellationException) { throw cancelled }
                    // A cover the server failed to send is skipped; the next refresh downloads it.
                    catch (error: NavidromeRequestException) { if (error.serverUnavailable) skipped.cover(error) }
                    catch (_: Exception) { /* A missing cover must not prevent importing its music. */ }
                    counting.withLock {
                        checked++
                        if (downloaded) downloads++
                        progress(ServerRefreshProgress(ServerRefreshStage.ARTWORK, checked, covers.size, downloaded = downloads))
                    }
                }
            } } }
        }

        /**
         * Navidrome changes a cover's ID with its image. Other Subsonic servers may keep it, so a refresh the user asks for downloads
         * all their covers, and an automatic one only those the library lacks.
         */
        private suspend fun versionsCovers(): Boolean = try { client.isNavidrome() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: NavidromeRequestException) { if (error.serverUnavailable) throw error else false }
            catch (_: Exception) { false }
    }

    private companion object {
        val LIBRARY_CHECK_INTERVAL = 30.seconds
        const val LIBRARY_MAX_AGE_MS = 24 * 60 * 60_000L
    }
}
