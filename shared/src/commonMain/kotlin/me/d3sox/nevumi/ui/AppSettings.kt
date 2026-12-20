package me.d3sox.nevumi.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.queue.QueueAction
import me.d3sox.nevumi.settings.ThemeMode
import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.settings.ColorMode
import me.d3sox.nevumi.settings.TrackAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.sources_gate_browser
import me.d3sox.nevumi.resources.ssh_authentication
import me.d3sox.nevumi.resources.statistics_grouping
import me.d3sox.nevumi.resources.music_sources
import me.d3sox.nevumi.resources.music_library
import me.d3sox.nevumi.resources.about_nevumi
import me.d3sox.nevumi.resources.add_to_queue
import me.d3sox.nevumi.resources.audio_effects
import me.d3sox.nevumi.resources.cancel
import me.d3sox.nevumi.resources.clear
import me.d3sox.nevumi.resources.connect_last_fm
import me.d3sox.nevumi.resources.connect_listenbrainz
import me.d3sox.nevumi.resources.customize_home
import me.d3sox.nevumi.resources.download_network
import me.d3sox.nevumi.resources.downloads
import me.d3sox.nevumi.resources.keep_undo_backups
import me.d3sox.nevumi.resources.library_tabs
import me.d3sox.nevumi.resources.music_server
import me.d3sox.nevumi.resources.on_launch
import me.d3sox.nevumi.resources.paired_devices
import me.d3sox.nevumi.resources.play_after
import me.d3sox.nevumi.resources.play_next
import me.d3sox.nevumi.resources.playback
import me.d3sox.nevumi.resources.playback_cache
import me.d3sox.nevumi.resources.saved_queues
import me.d3sox.nevumi.resources.server
import me.d3sox.nevumi.resources.server_files_sftp
import me.d3sox.nevumi.resources.settings
import me.d3sox.nevumi.resources.settings_appearance
import me.d3sox.nevumi.resources.settings_backup_restore
import me.d3sox.nevumi.resources.settings_clear_all_favorites
import me.d3sox.nevumi.resources.settings_clear_all_favorites_message
import me.d3sox.nevumi.resources.settings_clear_all_ratings
import me.d3sox.nevumi.resources.settings_clear_all_ratings_message
import me.d3sox.nevumi.resources.settings_clear_history
import me.d3sox.nevumi.resources.settings_clear_listening_history_message
import me.d3sox.nevumi.resources.settings_clear_listening_history_question
import me.d3sox.nevumi.resources.settings_could_not_select_folder
import me.d3sox.nevumi.resources.settings_downloads_cache
import me.d3sox.nevumi.resources.settings_files_recovery
import me.d3sox.nevumi.resources.settings_library_gestures
import me.d3sox.nevumi.resources.settings_listening_scrobbling
import me.d3sox.nevumi.resources.settings_local_music
import me.d3sox.nevumi.resources.settings_manage_downloads
import me.d3sox.nevumi.resources.settings_search_settings
import me.d3sox.nevumi.resources.settings_soundcloud
import me.d3sox.nevumi.resources.youtube
import me.d3sox.nevumi.resources.settings_waveforms
import me.d3sox.nevumi.resources.songs
import me.d3sox.nevumi.resources.tunnel
import me.d3sox.nevumi.resources.undo_backup_storage
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString

@Composable
internal fun QueueAction.label(): String = stringResource(when (this) {
    QueueAction.PLAY_NEXT -> Res.string.play_next
    QueueAction.PLAY_AFTER -> Res.string.play_after
    QueueAction.APPEND -> Res.string.add_to_queue
})

