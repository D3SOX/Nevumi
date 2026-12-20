package me.d3sox.nevumi.ui

import me.d3sox.nevumi.settings.bitPerfect
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.settings.ThemeMode
import me.d3sox.nevumi.playback.ReplayGainMode
import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.settings.ColorMode
import me.d3sox.nevumi.settings.TrackAction
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import org.jetbrains.compose.resources.stringResource
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.settings_minimum_song_length
import me.d3sox.nevumi.resources.settings_shorter_than
import me.d3sox.nevumi.resources.about_nevumi
import me.d3sox.nevumi.resources.audio_effects
import me.d3sox.nevumi.resources.colors
import me.d3sox.nevumi.resources.crossfade
import me.d3sox.nevumi.resources.customize_home
import me.d3sox.nevumi.resources.download_network
import me.d3sox.nevumi.resources.downloads
import me.d3sox.nevumi.resources.keep_undo_backups
import me.d3sox.nevumi.resources.library_tabs
import me.d3sox.nevumi.resources.music_server
import me.d3sox.nevumi.resources.off
import me.d3sox.nevumi.resources.on
import me.d3sox.nevumi.resources.on_launch
import me.d3sox.nevumi.resources.paired_devices
import me.d3sox.nevumi.resources.playback
import me.d3sox.nevumi.resources.playback_cache
import me.d3sox.nevumi.resources.quick_action
import me.d3sox.nevumi.resources.record_listening_history
import me.d3sox.nevumi.resources.saved_queues
import me.d3sox.nevumi.resources.server
import me.d3sox.nevumi.resources.server_files_sftp
import me.d3sox.nevumi.resources.settings
import me.d3sox.nevumi.resources.settings_about_nevumi_description
import me.d3sox.nevumi.resources.settings_add_excluded_folder
import me.d3sox.nevumi.resources.settings_add_included_folder
import me.d3sox.nevumi.resources.settings_amoled_black
import me.d3sox.nevumi.resources.settings_amoled_black_description
import me.d3sox.nevumi.resources.settings_any_network
import me.d3sox.nevumi.resources.settings_stream_quality
import me.d3sox.nevumi.resources.settings_stream_quality_bit_rate
import me.d3sox.nevumi.resources.settings_stream_quality_metered
import me.d3sox.nevumi.resources.settings_stream_quality_original
import me.d3sox.nevumi.resources.settings_appearance
import me.d3sox.nevumi.resources.settings_appearance_description
import me.d3sox.nevumi.resources.settings_audio_effects_description
import me.d3sox.nevumi.resources.settings_backup_restore
import me.d3sox.nevumi.resources.settings_backup_restore_description
import me.d3sox.nevumi.resources.settings_clear_favorites
import me.d3sox.nevumi.resources.settings_clear_listening_history
import me.d3sox.nevumi.resources.settings_clear_ratings
import me.d3sox.nevumi.resources.settings_colors_artwork
import me.d3sox.nevumi.resources.settings_colors_custom
import me.d3sox.nevumi.resources.settings_colors_system
import me.d3sox.nevumi.resources.settings_confirm_queue_jumps
import me.d3sox.nevumi.resources.settings_keep_playing
import me.d3sox.nevumi.resources.settings_keep_playing_description
import me.d3sox.nevumi.resources.settings_tray_icon
import me.d3sox.nevumi.resources.settings_bit_perfect
import me.d3sox.nevumi.resources.settings_bit_perfect_description
import me.d3sox.nevumi.resources.settings_resume_on_headphones
import me.d3sox.nevumi.resources.settings_resume_on_headphones_description
import me.d3sox.nevumi.resources.settings_tray_icon_description
import me.d3sox.nevumi.resources.settings_confirm_queue_jumps_description
import me.d3sox.nevumi.resources.settings_confirm_up_next_interruption
import me.d3sox.nevumi.resources.settings_confirm_up_next_interruption_description
import me.d3sox.nevumi.resources.settings_customize_home_description
import me.d3sox.nevumi.resources.settings_days
import me.d3sox.nevumi.resources.settings_dismiss_folder_error
import me.d3sox.nevumi.resources.settings_downloads_cache
import me.d3sox.nevumi.resources.settings_downloads_cache_description
import me.d3sox.nevumi.resources.settings_exclude_folders
import me.d3sox.nevumi.resources.settings_exclude_folders_empty
import me.d3sox.nevumi.resources.settings_files_recovery
import me.d3sox.nevumi.resources.settings_files_recovery_description
import me.d3sox.nevumi.resources.settings_folder_rules_note
import me.d3sox.nevumi.resources.settings_gapless_playback
import me.d3sox.nevumi.resources.settings_fade_play_pause
import me.d3sox.nevumi.resources.settings_fade_play_pause_description
import me.d3sox.nevumi.resources.settings_skip_silence
import me.d3sox.nevumi.resources.settings_skip_silence_description
import me.d3sox.nevumi.resources.settings_resume_long_songs
import me.d3sox.nevumi.resources.settings_resume_long_songs_minutes
import me.d3sox.nevumi.resources.settings_pause_at_zero_volume
import me.d3sox.nevumi.resources.settings_pause_at_zero_volume_description
import me.d3sox.nevumi.resources.settings_gapless_playback_description
import me.d3sox.nevumi.resources.settings_replay_gain
import me.d3sox.nevumi.resources.settings_replay_gain_album
import me.d3sox.nevumi.resources.settings_replay_gain_preamp
import me.d3sox.nevumi.resources.settings_replay_gain_track
import me.d3sox.nevumi.resources.settings_include_folders
import me.d3sox.nevumi.resources.settings_include_folders_empty
import me.d3sox.nevumi.resources.settings_last_opened_page
import me.d3sox.nevumi.resources.settings_library_gestures
import me.d3sox.nevumi.resources.settings_library_gestures_description
import me.d3sox.nevumi.resources.settings_library_tabs_description
import me.d3sox.nevumi.resources.settings_listening_scrobbling
import me.d3sox.nevumi.resources.settings_listening_scrobbling_description
import me.d3sox.nevumi.resources.settings_local_music
import me.d3sox.nevumi.resources.settings_local_music_description
import me.d3sox.nevumi.resources.settings_local_music_summary
import me.d3sox.nevumi.resources.settings_manage_downloads
import me.d3sox.nevumi.resources.settings_manage_downloads_description
import me.d3sox.nevumi.resources.settings_music_server_description
import me.d3sox.nevumi.resources.settings_original_pitch
import me.d3sox.nevumi.resources.settings_paired_devices_description
import me.d3sox.nevumi.resources.settings_playback_description
import me.d3sox.nevumi.resources.settings_playback_pitch
import me.d3sox.nevumi.resources.settings_playback_speed
import me.d3sox.nevumi.resources.settings_previous_track_limit
import me.d3sox.nevumi.resources.settings_remember_scroll_positions
import me.d3sox.nevumi.resources.settings_remember_scroll_positions_description
import me.d3sox.nevumi.resources.settings_remove_excluded_folder
import me.d3sox.nevumi.resources.settings_remove_included_folder
import me.d3sox.nevumi.resources.settings_review_interrupted_edit
import me.d3sox.nevumi.resources.settings_review_interrupted_edit_description
import me.d3sox.nevumi.resources.settings_saved_queues_description
import me.d3sox.nevumi.resources.settings_scan_complete
import me.d3sox.nevumi.resources.settings_scan_music
import me.d3sox.nevumi.resources.settings_scanning_music
import me.d3sox.nevumi.resources.settings_seconds
import me.d3sox.nevumi.resources.settings_semitones_down
import me.d3sox.nevumi.resources.settings_semitones_up
import me.d3sox.nevumi.resources.settings_server_files_description
import me.d3sox.nevumi.resources.settings_show_audio_info
import me.d3sox.nevumi.resources.settings_show_audio_info_description
import me.d3sox.nevumi.resources.settings_show_options_buttons_description
import me.d3sox.nevumi.resources.settings_show_previous_tracks
import me.d3sox.nevumi.resources.settings_show_previous_tracks_description
import me.d3sox.nevumi.resources.settings_smart_shuffle
import me.d3sox.nevumi.resources.settings_smart_shuffle_description
import me.d3sox.nevumi.resources.settings_soundcloud
import me.d3sox.nevumi.resources.settings_youtube_description
import me.d3sox.nevumi.resources.youtube
import me.d3sox.nevumi.resources.settings_soundcloud_description
import me.d3sox.nevumi.resources.settings_source_local
import me.d3sox.nevumi.resources.settings_theme_dark
import me.d3sox.nevumi.resources.settings_theme_follow_system
import me.d3sox.nevumi.resources.settings_theme_light
import me.d3sox.nevumi.resources.settings_title_scroll_speed
import me.d3sox.nevumi.resources.settings_tunnel_description
import me.d3sox.nevumi.resources.settings_undo_backups_note
import me.d3sox.nevumi.resources.settings_unmetered_only
import me.d3sox.nevumi.resources.settings_waveforms
import me.d3sox.nevumi.resources.settings_waveforms_description
import me.d3sox.nevumi.resources.show_options_buttons
import me.d3sox.nevumi.resources.songs
import me.d3sox.nevumi.resources.source_priority
import me.d3sox.nevumi.resources.swipe_left
import me.d3sox.nevumi.resources.swipe_right
import me.d3sox.nevumi.resources.theme
import me.d3sox.nevumi.resources.tunnel
import me.d3sox.nevumi.resources.undo_backup_storage
import me.d3sox.nevumi.history.ScrobblingService
import org.jetbrains.compose.resources.pluralStringResource
import me.d3sox.nevumi.settings.MusicSettings
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import me.d3sox.nevumi.resources.settings_add_folder
import org.jetbrains.compose.resources.StringResource

