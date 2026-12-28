package me.d3sox.nevumi

import android.app.Application
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.history.ListeningHistory
import me.d3sox.nevumi.history.Scrobbling
import me.d3sox.nevumi.library.AndroidLocalSources
import me.d3sox.nevumi.library.AndroidFileEdits
import me.d3sox.nevumi.navidrome.NavidromeConnection
import me.d3sox.nevumi.navidrome.NavidromeChanges
import me.d3sox.nevumi.playback.AndroidPlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.security.AndroidCredentialVault
import me.d3sox.nevumi.storage.MusicStore
import me.d3sox.nevumi.storage.openMusicStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import me.d3sox.nevumi.downloads.OfflineMusic
import me.d3sox.nevumi.downloads.AndroidDownloadNetwork
import me.d3sox.nevumi.playlists.Playlists
import java.io.File
import me.d3sox.nevumi.library.AndroidAudioAccess
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.artwork.ArtworkLibrary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import me.d3sox.nevumi.sftp.SftpConnection
import me.d3sox.nevumi.tunnel.Tailscale
import me.d3sox.nevumi.tunnel.TailscaleTunnel
import android.net.Uri
import me.d3sox.nevumi.soundcloud.MediaStoreMusicFiles
import me.d3sox.nevumi.soundcloud.SoundCloudDownloads

