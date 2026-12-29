package me.d3sox.nevumi.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.history.ScrobblingService
import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.playback.ReplayGainMode
import me.d3sox.nevumi.playback.speedKeepsBeat
import me.d3sox.nevumi.resources.*
import me.d3sox.nevumi.settings.ColorMode
import me.d3sox.nevumi.settings.MusicSettings
import me.d3sox.nevumi.settings.RESUME_LONG_SONG_MINUTES
import me.d3sox.nevumi.settings.STREAM_BIT_RATES
import me.d3sox.nevumi.settings.ThemeMode
import me.d3sox.nevumi.settings.TrackAction
import me.d3sox.nevumi.settings.bitPerfect
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt

// The pages of Settings, which AppSettings shows and navigates between.

@Composable
internal fun ThemeMode.displayName() = stringResource(when (this) {
    ThemeMode.SYSTEM -> Res.string.settings_theme_follow_system
    ThemeMode.LIGHT -> Res.string.settings_theme_light
    ThemeMode.DARK -> Res.string.settings_theme_dark
})

@Composable
internal fun ColorMode.displayName() = stringResource(when (this) {
    ColorMode.SYSTEM -> Res.string.settings_colors_system
    ColorMode.ARTWORK -> Res.string.settings_colors_artwork
    ColorMode.CUSTOM -> Res.string.settings_colors_custom
})

@Composable
internal fun AppearanceSettings(settings: MusicSettings, controller: MusicController, back: () -> Unit) = SettingsCategory(SettingsPage.APPEARANCE, back) {
    SettingsSection(null) {
        SettingSegmented(SettingDefs.theme, settings.themeMode, listOf(ThemeMode.SYSTEM to stringResource(Res.string.settings_theme_system),
            ThemeMode.LIGHT to stringResource(Res.string.settings_theme_light), ThemeMode.DARK to stringResource(Res.string.settings_theme_dark))) { mode ->
            controller.updatePreferences { it.copy(themeMode = mode) }
        }
        // Black backgrounds only show in dark mode.
        SettingsToggle(SettingDefs.amoledBlack, stringResource(Res.string.settings_amoled_black_description), settings.amoledBlack,
            enabled = settings.themeMode != ThemeMode.LIGHT) { enabled -> controller.updatePreferences { it.copy(amoledBlack = enabled) } }
        SettingChoice(SettingDefs.colors, settings.colors, ColorMode.entries.map { it to it.displayName() }) { colors ->
            controller.updatePreferences { it.copy(colors = colors) }
        }
        if (settings.colors == ColorMode.CUSTOM) CustomColorPicker(settings.customColor) { color ->
            controller.updatePreferences { it.copy(customColor = color) }
        }
        SettingsSlider(SettingDefs.titleScrollSpeed, settings.marqueeSpeed.toFloat(), 0.5f..3f, 9,
            format = { value -> "${(value * 100).roundToInt() / 100.0}×" }) { value ->
            controller.updatePreferences { it.copy(marqueeSpeed = (value * 4).roundToInt() / 4.0) }
        }
    }
}