/** Settings navigation uses these page ids; this resolves the localized title shown for a page. */
@Composable
internal fun settingsPageTitle(page: String): String = stringResource(when (page) {
    "Appearance" -> Res.string.settings_appearance
    "Library & gestures" -> Res.string.settings_library_gestures
    "Local music" -> Res.string.settings_local_music
    "Playback" -> Res.string.playback
    "Waveforms" -> Res.string.settings_waveforms
    "Downloads & cache" -> Res.string.settings_downloads_cache
    "Listening & scrobbling" -> Res.string.settings_listening_scrobbling
    "Files & recovery" -> Res.string.settings_files_recovery
    "Backup & restore" -> Res.string.settings_backup_restore
    "Music server" -> Res.string.music_server
    "Manage downloads" -> Res.string.settings_manage_downloads
    "Audio effects" -> Res.string.audio_effects
    "Server files (SFTP)" -> Res.string.server_files_sftp
    "Tunnel" -> Res.string.tunnel
    "SoundCloud" -> Res.string.settings_soundcloud
    "YouTube" -> Res.string.youtube
    "Paired devices" -> Res.string.paired_devices
    "Saved queues" -> Res.string.saved_queues
    "About Nevumi" -> Res.string.about_nevumi
    "Customize Home" -> Res.string.customize_home
    "Library tabs" -> Res.string.library_tabs
    "Connect Last.fm" -> Res.string.connect_last_fm
    "Connect ListenBrainz" -> Res.string.connect_listenbrainz
    "Search settings" -> Res.string.settings_search_settings
    else -> return page
})