@Composable
internal fun AppearanceSettings(settings: MusicSettings, controller: MusicController) {
    SettingsGroup {
        SettingChoice(Res.string.theme, settings.themeMode, listOf(ThemeMode.SYSTEM to stringResource(Res.string.settings_theme_follow_system), ThemeMode.LIGHT to stringResource(Res.string.settings_theme_light),
            ThemeMode.DARK to stringResource(Res.string.settings_theme_dark))) { mode ->
            controller.updatePreferences { it.copy(themeMode = mode) }
        }
        SettingsToggle(stringResource(Res.string.settings_amoled_black), AppIcon.DARK_THEME, stringResource(Res.string.settings_amoled_black_description), settings.amoledBlack) {
            enabled -> controller.updatePreferences { it.copy(amoledBlack = enabled) }
        }
        SettingChoice(Res.string.colors, settings.colors, listOf(ColorMode.SYSTEM to stringResource(Res.string.settings_colors_system), ColorMode.ARTWORK to stringResource(Res.string.settings_colors_artwork),
            ColorMode.CUSTOM to stringResource(Res.string.settings_colors_custom))) { colors ->
            controller.updatePreferences { it.copy(colors = colors) }
        }
        if (settings.colors == ColorMode.CUSTOM) CustomColorPicker(settings.customColor) { color ->
            controller.updatePreferences { it.copy(customColor = color) }
        }
        SettingsSlider(stringResource(Res.string.settings_title_scroll_speed), AppIcon.TEXT_SCROLL, settings.marqueeSpeed.toFloat(), 0.5f..3f, 9,
            { value -> "${(value * 100).roundToInt() / 100.0}×" }) { value ->
            controller.updatePreferences { it.copy(marqueeSpeed = (value * 4).roundToInt() / 4.0) }
        }
    }
}