@Composable
internal fun LocalMusicSettings(state: AppState, controller: MusicController, onAddMusic: (() -> Unit)?, folderPicker: FolderPicker, back: () -> Unit) {
    val settings = state.preferences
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
    SettingsCategory(SettingsPage.LOCAL_MUSIC, back) {
        SettingsNote(stringResource(Res.string.settings_local_music_description))
        SettingsSection(stringResource(Res.string.settings_section_scanning)) {
            val scan = state.localScan
            SettingsAction(SettingDefs.scanMusic, when {
                scan != null -> stringResource(Res.string.settings_scanning_music, scan.processed, scan.total)
                state.lastLocalScanCount != null -> stringResource(Res.string.settings_scan_complete, countLabel(requireNotNull(state.lastLocalScanCount), Res.plurals.songs))
                else -> stringResource(Res.string.settings_scan_music_description)
            }, enabled = !state.loading && scan == null) { if (onAddMusic != null) onAddMusic() else controller.rescanLocalMusic() }
            if (scan != null) LinearProgressIndicator(progress = { if (scan.total == 0) 0f else scan.processed.toFloat() / scan.total },
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp))
            SettingChoice(SettingDefs.minimumSongLength, settings.minimumSongSeconds,
                listOf(0 to stringResource(Res.string.off)) + listOf(10, 20, 30, 60).map { seconds ->
                    seconds to stringResource(Res.string.settings_shorter_than, pluralStringResource(Res.plurals.settings_seconds, seconds, seconds))
                }) { seconds -> controller.updatePreferences { it.copy(minimumSongSeconds = seconds) } }
        }
        FolderRuleList(SettingDefs.includeFolders, settings.includeFolders, stringResource(Res.string.settings_add_included_folder),
            Res.string.settings_remove_included_folder, pickingFolder, stringResource(Res.string.settings_include_folders_empty), { pickFolder(true) }) { folder ->
            controller.updateLocalFolders(settings.includeFolders - folder, settings.excludeFolders)
        }
        FolderRuleList(SettingDefs.excludeFolders, settings.excludeFolders, stringResource(Res.string.settings_add_excluded_folder),
            Res.string.settings_remove_excluded_folder, pickingFolder, stringResource(Res.string.settings_exclude_folders_empty), { pickFolder(false) }) { folder ->
            controller.updateLocalFolders(settings.includeFolders, settings.excludeFolders - folder)
        }
        if (pickingFolder) LinearProgressIndicator(Modifier.fillMaxWidth())
        folderError?.let { error ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                SettingsNote(error, Modifier.weight(1f), error = true)
                AppIconButton(AppIcon.CLOSE, stringResource(Res.string.settings_dismiss_folder_error)) { folderError = null }
            }
        }
        SettingsNote(stringResource(Res.string.settings_folder_rules_note))
    }
}

@Composable
internal fun LibrarySettings(settings: MusicSettings, controller: MusicController, open: (SettingsPage) -> Unit, back: () -> Unit) {
    val trackActions = TrackAction.entries.filter { it != TrackAction.PLAY }.map { it to it.displayLabel() }
    SettingsCategory(SettingsPage.LIBRARY, back) {
        SettingsSection(stringResource(Res.string.settings_section_library)) {
            SettingChoice(SettingDefs.onLaunch, settings.startupTab,
                listOf(null to stringResource(Res.string.settings_last_opened_page)) + settings.libraryTabs.map { it to stringResource(it.label) },
                choiceIcon = { it?.icon() ?: AppIcon.HISTORY }) { tab -> controller.updatePreferences { it.copy(startupTab = tab) } }
            SettingsLink(SettingDefs.libraryTabs, stringResource(Res.string.settings_library_tabs_description)) { open(SettingsPage.LIBRARY_TABS) }
            SettingsLink(SettingDefs.customizeHome, stringResource(Res.string.settings_customize_home_description)) { open(SettingsPage.CUSTOMIZE_HOME) }
            ArtistSplittingSetting(settings, controller)
            SettingsToggle(SettingDefs.rememberScrollPositions, stringResource(Res.string.settings_remember_scroll_positions_description), settings.rememberScrollPositions) {
                enabled -> controller.updatePreferences { it.copy(rememberScrollPositions = enabled) }
            }
        }
        SettingsSection(stringResource(Res.string.settings_section_gestures)) {
            SettingChoice(SettingDefs.swipeRight, settings.swipeRight, trackActions) { action -> controller.updatePreferences { it.copy(swipeRight = action) } }
            SettingChoice(SettingDefs.swipeLeft, settings.swipeLeft, trackActions) { action -> controller.updatePreferences { it.copy(swipeLeft = action) } }
            SettingChoice(SettingDefs.quickAction, settings.quickAction, trackActions) { action -> controller.updatePreferences { it.copy(quickAction = action) } }
            SettingsToggle(SettingDefs.showOptionsButtons, stringResource(Res.string.settings_show_options_buttons_description), settings.showMoreButtons) {
                enabled -> controller.updatePreferences { it.copy(showMoreButtons = enabled) }
            }
        }
    }
}