@Composable
internal fun AppSettings(state: AppState, controller: MusicController, server: () -> Unit, downloads: () -> Unit,
    savedQueues: () -> Unit, audioEffects: () -> Unit, serverFiles: () -> Unit, tunnel: () -> Unit, pairedDevices: () -> Unit,
    fileRecovery: () -> Unit, soundCloud: () -> Unit = {}, categoryState: MutableState<String?>, onAddMusic: (() -> Unit)? = null, folderPicker: FolderPicker, dismiss: () -> Unit) {
    val settings = state.preferences
    var category by categoryState
    val scope = rememberCoroutineScope()
    var pickingFolder by remember { mutableStateOf(false) }
    var folderError by remember { mutableStateOf<String?>(null) }
    fun pickFolder(include: Boolean) {
        folderError = null
        pickingFolder = true
        scope.launch {
            try {
                folderPicker.pick()?.let { folder ->
                    val current = controller.state.value.preferences
                    controller.updateLocalFolders(
                        if (include) current.includeFolders + folder else current.includeFolders,
                        if (include) current.excludeFolders else current.excludeFolders + folder).join()
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { folderError = error.message ?: getString(Res.string.settings_could_not_select_folder) }
            finally { pickingFolder = false }
        }
    }
    var customizeHome by rememberSaveable { mutableStateOf(false) }
    var libraryTabs by rememberSaveable { mutableStateOf(false) }
    var clearHistory by remember { mutableStateOf(false) }
    var clearingRatings by remember { mutableStateOf(false) }
    val ratingCount = remember(state.tracks) { state.tracks.count { it.rating != 0 } }
    var clearingFavorites by remember { mutableStateOf(false) }
    val favoriteIds = remember(state.tracks) { state.tracks.filter { it.favorite }.map { it.id } }
    var about by rememberSaveable { mutableStateOf(false) }
    var searching by rememberSaveable { mutableStateOf(false) }
    var search by rememberSaveable { mutableStateOf("") }
    val destination = when { searching -> "Search settings"; customizeHome -> "Customize Home"; libraryTabs -> "Library tabs"; about -> "About Nevumi"; else -> category }
    val back = { when { searching -> searching = false; customizeHome -> customizeHome = false; libraryTabs -> libraryTabs = false; about -> about = false;
        category == "Connect ListenBrainz" || category == "Connect Last.fm" -> category = "Listening & scrobbling";
        category == "Waveforms" -> category = "Playback"; category != null -> category = null; else -> dismiss() } }
    val parent = if (searching || customizeHome || libraryTabs || about) category else when (category) {
        "Waveforms" -> "Playback"
        "Connect ListenBrainz", "Connect Last.fm" -> "Listening & scrobbling"
        else -> null
    }
    AnimatedNavigation(destination, parent, canGoBack = destination != null,
        onBack = back, depth = { when {
            it == null -> 0
            it == "Search settings" && category == "Waveforms" -> 3
            it == "Waveforms" || it == "Customize Home" || it == "Library tabs" || it == "Connect ListenBrainz" || it == "Connect Last.fm" || it == "Search settings" && category != null -> 2
            else -> 1
        } }) { shownCategory ->
    if (shownCategory == "Search settings") {
        SettingsSearch(search, { search = it }, back, controller) { result ->
            searching = false
            when (result.destination) {
                "Music server" -> server()
                "Manage downloads" -> downloads()
                "Audio effects" -> audioEffects()
                "Server files (SFTP)" -> serverFiles()
                "Tunnel" -> tunnel()
                "SoundCloud" -> soundCloud()
                "Paired devices" -> pairedDevices()
                "Saved queues" -> savedQueues()
                "About Nevumi" -> about = true
                "Customize Home" -> { categoryState.value = "Library & gestures"; customizeHome = true }
                "Library tabs" -> { categoryState.value = "Library & gestures"; libraryTabs = true }
                else -> categoryState.value = result.destination
            }
        }
    }
    else if (shownCategory == "Customize Home") { HomeCustomization(settings.homeSections, controller) { customizeHome = false } }
    else if (shownCategory == "Library tabs") { LibraryTabsDialog(settings.libraryTabs, controller, settings.bottomNavigationTabs) { libraryTabs = false } }
    else if (shownCategory == "About Nevumi") { AboutNevumi { about = false } }
    else if (shownCategory == "Connect ListenBrainz") { ConnectListenBrainz(controller, back) }
    else if (shownCategory == "Connect Last.fm") { ConnectLastFm(controller, back) }
    else {
    val category = shownCategory
    SettingsScreen(onDismissRequest = back, title = { Text(category?.let { settingsPageTitle(it) } ?: stringResource(Res.string.settings)) },
        actions = { AppIconButton(AppIcon.SEARCH, stringResource(Res.string.settings_search_settings)) { search = ""; searching = true } }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (category == "Appearance") AppearanceSettings(settings, controller)
            if (category == "Library & gestures") LibraryGestureSettings(settings, controller, favoriteIds.isNotEmpty(), ratingCount > 0, { customizeHome = true }, { libraryTabs = true },
                { clearingFavorites = true }, { clearingRatings = true })
            if (category == "Playback") PlaybackSettings(settings, controller, audioEffects) { categoryState.value = "Waveforms" }
            if (category == "Waveforms") { WaveformSettings(state, controller) }
            if (category == "Downloads & cache") DownloadCacheSettings(settings, controller, downloads)
            if (category == "YouTube") YouTubeSettings(settings, controller)
            if (category == "Listening & scrobbling") ListeningSettings(state, controller, { clearHistory = true }) { categoryState.value = it }
            if (category == "Files & recovery") FilesRecoverySettings(state, controller, fileRecovery, serverFiles)
            if (category == "Local music") LocalMusicSettings(state, controller, onAddMusic, pickingFolder, folderError, ::pickFolder) { folderError = null }
            if (category == "Backup & restore") BackupSettings(controller)
            if (category == null) SettingsOverview(controller, server, tunnel, soundCloud, pairedDevices, savedQueues, { about = true }) { categoryState.value = it }
        }
    })
    }
    }
    if (clearingRatings) AlertDialog(onDismissRequest = { clearingRatings = false },
        title = { Text(stringResource(Res.string.settings_clear_all_ratings)) },
        text = { Text(stringResource(Res.string.settings_clear_all_ratings_message, countLabel(ratingCount, Res.plurals.songs))) },
        confirmButton = { TextButton(onClick = { controller.clearRatings(); clearingRatings = false },
            enabled = ratingCount > 0) { Text(stringResource(Res.string.clear)) } },
        dismissButton = { TextButton(onClick = { clearingRatings = false }) { Text(stringResource(Res.string.cancel)) } })
    if (clearingFavorites) AlertDialog(onDismissRequest = { clearingFavorites = false },
        title = { Text(stringResource(Res.string.settings_clear_all_favorites)) },
        text = { Text(stringResource(Res.string.settings_clear_all_favorites_message, countLabel(favoriteIds.size, Res.plurals.songs))) },
        confirmButton = {
            TextButton(onClick = { controller.setFavorite(favoriteIds, false); clearingFavorites = false },
                enabled = favoriteIds.isNotEmpty()) { Text(stringResource(Res.string.clear)) }
        },
        dismissButton = { TextButton(onClick = { clearingFavorites = false }) { Text(stringResource(Res.string.cancel)) } })
    if (clearHistory) AlertDialog(onDismissRequest = { clearHistory = false }, title = { Text(stringResource(Res.string.settings_clear_listening_history_question)) },
        text = { Text(stringResource(Res.string.settings_clear_listening_history_message)) },
        confirmButton = { TextButton(onClick = { controller.clearListeningHistory(); clearHistory = false }) { Text(stringResource(Res.string.settings_clear_history)) } },
        dismissButton = { TextButton(onClick = { clearHistory = false }) { Text(stringResource(Res.string.cancel)) } })
}