@Composable
internal fun LibraryGestureSettings(settings: MusicSettings, controller: MusicController, hasFavorites: Boolean, hasRatings: Boolean,
    onCustomizeHome: () -> Unit, onLibraryTabs: () -> Unit, onClearFavorites: () -> Unit, onClearRatings: () -> Unit) {
    val trackActions = TrackAction.entries.filter { it != TrackAction.PLAY }.map { it to it.displayLabel() }
    SettingsGroup {
        SettingChoice(Res.string.on_launch, settings.startupTab,
            listOf(null to stringResource(Res.string.settings_last_opened_page)) + settings.libraryTabs.map { it to stringResource(it.label) }) { tab ->
            controller.updatePreferences { it.copy(startupTab = tab) }
        }
        SettingChoice(Res.string.swipe_right, settings.swipeRight, trackActions) { action ->
            controller.updatePreferences { it.copy(swipeRight = action) }
        }
        SettingChoice(Res.string.swipe_left, settings.swipeLeft, trackActions) { action ->
            controller.updatePreferences { it.copy(swipeLeft = action) }
        }
        SettingChoice(Res.string.quick_action, settings.quickAction, trackActions) { action ->
            controller.updatePreferences { it.copy(quickAction = action) }
        }
        SettingsToggle(stringResource(Res.string.show_options_buttons), AppIcon.MORE, stringResource(Res.string.settings_show_options_buttons_description), settings.showMoreButtons) {
            enabled -> controller.updatePreferences { it.copy(showMoreButtons = enabled) }
        }
        SettingsToggle(stringResource(Res.string.settings_remember_scroll_positions), AppIcon.LIBRARY, stringResource(Res.string.settings_remember_scroll_positions_description), settings.rememberScrollPositions) {
            enabled -> controller.updatePreferences { it.copy(rememberScrollPositions = enabled) }
        }
        ArtistSplittingSetting(settings, controller)
        SettingsLink(stringResource(Res.string.customize_home), AppIcon.HOME, stringResource(Res.string.settings_customize_home_description)) { onCustomizeHome() }
        SettingsLink(stringResource(Res.string.library_tabs), AppIcon.TABS, stringResource(Res.string.settings_library_tabs_description)) { onLibraryTabs() }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ActionButton(stringResource(Res.string.settings_clear_favorites), AppIcon.FAVORITE, enabled = hasFavorites,
            style = ActionStyle.DESTRUCTIVE) { onClearFavorites() }
        ActionButton(stringResource(Res.string.settings_clear_ratings), AppIcon.RATING, enabled = hasRatings,
            style = ActionStyle.DESTRUCTIVE) { onClearRatings() }
    }
}