@Composable
internal fun PlaybackSettings(settings: MusicSettings, controller: MusicController, open: (SettingsPage) -> Unit, back: () -> Unit) =
    SettingsCategory(SettingsPage.PLAYBACK, back) {
    val bitPerfect = settings.bitPerfect(controller.engine.supportsBitPerfectOutput)
    PlaybackSoundSection(settings, controller, sound = !bitPerfect, open)
    if (bitPerfect) SettingsNote(stringResource(Res.string.settings_bit_perfect_on_note))
    SettingsSection(stringResource(Res.string.settings_section_now_playing)) {
        SettingsToggle(SettingDefs.showAudioInfo, stringResource(Res.string.settings_show_audio_info_description), settings.showAudioInfo) {
            enabled -> controller.updatePreferences { it.copy(showAudioInfo = enabled) }
        }
        SettingsLink(SettingDefs.songAnalysis, stringResource(Res.string.settings_song_analysis_description)) { open(SettingsPage.SONG_ANALYSIS) }
        LyricsSettings(settings, controller)
    }
    PlaybackQueueSection(settings, controller)
    if (deviceAudioSettings || desktopWindowSettings) SettingsSection(stringResource(Res.string.settings_section_devices)) {
        if (deviceAudioSettings) {
            SettingsToggle(SettingDefs.resumeOnHeadphones, stringResource(Res.string.settings_resume_on_headphones_description), settings.resumeOnHeadphones) { enabled ->
                controller.updatePreferences { it.copy(resumeOnHeadphones = enabled) }
            }
            SettingsToggle(SettingDefs.pauseAtZeroVolume, stringResource(Res.string.settings_pause_at_zero_volume_description), settings.pauseAtZeroVolume) { enabled ->
                controller.updatePreferences { it.copy(pauseAtZeroVolume = enabled) }
            }
        }
        if (desktopWindowSettings) {
            SettingsToggle(SettingDefs.keepPlaying, stringResource(Res.string.settings_keep_playing_description), settings.keepPlayingInBackground) { enabled ->
                controller.updatePreferences { it.copy(keepPlayingInBackground = enabled) }
            }
            SettingsToggle(SettingDefs.trayIcon, stringResource(Res.string.settings_tray_icon_description), settings.trayIcon) { enabled ->
                controller.updatePreferences { it.copy(trayIcon = enabled) }
            }
        }
    }
}

@Composable
internal fun automixDescription(settings: MusicSettings) = stringResource(
    if (speedKeepsBeat(settings.speed, settings.pitch)) Res.string.settings_automix_description else Res.string.settings_automix_speed_description)

