package me.d3sox.nevumi.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.queue.QueueAction
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun QueueAction.label(): String = stringResource(when (this) {
    QueueAction.PLAY_NEXT -> Res.string.play_next
    QueueAction.PLAY_AFTER -> Res.string.play_after
    QueueAction.APPEND -> Res.string.add_to_queue
})

/** Settings search, shown above the page it was opened from. */
private data object SearchDestination

/** Windows at least this wide show the Settings overview beside the open page. */
private val SettingsTwoPaneWidth = 1080.dp

/**
 * Settings: an overview of categories and every page reachable from it. [pageState] is the open page, or null for the
 * overview. Wide windows show the overview beside the open page. [onPageShown] gets the page in view, which is none while
 * the settings search covers it.
 */
@Composable
internal fun AppSettings(state: AppState, controller: MusicController, pageState: MutableState<SettingsPage?>, onAddMusic: (() -> Unit)? = null,
    folderPicker: FolderPicker, showInSongs: (String) -> Unit = {}, lock: SettingsNavigationLock = remember { SettingsNavigationLock() },
    onPageShown: (SettingsPage?) -> Unit = {}, dismiss: () -> Unit) {
    var page by pageState
    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var highlight by remember { mutableStateOf<SettingDef?>(null) }
    SideEffect { onPageShown(page.takeUnless { searching }) }
    // A page closes itself through pageBack, such as after connecting, and guards its own Back button while busy.
    val pageBack: () -> Unit = { when { searching -> searching = false; page != null -> page = page?.parent; else -> dismiss() } }
    // Back gestures, Escape and the overview's Back button come from outside the page, so they wait while it is busy.
    val back: () -> Unit = { if (!lock.busy) pageBack() }
    val close: () -> Unit = { if (!lock.busy) dismiss() }
    val openSearch: () -> Unit = { if (!lock.busy) { query = ""; searching = true } }
    val openPage: (SettingsPage) -> Unit = { if (!lock.busy) { searching = false; page = it } }
    val destination: Any? = if (searching) SearchDestination else page
    val parent: Any? = if (searching) page else page?.parent
    fun depth(shown: Any?) = when (shown) { SearchDestination -> (page?.depth ?: 0) + 1; is SettingsPage -> shown.depth; else -> 0 }
    val highlightState = remember(highlight) { highlight?.let { target -> SettingHighlight(target) { highlight = null } } }
    val content: @Composable (Any?, Boolean) -> Unit = { shown, twoPane ->
        when (shown) {
            SearchDestination -> SettingsSearch(query, { query = it }, pageBack, controller) { def ->
                searching = false
                page = def.opens ?: def.page
                highlight = def.takeIf { it.opens == null }
            }
            is SettingsPage -> CompositionLocalProvider(LocalSettingHighlight provides highlightState?.takeIf { it.target.page == shown }) {
                // A page that finishes its work after the user moved on, such as a server import, closes only itself.
                SettingsPageContent(shown, state, controller, onAddMusic, folderPicker, showInSongs, openPage) {
                    if (page == shown && !searching) pageBack()
                }
            }
            else -> if (twoPane) SettingsPlaceholder() else SettingsOverview(state, controller, null, openPage, pageBack)
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val twoPane = maxWidth >= SettingsTwoPaneWidth
        CompositionLocalProvider(LocalOpenSettingsSearch provides openSearch, LocalSettingsNavigationLock provides lock) {
            Row(Modifier.fillMaxSize()) {
                if (twoPane) {
                    Box(Modifier.width(360.dp).fillMaxHeight()) { SettingsOverview(state, controller, page?.root, openPage, close) }
                    VerticalDivider()
                }
                // The open page keeps its place in the composition when the window crosses the two-pane width, so it keeps what was typed.
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    AnimatedNavigation(destination, parent, canGoBack = destination != null, onBack = back, depth = ::depth) { content(it, twoPane) }
                }
            }
        }
    }
}

