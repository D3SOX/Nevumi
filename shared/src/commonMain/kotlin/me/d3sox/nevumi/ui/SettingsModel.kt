package me.d3sox.nevumi.ui

import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.StringResource

/** A page reachable from Settings. Back from a page returns to its [parent], or to the Settings overview when it has none. */
internal enum class SettingsPage(val title: StringResource, val parent: SettingsPage? = null) {
    APPEARANCE(Res.string.settings_appearance),
    CUSTOMIZE_PLAYER(Res.string.now_playing, APPEARANCE),
    LOCAL_MUSIC(Res.string.settings_local_music),
    LIBRARY(Res.string.settings_library_gestures),
    CUSTOMIZE_HOME(Res.string.customize_home, LIBRARY),
    LIBRARY_TABS(Res.string.library_tabs, LIBRARY),
    PLAYBACK(Res.string.playback),
    SONG_ANALYSIS(Res.string.settings_song_analysis, PLAYBACK),
    AUDIO_EFFECTS(Res.string.audio_effects, PLAYBACK),
    DOWNLOADS(Res.string.settings_downloads_cache),
    TRANSFERS(Res.string.settings_transfers),
    MUSIC_SERVER(Res.string.music_server),
    TUNNEL(Res.string.tunnel),
    SOUNDCLOUD(Res.string.soundcloud),
    YOUTUBE(Res.string.youtube),
    LISTENING(Res.string.settings_listening_scrobbling),
    CONNECT_LISTENBRAINZ(Res.string.connect_listenbrainz, LISTENING),
    CONNECT_LAST_FM(Res.string.connect_last_fm, LISTENING),
    PAIRED_DEVICES(Res.string.paired_devices),
    FILES(Res.string.settings_files_recovery),
    FILE_RECOVERY(Res.string.sources_file_recovery, FILES),
    SERVER_FILES(Res.string.server_files_sftp, FILES),
    SAVED_QUEUES(Res.string.saved_queues),
    BACKUP(Res.string.settings_backup_restore),
    ABOUT(Res.string.about_nevumi);

    val depth: Int get() = 1 + (parent?.depth ?: 0)

    /** The overview entry this page belongs to. */
    val root: SettingsPage get() = parent?.root ?: this
}

/**
 * A setting as Settings shows it and as Settings search finds it. Each row on a Settings page is built from one, so a row
 * cannot be missing from search. [opens] is the page the setting leads to instead of a control on [page]. [available]
 * matches when [page] shows the row.
 */
internal class SettingDef(val title: StringResource, val page: SettingsPage, val icon: AppIcon, val keywords: StringResource? = null,
    val opens: SettingsPage? = null, val available: (MusicController) -> Boolean = { true })

internal object SettingDefs {
    val theme = SettingDef(Res.string.theme, SettingsPage.APPEARANCE, AppIcon.THEME, Res.string.settings_keywords_theme)
    val amoledBlack = SettingDef(Res.string.settings_amoled_black, SettingsPage.APPEARANCE, AppIcon.DARK_THEME, Res.string.settings_keywords_amoled_black)
    val colors = SettingDef(Res.string.colors, SettingsPage.APPEARANCE, AppIcon.ARTWORK_COLORS, Res.string.settings_keywords_colors)
    val titleScrollSpeed = SettingDef(Res.string.settings_title_scroll_speed, SettingsPage.APPEARANCE, AppIcon.TEXT_SCROLL,
        Res.string.settings_keywords_title_scroll_speed)
    val customizePlayer = SettingDef(Res.string.now_playing, SettingsPage.APPEARANCE, AppIcon.LAYOUT,
        Res.string.settings_keywords_customize_now_playing, opens = SettingsPage.CUSTOMIZE_PLAYER)
    val showAudioInfo = SettingDef(Res.string.settings_show_audio_info, SettingsPage.CUSTOMIZE_PLAYER, AppIcon.INFO, Res.string.settings_keywords_show_audio_info)
    val bounceCover = SettingDef(Res.string.settings_bounce_cover, SettingsPage.CUSTOMIZE_PLAYER, AppIcon.ALBUM, Res.string.settings_keywords_bounce_cover)
    val visualizerBackground = SettingDef(Res.string.player_visualizer_background, SettingsPage.CUSTOMIZE_PLAYER, AppIcon.VISUALIZER,
        Res.string.settings_keywords_visualizer_background, available = { milkDropBackgroundSupported })
    val dimBackground = SettingDef(Res.string.player_dim_background, SettingsPage.CUSTOMIZE_PLAYER, AppIcon.DARK_THEME,
        Res.string.settings_keywords_visualizer_background, available = { milkDropBackgroundSupported && it.state.value.preferences.milkDrop.background })
    val blurBackground = SettingDef(Res.string.player_blur_background, SettingsPage.CUSTOMIZE_PLAYER, AppIcon.THEME,
        Res.string.settings_keywords_visualizer_background, available = { milkDropBackgroundSupported && it.state.value.preferences.milkDrop.background })