/** Playback's Sound section. Bit-perfect output plays files unchanged, so while it is on, the settings that change the sound wait ([sound] is false). */
@Composable
private fun PlaybackSoundSection(settings: MusicSettings, controller: MusicController, sound: Boolean, open: (SettingsPage) -> Unit) {
    SettingsSection(stringResource(Res.string.settings_section_sound)) {
        if (SettingDefs.bitPerfect.available(controller)) SettingsToggle(SettingDefs.bitPerfect, stringResource(Res.string.settings_bit_perfect_description),
            settings.bitPerfectOutput) { enabled -> controller.updatePreferences { it.copy(bitPerfectOutput = enabled) } }
        SettingsSlider(SettingDefs.speed, settings.speed.toFloat(), 0.5f..2f, 29, enabled = sound,
            format = { value -> "${(value * 100).roundToInt() / 100.0}×" }) { controller.setSpeed(it.toDouble()) }
        SettingsSlider(SettingDefs.pitch, (12 * log2(settings.pitch)).toFloat(), -12f..12f, 23, enabled = sound,
            format = { value -> when (val semitones = value.roundToInt()) {
                0 -> stringResource(Res.string.settings_original_pitch)
                else -> if (semitones > 0) pluralStringResource(Res.plurals.settings_semitones_up, semitones, semitones)
                    else pluralStringResource(Res.plurals.settings_semitones_down, -semitones, -semitones)
            } }) { controller.setPitch(2.0.pow(it.roundToInt() / 12.0)) }
        SettingsToggle(SettingDefs.automix, automixDescription(settings), settings.automix, enabled = sound) {
            enabled -> controller.updatePreferences { it.copy(automix = enabled) }
        }
        SettingsSlider(SettingDefs.crossfade, settings.crossfadeDurationMs / 1_000f, 0f..12f, 11, enabled = sound,
            format = { value -> when (val seconds = value.roundToInt()) { 0 -> stringResource(Res.string.off); else -> pluralStringResource(Res.plurals.settings_seconds, seconds, seconds) } }) {
            controller.updatePreferences { preferences -> preferences.copy(crossfadeDurationMs = it.roundToInt() * 1_000L) }
        }
        SettingsToggle(SettingDefs.gapless, stringResource(Res.string.settings_gapless_playback_description), settings.gaplessPlayback) {
            enabled -> controller.updatePreferences { it.copy(gaplessPlayback = enabled) }
        }
        SettingsToggle(SettingDefs.fadePlayPause, stringResource(Res.string.settings_fade_play_pause_description), settings.fadePlayPause, enabled = sound) {
            enabled -> controller.updatePreferences { it.copy(fadePlayPause = enabled) }
        }
        SettingsToggle(SettingDefs.skipSilence, stringResource(Res.string.settings_skip_silence_description), settings.skipSilence, enabled = sound) {
            enabled -> controller.updatePreferences { it.copy(skipSilence = enabled) }
        }
        SettingChoice(SettingDefs.replayGain, settings.replayGain.mode, listOf(ReplayGainMode.OFF to stringResource(Res.string.off),
            ReplayGainMode.TRACK to stringResource(Res.string.settings_replay_gain_track),
            ReplayGainMode.ALBUM to stringResource(Res.string.settings_replay_gain_album)), enabled = sound) { mode ->
            controller.updatePreferences { it.copy(replayGain = it.replayGain.copy(mode = mode)) }
        }
        SettingsSlider(SettingDefs.replayGainPreamp, settings.replayGain.preampDb.toFloat(), -15f..15f, 29,
            enabled = sound && settings.replayGain.mode != ReplayGainMode.OFF, format = { value -> "${value.roundToInt()} dB" }) { value ->
            controller.updatePreferences { it.copy(replayGain = it.replayGain.copy(preampDb = value.roundToInt().toDouble())) }
        }
        SettingsLink(SettingDefs.audioEffects, stringResource(Res.string.settings_audio_effects_description)) { open(SettingsPage.AUDIO_EFFECTS) }
    }
}

@Composable
private fun PlaybackQueueSection(settings: MusicSettings, controller: MusicController) {
    SettingsSection(stringResource(Res.string.queue)) {
        SettingsToggle(SettingDefs.smartShuffle, stringResource(Res.string.settings_smart_shuffle_description), settings.smartShuffle) {
            enabled -> controller.updatePreferences { it.copy(smartShuffle = enabled) }
        }
        SettingChoice(SettingDefs.resumeLongSongs, settings.resumeLongSongsMinutes, RESUME_LONG_SONG_MINUTES.map { minutes ->
            minutes to if (minutes == 0) stringResource(Res.string.off) else stringResource(Res.string.settings_resume_long_songs_minutes, minutes)
        }) { minutes -> controller.updatePreferences { it.copy(resumeLongSongsMinutes = minutes) } }
        SettingsToggle(SettingDefs.showPreviousTracks, stringResource(Res.string.settings_show_previous_tracks_description), settings.showPreviousQueueTracks) {
            enabled -> controller.updatePreferences { it.copy(showPreviousQueueTracks = enabled) }
        }
        SettingsSlider(SettingDefs.previousTrackLimit, settings.previousQueueTrackLimit.toFloat(), 1f..100f, 98, enabled = settings.showPreviousQueueTracks,
            format = { it.roundToInt().toString() }) { value -> controller.updatePreferences { it.copy(previousQueueTrackLimit = value.roundToInt()) } }
        SettingsToggle(SettingDefs.confirmQueueJumps, stringResource(Res.string.settings_confirm_queue_jumps_description), settings.confirmQueueJumps) {
            enabled -> controller.updatePreferences { it.copy(confirmQueueJumps = enabled) }
        }
        SettingsToggle(SettingDefs.confirmUpNext, stringResource(Res.string.settings_confirm_up_next_interruption_description), settings.confirmNextUpInterruption) {
            enabled -> controller.updatePreferences { it.copy(confirmNextUpInterruption = enabled) }
        }
    }
}