@Composable
internal fun <T> SettingChoice(label: StringResource, selected: T, choices: List<Pair<T, String>>, card: Boolean = true, change: (T) -> Unit) {
    SettingChoice(stringResource(label), label, settingsIcon(label), selected, choices, card, change)
}

@Composable
internal fun <T> SettingChoice(label: String, selected: T, choices: List<Pair<T, String>>, card: Boolean = true, change: (T) -> Unit) {
    val key = settingKey(label)
    SettingChoice(label, key, key?.let(::settingsIcon) ?: AppIcon.SETTINGS, selected, choices, card, change)
}

@Composable
private fun <T> SettingChoice(label: String, key: StringResource?, icon: AppIcon, selected: T, choices: List<Pair<T, String>>,
    card: Boolean, change: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    fun choiceIcon(value: T): AppIcon? = when (value) {
        is QueueAction -> value.icon()
        is me.d3sox.nevumi.playlists.PlaylistSort -> value.icon()
        is me.d3sox.nevumi.settings.PlaylistPickerSort -> value.icon()
        is me.d3sox.nevumi.settings.TrackAction -> value.icon()
        is me.d3sox.nevumi.library.LibrarySort -> value.icon()
        is me.d3sox.nevumi.library.LibraryTab -> value.icon()
        is ThemeMode -> when (value) { ThemeMode.SYSTEM -> AppIcon.SYSTEM_THEME; ThemeMode.LIGHT -> AppIcon.LIGHT_THEME; ThemeMode.DARK -> AppIcon.DARK_THEME }
        is ColorMode -> when (value) { ColorMode.SYSTEM -> AppIcon.SYSTEM_COLORS; ColorMode.ARTWORK -> AppIcon.ARTWORK_COLORS; ColorMode.CUSTOM -> AppIcon.THEME }
        is me.d3sox.nevumi.soundcloud.ScGateFormat -> AppIcon.MUSIC
        is me.d3sox.nevumi.soundcloud.ScGateBrowser -> when (value) {
            me.d3sox.nevumi.soundcloud.ScGateBrowser.HEADLESS -> AppIcon.CODE
            me.d3sox.nevumi.soundcloud.ScGateBrowser.XVFB -> AppIcon.HIDDEN
            me.d3sox.nevumi.soundcloud.ScGateBrowser.HEADED -> AppIcon.VISIBLE
        }
        is me.d3sox.nevumi.soundcloud.SoundCloudDestination -> when (value) {
            me.d3sox.nevumi.soundcloud.SoundCloudDestination.ASK -> AppIcon.CONFIRM
            me.d3sox.nevumi.soundcloud.SoundCloudDestination.SERVER -> AppIcon.SERVER
            me.d3sox.nevumi.soundcloud.SoundCloudDestination.DEVICE -> AppIcon.DEVICE
        }
        is SourceKind -> when (value) { SourceKind.LOCAL -> AppIcon.DEVICE; SourceKind.DOWNLOAD -> AppIcon.DOWNLOAD; SourceKind.SERVER -> AppIcon.CLOUD; SourceKind.YOUTUBE -> AppIcon.YOUTUBE
            SourceKind.RADIO -> AppIcon.RADIO; SourceKind.PODCAST -> AppIcon.PODCAST }
        is List<*> -> when (value.firstOrNull()) { SourceKind.LOCAL -> AppIcon.DEVICE; SourceKind.DOWNLOAD -> AppIcon.DOWNLOAD; SourceKind.SERVER -> AppIcon.CLOUD; else -> null }
        is Boolean -> if (key == Res.string.download_network) { if (value) AppIcon.NETWORK else AppIcon.WIFI }
            else if (value) AppIcon.CHECK else AppIcon.CLOSE
        is Long -> when (key) { Res.string.playback_cache, Res.string.undo_backup_storage -> AppIcon.STORAGE; Res.string.music_library -> AppIcon.FOLDER; else -> null }
        is Int -> if (key == Res.string.keep_undo_backups) AppIcon.YEAR else null
        is me.d3sox.nevumi.history.ListeningPeriod -> if (value.days == null) AppIcon.HISTORY else AppIcon.YEAR
        null -> when (key) { Res.string.on_launch -> AppIcon.HISTORY; Res.string.music_sources -> AppIcon.LIBRARY
            Res.string.sources_gate_browser -> AppIcon.SERVER; else -> null }
        is String -> if (key == Res.string.statistics_grouping) when (value) {
            "Songs" -> AppIcon.MUSIC; "Artists" -> AppIcon.ARTIST; "Albums" -> AppIcon.ALBUM; "Genres" -> AppIcon.GENRE; else -> null
        } else if (key == Res.string.ssh_authentication) { if (value == "SSH private key") AppIcon.KEY else AppIcon.LOCK } else null
        else -> null
    }
    val distinctIcons = choices.map { choiceIcon(it.first) }.distinct().size > 1
    val row: @Composable () -> Unit = { BoxWithConstraints {
    // A long value, such as the source order, must leave its label room on a phone instead of wrapping it letter by letter.
    val valueWidth = minOf(240.dp, maxWidth * 0.6f)
    Row(Modifier.fillMaxWidth().then(if (card && LocalSettingsCards.current) Modifier else Modifier.clickable { expanded = true })
        .semantics { contentDescription = label }, verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Box {
            Row(Modifier.widthIn(max = valueWidth).padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                choiceIcon(selected)?.takeIf { distinctIcons }?.let { icon ->
                    Icon(icon.vector, null, Modifier.size(20.dp)); Spacer(Modifier.width(8.dp))
                }
                Text(choices.first { it.first == selected }.second, Modifier.weight(1f, fill = false))
                Spacer(Modifier.width(4.dp))
                Icon(AppIcon.DOWN.vector, null, Modifier.size(16.dp))
            }
        }
    }
    } }
    Box(Modifier.fillMaxWidth()) {
        if (card && LocalSettingsCards.current) SettingsCard(icon, onClick = { expanded = true }) {
            Box(Modifier.weight(1f)) { row() }
        } else row()
        // Keep the popup outside the clickable card so choosing an option cannot reopen it.
        Box(Modifier.align(Alignment.CenterEnd)) {
            DropdownMenu(expanded, { expanded = false }) {
                choices.forEach { (value, name) ->
                    AppMenuItem(text = { Text(name) }, leadingIcon = choiceIcon(value)?.takeIf { distinctIcons }?.let { icon -> { Icon(icon.vector, null) } },
                        onClick = { change(value); expanded = false })
                }
            }
        }
    }
}

@Composable
internal fun SettingsLink(title: String, icon: AppIcon, description: String, click: () -> Unit) {
    SettingsCard(icon, onClick = click) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(AppIcon.FORWARD.vector, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun SettingsSlider(label: String, icon: AppIcon, selected: Float, range: ClosedFloatingPointRange<Float>,
    steps: Int = 0, format: @Composable (Float) -> String, change: (Float) -> Unit) {
    var value by remember(selected) { mutableFloatStateOf(selected) }
    SettingsCard(icon) {
        PreciseSlider(label, format(value), value, range, steps, Modifier.weight(1f), change = { value = it }, finish = { change(value) })
    }
}