    val scanMusic = SettingDef(Res.string.settings_scan_music, SettingsPage.LOCAL_MUSIC, AppIcon.REFRESH, Res.string.settings_keywords_scan_music)
    val minimumSongLength = SettingDef(Res.string.settings_minimum_song_length, SettingsPage.LOCAL_MUSIC, AppIcon.RECENT,
        Res.string.settings_keywords_minimum_song_length)
    val includeFolders = SettingDef(Res.string.settings_include_folders, SettingsPage.LOCAL_MUSIC, AppIcon.FOLDER, Res.string.settings_keywords_include_folders)
    val excludeFolders = SettingDef(Res.string.settings_exclude_folders, SettingsPage.LOCAL_MUSIC, AppIcon.FILTER_OFF, Res.string.settings_keywords_exclude_folders)

    val onLaunch = SettingDef(Res.string.on_launch, SettingsPage.LIBRARY, AppIcon.STARTUP, Res.string.settings_keywords_on_launch)
    val rememberScrollPositions = SettingDef(Res.string.settings_remember_scroll_positions, SettingsPage.LIBRARY, AppIcon.LIBRARY,
        Res.string.settings_keywords_remember_scroll_positions)
    val splitArtists = SettingDef(Res.string.settings_split_artists, SettingsPage.LIBRARY, AppIcon.ALBUM_ARTIST, Res.string.settings_keywords_split_artists)
    val customizeHome = SettingDef(Res.string.customize_home, SettingsPage.LIBRARY, AppIcon.HOME, Res.string.settings_keywords_customize_home,
        opens = SettingsPage.CUSTOMIZE_HOME)
    val libraryTabs = SettingDef(Res.string.library_tabs, SettingsPage.LIBRARY, AppIcon.TABS, Res.string.settings_keywords_library_tabs,
        opens = SettingsPage.LIBRARY_TABS)
    val swipeRight = SettingDef(Res.string.swipe_right, SettingsPage.LIBRARY, AppIcon.SWIPE_RIGHT, Res.string.settings_keywords_swipe_right)
    val swipeLeft = SettingDef(Res.string.swipe_left, SettingsPage.LIBRARY, AppIcon.SWIPE_LEFT, Res.string.settings_keywords_swipe_left)
    val quickAction = SettingDef(Res.string.quick_action, SettingsPage.LIBRARY, AppIcon.QUICK_ACTION, Res.string.settings_keywords_quick_action)
    val showOptionsButtons = SettingDef(Res.string.show_options_buttons, SettingsPage.LIBRARY, AppIcon.MORE, Res.string.settings_keywords_show_options_buttons)