@Composable
internal fun DownloadSettings(settings: MusicSettings, controller: MusicController, open: (SettingsPage) -> Unit, back: () -> Unit) =
    SettingsCategory(SettingsPage.DOWNLOADS, back) {
    val streamQualities = STREAM_BIT_RATES.map { rate ->
        rate to if (rate == 0) stringResource(Res.string.settings_stream_quality_original) else stringResource(Res.string.settings_stream_quality_bit_rate, rate)
    }
    SettingsSection(stringResource(Res.string.settings_section_streaming)) {
        SettingChoice(SettingDefs.streamQuality, settings.streamBitRate, streamQualities) { rate -> controller.updatePreferences { it.copy(streamBitRate = rate) } }
        SettingChoice(SettingDefs.meteredStreamQuality, settings.meteredStreamBitRate, streamQualities) { rate ->
            controller.updatePreferences { it.copy(meteredStreamBitRate = rate) }
        }
        SettingChoice(SettingDefs.playbackCache, settings.cacheBytes, listOf(0L to stringResource(Res.string.off), 268_435_456L to "256 MiB",
            1_073_741_824L to "1 GiB", 2_147_483_648L to "2 GiB", 5_368_709_120L to "5 GiB")) { bytes ->
            controller.updatePreferences { it.copy(cacheBytes = bytes) }
        }
    }
    SettingsSection(stringResource(Res.string.downloads)) {
        SettingsToggle(SettingDefs.downloadOnMetered, stringResource(Res.string.settings_download_on_metered_description), settings.downloadOnMetered) { allowed ->
            controller.updatePreferences { it.copy(downloadOnMetered = allowed) }
        }
        SettingsLink(SettingDefs.manageDownloads, stringResource(Res.string.settings_manage_downloads_description)) { open(SettingsPage.MANAGE_DOWNLOADS) }
    }
    SourcePriority(settings.sourcePriority) { order -> controller.updatePreferences { it.copy(sourcePriority = order) } }
}

