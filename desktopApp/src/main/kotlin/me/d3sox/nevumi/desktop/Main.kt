package me.d3sox.nevumi.desktop

import androidx.compose.runtime.*
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import androidx.compose.ui.res.painterResource
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.history.ListeningHistory
import me.d3sox.nevumi.history.Scrobbling
import me.d3sox.nevumi.library.WatchingLocalFiles
import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.library.LocalFileEdits
import me.d3sox.nevumi.library.LocalFiles
import me.d3sox.nevumi.navidrome.NavidromeConnection
import me.d3sox.nevumi.navidrome.NavidromeChanges
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.playback.CrossfadePlaybackEngine
import me.d3sox.nevumi.playback.FfmpegAudioWaveforms
import me.d3sox.nevumi.playback.songRhythmLookup
import me.d3sox.nevumi.playback.soundEdgeLookup
import me.d3sox.nevumi.playback.DesktopTrayIcon
import me.d3sox.nevumi.playback.desktopMediaSession
import me.d3sox.nevumi.playback.desktopTrayIcon
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.security.desktopCredentialVault
import me.d3sox.nevumi.storage.openMusicStore
import me.d3sox.nevumi.diagnostics.CrashLog
import me.d3sox.nevumi.ui.AppShortcuts
import me.d3sox.nevumi.ui.NEVUMI_VERSION
import me.d3sox.nevumi.ui.closeHidesWindow
import me.d3sox.nevumi.ui.MusicPlayerApp
import me.d3sox.nevumi.ui.MusicPlayerStartup
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import java.awt.Desktop
import java.awt.desktop.AppReopenedListener
import java.io.File
import me.d3sox.nevumi.downloads.OfflineMusic
import me.d3sox.nevumi.downloads.desktopDownloadNetwork
import me.d3sox.nevumi.system.DesktopSystem
import me.d3sox.nevumi.system.defaultDataDirectory
import me.d3sox.nevumi.downloads.DownloadNetwork
import me.d3sox.nevumi.playlists.Playlists
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.artwork.ArtworkLibrary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow

private class DesktopPlayer(val controller: MusicController, val mediaControlsAvailable: Boolean, val close: suspend () -> Unit)

private suspend fun closeResources(resources: List<suspend () -> Unit>) {
    var failure: Throwable? = null
    for (close in resources.asReversed()) {
        try { close() }
        catch (error: Throwable) {
            val previous = failure
            if (previous == null) failure = error else previous.addSuppressed(error)
        }
    }
    failure?.let { throw it }
}

