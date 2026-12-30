package me.d3sox.nevumi.soundcloud

import io.ktor.client.HttpClient
import io.ktor.http.Url
import io.ktor.http.hostWithPortIfSpecified
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import me.d3sox.nevumi.artwork.ArtworkLibrary
import me.d3sox.nevumi.downloads.OfflineMusic
import me.d3sox.nevumi.library.LocalSources
import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.navidrome.NavidromeChanges
import me.d3sox.nevumi.navidrome.NavidromeClient
import me.d3sox.nevumi.navidrome.ServerSong
import me.d3sox.nevumi.navidrome.normalizeServerAddress
import me.d3sox.nevumi.storage.MusicStore
import okio.BufferedSink
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer
import kotlin.time.Clock
import kotlin.uuid.Uuid

/** What tapping a SoundCloud search result does. */
@Serializable
enum class SoundCloudDestination { ASK, SERVER, DEVICE }

@Serializable
data class SoundCloudProfile(val baseUrl: String, val format: ScGateFormat = ScGateFormat.MP3_320,
    val destination: SoundCloudDestination = SoundCloudDestination.ASK,
    /** sc-gate-dl can save into the music server's library folder. */
    val libraryDestination: Boolean = false,
    /** How sc-gate-dl runs the browser for download gates, or null for its own default. */
    val browser: ScGateBrowser? = null,
    /** New downloads wait until their tags are checked. */
    val reviewTags: Boolean = false,
    /** The browser modes sc-gate-dl offers. */
    val browserModes: List<ScGateBrowser> = emptyList(),
    /**
     * sc-gate-dl offers a viewer for its visible browser, such as noVNC. Its address can carry a password, so it is not saved
     * but asked for each time it opens.
     */
    val browserViewer: Boolean = false,
    /** sc-gate-dl cannot sign in to SoundCloud, such as without Firefox, so gates that need an account fail. */
    val signInWarning: String? = null,
    /** sc-gate-dl can stream tracks, so songs play without downloading them. */
    val streaming: Boolean = false,
    /** Whether the listener's own account is signed in on sc-gate-dl, whose feed Home shows; null when sc-gate-dl is too old for that. */
    val feed: Boolean? = null) {
    internal fun with(capabilities: ScGateCapabilities) = copy(libraryDestination = capabilities.libraryDestination,
        browserModes = capabilities.browserModes, browserViewer = capabilities.browserViewUrl != null, signInWarning = capabilities.signInWarning,
        streaming = capabilities.streaming, feed = capabilities.feed,
        browser = browser?.takeIf { it in capabilities.browserModes })
}

/** What sc-gate-dl offers for the tags of a downloaded file; [fileTags] and [fileCover] come from the file itself. */
@Serializable
data class SoundCloudTagReview(val tags: ScGateTags, val fileTags: ScGateTags? = null, val cover: Boolean = false, val fileCover: Boolean = false,
    /** Whether sc-gate-dl found the downloaded source lossless; null when it did not check. */
    val losslessSource: Boolean? = null,
    /** The downloaded file's name on the server. */
    val fileName: String? = null,
    /** The downloaded file's size in bytes. */
    val fileSize: Long? = null)

@Serializable
enum class SoundCloudJobState { STARTING, WORKING, NEEDS_LINK, NEEDS_TRACK, NEEDS_TAGS, TRANSFERRING, IMPORTING, COMPLETE, FAILED, LOST, CANCELLED }

@Serializable
data class SoundCloudJob(
    val id: String,
    val track: SoundCloudTrack,
    val destination: ScGateDestination,
    val format: ScGateFormat,
    /** The sc-gate-dl server that knows [remoteId], which stays the same when Settings switch to another server. */
    val baseUrl: String,
    /** The music server whose library a [ScGateDestination.LIBRARY] download goes into. */
    val musicServerId: String? = null,
    val state: SoundCloudJobState,
    val keepOffline: Boolean = false,
    val remoteId: String? = null,
    val message: String = "",
    val percent: Int = 0,
    /** The gate browser waits for someone to solve a captcha or sign in. */
    val attention: Boolean = false,
    val bandcampTracks: List<BandcampChoice> = emptyList(),
    /** The finished file's name on the server. */
    val fileName: String? = null,
    /** Where the file was saved on this device. */
    val location: String? = null,
    val trackId: String? = null,
    /** The music server's song for the downloaded file, saved as soon as an import finds it. */
    val serverSongId: String? = null,
    /**
     * What the library knew when the download started, so an import can tell the new song apart: the revision of its server songs,
     * which covers songs whose tags changed later, and the songs that matched then, which covers ones relinked since.
     */
    val knownSongsRevision: Long? = null,
    val knownSongIds: List<String>? = null,
    /**
     * The known songs whose files were gone then, such as one deleted to download it again. Navidrome gives a new file with the
     * same tags the song of the file it replaces, so such a song can still be this download's.
     */
    val missingSongIds: List<String>? = null,
    /** The device folder the song was saved to while the local folder rules leave it out of the library. */
    val excludedFolder: String? = null,
    val createdAt: Long = 0,
    /** sc-gate-dl waits with the downloaded file until its tags are checked. */
    val reviewTags: Boolean = false,
    /** What sc-gate-dl offers while the job is [SoundCloudJobState.NEEDS_TAGS]. */
    val review: SoundCloudTagReview? = null,
    /** The tags written into the file, when they were checked. */
    val tags: ScGateTags? = null,
    /** sc-gate-dl's visible gate browser is open, so its browser viewer shows it. */
    val browser: Boolean = false,
    /** The browser mode sc-gate-dl last ran the job's gate in. */
    val browserMode: ScGateBrowser? = null,
) {
    val active: Boolean get() = state in setOf(SoundCloudJobState.STARTING, SoundCloudJobState.WORKING,
        SoundCloudJobState.TRANSFERRING, SoundCloudJobState.IMPORTING)
    val finished: Boolean get() = state in setOf(SoundCloudJobState.COMPLETE, SoundCloudJobState.FAILED,
        SoundCloudJobState.LOST, SoundCloudJobState.CANCELLED)
    /** sc-gate-dl still has the failed job, so it can try another browser mode, another gate link or the SoundCloud stream. */
    val recoverable: Boolean get() = state == SoundCloudJobState.FAILED && remoteId != null && fileName == null

    /**
     * Whether [track] surely holds the file this job saved. A music server that lists no file paths is searched by title and
     * artist, which another song can share, and a song whose file was gone before may have got its old file back.
     */
    internal fun savedAs(track: Track): Boolean = destination == ScGateDestination.CLIENT ||
        fileName != null && serverSongId !in missingSongIds.orEmpty() &&
        track.sources.any { it.id == "server:$musicServerId:$serverSongId" && it.filePath.isNamed(fileName) }
}

