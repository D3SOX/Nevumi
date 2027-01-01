package me.d3sox.nevumi.ui

import androidx.compose.foundation.gestures.AnchoredDraggableState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import me.d3sox.nevumi.app.MusicController
import com.materialkolor.ktx.themeColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest
import me.d3sox.nevumi.app.ActionDestination
import androidx.compose.foundation.gestures.animateTo
import androidx.compose.foundation.gestures.snapTo
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.ui.layout.layout
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.withContext
import me.d3sox.nevumi.settings.ColorMode
import me.d3sox.nevumi.settings.PlayerLayout
import me.d3sox.nevumi.playback.PlaybackStatus
import me.d3sox.nevumi.queue.QueueSnapshot
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.NoticeDuration
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.stringResource

/** The app state without playback progress, shared so song rows do not each wake on every position update. */
internal val LocalSteadyState = staticCompositionLocalOf<StateFlow<AppState>?> { null }

private fun AppState.withoutProgress() = copy(queue = queue.copy(positionMs = 0), playback = playback.copy(positionMs = 0))

/** Pages above the library. Settings shows its own pages; the others here also open from outside Settings, such as from the player. */
private enum class AppPage { LIBRARY, SETTINGS, TRANSFERS, SAVED_QUEUES, AUDIO_EFFECTS, CUSTOMIZE_PLAYER, PAIRED_DEVICES, SEARCH }

@Composable
fun MusicPlayerApp(controller: MusicController, onAddMusic: (() -> Unit)? = null, artworkPicker: ArtworkPicker? = null,
    playlistFiles: PlaylistFiles? = null, equalizerFiles: EqualizerFiles? = null, folderPicker: FolderPicker? = null,
    audioWaveforms: me.d3sox.nevumi.playback.AudioWaveforms? = null, backupFiles: BackupFiles? = null, shortcuts: AppShortcuts? = null,
    crashReports: me.d3sox.nevumi.diagnostics.CrashReports? = null, spotifyExportFiles: SpotifyExportFiles? = null) {
    // The layout follows the space the app gets, which on the desktop and in tests is not always the whole screen.
    val sheetBackdrop = remember { SheetBackdrop() }
    BoxWithConstraints(Modifier.fillMaxSize().sheetBackdrop(sheetBackdrop)) {
        CompositionLocalProvider(LocalWindowLayout provides windowLayout(maxWidth, maxHeight), LocalShortWindow provides isShortWindow(maxHeight), LocalCrashReports provides crashReports,
            LocalSheetBackdrop provides sheetBackdrop, LocalSpotifyExportFiles provides (spotifyExportFiles ?: rememberSpotifyExportFiles())) {
            MusicPlayerScreen(controller, onAddMusic, artworkPicker, playlistFiles, equalizerFiles, folderPicker, audioWaveforms,
                backupFiles, shortcuts, nowPlayingPaneWidth(maxWidth))
        }
    }
}

