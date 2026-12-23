package me.d3sox.nevumi.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.d3sox.nevumi.artwork.ArtworkLibrary
import me.d3sox.nevumi.library.LocalFolderRules
import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.library.TrackMetadata
import me.d3sox.nevumi.library.TrackSource
import me.d3sox.nevumi.queue.QueueAction
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.notice_soundcloud_added
import me.d3sox.nevumi.resources.notice_soundcloud_check_tags
import me.d3sox.nevumi.resources.notice_soundcloud_downloading
import me.d3sox.nevumi.resources.notice_soundcloud_failed
import me.d3sox.nevumi.resources.notice_soundcloud_needs_choice
import me.d3sox.nevumi.resources.notice_soundcloud_saved_outside
import me.d3sox.nevumi.soundcloud.*
import kotlin.time.Clock

/** The part of the listener's SoundCloud feed loaded so far, newest first; [nextCursor] continues it, and null ends it. */
data class SoundCloudFeed(val items: List<SoundCloudFeedItem> = emptyList(), val nextCursor: String? = null, val loadedAt: Long? = null,
    val loading: Boolean = false, val error: String? = null)

/** Searches, streams and shows SoundCloud's feed through sc-gate-dl, and follows its downloads until the songs join the library. */
class SoundCloudController internal constructor(private val context: ControllerContext, private val server: ServerController,
    private val library: MusicLibrary, private val libraryController: LibraryController, private val queueController: QueueController,
    private val artwork: ArtworkLibrary?,
    private val soundCloud: SoundCloudDownloads?) {
    val soundCloudAvailable: Boolean get() = soundCloud != null
    val soundCloudDeviceDownloads: Boolean get() = soundCloud?.deviceDownloads == true
    private val mutableFeed = MutableStateFlow(SoundCloudFeed())
    val feed = mutableFeed.asStateFlow()
    private val feedLoads = Mutex()
    private val streamed = StreamedSongs(context, library, artwork) { service().artwork(it) }

    init {
        soundCloud?.let { service -> context.scope.launch {
            var shown: SoundCloudProfile? = null
            service.profile.collect { profile ->
                // Another server has another feed, and a signed-out account none. This comes before the pages learn of the change,
                // as they then load the feed again.
                if (shown?.baseUrl != profile?.baseUrl || shown?.feed == true && profile?.feed != true) mutableFeed.value = SoundCloudFeed()
                shown = profile
                context.update { it.copy(soundCloud = profile) }
            }
        } }
        soundCloud?.let { service -> context.scope.launch {
            var previous: Map<String, SoundCloudJobState>? = null
            service.jobs.collect { jobs ->
                if (jobs == null) return@collect
                context.update { it.copy(soundCloudJobs = jobs) }
                // Jobs stored before this launch only announce later changes.
                val before = previous
                previous = jobs.associate { it.id to it.state }
                if (before != null) jobs.filter { before[it.id] != it.state }.forEach { job ->
                    val message = when (job.state) {
                        SoundCloudJobState.NEEDS_LINK, SoundCloudJobState.NEEDS_TRACK -> Res.string.notice_soundcloud_needs_choice
                        SoundCloudJobState.NEEDS_TAGS -> Res.string.notice_soundcloud_check_tags
                        SoundCloudJobState.FAILED, SoundCloudJobState.LOST -> Res.string.notice_soundcloud_failed
                        else -> null
                    }
                    if (message != null) context.mutableNotices.tryEmit(ActionNotice(message, ActionDestination.SOUNDCLOUD_DOWNLOADS, arguments = listOf(job.track.title),
                        duration = NoticeDuration.UNTIL_DISMISSED))
                }
            }
        } }
        soundCloud?.let { service -> context.scope.launch {
            service.completed.collect { job ->
                val trackId = job.trackId
                // Nothing separates linked songs again, so one that may only share the download's tags keeps streaming on its own.
                if (trackId != null && library.findTrack(trackId)?.let(job::savedAs) == true)
                    streamed.linkTo(trackId, sourceId(job.track)) { libraryController.linkTracks(trackId, it).join() }
                context.mutableNotices.tryEmit(if (trackId != null) ActionNotice(Res.string.notice_soundcloud_added, arguments = listOf(job.track.title),
                    play = { queueController.playTrack(trackId, listOf(trackId), 0, "SoundCloud") })
                    else ActionNotice(Res.string.notice_soundcloud_saved_outside, ActionDestination.SOUNDCLOUD_DOWNLOADS, arguments = listOf(job.track.title),
                        duration = NoticeDuration.LONG))
            }
        } }
    }

    private fun service() = requireNotNull(soundCloud) { "SoundCloud downloads are unavailable" }
    private suspend fun reachProfile() { context.state.value.soundCloud?.let { server.scGateAccess(it.baseUrl) } }

    suspend fun testSoundCloud(address: String): ScGateCapabilities {
        server.scGateAccess(address)
        return service().capabilities(address)
    }
    suspend fun soundCloudServerUpdate(address: String): ScGateUpdate? {
        server.scGateAccess(address)
        return service().serverUpdate(address)
    }
    suspend fun connectSoundCloud(address: String, format: ScGateFormat, destination: SoundCloudDestination, browser: ScGateBrowser? = null,
        reviewTags: Boolean = false): SoundCloudProfile {
        server.scGateAccess(address)
        // Queued SoundCloud songs stream from the new server.
        return service().connect(address, format, destination, browser, reviewTags).also { server.reloadStreams() }
    }
    fun updateSoundCloud(format: ScGateFormat, destination: SoundCloudDestination, browser: ScGateBrowser?, reviewTags: Boolean) =
        context.action(serialized = false) { service().update(format, destination, browser, reviewTags) }
    suspend fun disconnectSoundCloud() {
        service().disconnect()
        server.reloadStreams()
    }

    /** Loads the newest part of the feed, unless it loaded a few minutes ago; [force] loads it anyway. */
    suspend fun refreshFeed(force: Boolean = false) = loadFeed { feed ->
        if (force || feed.loadedAt == null || Clock.System.now().toEpochMilliseconds() - feed.loadedAt !in 0..<FEED_FRESH_MS) null else feed
    }

    /** Loads the part of the feed after the one loaded last. */
    suspend fun loadMoreFeed() {
        val cursor = feed.value.nextCursor ?: return
        // A refresh meanwhile starts over, so the older cursor no longer continues the list.
        loadFeed(cursor) { feed -> feed.takeIf { it.nextCursor != cursor } }
    }

    /** Loads the page at [cursor]; [current] returns the feed when it needs no load any more once earlier loads finished. */
    private suspend fun loadFeed(cursor: String? = null, current: (SoundCloudFeed) -> SoundCloudFeed?) = feedLoads.withLock {
        if (current(mutableFeed.value) != null) return@withLock
        val server = service().profile.value?.baseUrl
        // What a server sent or failed with before Settings switched to another one is not part of the new one's feed.
        fun update(change: (SoundCloudFeed) -> SoundCloudFeed) =
            mutableFeed.update { if (service().profile.value?.baseUrl == server) change(it) else it }
        update { it.copy(loading = true, error = null) }
        try {
            reachProfile()
            service().checkCapabilities()
            // Without the listener's account there is no feed; the profile says so.
            if (service().profile.value?.feed != true) return@withLock
            val page = service().feed(cursor) ?: return@withLock
            update { feed ->
                // A song reposted again later would show twice.
                val known = if (cursor == null) emptyList() else feed.items
                val ids = known.mapTo(HashSet()) { it.track.id }
                feed.copy(items = known + page.items.filter { ids.add(it.track.id) }, nextCursor = page.nextCursor,
                    loadedAt = if (cursor == null) Clock.System.now().toEpochMilliseconds() else feed.loadedAt)
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { update { it.copy(error = failure.message ?: "The SoundCloud feed is unavailable") } }
        finally { update { it.copy(loading = false) } }
    }

    suspend fun feedLogin(): ScGateFeedLogin {
        reachProfile()
        return service().feedLogin()
    }

    /**
     * Opens SoundCloud's sign-in for the listener's own account in a browser on sc-gate-dl's machine. Returns the address of its
     * browser viewer, or null when the browser only shows on that machine's screen.
     */
    suspend fun signInToFeed(): String? {
        reachProfile()
        service().signInToFeed()
        return service().browserView()
    }

    /** Waits until the sign-in open on sc-gate-dl ends. */
    suspend fun awaitFeedSignIn(): ScGateFeedLogin {
        val service = service()
        var failures = 0
        var login: ScGateFeedLogin? = null
        while (login?.signingIn != false) {
            delay(SIGN_IN_POLL_MS)
            // Android may cut the network while the listener signs in in the browser.
            try { login = service.feedLogin(); failures = 0 }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { if (++failures >= 10) throw failure }
        }
        if (login.signedIn) {
            // Another account may have signed in, whose feed replaces the one shown. A load still running ends first, as its songs
            // or its rejection belong to the earlier account.
            feedLoads.withLock {
                mutableFeed.value = SoundCloudFeed()
                context.state.value.soundCloud?.let { service.capabilities(it.baseUrl) }
            }
            // The page that asked for the sign-in may close now, which must not stop the feed from loading.
            context.scope.launch { refreshFeed(force = true) }
        }
        return login
    }

    private fun SoundCloudTrack.streamed() = StreamedSong(TrackMetadata(title, artist, durationMs = durationMs, genres = listOfNotNull(genre)),
        TrackSource(sourceId(this), SourceKind.SOUNDCLOUD, url), artworkUrl)

    /** Streams [tracks], such as the feed, starting at [index]. */
    fun playSoundCloud(tracks: List<SoundCloudTrack>, index: Int, name: String): kotlinx.coroutines.Job {
        // Numbered when tapped, so anything chosen while the songs load wins.
        val request = ++context.playRequests
        return context.action(serialized = false) {
            reachProfile()
            val songs = tracks.map { it.streamed() }
            val ids = streamed.import(songs)
            // The other covers follow while the first song plays.
            streamed.saveArtwork(songs, ids, first = ids[index]) { current ->
                queueController.playTrack(current[index], current, index, name, request = request).join()
            }
        }
    }

    fun enqueueSoundCloud(track: SoundCloudTrack, action: QueueAction) = context.action(serialized = false) {
        reachProfile()
        val songs = listOf(track.streamed())
        streamed.saveArtwork(songs, streamed.import(songs)) { ids -> queueController.enqueue(ids, action).join() }
    }

    suspend fun searchSoundCloud(query: String, offset: Int = 0): SoundCloudPage {
        reachProfile()
        return service().search(query, offset)
    }
    suspend fun soundCloudArtwork(url: String): ByteArray = service().artwork(url)
    /** [keepOffline] also downloads a song added to the music server for offline playback; [reviewTags] defaults to the setting. */
    fun downloadFromSoundCloud(track: SoundCloudTrack, destination: ScGateDestination, keepOffline: Boolean = false,
        reviewTags: Boolean? = null) = context.action(serialized = false) {
        val service = service()
        val profile = requireNotNull(context.state.value.soundCloud) { "Set up SoundCloud downloads in Settings first" }
        if (destination == ScGateDestination.LIBRARY) requireNotNull(context.state.value.server) { "Connect to your music server first" }
        server.scGateAccess(profile.baseUrl)
        context.confirm(Res.string.notice_soundcloud_downloading, ActionDestination.SOUNDCLOUD_DOWNLOADS, arguments = listOf(track.title))
        service.download(track, destination, keepOffline, reviewTags)
    }
    fun submitSoundCloudLink(id: String, link: String) = context.action(serialized = false) {
        reachProfile()
        service().submitLink(id, link)
    }
    fun useSoundCloudStream(id: String) = context.action(serialized = false) {
        reachProfile()
        service().useStream(id)
    }
    fun chooseSoundCloudTrack(id: String, url: String) = context.action(serialized = false) { service().chooseBandcampTrack(id, url) }
    suspend fun soundCloudCover(id: String, fromFile: Boolean): ByteArray = service().cover(id, fromFile)
    suspend fun finishSoundCloudTags(id: String, choice: ScGateTagChoice) {
        reachProfile()
        service().finishTags(id, choice)
    }
    /** The address of sc-gate-dl's browser viewer, which a browser on this device can open. */
    suspend fun soundCloudBrowserView(id: String): String {
        reachProfile()
        return service().browserView(id)
    }
    fun cancelSoundCloudDownload(id: String) = context.action(serialized = false) { service().cancel(id) }
    /** Retries in [browser], or else in the browser mode chosen in Settings. */
    fun retrySoundCloudDownload(id: String, browser: ScGateBrowser? = null) = context.action(serialized = false) {
        reachProfile()
        service().retry(id, browser)
    }
    fun dismissSoundCloudDownload(id: String) = context.action(serialized = false) { service().dismiss(id) }
    /** Adds the folder a finished download was saved to, so the song joins the library. */
    fun addSoundCloudFolder(id: String) = context.action(serialized = false) {
        val folder = requireNotNull(context.state.value.soundCloudJobs.firstOrNull { it.id == id }?.excludedFolder) { "The download is no longer listed" }
        val rules = LocalFolderRules(context.state.value.preferences.includeFolders, context.state.value.preferences.excludeFolders)
        // Lifting an excluded parent would add everything else in it too, so leave that choice to Local music settings.
        rules.excludedParent(folder)?.let { parent ->
            error("Your excluded folder $parent also hides $folder. Remove that exclusion in Settings › Local music to add your downloads.")
        }
        val allowed = rules.allowing(folder)
        libraryController.updateLocalFolders(allowed.included, allowed.excluded).join()
        service().importSaved(id)
    }

    private companion object {
        const val FEED_FRESH_MS = 5 * 60_000L
        const val SIGN_IN_POLL_MS = 2_000L
        fun sourceId(track: SoundCloudTrack) = "soundcloud:${track.id}"
    }
}