private suspend fun openPlayer(arguments: Array<String>, raise: () -> Unit, quit: () -> Unit): DesktopPlayer {
    val resources = mutableListOf<suspend () -> Unit>()
    try {
        fun option(name: String) = arguments.firstOrNull { it.startsWith("$name=") }?.substringAfter('=')
        val directory = dataDirectory(arguments).apply { mkdirs() }
        // A second instance, such as one launched to import a folder, would write the same database and downloads.
        val lockChannel = java.nio.channels.FileChannel.open(File(directory, "nevumi.lock").toPath(),
            java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE).also { resources += { it.close() } }
        checkNotNull(lockChannel.tryLock()) { "Nevumi is already running with this library. Close it and try again." }
        if (DesktopSystem.current != DesktopSystem.LINUX) try { RaiseRequests(directory, raise).also { resources += { it.close() } } }
            catch (error: java.io.IOException) { System.err.println("A second launch cannot show this window: ${error.message}") }
        val store = openMusicStore(File(directory, "music-player.db").path).also { resources += { it.close() } }
        val library = MusicLibrary(store)
        val http = HttpClient(OkHttp).also { resources += { it.close() } }
        val credentials = desktopCredentialVault(directory)
        val tunnel = me.d3sox.nevumi.tunnel.TailscaleTunnel(store, me.d3sox.nevumi.tunnel.Tailscale(File(directory, "tailscale"), "nevumi-${DesktopSystem.current.name.lowercase()}"))
        val connection = NavidromeConnection(store, http, credentials, tunnel::musicServerUrl)
        val artwork = ArtworkLibrary(File(directory, "artwork").path)
        val serverChanges = NavidromeChanges(store, library, artwork, savedConnection = true, client = connection::client)
        val history = ListeningHistory(store, library)
        val playlists = Playlists(store, library = library, history = history)
        val downloadNetwork = try { runInterruptible { desktopDownloadNetwork().also { resources += { it.close() } } } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { System.err.println("Network monitoring unavailable: ${error.message}"); null }
        val offline = OfflineMusic(store, library, connection::client, File(directory, "audio").path, playlists,
            downloadNetwork?.state ?: MutableStateFlow(DownloadNetwork()))
        val localFiles = WatchingLocalFiles(library, artwork)
        val musicFolder = me.d3sox.nevumi.soundcloud.musicDirectory()
        val soundCloud = me.d3sox.nevumi.soundcloud.SoundCloudDownloads(store, http, tunnel::scGateUrl,
            me.d3sox.nevumi.soundcloud.DirectoryMusicFiles(File(musicFolder, "SoundCloud").path), localFiles,
            connection::client, library, serverChanges, artwork, offline)
        val serverFiles = me.d3sox.nevumi.sftp.SftpConnection(store, library, connection::client, credentials,
            File(directory, "server-edits").path, changes = serverChanges, artwork = artwork, tailscale = tunnel::serverFiles)
        val youTube = me.d3sox.nevumi.youtube.NewPipeYouTube().also { resources += { it.close() } }
        val youTubeDownloads = me.d3sox.nevumi.youtube.YouTubeDownloads(store, http, youTube, File(directory, "youtube-downloads").path,
            me.d3sox.nevumi.soundcloud.DirectoryMusicFiles(File(musicFolder, "YouTube").path), localFiles,
            upload = { trackId, path -> serverFiles.upload(trackId, path) })
        val scrobbling = Scrobbling(store, library, http, credentials, offline.network, connection::client)
        val equalizerProfiles = me.d3sox.nevumi.playback.AutoEqProfiles(store, http)
        val waveforms = FfmpegAudioWaveforms()
        val controller = MusicController(library, PlaybackQueue(store),
            CrossfadePlaybackEngine(soundEdgeLookup(library, waveforms), songRhythmLookup(library, waveforms)) {
                MpvPlaybackEngine(option("--audio-output") ?: "auto")
            },
            connection, localFiles, offline, playlists, preferences = MusicPreferences(store), artwork = artwork,
            serverChanges = serverChanges,
            fileEdits = LocalFileEdits(store, library, File(directory, "file-edits").path, localSources = LocalFiles(library, artwork)),
            listeningHistory = history,
            scrobbling = scrobbling, equalizerProfiles = equalizerProfiles,
            serverFiles = serverFiles,
            pairedDevices = me.d3sox.nevumi.sync.JvmPairedDevices(store,
                me.d3sox.nevumi.sync.LibrarySync(store, library, serverChanges), credentials, "${DesktopSystem.current.displayName} desktop"),
            tunnel = tunnel, soundCloud = soundCloud, youTube = youTube, youTubeDownloads = youTubeDownloads, discovery = me.d3sox.nevumi.navidrome.ServerDiscovery(store, connection::client),
            backup = me.d3sox.nevumi.backup.MusicBackup(store, library, serverChanges, scrobbling, soundCloud, equalizerProfiles, offline, history),
            lyrics = me.d3sox.nevumi.lyrics.LyricsSources(store, me.d3sox.nevumi.lyrics.FileLyrics(), connection::client,
                listOf(me.d3sox.nevumi.lyrics.LrcLibClient(http, me.d3sox.nevumi.ui.NEVUMI_VERSION),
                    me.d3sox.nevumi.lyrics.NetEaseClient(http, me.d3sox.nevumi.ui.NEVUMI_VERSION))),
            releases = me.d3sox.nevumi.releases.ArtistReleases(store, me.d3sox.nevumi.releases.MusicBrainzClient(http, me.d3sox.nevumi.ui.NEVUMI_VERSION)),
            releaseNotifier = me.d3sox.nevumi.releases.desktopReleaseNotifier(), waveforms = waveforms,
            sounds = me.d3sox.nevumi.playback.SongSounds(store, waveforms))
        resources += { controller.closeAndJoin() }
        option("--import-folder")?.let { controller.importSource(it) }
        val mediaControlsAvailable = try {
            runInterruptible { desktopMediaSession(controller, raise = raise, quit = quit).also { resources += { it.close() } } }
            true
        }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { System.err.println("Desktop media controls unavailable: ${error.message}"); false }
        return DesktopPlayer(controller, mediaControlsAvailable) { closeResources(resources) }
    } catch (error: Throwable) {
        withContext(NonCancellable) {
            try { closeResources(resources) }
            catch (cleanupError: Throwable) { error.addSuppressed(cleanupError) }
        }
        throw error
    }
}

private fun dataDirectory(arguments: Array<String>): File =
    arguments.firstOrNull { it.startsWith("--data-dir=") }?.substringAfter('=')?.let(::File) ?: defaultDataDirectory()

fun main(arguments: Array<String>) {
    // Options such as another data directory or a folder to import need their own instance, so only a plain launch is handed over.
    if (arguments.isEmpty() && raiseRunningPlayer(dataDirectory(arguments))) return
    val crashLog = CrashLog(File(dataDirectory(arguments), "crashes"), {
        "Nevumi $NEVUMI_VERSION on ${DesktopSystem.current.displayName} ${System.getProperty("os.version")} (${System.getProperty("os.arch")}, Java ${System.getProperty("java.version")})"
    }).apply { install() }
    runApplication(arguments, crashLog)
}

private fun runApplication(arguments: Array<String>, crashLog: CrashLog) = application {
    val lifecycle = rememberCoroutineScope()
    var closing by remember { mutableStateOf(false) }
    var visible by remember { mutableStateOf(true) }
    var raised by remember { mutableIntStateOf(0) }
    var controller by remember { mutableStateOf<MusicController?>(null) }
    var startupError by remember { mutableStateOf<String?>(null) }
    var mediaControlsAvailable by remember { mutableStateOf(false) }
    var activeTray by remember { mutableStateOf<DesktopTrayIcon?>(null) }
    val initialized = remember { CompletableDeferred<DesktopPlayer>() }
    val windowState = rememberWindowState(size = DpSize(1100.dp, 800.dp))
    lateinit var startup: Job
    fun quit() {
        if (closing) return
        closing = true
        lifecycle.launch {
            try {
                startup.cancel()
                if (controller != null) startup.join()
                else withTimeoutOrNull(2_000) { startup.join() }
            } finally { exitApplication() }
        }
    }
    fun show() { visible = true; windowState.isMinimized = false; raised++ }
    // The desktop asks for these on D-Bus threads; the window state belongs to the UI thread.
    val showLater = { lifecycle.launch { show() }; Unit }
    val quitLater = { lifecycle.launch { quit() }; Unit }
    if (DesktopSystem.current == DesktopSystem.MACOS) DisposableEffect(Unit) {
        // Clicking the Dock icon brings a hidden window back, and Quit in the app menu must close the library first.
        val reopened = AppReopenedListener { showLater() }
        Desktop.getDesktop().addAppEventListener(reopened)
        Desktop.getDesktop().setQuitHandler { _, _ -> quitLater() }
        onDispose { Desktop.getDesktop().removeAppEventListener(reopened); Desktop.getDesktop().setQuitHandler(null) }
    }
    startup = remember {
        // A blocked service must not keep the application's UI scope alive after the window closes.
        CoroutineScope(Dispatchers.IO).launch(start = CoroutineStart.LAZY) {
            try {
                val opened = openPlayer(arguments, showLater, quitLater)
                try {
                    initialized.complete(opened)
                    awaitCancellation()
                } finally { withContext(NonCancellable) { opened.close() } }
            } catch (cancelled: CancellationException) {
                initialized.cancel(cancelled)
                throw cancelled
            } catch (error: Throwable) { initialized.completeExceptionally(error) }
        }
    }
    val ready = controller
    val shortcuts = remember(ready) { ready?.let { AppShortcuts(it, ::quit) } }
    val trayIcon by produceState(false, ready) { ready?.state?.collect { value = it.preferences.trayIcon } }
    if (ready != null && trayIcon) LaunchedEffect(ready) {
        val tray = try {
            runInterruptible(Dispatchers.IO) {
                val icon = DesktopPlayer::class.java.getResource("/nevumi.png")?.let(javax.imageio.ImageIO::read)
                desktopTrayIcon(ready, icon, showLater, quitLater)
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { System.err.println("Tray icon unavailable: ${error.message}"); return@LaunchedEffect }
        activeTray = tray
        try { awaitCancellation() } finally { activeTray = null; tray.close() }
    }
    Window(title = "Nevumi", icon = painterResource("nevumi.png"), state = windowState, visible = visible,
        onKeyEvent = { shortcuts?.onKeyEvent(it) == true },
        onCloseRequest = {
            // The tray icon or the desktop's media controls bring a hidden window back.
            if (controller?.state?.value?.closeHidesWindow(activeTray?.registered == true, mediaControlsAvailable) == true) visible = false else quit()
        }) {
        LaunchedEffect(startup) {
            startup.start()
            try {
                val opened = initialized.await()
                mediaControlsAvailable = opened.mediaControlsAvailable
                controller = opened.controller
            }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Throwable) { startupError = error.message ?: error.toString() }
        }
        LaunchedEffect(raised) { if (raised > 0) window.toFront() }
        if (ready != null) MusicPlayerApp(ready, shortcuts = shortcuts, crashReports = crashLog)
        else MusicPlayerStartup(startupError)
    }
}