    val bitPerfect = SettingDef(Res.string.settings_bit_perfect, SettingsPage.PLAYBACK, AppIcon.USB, Res.string.settings_keywords_bit_perfect,
        available = { it.engine.supportsBitPerfectOutput })
    val speed = SettingDef(Res.string.settings_playback_speed, SettingsPage.PLAYBACK, AppIcon.SPEED, Res.string.settings_keywords_playback_speed)
    val pitch = SettingDef(Res.string.settings_playback_pitch, SettingsPage.PLAYBACK, AppIcon.PITCH, Res.string.settings_keywords_playback_pitch)
    val crossfade = SettingDef(Res.string.crossfade, SettingsPage.PLAYBACK, AppIcon.CROSSFADE, Res.string.settings_keywords_crossfade)
    val crossfadeOnSkip = SettingDef(Res.string.settings_crossfade_on_skip, SettingsPage.PLAYBACK, AppIcon.NEXT, Res.string.settings_keywords_crossfade_on_skip)
    val automix = SettingDef(Res.string.automix, SettingsPage.PLAYBACK, AppIcon.AUTOMIX, Res.string.settings_keywords_automix)
    val gapless = SettingDef(Res.string.settings_gapless_playback, SettingsPage.PLAYBACK, AppIcon.MUSIC, Res.string.settings_keywords_gapless_playback)
    val fadePlayPause = SettingDef(Res.string.settings_fade_play_pause, SettingsPage.PLAYBACK, AppIcon.FADE, Res.string.settings_keywords_fade_play_pause)
    val skipSilence = SettingDef(Res.string.settings_skip_silence, SettingsPage.PLAYBACK, AppIcon.SKIP_SILENCE, Res.string.settings_keywords_skip_silence)
    val replayGain = SettingDef(Res.string.settings_replay_gain, SettingsPage.PLAYBACK, AppIcon.VOLUME, Res.string.settings_keywords_replay_gain)
    val replayGainPreamp = SettingDef(Res.string.settings_replay_gain_preamp, SettingsPage.PLAYBACK, AppIcon.VOLUME,
        Res.string.settings_keywords_replay_gain_preamp)
    val audioEffects = SettingDef(Res.string.audio_effects, SettingsPage.PLAYBACK, AppIcon.EQUALIZER, Res.string.settings_keywords_audio_effects,
        opens = SettingsPage.AUDIO_EFFECTS)
    val songAnalysis = SettingDef(Res.string.settings_song_analysis, SettingsPage.PLAYBACK, AppIcon.WAVEFORM, Res.string.settings_keywords_song_analysis,
        opens = SettingsPage.SONG_ANALYSIS)
    val lyricsAuto = SettingDef(Res.string.lyrics_setting_auto, SettingsPage.PLAYBACK, AppIcon.LYRICS, Res.string.lyrics_keywords_auto)
    val lyricsOnline = SettingDef(Res.string.lyrics_setting_online, SettingsPage.PLAYBACK, AppIcon.NETWORK, Res.string.lyrics_keywords_online)
    val lyricsNetEase = SettingDef(Res.string.lyrics_setting_netease, SettingsPage.PLAYBACK, AppIcon.NETWORK, Res.string.lyrics_keywords_netease)
    val smartShuffle = SettingDef(Res.string.settings_smart_shuffle, SettingsPage.PLAYBACK, AppIcon.SHUFFLE, Res.string.settings_keywords_smart_shuffle)
    val resumeLongSongs = SettingDef(Res.string.settings_resume_long_songs, SettingsPage.PLAYBACK, AppIcon.BOOKMARK, Res.string.settings_keywords_resume_long_songs)
    val showPreviousTracks = SettingDef(Res.string.settings_show_previous_tracks, SettingsPage.PLAYBACK, AppIcon.HISTORY,
        Res.string.settings_keywords_show_previous_tracks)
    val previousTrackLimit = SettingDef(Res.string.settings_previous_track_limit, SettingsPage.PLAYBACK, AppIcon.REPEAT_COUNT,
        Res.string.settings_keywords_previous_track_limit)
    val confirmQueueJumps = SettingDef(Res.string.settings_confirm_queue_jumps, SettingsPage.PLAYBACK, AppIcon.CONFIRM,
        Res.string.settings_keywords_confirm_queue_jumps)
    val confirmUpNext = SettingDef(Res.string.settings_confirm_up_next_interruption, SettingsPage.PLAYBACK, AppIcon.CONFIRM,
        Res.string.settings_keywords_confirm_up_next_interruption)
    val resumeOnHeadphones = SettingDef(Res.string.settings_resume_on_headphones, SettingsPage.PLAYBACK, AppIcon.HEADPHONES,
        Res.string.settings_keywords_resume_on_headphones, available = { !desktopWindowSettings })
    val pauseAtZeroVolume = SettingDef(Res.string.settings_pause_at_zero_volume, SettingsPage.PLAYBACK, AppIcon.MUTE,
        Res.string.settings_keywords_pause_at_zero_volume, available = { !desktopWindowSettings })
    val keepPlaying = SettingDef(Res.string.settings_keep_playing, SettingsPage.PLAYBACK, AppIcon.HEADPHONES, Res.string.settings_keywords_keep_playing,
        available = { desktopWindowSettings })
    val trayIcon = SettingDef(Res.string.settings_tray_icon, SettingsPage.PLAYBACK, AppIcon.DESKTOP, Res.string.settings_keywords_tray_icon,
        available = { desktopWindowSettings })