private fun String?.isNamed(fileName: String) = this != null && (this == fileName || endsWith("/$fileName"))

/** Saves finished downloads on this device. */
interface DeviceMusicFiles {
    /** The folder downloads go to, written like a folder picked in Local music. */
    val folder: String
    /** Writes a new file named like [fileName] through [write] and returns its location for the local scanner. */
    suspend fun save(fileName: String, write: suspend (BufferedSink) -> Unit): String
}

internal fun downloadFileName(name: String): String {
    val file = name.substringAfterLast('/').substringAfterLast('\\').trim()
    require(file.isNotEmpty() && file != "." && file != ".." && !file.startsWith(".")) { "sc-gate-dl returned an invalid file name" }
    return file
}

private val windowsForbidden = Regex("""[<>:"|?*\u0000-\u001F]""")
private val windowsDevice = Regex("""(?i)^(con|prn|aux|nul|com\d|lpt\d)(?=\.|$)""")

/** A server's file name as Windows can store it: some characters are forbidden there and device names are reserved. */
internal fun windowsFileName(name: String): String = windowsDevice.replace(windowsForbidden.replace(name, "_"), "$1_").trimEnd('.', ' ')

/** Saves downloads into a folder, without replacing a file that already has the same name. */
class DirectoryMusicFiles(override val folder: String) : DeviceMusicFiles {
    private companion object { val publishing = Mutex() }
    override suspend fun save(fileName: String, write: suspend (BufferedSink) -> Unit): String = withContext(Dispatchers.IO) {
        val fs = FileSystem.SYSTEM
        val root = folder.toPath()
        fs.createDirectories(root)
        val name = downloadFileName(fileName).let { if (Path.DIRECTORY_SEPARATOR == "\\") windowsFileName(it) else it }
        // Named without the song, so a name near the file system's length limit still fits.
        val partial = root / ".${Uuid.random()}.part"
        try {
            val sink = fs.sink(partial).buffer()
            try { write(sink) } finally { sink.close() }
            val base = name.substringBeforeLast('.')
            val extension = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
            // Choosing a free name and moving there are one step, so two downloads with the same name cannot replace each other.
            publishing.withLock {
                val target = generateSequence(1) { it + 1 }.map { if (it == 1) root / name else root / "$base ($it)$extension" }
                    .first { !fs.exists(it) }
                fs.atomicMove(partial, target)
                target.toString()
            }
        } finally { fs.delete(partial, mustExist = false) }
    }
}

/**
 * Searches SoundCloud and tracks downloads through an sc-gate-dl server. Jobs survive restarts: their state is stored,
 * active ones are polled, and finished files are indexed on the music server or saved to this device.
 */