@Composable
internal fun PlaybackSettings(settings: MusicSettings, controller: MusicController, audioEffects: () -> Unit, onWaveforms: () -> Unit) {
    SettingsGroup {
        val bitPerfect = settings.bitPerfect(controller.engine.supportsBitPerfectOutput)
        if (controller.engine.supportsBitPerfectOutput) {
            SettingsToggle(stringResource(Res.string.settings_bit_perfect), AppIcon.USB, stringResource(Res.string.settings_bit_perfect_description),
                settings.bitPerfectOutput) { enabled -> controller.updatePreferences { it.copy(bitPerfectOutput = enabled) } }
        }
        // Bit-perfect output plays files unchanged, so the settings that change the sound wait until it is off.
        if (!bitPerfect) {
            SettingsSlider(stringResource(Res.string.settings_playback_speed), AppIcon.SPEED, settings.speed.toFloat(), 0.5f..2f, 29,
                { value -> "${(value * 100).roundToInt() / 100.0}×" }) { controller.setSpeed(it.toDouble()) }
            SettingsSlider(stringResource(Res.string.settings_playback_pitch), AppIcon.PITCH, (12 * log2(settings.pitch)).toFloat(), -12f..12f, 23,
                { value -> when (val semitones = value.roundToInt()) {
                    0 -> stringResource(Res.string.settings_original_pitch)
                    else -> if (semitones > 0) pluralStringResource(Res.plurals.settings_semitones_up, semitones, semitones)
                    else pluralStringResource(Res.plurals.settings_semitones_down, -semitones, -semitones)
                    } }) { controller.setPitch(2.0.pow(it.roundToInt() / 12.0)) }
        }
        SettingsLink(stringResource(Res.string.settings_waveforms), AppIcon.WAVEFORM, stringResource(Res.string.settings_waveforms_description)) { onWaveforms() }
        SettingsToggle(stringResource(Res.string.settings_show_audio_info), AppIcon.INFO, stringResource(Res.string.settings_show_audio_info_description), settings.showAudioInfo) {
            enabled -> controller.updatePreferences { it.copy(showAudioInfo = enabled) }
        }
        LyricsSettings(settings, controller)
        SettingsLink(stringResource(Res.string.audio_effects), AppIcon.EQUALIZER, stringResource(Res.string.settings_audio_effects_description), audioEffects)
        if (!bitPerfect) {
            SettingsSlider(stringResource(Res.string.crossfade), AppIcon.CROSSFADE, settings.crossfadeDurationMs / 1_000f, 0f..12f, 11,
                { value -> when (val seconds = value.roundToInt()) { 0 -> stringResource(Res.string.off); else -> pluralStringResource(Res.plurals.settings_seconds, seconds, seconds) } }) {
                controller.updatePreferences { preferences -> preferences.copy(crossfadeDurationMs = it.roundToInt() * 1_000L) }
            }
        }
        SettingsToggle(stringResource(Res.string.settings_gapless_playback), AppIcon.MUSIC, stringResource(Res.string.settings_gapless_playback_description), settings.gaplessPlayback) {
            enabled -> controller.updatePreferences { it.copy(gaplessPlayback = enabled) }
        }
        if (!bitPerfect) {
            SettingsToggle(stringResource(Res.string.settings_fade_play_pause), AppIcon.FADE, stringResource(Res.string.settings_fade_play_pause_description),
                settings.fadePlayPause) { enabled -> controller.updatePreferences { it.copy(fadePlayPause = enabled) } }
            SettingsToggle(stringResource(Res.string.settings_skip_silence), AppIcon.SKIP_SILENCE, stringResource(Res.string.settings_skip_silence_description),
                settings.skipSilence) { enabled -> controller.updatePreferences { it.copy(skipSilence = enabled) } }
            SettingChoice(Res.string.settings_replay_gain, settings.replayGain.mode, listOf(ReplayGainMode.OFF to stringResource(Res.string.off),
                ReplayGainMode.TRACK to stringResource(Res.string.settings_replay_gain_track),
                ReplayGainMode.ALBUM to stringResource(Res.string.settings_replay_gain_album))) { mode ->
                controller.updatePreferences { it.copy(replayGain = it.replayGain.copy(mode = mode)) }
            }
            if (settings.replayGain.mode != ReplayGainMode.OFF) {
                SettingsSlider(stringResource(Res.string.settings_replay_gain_preamp), AppIcon.VOLUME, settings.replayGain.preampDb.toFloat(), -15f..15f, 29,
                    { value -> "${value.roundToInt()} dB" }) { value ->
                    controller.updatePreferences { it.copy(replayGain = it.replayGain.copy(preampDb = value.roundToInt().toDouble())) }
                }
            }
        }
        SettingChoice(Res.string.settings_resume_long_songs, settings.resumeLongSongsMinutes, me.d3sox.nevumi.settings.RESUME_LONG_SONG_MINUTES.map { minutes ->
            minutes to if (minutes == 0) stringResource(Res.string.off) else stringResource(Res.string.settings_resume_long_songs_minutes, minutes)
        }) { minutes -> controller.updatePreferences { it.copy(resumeLongSongsMinutes = minutes) } }
        SettingsToggle(stringResource(Res.string.settings_smart_shuffle), AppIcon.SHUFFLE, stringResource(Res.string.settings_smart_shuffle_description), settings.smartShuffle) {
            enabled -> controller.updatePreferences { it.copy(smartShuffle = enabled) }
        }
        SettingsToggle(stringResource(Res.string.settings_show_previous_tracks), AppIcon.HISTORY, stringResource(Res.string.settings_show_previous_tracks_description), settings.showPreviousQueueTracks) {
            enabled -> controller.updatePreferences { it.copy(showPreviousQueueTracks = enabled) }
        }
        SettingsToggle(stringResource(Res.string.settings_confirm_queue_jumps), AppIcon.CONFIRM, stringResource(Res.string.settings_confirm_queue_jumps_description), settings.confirmQueueJumps) {
            enabled -> controller.updatePreferences { it.copy(confirmQueueJumps = enabled) }
        }
        SettingsToggle(stringResource(Res.string.settings_confirm_up_next_interruption), AppIcon.CONFIRM, stringResource(Res.string.settings_confirm_up_next_interruption_description), settings.confirmNextUpInterruption) {
            enabled -> controller.updatePreferences { it.copy(confirmNextUpInterruption = enabled) }
        }
        if (deviceAudioSettings) {
            SettingsToggle(stringResource(Res.string.settings_resume_on_headphones), AppIcon.HEADPHONES,
                stringResource(Res.string.settings_resume_on_headphones_description), settings.resumeOnHeadphones) { enabled ->
                controller.updatePreferences { it.copy(resumeOnHeadphones = enabled) }
            }
            SettingsToggle(stringResource(Res.string.settings_pause_at_zero_volume), AppIcon.MUTE,
                stringResource(Res.string.settings_pause_at_zero_volume_description), settings.pauseAtZeroVolume) { enabled ->
                controller.updatePreferences { it.copy(pauseAtZeroVolume = enabled) }
            }
        }
        if (desktopWindowSettings) {
            SettingsToggle(stringResource(Res.string.settings_keep_playing), AppIcon.HEADPHONES, stringResource(Res.string.settings_keep_playing_description),
                settings.keepPlayingInBackground) { enabled -> controller.updatePreferences { it.copy(keepPlayingInBackground = enabled) } }
            SettingsToggle(stringResource(Res.string.settings_tray_icon), AppIcon.DESKTOP, stringResource(Res.string.settings_tray_icon_description),
                settings.trayIcon) { enabled -> controller.updatePreferences { it.copy(trayIcon = enabled) } }
        }
        if (settings.showPreviousQueueTracks) {
            SettingsSlider(stringResource(Res.string.settings_previous_track_limit), AppIcon.REPEAT_COUNT, settings.previousQueueTrackLimit.toFloat(), 1f..100f, 98,
                format = { it.roundToInt().toString() }) { value ->
                controller.updatePreferences { it.copy(previousQueueTrackLimit = value.roundToInt()) }
            }
        }
    }
}