    val prepareAutomatically = SettingDef(Res.string.settings_prepare_automatically, SettingsPage.SONG_ANALYSIS, AppIcon.EQUALIZER,
        Res.string.settings_keywords_prepare_automatically)
    val prepareAllSongs = SettingDef(Res.string.settings_prepare_all_songs, SettingsPage.SONG_ANALYSIS, AppIcon.PLAY,
        Res.string.settings_keywords_prepare_all_songs)

    val streamQuality = SettingDef(Res.string.settings_stream_quality, SettingsPage.DOWNLOADS, AppIcon.WIFI, Res.string.settings_keywords_stream_quality)
    val meteredStreamQuality = SettingDef(Res.string.settings_stream_quality_metered, SettingsPage.DOWNLOADS, AppIcon.MOBILE_DATA,
        Res.string.settings_keywords_stream_quality_metered)
    val playbackCache = SettingDef(Res.string.playback_cache, SettingsPage.DOWNLOADS, AppIcon.CACHE, Res.string.settings_keywords_playback_cache)
    val downloadOnMetered = SettingDef(Res.string.settings_download_on_metered, SettingsPage.DOWNLOADS, AppIcon.MOBILE_DATA,
        Res.string.settings_keywords_download_network)
    val sourcePriority = SettingDef(Res.string.source_priority, SettingsPage.DOWNLOADS, AppIcon.SOURCE_PRIORITY, Res.string.settings_keywords_source_priority)
    val transfers = SettingDef(Res.string.settings_transfers, SettingsPage.TRANSFERS, AppIcon.TRANSFERS, Res.string.settings_keywords_transfers)

    val musicServer = SettingDef(Res.string.music_server, SettingsPage.MUSIC_SERVER, AppIcon.SERVER, Res.string.settings_keywords_music_server)
    val syncPlayQueue = SettingDef(Res.string.sources_sync_play_queue, SettingsPage.MUSIC_SERVER, AppIcon.QUEUE, Res.string.settings_keywords_sync_play_queue)
    val tunnel = SettingDef(Res.string.tunnel, SettingsPage.TUNNEL, AppIcon.TAILSCALE, Res.string.settings_keywords_tunnel, available = { it.tunnel != null })
    val tunnelMusicServer = SettingDef(Res.string.music_server, SettingsPage.TUNNEL, AppIcon.SERVER, Res.string.settings_keywords_tunnel_music_server,
        available = { it.tunnel != null })
    val tunnelServerFiles = SettingDef(Res.string.server_files_sftp, SettingsPage.TUNNEL, AppIcon.SERVER_FILES, Res.string.settings_keywords_tunnel_server_files,
        available = { it.tunnel != null })
    val tunnelSoundCloud = SettingDef(Res.string.sources_soundcloud_downloads, SettingsPage.TUNNEL, AppIcon.CLOUD, Res.string.settings_keywords_tunnel_soundcloud,
        available = { it.tunnel != null })
    val soundCloud = SettingDef(Res.string.soundcloud, SettingsPage.SOUNDCLOUD, AppIcon.CLOUD, Res.string.settings_keywords_soundcloud)
    val soundCloudFormat = SettingDef(Res.string.sources_download_format, SettingsPage.SOUNDCLOUD, AppIcon.MUSIC, Res.string.settings_keywords_soundcloud_format)
    val soundCloudDestination = SettingDef(Res.string.sources_when_you_pick_a_song, SettingsPage.SOUNDCLOUD, AppIcon.DOWNLOAD,
        Res.string.settings_keywords_soundcloud_destination)
    // sc-gate-dl reports its browser modes once it is connected, and the choice only shows then.
    val soundCloudBrowser = SettingDef(Res.string.sources_gate_browser, SettingsPage.SOUNDCLOUD, AppIcon.BROWSER, Res.string.settings_keywords_soundcloud_browser,
        available = { it.state.value.soundCloud?.browserModes?.isNotEmpty() == true })
    val soundCloudReviewTags = SettingDef(Res.string.sources_check_tags_before_saving, SettingsPage.SOUNDCLOUD, AppIcon.TAGS,
        Res.string.settings_keywords_soundcloud_review_tags)
    val youTube = SettingDef(Res.string.settings_youtube_enable, SettingsPage.YOUTUBE, AppIcon.YOUTUBE, Res.string.settings_keywords_youtube)
    val youTubeReviewTags = SettingDef(Res.string.sources_check_tags_before_saving, SettingsPage.YOUTUBE, AppIcon.TAGS,
        Res.string.settings_keywords_youtube_review_tags)