class SoundCloudDownloads(private val store: MusicStore, private val http: HttpClient,
    private val route: suspend (String) -> String = { it },
    private val files: DeviceMusicFiles? = null,
    private val localSources: LocalSources? = null,
    private val server: suspend () -> NavidromeClient? = { null },
    private val serverChanges: NavidromeChanges? = null,
    private val artwork: ArtworkLibrary? = null,
    private val offline: OfflineMusic? = null,
    private val scheduleWork: ((userInitiated: Boolean) -> Unit)? = null,
    private val pollMillis: Long = 2_000) : AutoCloseable {
    private val supervisor = SupervisorJob()
    private val scope = CoroutineScope(supervisor + Dispatchers.IO)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val runs = Mutex()
    private val edits = Mutex()
    // Profile writes, so a late settings change cannot bring back a profile that Disconnect removed.
    private val profiles = Mutex()
    // Jobs whose creation request is running in this process.
    private val creating = MutableStateFlow<Set<String>>(emptySet())
    // Consecutive failed polls per job, so a short outage does not end a download.
    private val failures = MutableStateFlow<Map<String, Int>>(emptyMap())
    @kotlin.concurrent.Volatile private var capabilitiesChecked = false
    private val mutableProfile = MutableStateFlow<SoundCloudProfile?>(null)
    val profile = mutableProfile.asStateFlow()
    private val mutableJobs = MutableStateFlow<List<SoundCloudJob>?>(null)
    /** Newest first, or null until the stored jobs are loaded. */
    val jobs = mutableJobs.asStateFlow()
    // Jobs resumed at launch can finish before the app subscribes, which still has to link their streamed songs.
    private val mutableCompleted = MutableSharedFlow<SoundCloudJob>(replay = 16)
    /** Jobs that just finished adding their song, including the last few that finished before collection started. */
    val completed = mutableCompleted.asSharedFlow()
    val deviceDownloads: Boolean get() = files != null && localSources != null

    init {
        scope.launch {
            forgetBrowserViewAddress()
            store.database.records().observeRevision("soundcloud-settings").distinctUntilChanged().collect {
                mutableProfile.value = store.read("soundcloud:profile")
            }
        }
        scope.launch {
            store.database.records().observeRevision("soundcloud-jobs").distinctUntilChanged().collect {
                mutableJobs.value = store.list<SoundCloudJob>("soundcloud-jobs").sortedByDescending { it.createdAt }
            }
        }
        scope.launch {
            // The app stopped while sc-gate-dl was creating these jobs, so their server IDs are unknown.
            edits.withLock { store.transaction {
                store.list<SoundCloudJob>("soundcloud-jobs").filter { it.state == SoundCloudJobState.STARTING && it.id !in creating.value }.forEach {
                    save(it.copy(state = SoundCloudJobState.FAILED, message = "Interrupted. Retry to start again."))
                }
            } }
            wake.trySend(Unit)
            while (isActive) {
                withTimeoutOrNull(30_000) { wake.receive() }
                try {
                    if (scheduleWork == null) runPending()
                    else if (store.list<SoundCloudJob>("soundcloud-jobs").any { it.active }) scheduleWork.invoke(false)
                } catch (cancelled: CancellationException) { currentCoroutineContext().ensureActive() }
            }
        }
    }

    override fun close() { supervisor.cancel() }
    suspend fun closeAndJoin() { close(); supervisor.join() }

    // Earlier versions saved the browser viewer's address, which can carry a password; only whether there is one stays.
    private suspend fun forgetBrowserViewAddress() = profiles.withLock {
        val saved = store.database.records().read("soundcloud:profile") ?: return@withLock
        val address = store.json.parseToJsonElement(saved).jsonObject["browserViewUrl"] ?: return@withLock
        val profile = store.read<SoundCloudProfile>("soundcloud:profile") ?: return@withLock
        store.put("soundcloud:profile", "soundcloud-settings", profile.copy(browserViewer = address !is JsonNull))
    }

    private suspend fun save(job: SoundCloudJob) = store.put("soundcloud-job:${job.id}", "soundcloud-jobs", job)
    private suspend fun job(id: String): SoundCloudJob = requireNotNull(store.read("soundcloud-job:$id")) { "The download is no longer listed" }

    /** Saves [next] only when nobody changed the job since [expected] was read, such as a cancellation during a request. */
    private suspend fun replace(expected: SoundCloudJob, next: SoundCloudJob): Boolean = edits.withLock {
        if (store.read<SoundCloudJob>("soundcloud-job:${expected.id}") != expected) false else { save(next); true }
    }

    private fun schedule() {
        if (scheduleWork == null) wake.trySend(Unit) else scheduleWork.invoke(true)
    }

    private suspend fun client(): ScGateClient {
        val profile = requireNotNull(store.read<SoundCloudProfile>("soundcloud:profile")) { "Set up SoundCloud downloads in Settings first" }
        return ScGateClient(http, profile.baseUrl, route(profile.baseUrl))
    }

    private suspend fun client(job: SoundCloudJob) = ScGateClient(http, job.baseUrl, route(job.baseUrl))

    /** The browser mode chosen for the job's server in Settings, which may have changed since the job started. */
    private suspend fun browser(job: SoundCloudJob) = store.read<SoundCloudProfile>("soundcloud:profile")?.takeIf { it.baseUrl == job.baseUrl }?.browser

    /** Also updates the connected server's profile, which may have gained a library folder or a browser viewer since it was set up. */
    suspend fun capabilities(baseUrl: String): ScGateCapabilities {
        val address = normalizeServerAddress(baseUrl)
        val capabilities = ScGateClient(http, address, route(address)).capabilities()
        if (!capabilities.search) throw ScGateException("Update sc-gate-dl to search SoundCloud from Nevumi")
        profiles.withLock {
            store.read<SoundCloudProfile>("soundcloud:profile")?.takeIf { it.baseUrl == address }?.let { profile ->
                profile.with(capabilities).takeIf { it != profile }?.let {
                    store.put("soundcloud:profile", "soundcloud-settings", it.also { updated -> mutableProfile.value = updated })
                }
                capabilitiesChecked = true
            }
        }
        return capabilities
    }

    /** The update the sc-gate-dl server at [baseUrl] is missing, if it can tell. */
    suspend fun serverUpdate(baseUrl: String): ScGateUpdate? = normalizeServerAddress(baseUrl).let { ScGateClient(http, it, route(it)).update() }

    suspend fun connect(baseUrl: String, format: ScGateFormat, destination: SoundCloudDestination, browser: ScGateBrowser? = null,
        reviewTags: Boolean = false): SoundCloudProfile {
        val address = normalizeServerAddress(baseUrl)
        val profile = SoundCloudProfile(address, format, destination, browser = browser, reviewTags = reviewTags).with(capabilities(address))
        profiles.withLock {
            store.put("soundcloud:profile", "soundcloud-settings", profile)
            capabilitiesChecked = true
            mutableProfile.value = profile
        }
        return profile
    }

    /** Does nothing after Disconnect, which may finish first when both are chosen quickly. */
    suspend fun update(format: ScGateFormat, destination: SoundCloudDestination, browser: ScGateBrowser?, reviewTags: Boolean) = profiles.withLock {
        val profile = store.read<SoundCloudProfile>("soundcloud:profile") ?: return@withLock
        store.put("soundcloud:profile", "soundcloud-settings", profile.copy(format = format, destination = destination,
            browser = browser?.takeIf { it in profile.browserModes }, reviewTags = reviewTags).also { mutableProfile.value = it })
    }

    /** Sets up [profile], such as from a backup, unless a server is already set up; returns whether it was set up. */
    suspend fun restore(profile: SoundCloudProfile): Boolean = profiles.withLock {
        if (store.read<SoundCloudProfile>("soundcloud:profile") != null) return@withLock false
        val restored = profile.copy(baseUrl = normalizeServerAddress(profile.baseUrl))
        store.put("soundcloud:profile", "soundcloud-settings", restored)
        capabilitiesChecked = false
        mutableProfile.value = restored
        true
    }

    suspend fun disconnect() = profiles.withLock {
        store.database.records().delete("soundcloud:profile")
        mutableProfile.value = null
    }

    suspend fun search(query: String, offset: Int = 0): SoundCloudPage {
        val client = client()
        if (!capabilitiesChecked) capabilities(client.baseUrl)
        return client.search(query, offset)
    }

    suspend fun artwork(url: String): ByteArray = client().artwork(url)

    /** Learns once per launch what the connected server offers, which an update may have changed since the last check. */
    suspend fun checkCapabilities() { profile()?.let { if (!capabilitiesChecked) capabilities(it.baseUrl) } }

    /** Null when the listener's account is not signed in, or SoundCloud no longer accepts its sign-in, which the profile then says. */
    suspend fun feed(cursor: String? = null): SoundCloudFeedPage? {
        val client = client()
        return try { client.feed(cursor) } catch (rejected: ScGateException) {
            if (rejected.status != 401 && rejected.status != 409) throw rejected
            profiles.withLock {
                // Settings may have switched to another server meanwhile, whose sign-in this says nothing about.
                profile()?.takeIf { it.baseUrl == client.baseUrl }?.copy(feed = false)
                    ?.let { store.put("soundcloud:profile", "soundcloud-settings", it); mutableProfile.value = it }
            }
            null
        }
    }

    /** Null without a server, or one too old to stream. */
    suspend fun streamUrl(trackUrl: String): String? =
        if (profile()?.streaming == true) client().streamUrl(trackUrl) else null

    suspend fun feedLogin(): ScGateFeedLogin = client().feedLogin()
    suspend fun signInToFeed() = client().signInToFeed()

    private suspend fun profile(): SoundCloudProfile? = store.read("soundcloud:profile")

    /** Starts a download, or returns the one already running for the same song and destination. [reviewTags] defaults to the setting. */
    suspend fun download(track: SoundCloudTrack, destination: ScGateDestination, keepOffline: Boolean = false, reviewTags: Boolean? = null): SoundCloudJob {
        val profile = requireNotNull(store.read<SoundCloudProfile>("soundcloud:profile")) { "Set up SoundCloud downloads in Settings first" }
        val musicServerId = musicServerFor(profile, destination)
        var started = false
        val job = edits.withLock {
            store.list<SoundCloudJob>("soundcloud-jobs").firstOrNull {
                it.track.url == track.url && it.destination == destination && it.baseUrl == profile.baseUrl && it.musicServerId == musicServerId && !it.finished
            }
                // Asking again to keep the song offline adds that to the running download.
                ?.let { running -> if (keepOffline && !running.keepOffline) running.copy(keepOffline = true).also { save(it) } else running }
                ?: SoundCloudJob(Uuid.random().toString(), track, destination, profile.format, profile.baseUrl, musicServerId, SoundCloudJobState.STARTING, keepOffline,
                    message = "Looking for a download", createdAt = Clock.System.now().toEpochMilliseconds(),
                    reviewTags = reviewTags ?: profile.reviewTags).let { withBaseline(it) }.also {
                    creating.update { ids -> ids + it.id }
                    save(it)
                    started = true
                }
        }
        return if (started) create(job) else job
    }

    /** Checks that [destination] is available and returns the music server a library download goes into. */
    private suspend fun musicServerFor(profile: SoundCloudProfile, destination: ScGateDestination): String? =
        if (destination == ScGateDestination.CLIENT) { check(deviceDownloads) { "Downloads to this device are unavailable" }; null }
        else {
            check(profile.libraryDestination) { "Your sc-gate-dl server has no music library folder" }
            requireNotNull(server()) { "Connect to your music server first" }.serverId
        }

    /** Records what the library knows before sc-gate-dl can save the file, so no refresh can have added this download's own song yet. */
    private suspend fun withBaseline(job: SoundCloudJob): SoundCloudJob = if (job.destination != ScGateDestination.LIBRARY) job
        else job.copy(knownSongsRevision = store.revision("source-owners"), knownSongIds = knownMatches(job, null), missingSongIds = missingSongs(job))

    /** Restarts [job] as a new server job, in [browser] or the mode chosen in Settings, when nobody changed it meanwhile. */
    private suspend fun restart(job: SoundCloudJob, browser: ScGateBrowser? = null) {
        // A new server job goes to the server configured now, which may differ from the one that lost or canceled it.
        val profile = requireNotNull(store.read<SoundCloudProfile>("soundcloud:profile")) { "Set up SoundCloud downloads in Settings first" }
        val restarted = withBaseline(job.copy(state = SoundCloudJobState.STARTING, message = "Looking for a download", remoteId = null,
            baseUrl = profile.baseUrl, musicServerId = musicServerFor(profile, job.destination)))
        creating.update { it + job.id }
        if (replace(job, restarted)) create(restarted, browser) else creating.update { it - job.id }
    }

    /** Asks sc-gate-dl to create the job saved as [job], in [browser] or the mode chosen in Settings; the caller has marked it as [creating]. */
    private suspend fun create(job: SoundCloudJob, browser: ScGateBrowser? = null): SoundCloudJob {
        // Keeps a keep-offline request made while sc-gate-dl was creating the job.
        suspend fun finish(change: (SoundCloudJob) -> SoundCloudJob) = edits.withLock {
            change(job.copy(keepOffline = store.read<SoundCloudJob>("soundcloud-job:${job.id}")?.keepOffline ?: job.keepOffline)).also { save(it) }
        }
        try {
            val mode = browser ?: browser(job)
            val created = client(job).createJob(job.track.url, job.format, job.destination, mode, job.reviewTags)
            val next = finish {
                it.copy(remoteId = created.jobId, state = if (created.needsGateLink) SoundCloudJobState.NEEDS_LINK else SoundCloudJobState.WORKING,
                    message = if (created.needsGateLink) "No download link found" else created.warning ?: "Starting", percent = 0,
                    attention = false, fileName = null, location = null, trackId = null, excludedFolder = null, review = null, tags = null, browser = false,
                    browserMode = mode)
            }
            if (next.active) schedule()
            return next
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { finish { it.copy(state = SoundCloudJobState.FAILED, message = "Interrupted. Retry to start again.") } }
            throw cancelled
        } catch (error: Exception) {
            return finish { it.copy(state = SoundCloudJobState.FAILED, message = error.message ?: "sc-gate-dl could not start the download") }
        } finally { creating.update { it - job.id } }
    }

    /** Continues a job that needs a gate link or failed with the one it had; the SoundCloud track itself downloads its stream. */
    suspend fun submitLink(id: String, link: String) {
        val job = job(id)
        require(job.state == SoundCloudJobState.NEEDS_LINK || job.recoverable) { "This download does not need a link" }
        require(link.isNotBlank()) { "Paste a download link" }
        val client = client(job)
        val remoteId = requireNotNull(job.remoteId)
        client.setGateLink(remoteId, link.trim())
        client.start(remoteId)
        failures.update { it - id }
        replace(job, job.copy(state = SoundCloudJobState.WORKING, message = "Starting", attention = false))
        schedule()
    }

    suspend fun useStream(id: String) = submitLink(id, job(id).track.url)

    suspend fun chooseBandcampTrack(id: String, url: String) {
        val job = job(id)
        require(job.state == SoundCloudJobState.NEEDS_TRACK && job.bandcampTracks.any { it.url == url }) { "Choose one of the album's songs" }
        client(job).chooseBandcampTrack(requireNotNull(job.remoteId), url)
        replace(job, job.copy(state = SoundCloudJobState.WORKING, message = "Downloading", bandcampTracks = emptyList()))
        schedule()
    }

    /** A cover for the tags of [id]: the one sc-gate-dl found, or with [fromFile] the downloaded file's own. */
    suspend fun cover(id: String, fromFile: Boolean): ByteArray {
        val job = job(id)
        return client(job).cover(requireNotNull(job.remoteId), fromFile)
    }

    /** Writes the checked tags; sc-gate-dl then saves the file like any other download. */
    suspend fun finishTags(id: String, choice: ScGateTagChoice) {
        val job = job(id)
        require(job.state == SoundCloudJobState.NEEDS_TAGS) { "This download is not waiting for its tags" }
        client(job).finishTags(requireNotNull(job.remoteId), choice)
        val written = if (choice.keepFileTags) job.review?.fileTags ?: choice.tags else choice.tags
        replace(job, job.copy(state = SoundCloudJobState.WORKING, message = "Writing tags", review = null, tags = written))
        schedule()
    }

    /** The address of sc-gate-dl's browser viewer for [id], through the tunnel when sc-gate-dl is reached through it. */
    suspend fun browserView(id: String): String {
        val job = job(id)
        return requireNotNull(browserView(client(job))) { "Set BROWSER_VIEW_URL on sc-gate-dl to watch its browser" }
    }

    /** The viewer of the connected server, such as for signing in there, or null when it has none. */
    suspend fun browserView(): String? = browserView(client())

    private suspend fun browserView(client: ScGateClient): String? {
        val viewer = client.capabilities().browserViewUrl ?: return null
        val host = Url(client.baseUrl).host.let { if (':' in it) "[$it]" else it }
        val address = Url(viewer.replace("{host}", host))
        val origin = "${address.protocol.name}://${address.hostWithPortIfSpecified}"
        val routed = route(origin)
        if (routed == origin) return address.toString()
        // noVNC finds its WebSocket next to its page, so the relay's path prefix carries over.
        return routed.trimEnd('/') + address.encodedPathAndQuery + address.encodedFragment.takeIf { it.isNotEmpty() }?.let { "#$it" }.orEmpty()
    }

    private val cancellable = setOf(SoundCloudJobState.WORKING, SoundCloudJobState.NEEDS_LINK, SoundCloudJobState.NEEDS_TRACK,
        SoundCloudJobState.NEEDS_TAGS)

    suspend fun cancel(id: String) {
        val job = job(id)
        require(job.state in cancellable) { "This download can no longer be canceled" }
        try { client(job).cancel(requireNotNull(job.remoteId)) }
        catch (missing: ScGateException) { if (missing.status != 404) throw missing }
        // The job may have finished downloading while the request ran; leave that progress alone.
        edits.withLock {
            job(id).takeIf { it.state in cancellable }?.let { save(it.copy(state = SoundCloudJobState.CANCELLED, message = "Canceled", attention = false, browser = false)) }
        }
    }

    /**
     * Resumes where the job stopped: indexing or saving a finished file, restarting the server's job, or starting a new one.
     * The gate runs in [browser], or else in the mode chosen in Settings.
     */
    suspend fun retry(id: String, browser: ScGateBrowser? = null) {
        val job = job(id)
        require(job.state in setOf(SoundCloudJobState.FAILED, SoundCloudJobState.LOST, SoundCloudJobState.CANCELLED)) { "This download is not stopped" }
        failures.update { it - id }
        val remoteId = job.remoteId
        if (job.fileName != null && job.state == SoundCloudJobState.FAILED) {
            val next = if (job.destination == ScGateDestination.LIBRARY || job.location != null) SoundCloudJobState.IMPORTING else SoundCloudJobState.TRANSFERRING
            replace(job, job.copy(state = next, message = "Retrying"))
        // A canceled job may have stopped before it had a download link, which sc-gate-dl cannot resume.
        } else if (remoteId == null || job.state == SoundCloudJobState.LOST || job.state == SoundCloudJobState.CANCELLED) {
            restart(job, browser)
            return
        } else {
            val mode = browser ?: browser(job)
            try { client(job).start(remoteId, mode) }
            catch (error: ScGateException) {
                if (error.status == 404) { restart(job, browser); return }
                // A job that is already running or waits for a link reports its real stage on the next poll.
                if (error.status != 400) throw error
            }
            replace(job, job.copy(state = SoundCloudJobState.WORKING, message = "Retrying", attention = false, browserMode = mode ?: job.browserMode))
        }
        schedule()
    }

    suspend fun dismiss(id: String) = edits.withLock {
        check(store.read<SoundCloudJob>("soundcloud-job:$id")?.active != true) { "Wait for the download to finish" }
        store.database.records().delete("soundcloud-job:$id")
    }

    /** Polls the active jobs until none needs this device anymore. */
    suspend fun runPending() = runs.withLock {
        while (true) {
            val active = store.list<SoundCloudJob>("soundcloud-jobs").filter { it.active && it.state != SoundCloudJobState.STARTING }
            if (active.isEmpty()) return@withLock
            for (job in active) advance(job)
            if (store.list<SoundCloudJob>("soundcloud-jobs").any { it.state == SoundCloudJobState.WORKING }) delay(pollMillis)
        }
    }

    private suspend fun advance(job: SoundCloudJob) {
        try {
            when (job.state) {
                SoundCloudJobState.WORKING -> poll(job)
                SoundCloudJobState.TRANSFERRING -> transfer(job)
                SoundCloudJobState.IMPORTING -> import(job)
                else -> Unit
            }
            failures.update { it - job.id }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: ScGateException) {
            val current = store.read<SoundCloudJob>("soundcloud-job:${job.id}")?.takeIf { it.active } ?: return
            when {
                error.status == 404 && current.state != SoundCloudJobState.IMPORTING -> replace(current, current.copy(state = SoundCloudJobState.LOST,
                    message = "sc-gate-dl no longer has this download. Retry to start it again.", attention = false))
                // A brief network or server outage should not end a download that keeps running on the server.
                error.status == null && current.state == SoundCloudJobState.WORKING && failures.value.getOrElse(job.id) { 0 } < 30 -> {
                    failures.update { it + (job.id to it.getOrElse(job.id) { 0 } + 1) }
                    replace(current, current.copy(message = "Reconnecting to sc-gate-dl"))
                }
                else -> replace(current, current.copy(state = SoundCloudJobState.FAILED, message = error.message ?: "sc-gate-dl request failed"))
            }
        } catch (error: Exception) {
            val current = store.read<SoundCloudJob>("soundcloud-job:${job.id}")?.takeIf { it.active } ?: return
            replace(current, current.copy(state = SoundCloudJobState.FAILED, message = error.message ?: "The download could not finish"))
        }
    }

    private suspend fun poll(job: SoundCloudJob) {
        val status = client(job).job(requireNotNull(job.remoteId))
        val next = when (status.stage) {
            "waiting_gate" -> job.copy(state = SoundCloudJobState.NEEDS_LINK, message = "No download link found", attention = false, browser = false)
            "waiting_bandcamp_track" -> job.copy(state = SoundCloudJobState.NEEDS_TRACK, message = "Choose the song on the Bandcamp album",
                bandcampTracks = status.bandcampTracks, attention = false, browser = false)
            "waiting_metadata" -> job.copy(state = SoundCloudJobState.NEEDS_TAGS, message = "Check the tags to finish", percent = 100, attention = false,
                browser = false, review = SoundCloudTagReview(status.tags ?: ScGateTags(job.track.title, job.track.artist), status.fileTags?.takeUnless { it.blank },
                    status.hasCover, status.hasFileCover, status.losslessSource, status.downloadFilename ?: status.outputFilename, status.fileSize))
            "error" -> job.copy(state = SoundCloudJobState.FAILED, message = status.error ?: status.message.ifBlank { "sc-gate-dl could not download this song" },
                attention = false, browser = false)
            "cancelled" -> job.copy(state = SoundCloudJobState.CANCELLED, message = "Canceled on sc-gate-dl", attention = false, browser = false)
            "ready" -> if (job.destination == ScGateDestination.LIBRARY) {
                val name = downloadFileName(requireNotNull(status.libraryFilename) { "sc-gate-dl did not report where it saved the song" })
                job.copy(state = SoundCloudJobState.IMPORTING, message = "Adding to your music server", percent = 100, attention = false, browser = false,
                    knownSongsRevision = job.knownSongsRevision ?: store.revision("source-owners"),
                    knownSongIds = job.knownSongIds ?: knownMatches(job, name), missingSongIds = job.missingSongIds ?: missingSongs(job), fileName = name)
            }
            else job.copy(state = SoundCloudJobState.TRANSFERRING, message = "Saving to this device", percent = 100, attention = false, browser = false,
                fileName = downloadFileName(requireNotNull(status.outputFilename) { "sc-gate-dl did not report the finished file" }))
            // Only a visible browser can be watched. Some progress reports leave out that it is open, and it closes once the file downloads.
            else -> job.copy(message = status.message.ifBlank { "Downloading" }, percent = status.percent.coerceIn(0, 100),
                attention = status.requiresAttention, browser = status.browserMode == ScGateBrowser.HEADED &&
                    (status.browserActive || job.browser && status.stage !in setOf("downloading", "processing_audio")))
        }.let { if (status.browserMode != null) it.copy(browserMode = status.browserMode) else it }
        if (replace(job, next) && next.state != SoundCloudJobState.WORKING) advance(next)
    }

    private suspend fun transfer(job: SoundCloudJob) {
        val destination = requireNotNull(files) { "Downloads to this device are unavailable" }
        val location = destination.save(requireNotNull(job.fileName)) { sink ->
            client(job).download(requireNotNull(job.remoteId)) { sink.write(it) }
        }
        val next = job.copy(state = SoundCloudJobState.IMPORTING, message = "Adding to your library", location = location)
        if (replace(job, next)) advance(next)
    }

    private suspend fun import(found: SoundCloudJob) {
        var job = found
        val next = if (job.destination == ScGateDestination.LIBRARY) {
            val client = requireNotNull(server()) { "Connect to your music server to add this song" }
            check(client.serverId == job.musicServerId) { "Connect to the music server this song was saved to, then retry" }
            val changes = requireNotNull(serverChanges) { "Music server changes are unavailable" }
            val name = requireNotNull(job.fileName)
            // Only Navidrome's own API lists real file paths. Other Subsonic servers are matched by the tags below.
            val navidrome = client.isNavidrome()
            // The library already knew these server songs, so only a match outside them is the new file. An older file elsewhere
            // can have the same name or tags, because sc-gate-dl only reports the file name inside its library folder. A download
            // that an earlier version started records them here, before its first attempt, and keeps them for its retries.
            val baseline = job.knownSongsRevision ?: store.revision("source-owners")
            val matches = job.knownSongIds ?: knownMatches(job, name)
            val missing = job.missingSongIds ?: missingSongs(job)
            if (job.knownSongsRevision == null || job.knownSongIds == null || job.missingSongIds == null)
                job.copy(knownSongsRevision = baseline, knownSongIds = matches, missingSongIds = missing).let { if (replace(job, it)) job = it }
            val owners = "source-owner:server:${client.serverId}:"
            val known = store.database.records().list("source-owners").mapNotNullTo(matches.toHashSet()) { record ->
                record.key.takeIf { key -> key.startsWith(owners) && record.changed <= baseline }?.removePrefix(owners)
            }
            // Another download with the same tags may have found its song first; that song is not this one.
            store.list<SoundCloudJob>("soundcloud-jobs").filter { it.id != job.id && it.musicServerId == client.serverId }
                .mapNotNullTo(known) { it.serverSongId }
            fun List<Pair<Track, ServerSong>>.indexed(except: Set<String> = known) = firstOrNull { (_, song) -> song.id !in except }
            // A deleted file's song can be the new file's only with the file to show for it, as a restored old song can share the tags.
            val replaceable = known - missing.toSet()
            client.rescan()
            val catalogue = changes.refreshLibrary(client, includeFilePaths = navidrome)
            // sc-gate-dl tags the file with the same title and artist the search showed, unless they were checked.
            val title = job.tags?.title ?: job.track.title
            val artist = job.tags?.artist ?: job.track.artist
            val (track, song) = job.serverSongId?.let { id -> catalogue.firstOrNull { (_, song) -> song.id == id } }
                ?: catalogue.filter { (_, song) -> song.filePath.isNamed(name) }.indexed(replaceable)
                ?: catalogue.filter { (_, song) -> song.metadata.title.equals(title, ignoreCase = true) &&
                    song.metadata.artist.equals(artist, ignoreCase = true) }.indexed()
                ?: throw IllegalStateException("The music server has not indexed the song yet. Retry in a moment.")
            // A retry after an interrupted import finds the song again, although the library knows it by then.
            if (job.serverSongId != song.id) job.copy(serverSongId = song.id).let { if (replace(job, it)) job = it }
            song.coverArt?.let { cover ->
                try { artwork?.fetch(track.id, client, cover) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* The next library refresh downloads the cover. */ }
            }
            if (job.keepOffline) offline?.request(listOf(track.id))
            job.copy(state = SoundCloudJobState.COMPLETE, message = "Added to your music server", trackId = track.id)
        } else importLocal(job)
        if (replace(job, next)) mutableCompleted.tryEmit(next)
    }

    /** The music server songs the library knows with the download's tags or, once known, its file name. */
    private suspend fun knownMatches(job: SoundCloudJob, fileName: String?): List<String> {
        val prefix = "server:${job.musicServerId}:"
        val title = job.tags?.title ?: job.track.title
        val artist = job.tags?.artist ?: job.track.artist
        return MusicLibrary(store).tracks().flatMap { track ->
            val tagged = track.metadata.title.equals(title, ignoreCase = true) && track.metadata.artist.equals(artist, ignoreCase = true)
            track.sources.filter { source -> source.kind == SourceKind.SERVER && source.id.startsWith(prefix) &&
                (tagged || fileName != null && source.filePath.isNamed(fileName)) }
                .map { it.id.removePrefix(prefix) }
        }.distinct()
    }

    /** The music server songs the library knows whose files are gone, such as ones deleted from the server. */
    private suspend fun missingSongs(job: SoundCloudJob): List<String> {
        val prefix = "server:${job.musicServerId}:"
        return MusicLibrary(store).tracks().flatMap { track ->
            track.sources.filter { it.kind == SourceKind.SERVER && !it.available && it.id.startsWith(prefix) }.map { it.id.removePrefix(prefix) }
        }.distinct()
    }

    private suspend fun importLocal(job: SoundCloudJob): SoundCloudJob {
        val track = requireNotNull(localSources) { "Local music access is unavailable" }.scan(requireNotNull(job.location)).firstOrNull()
        return if (track == null) job.copy(state = SoundCloudJobState.COMPLETE, message = "Saved to ${files?.folder}", excludedFolder = files?.folder)
        else job.copy(state = SoundCloudJobState.COMPLETE, message = "Added to your library", trackId = track.id, excludedFolder = null)
    }

    /** Indexes a saved download again after its folder joined the library. */
    suspend fun importSaved(id: String) {
        val job = job(id)
        require(job.state == SoundCloudJobState.COMPLETE && job.location != null) { "This download was not saved to this device" }
        val next = importLocal(job)
        check(next.trackId != null) { "Your local folder rules still leave out ${job.excludedFolder}" }
        if (replace(job, next)) mutableCompleted.tryEmit(next)
    }
}