@Composable
private fun SettingsPlaceholder() {
    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Icon(AppIcon.SETTINGS.vector, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(stringResource(Res.string.settings_choose_category), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun SettingsPageContent(page: SettingsPage, state: AppState, controller: MusicController, onAddMusic: (() -> Unit)?, folderPicker: FolderPicker,
    showInSongs: (String) -> Unit, open: (SettingsPage) -> Unit, back: () -> Unit) {
    val settings = state.preferences
    when (page) {
        SettingsPage.APPEARANCE -> AppearanceSettings(settings, controller, open, back)
        SettingsPage.CUSTOMIZE_PLAYER -> PlayerCustomization(settings, controller, back)
        SettingsPage.LOCAL_MUSIC -> LocalMusicSettings(state, controller, onAddMusic, folderPicker, back)
        SettingsPage.LIBRARY -> LibrarySettings(settings, controller, open, back)
        SettingsPage.CUSTOMIZE_HOME -> HomeCustomization(settings.homeSections, controller, back)
        SettingsPage.LIBRARY_TABS -> LibraryTabsDialog(settings.libraryTabs, controller, settings.bottomNavigationTabs, back)
        SettingsPage.PLAYBACK -> PlaybackSettings(settings, controller, open, back)
        SettingsPage.SONG_ANALYSIS -> SettingsCategory(page, back) { SongAnalysisSettings(state, controller) }
        SettingsPage.AUDIO_EFFECTS -> AudioEffectsScreen(state, controller, back)
        SettingsPage.DOWNLOADS -> DownloadSettings(settings, controller, back)
        SettingsPage.TRANSFERS -> TransfersScreen(state, controller, showInSongs = showInSongs, dismiss = back)
        SettingsPage.MUSIC_SERVER -> ServerSettings(state, controller, back)
        SettingsPage.TUNNEL -> TunnelSettings(controller, back)
        SettingsPage.SOUNDCLOUD -> SoundCloudSettings(state, controller, back)
        SettingsPage.YOUTUBE -> SettingsCategory(page, back) { YouTubeSettings(settings, controller) }
        SettingsPage.LISTENING -> ListeningSettings(state, controller, open, back)
        SettingsPage.CONNECT_LISTENBRAINZ -> ConnectListenBrainz(controller, back)
        SettingsPage.CONNECT_LAST_FM -> ConnectLastFm(controller, back)
        SettingsPage.PAIRED_DEVICES -> controller.pairedDevices?.let { PairingSettings(it, state.tracks, back, state.artwork) }
        SettingsPage.FILES -> FilesSettings(state, controller, open, back)
        SettingsPage.FILE_RECOVERY -> FileRecovery(state, controller, back)
        SettingsPage.SERVER_FILES -> SftpSettings(state, controller, back)
        SettingsPage.SAVED_QUEUES -> SavedQueuesScreen(state, controller, back)
        SettingsPage.BACKUP -> BackupPage(state, controller, back)
        SettingsPage.ABOUT -> AboutNevumi(controller, back)
    }
}

/** A Settings page of rows in titled sections. */
@Composable
internal fun SettingsCategory(page: SettingsPage, back: () -> Unit, actions: (@Composable () -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    SettingsScreen(onDismissRequest = back, title = { Text(stringResource(page.title)) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }, actions = actions)
}

@Composable
private fun SettingsOverview(state: AppState, controller: MusicController, selected: SettingsPage?, open: (SettingsPage) -> Unit, back: () -> Unit) {
    val settings = state.preferences
    val peers = controller.pairedDevices?.state?.collectAsState()?.value?.peers.orEmpty()
    val lastBackup by controller.backupController.lastExportedAt.collectAsState(initial = null)
    @Composable fun entry(page: SettingsPage, icon: AppIcon, description: String, status: String? = null) =
        SettingsLink(stringResource(page.title), icon, status ?: description, selected = page == selected) { open(page) }
    SettingsScreen(onDismissRequest = back, title = { Text(stringResource(Res.string.settings)) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SettingsSection(stringResource(Res.string.settings_section_library_playback), SettingsTint.VIOLET) {
                entry(SettingsPage.APPEARANCE, AppIcon.THEME, stringResource(Res.string.settings_appearance_description),
                    "${settings.themeMode.displayName()} · ${settings.colors.displayName()}")
                entry(SettingsPage.LOCAL_MUSIC, AppIcon.FOLDER, stringResource(Res.string.settings_local_music_summary),
                    state.localScan?.let { stringResource(Res.string.settings_scanning_music, it.processed, it.total) })
                entry(SettingsPage.LIBRARY, AppIcon.GESTURES, stringResource(Res.string.settings_library_gestures_description))
                entry(SettingsPage.PLAYBACK, AppIcon.PLAY, stringResource(Res.string.settings_playback_description))
            }
            SettingsSection(stringResource(Res.string.settings_section_sources), SettingsTint.BLUE) {
                entry(SettingsPage.DOWNLOADS, AppIcon.DOWNLOAD, stringResource(Res.string.settings_downloads_cache_description))
                entry(SettingsPage.TRANSFERS, AppIcon.TRANSFERS, stringResource(Res.string.settings_transfers_description))
                entry(SettingsPage.MUSIC_SERVER, AppIcon.SERVER, stringResource(Res.string.settings_music_server_description),
                    state.server?.let { stringResource(Res.string.sources_user_on_server, it.username, it.baseUrl.substringAfter("://")) })
                if (controller.tunnel != null) entry(SettingsPage.TUNNEL, AppIcon.TAILSCALE, stringResource(Res.string.settings_tunnel_description))
                entry(SettingsPage.SOUNDCLOUD, AppIcon.CLOUD, stringResource(Res.string.settings_soundcloud_description),
                    state.soundCloud?.let { stringResource(Res.string.settings_status_connected_to, it.baseUrl.substringAfter("://")) })
                entry(SettingsPage.YOUTUBE, AppIcon.YOUTUBE, stringResource(Res.string.settings_youtube_description),
                    if (settings.youTube) stringResource(Res.string.on) else null)
                val scrobbling = state.scrobbling.profiles.filter { it.enabled }.map { it.service.displayName() }.distinct()
                entry(SettingsPage.LISTENING, AppIcon.HISTORY, stringResource(Res.string.settings_listening_scrobbling_description), when {
                    !settings.recordListeningHistory -> stringResource(Res.string.settings_status_history_off)
                    scrobbling.isNotEmpty() -> stringResource(Res.string.settings_status_scrobbling_to, scrobbling.joinToString())
                    else -> null
                })
            }
            SettingsSection(stringResource(Res.string.settings_section_data), SettingsTint.PEACH) {
                if (controller.pairedDevices != null) entry(SettingsPage.PAIRED_DEVICES, AppIcon.DEVICES, stringResource(Res.string.settings_paired_devices_description),
                    if (peers.isEmpty()) null else pluralStringResource(Res.plurals.settings_status_paired_devices, peers.size, peers.size))
                entry(SettingsPage.FILES, AppIcon.UNDO,
                    stringResource(Res.string.settings_files_recovery_description),
                    if (state.fileEdits.needsReview()) stringResource(Res.string.settings_review_interrupted_edit) else null)
                entry(SettingsPage.SAVED_QUEUES, AppIcon.QUEUE, stringResource(Res.string.settings_saved_queues_description))
                entry(SettingsPage.BACKUP, AppIcon.BACKUP_FILES, stringResource(Res.string.settings_backup_restore_description),
                    lastBackup?.let { stringResource(Res.string.settings_status_last_backup, formatListenTime(it)) })
            }
            SettingsSection(null, SettingsTint.NEUTRAL) {
                entry(SettingsPage.ABOUT, AppIcon.INFO, stringResource(Res.string.settings_about_nevumi_description))
            }
        }
    })
}

/** Whether this interrupted edit waits to be restored or finished in File recovery. */
internal val me.d3sox.nevumi.library.LocalFileEdit.needsReview get() = needsRecovery || (!applied && !undone && !writing)
internal fun List<me.d3sox.nevumi.library.LocalFileEdit>.needsReview() = any { it.needsReview }