    val recordListeningHistory = SettingDef(Res.string.record_listening_history, SettingsPage.LISTENING, AppIcon.HISTORY,
        Res.string.settings_keywords_record_listening_history)
    val scrobbleAfter = SettingDef(Res.string.sources_scrobble_after, SettingsPage.LISTENING, AppIcon.SCROBBLING, Res.string.settings_keywords_scrobble_after)
    val scrobbleOrAfter = SettingDef(Res.string.sources_scrobble_or_after, SettingsPage.LISTENING, AppIcon.RECENT, Res.string.settings_keywords_or_after)
    val listenBrainz = SettingDef(Res.string.connect_listenbrainz, SettingsPage.LISTENING, AppIcon.SCROBBLING, Res.string.settings_keywords_connect_listenbrainz,
        opens = SettingsPage.CONNECT_LISTENBRAINZ)
    val lastFm = SettingDef(Res.string.connect_last_fm, SettingsPage.LISTENING, AppIcon.SCROBBLING, Res.string.settings_keywords_connect_last_fm,
        opens = SettingsPage.CONNECT_LAST_FM)

    val listenBrainzHistory = SettingDef(Res.string.sources_listenbrainz_history, SettingsPage.LISTENING, AppIcon.HISTORY, Res.string.settings_keywords_listenbrainz_history,
        available = { controller -> controller.state.value.scrobbling.profiles.any { it.service == me.d3sox.nevumi.history.ScrobblingService.LISTENBRAINZ } })
    val lastFmHistory = SettingDef(Res.string.sources_lastfm_history, SettingsPage.LISTENING, AppIcon.HISTORY, Res.string.settings_keywords_lastfm_history,
        available = { controller -> controller.state.value.scrobbling.profiles.any { it.service == me.d3sox.nevumi.history.ScrobblingService.LASTFM } })
    val spotifyHistory = SettingDef(Res.string.sources_spotify_history, SettingsPage.LISTENING, AppIcon.HISTORY, Res.string.settings_keywords_spotify_history)

    val keepUndoBackups = SettingDef(Res.string.keep_undo_backups, SettingsPage.FILES, AppIcon.UNDO, Res.string.settings_keywords_keep_undo_backups)
    val undoBackupStorage = SettingDef(Res.string.undo_backup_storage, SettingsPage.FILES, AppIcon.STORAGE, Res.string.settings_keywords_undo_backup_storage)
    // Only offered while an edit waits for review, as the row is.
    val reviewInterruptedEdit = SettingDef(Res.string.settings_review_interrupted_edit, SettingsPage.FILES, AppIcon.UNDO,
        Res.string.settings_keywords_review_interrupted_edit, opens = SettingsPage.FILE_RECOVERY, available = { it.state.value.fileEdits.needsReview() })
    val serverFiles = SettingDef(Res.string.server_files_sftp, SettingsPage.FILES, AppIcon.SERVER_FILES, Res.string.settings_keywords_server_files,
        opens = SettingsPage.SERVER_FILES)
    val uploadFolder = SettingDef(Res.string.settings_upload_folder, SettingsPage.FILES, AppIcon.FOLDER, Res.string.settings_keywords_upload_folder)