@Composable
internal fun DownloadCacheSettings(settings: MusicSettings, controller: MusicController, downloads: () -> Unit) {
    SettingsGroup {
        val sourceNames = mapOf(SourceKind.LOCAL to stringResource(Res.string.settings_source_local), SourceKind.DOWNLOAD to stringResource(Res.string.downloads),
            SourceKind.SERVER to stringResource(Res.string.server))
        val sourceOrders = SourceKind.prioritized.flatMap { first ->
            SourceKind.prioritized.filter { it != first }.map { second ->
                listOf(first, second, SourceKind.prioritized.first { it != first && it != second })
            }
        }
        SettingChoice(Res.string.source_priority, settings.sourcePriority, sourceOrders.map { order -> order to order.joinToString(" → ") { source ->
            sourceNames.getValue(source)
        } }) { order -> controller.updatePreferences { it.copy(sourcePriority = order) } }
        SettingChoice(Res.string.playback_cache, settings.cacheBytes, listOf(0L to stringResource(Res.string.off), 268_435_456L to "256 MiB",
            1_073_741_824L to "1 GiB", 2_147_483_648L to "2 GiB", 5_368_709_120L to "5 GiB")) { bytes ->
            controller.updatePreferences { it.copy(cacheBytes = bytes) }
        }
        val streamQualities = me.d3sox.nevumi.settings.STREAM_BIT_RATES.map { rate ->
            rate to if (rate == 0) stringResource(Res.string.settings_stream_quality_original) else stringResource(Res.string.settings_stream_quality_bit_rate, rate)
        }
        SettingChoice(Res.string.settings_stream_quality, settings.streamBitRate, streamQualities) { rate ->
            controller.updatePreferences { it.copy(streamBitRate = rate) }
        }
        SettingChoice(Res.string.settings_stream_quality_metered, settings.meteredStreamBitRate, streamQualities) { rate ->
            controller.updatePreferences { it.copy(meteredStreamBitRate = rate) }
        }
        SettingChoice(Res.string.download_network, settings.downloadOnMetered,
            listOf(false to stringResource(Res.string.settings_unmetered_only), true to stringResource(Res.string.settings_any_network))) { allowed ->
            controller.updatePreferences { it.copy(downloadOnMetered = allowed) }
        }
        SettingsLink(stringResource(Res.string.settings_manage_downloads), AppIcon.DOWNLOAD, stringResource(Res.string.settings_manage_downloads_description), downloads)
    }
}