class MusicApplication : Application() {
    lateinit var controller: MusicController
        private set
    lateinit var widgetUpdates: NowPlayingWidgetUpdates
        private set
    lateinit var store: MusicStore
        private set
    lateinit var offline: OfflineMusic
        private set
    lateinit var soundCloud: SoundCloudDownloads
        private set
    lateinit var youTubeDownloads: me.d3sox.nevumi.youtube.YouTubeDownloads
        private set
    private lateinit var http: HttpClient
    private lateinit var downloadNetwork: AndroidDownloadNetwork
    private lateinit var connection: NavidromeConnection
    private lateinit var serverChanges: NavidromeChanges
    lateinit var downloadJobs: AndroidDownloadJobs
        private set
    private lateinit var serverFiles: SftpConnection
    lateinit var mediaWriteRequests: MediaWriteRequests
        private set
    lateinit var localNetworkRequests: LocalNetworkRequests
        private set
    lateinit var crashLog: me.d3sox.nevumi.diagnostics.CrashLog
        private set
    /** Launcher shortcut requests already handed to the controller; it outlives activities, so a restored request runs once. */
    val dispatchedShortcuts = mutableSetOf<String>()
    private val visible = MutableStateFlow(false)
    val windowVisible = visible.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableDownloadNotifications = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val downloadNotificationsRequested = mutableDownloadNotifications.asSharedFlow()

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        // Installed first, so a crash while the app starts is recorded too.
        crashLog = me.d3sox.nevumi.diagnostics.CrashLog(File(filesDir, "crashes"), {
            "Nevumi ${packageManager.getPackageInfo(packageName, 0).versionName} on Android ${android.os.Build.VERSION.RELEASE} " +
                "(API ${android.os.Build.VERSION.SDK_INT}, ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL})"
        }).apply { install() }
        mediaWriteRequests = MediaWriteRequests(this)
        localNetworkRequests = LocalNetworkRequests(this)
        store = openMusicStore(this)
        http = HttpClient(OkHttp)
        val library = MusicLibrary(store)
        val credentials = AndroidCredentialVault(this)
        val artwork = ArtworkLibrary(File(filesDir, "artwork").path)
        val tunnel = TailscaleTunnel(store, Tailscale(File(noBackupFilesDir, "tailscale"), "nevumi-android"))
        connection = NavidromeConnection(store, http, credentials, tunnel::musicServerUrl)
        serverChanges = NavidromeChanges(store, library, artwork, savedConnection = true, client = connection::client)
        serverFiles = SftpConnection(store, library, connection::client, credentials, File(filesDir, "server-edits").path,
            readLocal = { location ->
                if (location.startsWith("content:")) requireNotNull(contentResolver.openInputStream(Uri.parse(location))) { "The local music file is unavailable" }
                else File(location).inputStream()
            }, changes = serverChanges, artwork = artwork, tailscale = tunnel::serverFiles)
        val history = ListeningHistory(store, library)
        val playlists = Playlists(store, library = library, history = history)
        downloadNetwork = AndroidDownloadNetwork(this)
        downloadJobs = AndroidDownloadJobs(this, MusicPreferences(store), playlists) { mutableDownloadNotifications.tryEmit(Unit) }
        offline = OfflineMusic(store, library, connection::client, File(filesDir, "audio").path, playlists, downloadNetwork.state,
            sourceAccessible = AndroidAudioAccess(this)::available, scheduleWork = downloadJobs::schedule)
        val localSources = AndroidLocalSources(this, library, artwork)
        soundCloud = SoundCloudDownloads(store, http, tunnel::scGateUrl, MediaStoreMusicFiles(this), localSources,
            connection::client, serverChanges, artwork, offline, scheduleWork = downloadJobs::scheduleSoundCloud)
        val youTube = me.d3sox.nevumi.youtube.NewPipeYouTube()
        youTubeDownloads = me.d3sox.nevumi.youtube.YouTubeDownloads(store, http, youTube, File(noBackupFilesDir, "youtube-downloads").path,
            MediaStoreMusicFiles(this, "Music/Nevumi/YouTube"), localSources, upload = { trackId, path -> serverFiles.upload(trackId, path) },
            scheduleWork = downloadJobs::scheduleYouTube)
        val scrobbling = Scrobbling(store, library, http, credentials, downloadNetwork.state, connection::client)
        val equalizerProfiles = me.d3sox.nevumi.playback.AutoEqProfiles(store, http)
        val version = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        val engine = AndroidPlaybackEngine(this, PlaybackService::class.java)
        // The controller outlives the activities, so tell the engine when nothing is on screen and it can poll less often.
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var started = 0
            override fun onActivityStarted(activity: android.app.Activity) = changed(1)
            override fun onActivityStopped(activity: android.app.Activity) {
                changed(-1)
                // Rotating the device replaces the activity right away, so nothing leaves the screen.
                if (started == 0 && !activity.isChangingConfigurations) scope.launch {
                    if (controller.backgroundWork().first() != null && !visible.value) BackgroundWorkService.start(this@MusicApplication)
                }
            }
            private fun changed(by: Int) {
                started += by
                visible.value = started > 0
                engine.setUiVisible(started > 0)
            }
            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) = Unit
            override fun onActivityResumed(activity: android.app.Activity) = Unit
            override fun onActivityPaused(activity: android.app.Activity) = Unit
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) = Unit
            override fun onActivityDestroyed(activity: android.app.Activity) = Unit
        })
        val waveforms = me.d3sox.nevumi.playback.AndroidAudioWaveforms(this)
        controller = MusicController(library, PlaybackQueue(store),
            engine,
            connection, localSources, offline, playlists, AndroidAudioAccess(this)::available,
            MusicPreferences(store), artwork, serverChanges,
            AndroidFileEdits(this, store, library, File(filesDir, "file-edits").path, mediaWriteRequests::request, artwork),
            listeningHistory = history,
            scrobbling = scrobbling, equalizerProfiles = equalizerProfiles, serverFiles = serverFiles,
            pairedDevices = me.d3sox.nevumi.sync.JvmPairedDevices(store,
                me.d3sox.nevumi.sync.LibrarySync(store, library, serverChanges, AndroidAudioAccess(this)::contentId), credentials, "Android phone",
                networkAccess = localNetworkRequests::request),
            tunnel = tunnel, networkAccess = localNetworkRequests::request, soundCloud = soundCloud,
            youTube = youTube, youTubeDownloads = youTubeDownloads,
            discovery = me.d3sox.nevumi.navidrome.ServerDiscovery(store, connection::client),
            backup = me.d3sox.nevumi.backup.MusicBackup(store, library, serverChanges, scrobbling, soundCloud, equalizerProfiles, offline, history),
            lyrics = me.d3sox.nevumi.lyrics.LyricsSources(store, me.d3sox.nevumi.lyrics.FileLyrics { contentResolver.openInputStream(Uri.parse(it)) },
                connection::client, listOf(me.d3sox.nevumi.lyrics.LrcLibClient(http, version), me.d3sox.nevumi.lyrics.NetEaseClient(http, version))),
            releases = me.d3sox.nevumi.releases.ArtistReleases(store, me.d3sox.nevumi.releases.MusicBrainzClient(http, version)),
            releaseNotifier = AndroidReleaseNotifier(this), waveforms = waveforms,
            sounds = me.d3sox.nevumi.playback.SongSounds(store, waveforms))
        widgetUpdates = NowPlayingWidgetUpdates(this, controller).apply { resume() }
        HeadphoneResume(this, controller).start()
        ZeroVolumePause(this, controller).start()
        ReleaseJobService.scheduleWhileNeeded(this, controller)
    }

    suspend fun refreshOfflinePlaylists() {
        connection.client()?.let { serverChanges.refreshPlaylists(it, includeFilePaths = serverFiles.configuration()?.serverId == it.serverId) }
    }

    fun retryUserDownloads() { downloadJobs.schedule(userInitiated = true) }
}