    val pairedDevices = SettingDef(Res.string.paired_devices, SettingsPage.PAIRED_DEVICES, AppIcon.DEVICES, Res.string.settings_keywords_paired_devices,
        available = { it.pairedDevices != null })
    val savedQueues = SettingDef(Res.string.saved_queues, SettingsPage.SAVED_QUEUES, AppIcon.QUEUE, Res.string.settings_keywords_saved_queues)
    val exportBackup = SettingDef(Res.string.backup_export, SettingsPage.BACKUP, AppIcon.SAVE, Res.string.backup_export_description)
    val restoreBackup = SettingDef(Res.string.backup_restore, SettingsPage.BACKUP, AppIcon.BACKUP_FILES, Res.string.backup_restore_description)
    val clearFavorites = SettingDef(Res.string.settings_clear_favorites, SettingsPage.BACKUP, AppIcon.FAVORITE, Res.string.settings_keywords_clear_favorites)
    val clearRatings = SettingDef(Res.string.settings_clear_ratings, SettingsPage.BACKUP, AppIcon.RATING, Res.string.settings_keywords_clear_ratings)
    val clearListeningHistory = SettingDef(Res.string.settings_clear_listening_history, SettingsPage.BACKUP, AppIcon.HISTORY,
        Res.string.settings_keywords_clear_listening_history)
    val about = SettingDef(Res.string.about_nevumi, SettingsPage.ABOUT, AppIcon.INFO, Res.string.settings_keywords_about_nevumi)

    /** Every setting, in the order search lists them. */
    val all = listOf(theme, amoledBlack, colors, titleScrollSpeed, customizePlayer, showAudioInfo, bounceCover,
        visualizerBackground, dimBackground, blurBackground,
        scanMusic, minimumSongLength, includeFolders, excludeFolders,
        onLaunch, rememberScrollPositions, splitArtists, customizeHome, libraryTabs, swipeRight, swipeLeft, quickAction, showOptionsButtons,
        bitPerfect, speed, pitch, automix, crossfade, crossfadeOnSkip, gapless, fadePlayPause, skipSilence, replayGain, replayGainPreamp, audioEffects,
        songAnalysis, lyricsAuto, lyricsOnline, lyricsNetEase, smartShuffle, resumeLongSongs, showPreviousTracks, previousTrackLimit,
        confirmQueueJumps, confirmUpNext, resumeOnHeadphones, pauseAtZeroVolume, keepPlaying, trayIcon,
        prepareAutomatically, prepareAllSongs,
        streamQuality, meteredStreamQuality, playbackCache, downloadOnMetered, sourcePriority, transfers,
        musicServer, syncPlayQueue, tunnel, tunnelMusicServer, tunnelServerFiles, tunnelSoundCloud,
        soundCloud, soundCloudFormat, soundCloudDestination, soundCloudBrowser, soundCloudReviewTags, youTube, youTubeReviewTags,
        recordListeningHistory, spotifyHistory, scrobbleAfter, scrobbleOrAfter, listenBrainz, lastFm, listenBrainzHistory, lastFmHistory,
        reviewInterruptedEdit, keepUndoBackups, undoBackupStorage, serverFiles, uploadFolder, pairedDevices, savedQueues,
        exportBackup, restoreBackup, clearFavorites, clearRatings, clearListeningHistory, about)
}

/** How a [PreciseSlider]'s value is typed in: a plain number in the slider's unit, a percentage of 0 to 1, or seconds as m:ss. */
internal enum class SliderInput { Plain, Percent, Time }