/** Orders where a song plays from, first to last, with a button to move each source up or down. */
@Composable
private fun SourcePriority(order: List<SourceKind>, change: (List<SourceKind>) -> Unit) {
    val names = mapOf(SourceKind.LOCAL to stringResource(Res.string.settings_source_local), SourceKind.DOWNLOAD to stringResource(Res.string.downloads),
        SourceKind.SERVER to stringResource(Res.string.server))
    fun moved(from: Int, to: Int) = order.toMutableList().apply { add(to, removeAt(from)) }
    SettingsSection(stringResource(SettingDefs.sourcePriority.title)) {
        order.forEachIndexed { index, source ->
            val name = names[source] ?: source.name
            SettingsCard(when (source) { SourceKind.LOCAL -> AppIcon.DEVICE; SourceKind.DOWNLOAD -> AppIcon.DOWNLOAD; else -> AppIcon.CLOUD },
                def = SettingDefs.sourcePriority) {
                Text("${index + 1}. $name", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                AppIconButton(AppIcon.UP, stringResource(Res.string.settings_move_section_up, name), enabled = index > 0) { change(moved(index, index - 1)) }
                AppIconButton(AppIcon.DOWN, stringResource(Res.string.settings_move_section_down, name), enabled = index < order.lastIndex) { change(moved(index, index + 1)) }
            }
        }
    }
    SettingsNote(stringResource(Res.string.settings_source_priority_description))
}

@Composable
internal fun ListeningSettings(state: AppState, controller: MusicController, open: (SettingsPage) -> Unit, back: () -> Unit) =
    SettingsCategory(SettingsPage.LISTENING, back) {
    SettingsSection(stringResource(Res.string.settings_section_history)) {
        SettingsToggle(SettingDefs.recordListeningHistory, stringResource(Res.string.settings_record_listening_history_description),
            state.preferences.recordListeningHistory) { enabled -> controller.updatePreferences { it.copy(recordListeningHistory = enabled) } }
        if (controller.spotifyController.available) SpotifyHistorySetting(state, controller)
    }
    if (controller.scrobblingAvailable) ScrobblingSettingsContent(state, controller) {
        open(when (it) {
            ScrobblingService.LISTENBRAINZ -> SettingsPage.CONNECT_LISTENBRAINZ
            ScrobblingService.LASTFM -> SettingsPage.CONNECT_LAST_FM
            ScrobblingService.NAVIDROME -> SettingsPage.MUSIC_SERVER
        })
    }
}

@Composable
internal fun FilesSettings(state: AppState, controller: MusicController, open: (SettingsPage) -> Unit, back: () -> Unit) =
    SettingsCategory(SettingsPage.FILES, back) {
    val settings = state.preferences
    if (state.fileEdits.needsReview()) SettingsSection(null) {
        SettingsLink(SettingDefs.reviewInterruptedEdit, stringResource(Res.string.settings_review_interrupted_edit_description)) { open(SettingsPage.FILE_RECOVERY) }
    }
    if (controller.fileEditingAvailable) {
        SettingsSection(stringResource(Res.string.settings_section_undo_backups)) {
            SettingChoice(SettingDefs.keepUndoBackups, settings.undoRetentionDays, listOf(7, 30, 90).map { it to pluralStringResource(Res.plurals.settings_days, it, it) },
                choiceIcon = { AppIcon.YEAR }) { days -> controller.updatePreferences { it.copy(undoRetentionDays = days) } }
            SettingChoice(SettingDefs.undoBackupStorage, settings.undoBackupBytes, listOf(268_435_456L to "256 MiB",
                1_073_741_824L to "1 GiB", 5_368_709_120L to "5 GiB")) { bytes -> controller.updatePreferences { it.copy(undoBackupBytes = bytes) } }
        }
        SettingsNote(stringResource(Res.string.settings_undo_backups_note))
    }
    if (controller.serverFilesAvailable) SettingsSection(null) {
        SettingsLink(SettingDefs.serverFiles, stringResource(Res.string.settings_server_files_description)) { open(SettingsPage.SERVER_FILES) }
        UploadFolderSetting(settings.uploadFolder, controller)
    }
}

/** Backup & restore, and clearing favorites, ratings or listening history. */
@Composable
internal fun BackupPage(state: AppState, controller: MusicController, back: () -> Unit) {
    var clearingRatings by remember { mutableStateOf(false) }
    var clearingFavorites by remember { mutableStateOf(false) }
    var clearingHistory by remember { mutableStateOf(false) }
    val ratingCount = remember(state.tracks) { state.tracks.count { it.rating != 0 } }
    val favoriteIds = remember(state.tracks) { state.tracks.filter { it.favorite }.map { it.id } }
    SettingsCategory(SettingsPage.BACKUP, back) {
        BackupSettings(controller)
        SettingsSection(stringResource(Res.string.settings_section_clear_data)) {
            SettingsAction(SettingDefs.clearFavorites, if (favoriteIds.isEmpty()) stringResource(Res.string.settings_no_favorites)
                else countLabel(favoriteIds.size, Res.plurals.songs), enabled = favoriteIds.isNotEmpty(), destructive = true) { clearingFavorites = true }
            SettingsAction(SettingDefs.clearRatings, if (ratingCount == 0) stringResource(Res.string.settings_no_ratings)
                else countLabel(ratingCount, Res.plurals.songs), enabled = ratingCount > 0, destructive = true) { clearingRatings = true }
            SettingsAction(SettingDefs.clearListeningHistory, stringResource(Res.string.settings_clear_listening_history_description), destructive = true) {
                clearingHistory = true
            }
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
    if (clearingHistory) AlertDialog(onDismissRequest = { clearingHistory = false }, title = { Text(stringResource(Res.string.settings_clear_listening_history_question)) },
        text = { Text(stringResource(Res.string.settings_clear_listening_history_message)) },
        confirmButton = { TextButton(onClick = { controller.clearListeningHistory(); clearingHistory = false }) { Text(stringResource(Res.string.settings_clear_history)) } },
        dismissButton = { TextButton(onClick = { clearingHistory = false }) { Text(stringResource(Res.string.cancel)) } })
}