@Composable
internal fun ListeningSettings(state: AppState, controller: MusicController, onClearHistory: () -> Unit, open: (String) -> Unit) {
    val settings = state.preferences
    SettingsGroup {
        SettingChoice(Res.string.record_listening_history, settings.recordListeningHistory,
            listOf(true to stringResource(Res.string.on), false to stringResource(Res.string.off))) { enabled ->
            controller.updatePreferences { it.copy(recordListeningHistory = enabled) }
        }
    }
    ActionButton(stringResource(Res.string.settings_clear_listening_history), AppIcon.REMOVE, style = ActionStyle.DESTRUCTIVE) { onClearHistory() }
    if (controller.scrobblingAvailable) ScrobblingSettingsContent(state, controller) {
        open(when (it) {
            ScrobblingService.LISTENBRAINZ -> "Connect ListenBrainz"
            ScrobblingService.LASTFM -> "Connect Last.fm"
            ScrobblingService.NAVIDROME -> "Connect Music server"
        })
    }
}

@Composable
internal fun FilesRecoverySettings(state: AppState, controller: MusicController, fileRecovery: () -> Unit, serverFiles: () -> Unit) {
    val settings = state.preferences
    SettingsGroup {
        if (state.fileEdits.any { it.needsRecovery || (!it.applied && !it.undone && !it.writing) })
        SettingsLink(stringResource(Res.string.settings_review_interrupted_edit), AppIcon.UNDO, stringResource(Res.string.settings_review_interrupted_edit_description), fileRecovery)
        if (controller.fileEditingAvailable) {
            SettingChoice(Res.string.keep_undo_backups, settings.undoRetentionDays, listOf(7, 30, 90).map { it to pluralStringResource(Res.plurals.settings_days, it, it) }) { days ->
                controller.updatePreferences { it.copy(undoRetentionDays = days) }
            }
            SettingChoice(Res.string.undo_backup_storage, settings.undoBackupBytes, listOf(268_435_456L to "256 MiB",
                1_073_741_824L to "1 GiB", 5_368_709_120L to "5 GiB")) { bytes ->
                controller.updatePreferences { it.copy(undoBackupBytes = bytes) }
            }
        }
        if (controller.serverFilesAvailable) SettingsLink(stringResource(Res.string.server_files_sftp), AppIcon.SERVER_FILES, stringResource(Res.string.settings_server_files_description), serverFiles)
    }
    if (controller.fileEditingAvailable)
    Text(stringResource(Res.string.settings_undo_backups_note),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun LocalMusicSettings(state: AppState, controller: MusicController, onAddMusic: (() -> Unit)?, pickingFolder: Boolean, folderError: String?,
    pickFolder: (include: Boolean) -> Unit, onDismissFolderError: () -> Unit) {
    val settings = state.preferences
    Text(stringResource(Res.string.settings_local_music_description),
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Button(enabled = !state.loading && state.localScan == null,
        onClick = { if (onAddMusic != null) onAddMusic() else controller.rescanLocalMusic() }) {
        Icon(AppIcon.SEARCH.vector, null); Spacer(Modifier.width(8.dp)); Text(stringResource(Res.string.settings_scan_music))
    }
    state.localScan?.let { scan ->
        LinearProgressIndicator(progress = { if (scan.total == 0) 0f else scan.processed.toFloat() / scan.total }, Modifier.fillMaxWidth())
        Text(stringResource(Res.string.settings_scanning_music, scan.processed, scan.total), style = MaterialTheme.typography.bodySmall)
    } ?: state.lastLocalScanCount?.let { count ->
        Text(stringResource(Res.string.settings_scan_complete, countLabel(count, Res.plurals.songs)), style = MaterialTheme.typography.bodySmall)
    }
    SettingChoice(Res.string.settings_minimum_song_length, settings.minimumSongSeconds,
        listOf(0 to stringResource(Res.string.off)) + listOf(10, 20, 30, 60).map { seconds ->
            seconds to stringResource(Res.string.settings_shorter_than, pluralStringResource(Res.plurals.settings_seconds, seconds, seconds))
        }) { seconds -> controller.updatePreferences { it.copy(minimumSongSeconds = seconds) } }
    Text(stringResource(Res.string.settings_folder_rules_note),
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    FolderRuleList(stringResource(Res.string.settings_include_folders), settings.includeFolders, stringResource(Res.string.settings_add_included_folder),
        Res.string.settings_remove_included_folder, pickingFolder, stringResource(Res.string.settings_include_folders_empty), { pickFolder(true) }) { folder ->
        controller.updateLocalFolders(settings.includeFolders - folder, settings.excludeFolders)
    }
    HorizontalDivider()
    FolderRuleList(stringResource(Res.string.settings_exclude_folders), settings.excludeFolders, stringResource(Res.string.settings_add_excluded_folder),
        Res.string.settings_remove_excluded_folder, pickingFolder, stringResource(Res.string.settings_exclude_folders_empty), { pickFolder(false) }) { folder ->
        controller.updateLocalFolders(settings.includeFolders, settings.excludeFolders - folder)
    }
    if (pickingFolder) LinearProgressIndicator(Modifier.fillMaxWidth())
    folderError?.let { error ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(error, Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
            AppIconButton(AppIcon.CLOSE, stringResource(Res.string.settings_dismiss_folder_error)) { onDismissFolderError() }
        }
    }
}

@Composable
internal fun SettingsOverview(controller: MusicController, server: () -> Unit, tunnel: () -> Unit, soundCloud: () -> Unit, pairedDevices: () -> Unit,
    savedQueues: () -> Unit, onAbout: () -> Unit, open: (String) -> Unit) {
    SettingsGroup {
        SettingsLink(stringResource(Res.string.settings_appearance), AppIcon.THEME, stringResource(Res.string.settings_appearance_description)) { open("Appearance") }
        SettingsLink(stringResource(Res.string.settings_local_music), AppIcon.FOLDER, stringResource(Res.string.settings_local_music_summary)) { open("Local music") }
        SettingsLink(stringResource(Res.string.settings_library_gestures), AppIcon.GESTURES, stringResource(Res.string.settings_library_gestures_description)) { open("Library & gestures") }
        SettingsLink(stringResource(Res.string.playback), AppIcon.PLAY, stringResource(Res.string.settings_playback_description)) { open("Playback") }
    }
    SettingsGroup {
        SettingsLink(stringResource(Res.string.settings_downloads_cache), AppIcon.DOWNLOAD, stringResource(Res.string.settings_downloads_cache_description)) { open("Downloads & cache") }
        SettingsLink(stringResource(Res.string.music_server), AppIcon.SERVER, stringResource(Res.string.settings_music_server_description), server)
        if (controller.tunnel != null) SettingsLink(stringResource(Res.string.tunnel), AppIcon.TAILSCALE, stringResource(Res.string.settings_tunnel_description), tunnel)
        if (controller.soundCloudAvailable) SettingsLink(stringResource(Res.string.settings_soundcloud), AppIcon.CLOUD, stringResource(Res.string.settings_soundcloud_description), soundCloud)
        if (controller.youTubeAvailable) SettingsLink(stringResource(Res.string.youtube), AppIcon.YOUTUBE, stringResource(Res.string.settings_youtube_description)) { open("YouTube") }
        SettingsLink(stringResource(Res.string.settings_listening_scrobbling), AppIcon.HISTORY, stringResource(Res.string.settings_listening_scrobbling_description)) { open("Listening & scrobbling") }
    }
    SettingsGroup {
        if (controller.pairedDevices != null) SettingsLink(stringResource(Res.string.paired_devices), AppIcon.DEVICES, stringResource(Res.string.settings_paired_devices_description), pairedDevices)
        if (controller.fileEditingAvailable || controller.serverFilesAvailable) SettingsLink(stringResource(Res.string.settings_files_recovery), AppIcon.UNDO, stringResource(Res.string.settings_files_recovery_description)) { open("Files & recovery") }
        SettingsLink(stringResource(Res.string.saved_queues), AppIcon.QUEUE, stringResource(Res.string.settings_saved_queues_description), savedQueues)
        if (controller.backupController.backupAvailable) SettingsLink(stringResource(Res.string.settings_backup_restore), AppIcon.BACKUP_FILES,
            stringResource(Res.string.settings_backup_restore_description)) { open("Backup & restore") }
        SettingsLink(stringResource(Res.string.about_nevumi), AppIcon.INFO, stringResource(Res.string.settings_about_nevumi_description)) { onAbout() }
    }
}

@Composable
private fun FolderRuleList(title: String, folders: List<String>, addDescription: String, removeDescription: StringResource, busy: Boolean,
    emptyMessage: String, add: () -> Unit, remove: (String) -> Unit) {
    Text(title, style = MaterialTheme.typography.titleMedium)
    if (folders.isEmpty()) Text(emptyMessage, style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    folders.forEach { folder ->
        ListItem(headlineContent = { Text(folder.trimEnd('/').substringAfterLast('/')) },
            supportingContent = { Text(folder) }, leadingContent = { Icon(AppIcon.FOLDER.vector, null) },
            trailingContent = { AppIconButton(AppIcon.REMOVE, stringResource(removeDescription, folder), enabled = !busy) { remove(folder) } })
    }
    TextButton(onClick = add, enabled = !busy, modifier = Modifier.semantics { contentDescription = addDescription }) {
        Icon(AppIcon.PLUS.vector, null)
        Spacer(Modifier.width(8.dp))
        Text(stringResource(Res.string.settings_add_folder))
    }
}