@Composable
private fun MusicPlayerScreen(controller: MusicController, onAddMusic: (() -> Unit)?, artworkPicker: ArtworkPicker?,
    playlistFiles: PlaylistFiles?, equalizerFiles: EqualizerFiles?, folderPicker: FolderPicker?,
    audioWaveforms: me.d3sox.nevumi.playback.AudioWaveforms?, backupFiles: BackupFiles?, shortcuts: AppShortcuts?, paneWidth: androidx.compose.ui.unit.Dp) {
    val picker = artworkPicker ?: rememberArtworkPicker()
    val files = playlistFiles ?: rememberPlaylistFiles()
    val equalizerDocuments = equalizerFiles ?: rememberEqualizerFiles()
    val folders = folderPicker ?: rememberFolderPicker()
    val backups = backupFiles ?: rememberBackupFiles()
    // The position changes many times per second; the seek bar observes it on its own so the app does not recompose.
    val steadyState = remember(controller) { MutableStateFlow(controller.state.value.withoutProgress()) }
    LaunchedEffect(steadyState) { controller.state.collect { steadyState.value = it.withoutProgress() } }
    val state by steadyState.collectAsState()
    // Returning to the app may follow listening elsewhere, so it looks for a queue another device saved on the server.
    val focused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(focused) { if (focused) controller.checkServerQueue() }
    // New songs on the server appear by themselves while the app is in use.
    LaunchedEffect(focused) { while (focused) { controller.checkServerLibrary(); delay(5.minutes) } }
    val waveformReader = audioWaveforms ?: rememberAudioWaveforms()
    val waveforms = remember(waveformReader) { me.d3sox.nevumi.playback.PreparedAudioWaveforms(waveformReader, sounds = controller.sounds) }
    DisposableEffect(waveforms) {
        controller.waveformPreparation.value = waveforms
        onDispose { controller.waveformPreparation.compareAndSet(waveforms, null); waveforms.close() }
    }
    // Newest files first, so a fresh library prepares recent additions before the rest; sorted once per library change.
    val waveformCandidates = rememberDerived(null, listOf(state.preferences.sourcePriority), listOf(state.tracks)) {
        val priority = state.preferences.sourcePriority
        state.tracks.sortedByDescending { track -> track.sources.maxOfOrNull { it.modifiedAt } ?: 0 }.mapNotNull { track ->
            track.sources.sortedBy { priority.indexOf(it.kind) }
                .firstOrNull { it.available && !it.kind.streams }
                ?.takeIf { track.metadata.durationMs > 0 }?.let { track.id to (it to track.metadata.durationMs) }
        }
    }
    // The queue's upcoming songs move to the front on each song change without sorting the whole library again.
    val waveformSources = rememberDerived(null, emptyList(), listOf(waveformCandidates, state.queue.entries, state.queue.currentEntryId)) {
        val upcoming = state.queue.entries.drop(state.queue.currentIndex.coerceAtLeast(0)).map { it.trackId }.distinct()
            .withIndex().associate { it.value to it.index }
        val (queued, rest) = waveformCandidates.partition { it.first in upcoming }
        (queued.sortedBy { upcoming.getValue(it.first) } + rest).map { it.second }
    }
    val prepareWaveforms = state.preferences.precomputeWaveforms && state.libraryReady && !state.loading &&
        state.localScan == null
    LaunchedEffect(waveforms, waveformSources, prepareWaveforms, state.preferences.automix) {
        waveforms.prepare(waveformSources, prepareWaveforms, rhythms = state.preferences.automix)
    }

    // Collected here, as pages without the player and the collapsed player still load each song's lyrics.
    val loadLyrics = state.preferences.autoLoadLyrics || state.preferences.playerLayout == PlayerLayout.LYRICS
    val lyrics = if (loadLyrics) controller.lyricsController.run { lyrics.collectWhileVisible(lyrics.value) } else null
    val hasPlayer = state.playback.trackId != null || state.queue.currentTrackId != null
    val playerSheet = rememberSaveable(saver = AnchoredDraggableState.Saver<PlayerPanel>()) { AnchoredDraggableState(PlayerPanel.MINI) }
    // Expanded windows dock the player beside the pages, where it switches between Now Playing and the queue.
    val dockedSheet = rememberSaveable(saver = AnchoredDraggableState.Saver<PlayerPanel>()) { AnchoredDraggableState(PlayerPanel.PLAYING) }
    val docked = hasPlayer && LocalWindowLayout.current == WindowLayout.EXPANDED
    // Only the mini player covers the pages; the docked player takes its own space.
    val miniPlayer = hasPlayer && !docked
    LaunchedEffect(docked) {
        // Widening the window while the player is open keeps the open panel in the docked player.
        if (docked && playerSheet.targetValue != PlayerPanel.MINI) {
            dockedSheet.snapTo(if (playerSheet.targetValue == PlayerPanel.QUEUE) PlayerPanel.QUEUE else PlayerPanel.PLAYING)
            playerSheet.snapTo(PlayerPanel.MINI)
        }
    }
    val libraryState by remember(controller) { derivedStateOf(structuralEqualityPolicy()) {
        state.copy(playback = PlaybackStatus(), queue = QueueSnapshot())
    } }
    val density = LocalDensity.current
    var navigationHeight by remember { mutableStateOf(80.dp) }
    val settingsPage = rememberSaveable { mutableStateOf<SettingsPage?>(null) }
    var shownSettingsPage by remember { mutableStateOf<SettingsPage?>(null) }
    var sessionLibraryTab by rememberSaveable { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    var libraryDestination by remember { mutableStateOf<LibraryDestination?>(null) }
    // Navigation that leaves Settings, such as the search shortcut or a notice, waits while a Settings page is busy.
    val settingsLock = remember { SettingsNavigationLock() }
    var page by guardedPage(rememberSaveable { mutableStateOf(AppPage.LIBRARY) }, settingsLock)
    var transfersFocus by remember { mutableStateOf<TransfersFocus?>(null) }
    // Saved so a request after the activity is recreated does not reuse a revision the restored page already applied.
    var requestRevision by rememberSaveable { mutableIntStateOf(0) }
    fun openLibrary(tab: me.d3sox.nevumi.library.LibraryTab, collectionId: String?, trackId: String? = null) {
        libraryDestination = LibraryDestination(tab, collectionId, ++requestRevision, trackId)
        page = AppPage.LIBRARY
        scope.launch { playerSheet.animateTo(PlayerPanel.MINI, spring()) }
    }
    // A YouTube Music page picked outside search, such as the playing song's artist or album, opens above the search page.
    var youTubePage by remember { mutableStateOf<me.d3sox.nevumi.youtube.YouTubeCollection?>(null) }
    var keepLibrary by remember { mutableStateOf(true) }
    LaunchedEffect(page) { if (page == AppPage.LIBRARY) keepLibrary = true }
    fun openSearch() {
        // The launcher, or a lookup that took a while, can open search over a dialog in the library, which must not stay on top of it.
        if (page == AppPage.LIBRARY) keepLibrary = false
        page = AppPage.SEARCH
        scope.launch { playerSheet.animateTo(PlayerPanel.MINI, spring()) }
    }
    fun openYouTubePage(collection: me.d3sox.nevumi.youtube.YouTubeCollection) { youTubePage = collection; openSearch() }
    // The year in review covers the whole app, including the system bars, so it is no page of its own.
    var recapYear by rememberSaveable { mutableStateOf<Int?>(null) }
    val openYouTubeLinkedPage = rememberYouTubeLinkedPageOpener(controller, ::openYouTubePage)
    val cover = if (state.preferences.colors == ColorMode.ARTWORK) rememberArtwork(state.artwork[state.playback.trackId]) else null
    val artworkColor by produceState<Color?>(null, cover) {
        value = if (cover == null) null else withContext(Dispatchers.Default) { cover.themeColor(Color(0xFF6750A4)) }
    }
    CompositionLocalProvider(LocalSteadyState provides steadyState, LocalPlayingIds provides rememberPlayingIds(state),
        // The opened player covers the pages.
        LocalMusicPlaying provides (state.playback.playing && (!miniPlayer || playerSheet.settledValue == PlayerPanel.MINI)),
        LocalAudioWaveforms provides waveforms, LocalArtworkPicker provides picker, LocalPlaylistFiles provides files, LocalEqualizerFiles provides equalizerDocuments,
        LocalBackupFiles provides backups,
        LocalArtworkPending provides !state.started,
        LocalMarqueeSpeed provides state.preferences.marqueeSpeed.toFloat(),
        LocalLibraryNavigate provides { tab, id -> openLibrary(tab, id) },
        LocalOpenYouTubeLinkedPage provides openYouTubeLinkedPage,
        LocalOpenSettings provides { page = AppPage.SETTINGS },
        LocalOpenRecap provides { recapYear = it },
        LocalLibraryFocusHandled provides { libraryDestination = libraryDestination?.copy(trackId = null) },
        LocalPlayingContextNavigate provides { origin, track ->
            origin.youTube?.let(::openYouTubePage) ?: openLibrary(origin.tab, origin.collectionId, track)
        }) {
    MusicTheme(state.preferences, artworkColor) {
        CrashReportPrompt()
        val messages = remember { SnackbarHostState() }
        fun openNotice(destination: ActionDestination) {
            recapYear = null
            when (destination) {
                ActionDestination.QUEUE -> {
                    if (docked) scope.launch { dockedSheet.animateTo(PlayerPanel.QUEUE, spring()) }
                    else {
                        if (page != AppPage.SEARCH) page = AppPage.LIBRARY
                        scope.launch { playerSheet.animateTo(PlayerPanel.QUEUE, spring()) }
                    }
                }
                ActionDestination.FAVORITES -> openLibrary(me.d3sox.nevumi.library.LibraryTab.FAVORITES, null)
                ActionDestination.PLAYLISTS -> openLibrary(me.d3sox.nevumi.library.LibraryTab.PLAYLISTS, null)
                ActionDestination.DOWNLOADS, ActionDestination.PLAYLIST_DOWNLOADS, ActionDestination.SOUNDCLOUD_DOWNLOADS,
                ActionDestination.YOUTUBE_DOWNLOADS, ActionDestination.UPLOADS -> {
                    val group = when (destination) {
                        ActionDestination.PLAYLIST_DOWNLOADS -> TransferGroup.PLAYLISTS
                        ActionDestination.SOUNDCLOUD_DOWNLOADS -> TransferGroup.SOUNDCLOUD
                        ActionDestination.YOUTUBE_DOWNLOADS -> TransferGroup.YOUTUBE
                        ActionDestination.UPLOADS -> TransferGroup.UPLOADS
                        else -> TransferGroup.SONGS
                    }
                    transfersFocus = TransfersFocus(group, ++requestRevision)
                    page = AppPage.TRANSFERS
                }
            }
        }
        LaunchedEffect(state.error) {
            state.error?.let { error ->
                // A notice waiting for the user would otherwise hold the error back until dismissed.
                messages.currentSnackbarData?.takeIf { it.visuals.duration == SnackbarDuration.Indefinite }?.dismiss()
                messages.showSnackbar(error, withDismissAction = true, duration = SnackbarDuration.Short)
                controller.dismissError(error)
            }
        }
        // The collector outlives layout changes, so it reads the latest callback, which knows whether the player is docked.
        val currentOpenNotice by rememberUpdatedState<(ActionDestination) -> Unit> { openNotice(it) }
        // The transfers page lists what a lasting notice is about, so there it only passes by instead of covering the list.
        val transfersOpen by remember { derivedStateOf {
            page == AppPage.TRANSFERS || page == AppPage.SETTINGS && shownSettingsPage == SettingsPage.TRANSFERS
        } }
        LaunchedEffect(transfersOpen) {
            if (transfersOpen) messages.currentSnackbarData?.takeIf { it.visuals.duration == SnackbarDuration.Indefinite }?.dismiss()
        }
        LaunchedEffect(controller) {
            controller.notices.collectLatest { notice ->
                messages.currentSnackbarData?.dismiss()
                val shown = if (transfersOpen && notice.duration == NoticeDuration.UNTIL_DISMISSED) notice.copy(duration = NoticeDuration.SHORT) else notice
                if (messages.showSnackbar(ActionSnackbarVisuals(shown)) == SnackbarResult.ActionPerformed) {
                    if (notice.undo != null) notice.undo.invoke()
                    else if (notice.play != null) notice.play.invoke()
                    else notice.destination?.let(currentOpenNotice)
                }
            }
        }
        fun closePage() { page = AppPage.LIBRARY }
        // The docked player stays beside an open saved queues screen, so each request carries a revision it applies once.
        var savedQueue by rememberSaveable { mutableStateOf<String?>(null) }
        var savedQueueRequest by rememberSaveable { mutableIntStateOf(0) }
        fun openSavedQueues(id: String?) { savedQueue = id; savedQueueRequest++; page = AppPage.SAVED_QUEUES }
        var searchFocus by remember { mutableIntStateOf(0) }
        LaunchedEffect(shortcuts) { shortcuts?.searches?.collect { recapYear = null; openSearch(); searchFocus++ } }
        val playerNavigationHeight = if (page == AppPage.LIBRARY) navigationHeight else 0.dp
        // Docking or undocking moves the player, so a dialog or sheet it opened stays open.
        val movablePlayer = remember { movableContentOf<@Composable () -> Unit> { it() } }
        val player: @Composable () -> Unit = {
            PlayerPanels(state, controller, if (docked) dockedSheet else playerSheet, scope, if (docked) 0.dp else playerNavigationHeight,
                onPairedDevices = { page = AppPage.PAIRED_DEVICES }, onAudioEffects = { page = AppPage.AUDIO_EFFECTS },
                onCustomize = { page = AppPage.CUSTOMIZE_PLAYER },
                docked = docked, lyrics = lyrics?.value, savedQueues = ::openSavedQueues)
        }
        MusicDropTarget(controller) {
        Surface(Modifier.fillMaxSize().testTag("app-window").then(if (recapYear != null) Modifier.clearAndSetSemantics {} else Modifier)) {
            TrackMenuHost {
            // Screens handle IME padding themselves so keyboard dismissal cannot resize page transitions.
            Row(Modifier.windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout))
                .fillMaxSize().testTag("app-navigation")) {
                Box(Modifier.weight(1f).fillMaxHeight()) {
                AnimatedNavigation(page, AppPage.LIBRARY, canGoBack = page != AppPage.LIBRARY, onBack = ::closePage,
                    depth = { when (it) { AppPage.LIBRARY -> 0; AppPage.SETTINGS -> 1; else -> 2 } }, keepParent = keepLibrary) { destination ->
                when (destination) {
                    AppPage.SEARCH -> Box(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxSize().then(if (miniPlayer && playerSheet.targetValue != PlayerPanel.MINI) Modifier.clearAndSetSemantics {} else Modifier)) {
                            LibrarySearchScreen(libraryState, controller, if (miniPlayer) 96.dp else 0.dp, ::closePage, focusRequest = searchFocus,
                                youTubePage = youTubePage, onYouTubePageShown = { youTubePage = null })
                        }
                    }
                    AppPage.TRANSFERS -> TransfersScreen(state, controller, transfersFocus,
                        showInSongs = { openLibrary(me.d3sox.nevumi.library.LibraryTab.SONGS, null, it) }, dismiss = ::closePage)
                    AppPage.SAVED_QUEUES -> SavedQueuesScreen(state, controller, ::closePage, savedQueue, savedQueueRequest)
                    AppPage.AUDIO_EFFECTS -> AudioEffectsScreen(state, controller, ::closePage)
                    AppPage.CUSTOMIZE_PLAYER -> PlayerCustomization(state.preferences, controller, ::closePage)
                    AppPage.PAIRED_DEVICES -> controller.pairedDevices?.let { PairingSettings(it, state.tracks, ::closePage, state.artwork) }
                    AppPage.SETTINGS -> AppSettings(state, controller,
                        pageState = settingsPage, onAddMusic = onAddMusic, folderPicker = folders,
                        showInSongs = { openLibrary(me.d3sox.nevumi.library.LibraryTab.SONGS, null, it) }, lock = settingsLock,
                        onPageShown = { shownSettingsPage = it }) { page = AppPage.LIBRARY }
                    AppPage.LIBRARY -> {
                        Column(Modifier.fillMaxSize().then(if (miniPlayer && playerSheet.targetValue != PlayerPanel.MINI) Modifier.clearAndSetSemantics {} else Modifier)) {
                            val refresh = state.serverRefresh
                            if (refresh != null) ServerRefreshStatus(refresh, controller::cancelServerRefresh, controller::dismissServerRefresh,
                                Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                            else if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                            if (state.libraryReady) LibraryScreens(libraryState, controller, Modifier.weight(1f), destination = libraryDestination,
                                backEnabled = LocalNavigationActive.current && (!miniPlayer || playerSheet.targetValue == PlayerPanel.MINI),
                                miniPlayerSpace = if (miniPlayer) 96.dp else 0.dp,
                                onNavigationHeight = { navigationHeight = with(density) { it.toDp() } },
                                initialTab = sessionLibraryTab?.let { me.d3sox.nevumi.library.LibraryTab.valueOf(it) },
                                onTabSelected = { sessionLibraryTab = it.name },
                                onSettings = { page = AppPage.SETTINGS }, onSearch = { page = AppPage.SEARCH })
                            else Spacer(Modifier.weight(1f))
                        }
                    }
                }
                }
                // The keyboard covers the library navigation, so the mini player only rises once the keyboard is taller.
                // An open player has no text fields of its own, so a keyboard typing into a dialog above it must not squeeze it.
                val playerOpen = playerSheet.settledValue != PlayerPanel.MINI
                Box(Modifier.fillMaxSize().consumeWindowInsets(PaddingValues(bottom = playerNavigationHeight))
                    .then(if (playerOpen) Modifier else Modifier.imePadding())) {
                if (!docked && (page == AppPage.LIBRARY || page == AppPage.SEARCH)) movablePlayer(player)
                val noticeInset by animateDpAsState(when (page) {
                    AppPage.LIBRARY -> navigationHeight + if (miniPlayer) 96.dp else 0.dp
                    AppPage.SEARCH -> if (miniPlayer) 96.dp else 0.dp
                    else -> 0.dp
                }, tween(250))
                val pageNoticeTop by animateFloatAsState(if (page != AppPage.LIBRARY && page != AppPage.SEARCH) 1f else 0f, tween(250))
                SnackbarHost(messages, Modifier.layout { measurable, constraints ->
                    val toast = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
                    layout(constraints.maxWidth, constraints.maxHeight) {
                        // Read drag progress during placement, so the toast tracks the finger in the same frame.
                        val offset = playerSheet.offset
                        val mini = playerSheet.anchors.positionOf(PlayerPanel.MINI)
                        val queue = playerSheet.anchors.positionOf(PlayerPanel.QUEUE)
                        val playingProgress = if (!miniPlayer || !offset.isFinite()) 0f else if (offset >= 0f)
                            (1f - offset / mini).coerceIn(0f, 1f) else (1f - offset / queue).coerceIn(0f, 1f)
                        val queueProgress = if (miniPlayer && offset.isFinite() && offset < 0f) (offset / queue).coerceIn(0f, 1f) else 0f
                        val topProgress = pageNoticeTop + (1f - pageNoticeTop) * playingProgress
                        val bottom = constraints.maxHeight - toast.height - 8.dp.roundToPx() - noticeInset.toPx() * (1f - queueProgress)
                        toast.placeRelative((constraints.maxWidth - toast.width) / 2, (bottom + (64.dp.toPx() - bottom) * topProgress).roundToInt())
                    }
                }.testTag("action-snackbar").padding(horizontal = 16.dp)) { data -> ActionSnackbar(data, ::openNotice) }
                }
                }
                if (docked) {
                    VerticalDivider()
                    Box(Modifier.width(paneWidth).fillMaxHeight().testTag("now-playing-pane")) { movablePlayer(player) }
                }
            }
        }
        }
        }
        RecapOverlay(recapYear, state, controller, choose = { recapYear = it }) { recapYear = null }
        // The review covers the app's own notices, so it shows them itself, below its controls.
        if (recapYear != null) Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars).padding(top = 64.dp, start = 16.dp, end = 16.dp),
            contentAlignment = androidx.compose.ui.Alignment.TopCenter) { SnackbarHost(messages) { data -> ActionSnackbar(data, ::openNotice) } }
    }
    }
    state.playbackConfirmation?.let { request ->
        MusicTheme(state.preferences, artworkColor) {
            AlertDialog(onDismissRequest = controller::cancelPlaybackConfirmation,
                title = { Text(stringResource(Res.string.player_interrupt_up_next_title)) },
                text = { Text(stringResource(Res.string.player_interrupt_up_next_text, request.title)) },
                confirmButton = { TextButton(onClick = controller::acceptPlaybackConfirmation) { Text(stringResource(Res.string.player_play_instead)) } },
                dismissButton = { TextButton(onClick = controller::cancelPlaybackConfirmation) { Text(stringResource(Res.string.player_keep_queue)) } })
        }
    }
}

/** The current page, which stays on Settings while a Settings page is in the middle of a change. */
private fun guardedPage(state: MutableState<AppPage>, lock: SettingsNavigationLock) = object : kotlin.properties.ReadWriteProperty<Any?, AppPage> {
    override fun getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>) = state.value
    override fun setValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>, value: AppPage) {
        if (state.value == AppPage.SETTINGS && value != AppPage.SETTINGS && lock.busy) return
        state.value = value
    }
}
