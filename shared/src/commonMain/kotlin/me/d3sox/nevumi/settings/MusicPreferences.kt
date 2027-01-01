package me.d3sox.nevumi.settings

import me.d3sox.nevumi.storage.MusicStore
import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.library.LibrarySort
import me.d3sox.nevumi.library.LibraryQuery
import me.d3sox.nevumi.library.LibraryTab
import me.d3sox.nevumi.sftp.isUploadFolder
import kotlinx.serialization.Serializable
import me.d3sox.nevumi.playback.AudioEffects
import me.d3sox.nevumi.playback.ReplayGain
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.StringResource

@Serializable
enum class ThemeMode { SYSTEM, LIGHT, DARK }

@Serializable
enum class ColorMode { SYSTEM, ARTWORK, CUSTOM }

@Serializable
enum class CollectionView { LIST, GRID }

@Serializable
enum class CollectionSort { NAME, ARTIST, YEAR, SONG_COUNT, RECENT, CUSTOM }

@Serializable
data class CollectionLayout(val view: CollectionView = CollectionView.GRID, val columns: Int? = null,
    val sort: CollectionSort = CollectionSort.NAME, val descending: Boolean = false, val order: List<String> = emptyList())

/** How the playlist picker orders playlists; [LIBRARY] follows the Playlists tab's order. */
@Serializable
enum class PlaylistPickerSort { UPDATED, ADDED, NAME, PLAYED, LIBRARY }

@Serializable
data class LibraryPosition(val index: Int = 0, val offset: Int = 0)

@Serializable
private data class StoredLibraryPosition(val key: String, val position: LibraryPosition)

@Serializable
enum class HomeSectionId(val label: StringResource) {
    MIXES(Res.string.home_section_mixes), RECENT(Res.string.home_section_recent), TOP(Res.string.home_section_top),
    RECENT_ALBUMS(Res.string.home_section_recent_albums), RECENT_ARTISTS(Res.string.home_section_recent_artists),
    TOP_ALBUMS(Res.string.home_section_top_albums), TOP_ARTISTS(Res.string.top_artists),
    REDISCOVER(Res.string.home_section_rediscover), PLAYLISTS(Res.string.home_section_playlists),
    SAVED_QUEUES(Res.string.saved_queues), ADDED(Res.string.recently_added),
    NEW_RELEASES(Res.string.releases_title), RADIO(Res.string.home_section_radio), PODCASTS(Res.string.podcasts_title),
    SOUNDCLOUD_FEED(Res.string.sources_soundcloud_feed)
}

@Serializable
enum class QueueRecoveryMode(val label: StringResource) {
    BEFORE_REPLACE(Res.string.queue_recovery_before_replace), ON_CHANGE(Res.string.queue_recovery_on_change), TIMER(Res.string.queue_recovery_timer)
}

/** Whether bit-perfect output is on and the engine can provide it. A backup from another device may turn it on where it can't. */
fun MusicSettings.bitPerfect(supported: Boolean) = bitPerfectOutput && supported

/** The playback values the engine gets: bit-perfect output plays files unchanged, while the settings keep the listener's choices. */
fun MusicSettings.forEngine(bitPerfectSupported: Boolean): MusicSettings = when {
    !bitPerfectOutput -> this
    !bitPerfectSupported -> copy(bitPerfectOutput = false)
    else -> copy(speed = 1.0, pitch = 1.0, audioEffects = AudioEffects(), crossfadeDurationMs = 0, replayGain = ReplayGain(),
        fadePlayPause = false, skipSilence = false, automix = false)
}

@Serializable
data class MusicSettings(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val amoledBlack: Boolean = false,
    val colors: ColorMode = ColorMode.SYSTEM,
    val customColor: Long = 0xFF6750A4,
    val marqueeSpeed: Double = 1.0,
    val bounceCover: Boolean = true,
    val playerLayout: PlayerLayout = PlayerLayout.STANDARD,
    /** The buttons under the playback controls of Now Playing, from left to right. */
    val playerButtons: List<PlayerButton> = DEFAULT_PLAYER_BUTTONS,
    val swipeRight: TrackAction = TrackAction.PLAY_NEXT,
    val swipeLeft: TrackAction = TrackAction.APPEND,
    val quickAction: TrackAction = TrackAction.ADD_TO_PLAYLIST,
    val showMoreButtons: Boolean = false,
    val sourcePriority: List<SourceKind> = listOf(SourceKind.LOCAL, SourceKind.DOWNLOAD, SourceKind.SERVER),
    val cacheBytes: Long = 2L * 1024 * 1024 * 1024,
    val downloadsPaused: Boolean = false,
    val downloadOnMetered: Boolean = false,
    /** The highest bitrate in kbit/s the server streams on an unmetered network; 0 streams the original file. Downloads always keep the original. */
    val streamBitRate: Int = 0,
    /** The same limit on a metered network, such as mobile data. */
    val meteredStreamBitRate: Int = 0,
    val speed: Double = 1.0,
    val pitch: Double = 1.0,
    val audioEffects: AudioEffects = AudioEffects(),
    val crossfadeDurationMs: Long = 0,
    /** While crossfade or Automix is on, skipping to or picking another song fades into it briefly. */
    val crossfadeOnSkip: Boolean = true,
    val gaplessPlayback: Boolean = true,
    /** Blends songs whose beats match into each other; other songs follow the crossfade and gapless settings. */
    val automix: Boolean = false,
    val replayGain: ReplayGain = ReplayGain(),
    /** Pausing fades the music out before it stops, and playing fades it in; see [me.d3sox.nevumi.playback.PLAY_PAUSE_FADE_MS]. */
    val fadePlayPause: Boolean = false,
    /** Shortens silent stretches, such as long gaps before a hidden track. */
    val skipSilence: Boolean = false,
    /** Songs at least this many minutes long, such as DJ mixes or audiobooks, continue where they were left; 0 turns it off. */
    val resumeLongSongsMinutes: Int = 0,
    /** Shares the queue with the music server, so other devices and Subsonic apps can continue it. Off until chosen, as it writes to the server. */
    val syncPlayQueue: Boolean = false,
    val milkDrop: me.d3sox.nevumi.visualizer.MilkDropSettings = me.d3sox.nevumi.visualizer.MilkDropSettings(),
    val showRemainingTime: Boolean = false,
    val showPreviousQueueTracks: Boolean = true,
    val confirmQueueJumps: Boolean = true,
    val confirmNextUpInterruption: Boolean = false,
    /** Shuffling favors favorites and higher ratings and holds back songs played in the last days; see [me.d3sox.nevumi.queue.smartShuffleWeight]. */
    val smartShuffle: Boolean = false,
    val queueRecoveryEnabled: Boolean = false,
    val queueRecoveryMode: QueueRecoveryMode = QueueRecoveryMode.BEFORE_REPLACE,
    val queueRecoveryIntervalMinutes: Int = 5,
    val precomputeWaveforms: Boolean = true,
    val showAudioInfo: Boolean = true,
    /** Finds the lyrics of each song as it plays and shows the current line in Now Playing. Otherwise, they load once opened. */
    val autoLoadLyrics: Boolean = true,
    /** Off by default because searching LRCLIB sends the song's artist, title, album and length to a third party. */
    val fetchLyricsOnline: Boolean = false,
    /** Also off by default, and asked together with LRCLIB, as NetEase Cloud Music's lyrics search is not a documented API. */
    val fetchLyricsFromNetEase: Boolean = false,
    /** Off by default because searching and streaming YouTube contacts it straight from this device. */
    val youTube: Boolean = false,
    /** Song radios also ask YouTube Music for songs. Off by default because that sends the song's title and artist to it. */
    val youTubeRadio: Boolean = false,
    /** New YouTube downloads wait until their tags are checked, since video titles rarely make good tags. */
    val youTubeReviewTags: Boolean = true,
    val notifyNewReleases: Boolean = false,
    /** Desktop: closing the window while music plays hides it instead of quitting. */
    val keepPlayingInBackground: Boolean = false,
    /** Desktop: a system tray icon with playback controls; closing the window then hides it to the tray. */
    val trayIcon: Boolean = false,
    /** Android: connecting headphones, a USB headset or Bluetooth audio resumes the paused song. */
    val resumeOnHeadphones: Boolean = false,
    /**
     * Android 14+: sends each file's samples unchanged to a USB DAC whose bit-perfect mixer takes the song's format, after a 20 ms
     * fade-in when playback starts or seeks; other songs play through Android's mixer. Speed, pitch, effects, crossfade, Automix, fades,
     * skipping silence and ReplayGain stay off.
     */
    val bitPerfectOutput: Boolean = false,
    /** Android: turning the media volume down to zero pauses, and turning it up again resumes what this paused. */
    val pauseAtZeroVolume: Boolean = false,
    val previousQueueTrackLimit: Int = 5,
    val recordListeningHistory: Boolean = true,
    val scrobblePercent: Int = 50,
    val scrobbleMaxSeconds: Int = 240,
    val songSort: LibrarySort = LibrarySort.TITLE,
    val songOrderReversed: Boolean = false,
    val sourceFilter: SourceKind? = null,
    val libraryFilter: LibraryQuery = LibraryQuery(),
    val libraryTabs: List<LibraryTab> = listOf(LibraryTab.HOME) + LibraryTab.entries.filter { it != LibraryTab.HOME && it != LibraryTab.ALBUM_ARTISTS && it != LibraryTab.SEARCH },
    val bottomNavigationTabs: Set<LibraryTab>? = null,
    val startupTab: LibraryTab? = null,
    val lastLibraryTab: LibraryTab = LibraryTab.SONGS,
    val homeSections: List<HomeSectionId> = HomeSectionId.entries,
    val disabledHomeSections: Set<HomeSectionId> = emptySet(),
    /** The latest year whose review the user took off Home. */
    val hiddenRecapYear: Int = 0,
    /** The user declined to add their Last.fm or ListenBrainz plays from Statistics; the scrobbling settings still offer it. */
    val hideLastFmHistoryOffer: Boolean = false,
    val rememberScrollPositions: Boolean = true,
    /** Only read to move the positions 0.17.0 saved here into their own records; see [MusicPreferences.libraryPositions]. */
    val libraryPositions: Map<String, LibraryPosition> = emptyMap(),
    val collectionLayouts: Map<LibraryTab, CollectionLayout> = emptyMap(),
    val playlistPickerSort: PlaylistPickerSort = PlaylistPickerSort.UPDATED,
    val includeFolders: List<String> = emptyList(),
    val excludeFolders: List<String> = emptyList(),
    /** Local songs shorter than this, such as ringtones and voice notes, stay out of the library; 0 keeps every song. */
    val minimumSongSeconds: Int = 0,
    /** See [me.d3sox.nevumi.library.ArtistSplitting]. */
    val artistSeparators: List<String> = me.d3sox.nevumi.library.DEFAULT_ARTIST_SEPARATORS,
    val artistSeparatorExceptions: List<String> = emptyList(),
    val featuredArtistsFromTitle: Boolean = true,
    /** The folder in the server's music directory that uploads go to, so their artists don't mix with folders already there; empty for the directory itself. */
    val uploadFolder: String = "Uploads",
    val undoRetentionDays: Int = 30,
    val undoBackupBytes: Long = 1_073_741_824L,
) {
    fun collectionLayout(tab: LibraryTab): CollectionLayout = collectionLayouts[tab] ?: CollectionLayout(view = when (tab) {
        LibraryTab.ARTISTS, LibraryTab.ALBUM_ARTISTS, LibraryTab.GENRES, LibraryTab.FOLDERS -> CollectionView.LIST
        else -> CollectionView.GRID
    })
}

/** Song lengths in minutes from which Settings offers to continue songs where they were left; 0 is off. */
val RESUME_LONG_SONG_MINUTES = listOf(0, 10, 20, 30, 60)

/** Streaming bitrate limits in kbit/s that Settings offers; 0 is the original file. */
val STREAM_BIT_RATES = listOf(0, 320, 256, 192, 128, 96)

class MusicPreferences(private val store: MusicStore) {
    // Settings saved by an older version lack the Home sections added since; they keep their order and gain the new ones.
    suspend fun load(): MusicSettings = (store.read("settings:music") ?: MusicSettings()).let { settings ->
        settings.copy(homeSections = settings.homeSections.distinct() + HomeSectionId.entries.filterNot { it in settings.homeSections })
    }
    /**
     * Scroll positions are saved on every scroll stop. They live in their own records because each settings write wakes the
     * download and scrobbling workers; positions an older version kept in the settings move here on first read.
     */
    suspend fun libraryPositions(): Map<String, LibraryPosition> = store.transaction {
        val settings = store.read<MusicSettings>("settings:music")
        if (settings != null && settings.libraryPositions.isNotEmpty()) {
            for ((key, position) in settings.libraryPositions) rememberLibraryPosition(key, position)
            store.put("settings:music", "settings", settings.copy(libraryPositions = emptyMap()))
        }
        store.list<StoredLibraryPosition>("library-positions").associate { it.key to it.position }
    }
    suspend fun rememberLibraryPosition(key: String, position: LibraryPosition) =
        store.put("library-position:$key", "library-positions", StoredLibraryPosition(key, position))
    suspend fun forgetLibraryPositions() = store.database.records().deleteKind("library-positions")

    suspend fun update(change: (MusicSettings) -> MusicSettings): MusicSettings = store.transaction {
        val settings = change(load())
        require(settings.customColor in 0xFF000000..0xFFFFFFFF) { "Choose an opaque RGB color" }
        require(settings.cacheBytes >= 0) { "Cache size cannot be negative" }
        require(settings.streamBitRate in STREAM_BIT_RATES && settings.meteredStreamBitRate in STREAM_BIT_RATES) { "Choose a listed streaming quality" }
        require(settings.libraryTabs.isNotEmpty() && settings.libraryTabs.distinct().size == settings.libraryTabs.size) {
            "Choose at least one library tab and include each tab once"
        }
        require(settings.playerButtons.size <= MAX_PLAYER_BUTTONS && settings.playerButtons.distinct().size == settings.playerButtons.size) {
            "Choose up to $MAX_PLAYER_BUTTONS player buttons and include each once"
        }
        require(settings.collectionLayouts.values.all { it.columns == null || it.columns in 2..6 }) { "Choose automatic or between 2 and 6 columns" }
        require(settings.homeSections.size == HomeSectionId.entries.size && settings.homeSections.toSet() == HomeSectionId.entries.toSet()) {
            "Include each Home section once"
        }
        require(settings.minimumSongSeconds in 0..600) { "Choose a minimum song length between 0 and 600 seconds" }
        require(isUploadFolder(settings.uploadFolder)) { "Choose an upload folder inside your server music directory" }
        require(settings.undoRetentionDays in 1..3650 && settings.undoBackupBytes >= 0) { "Choose a valid undo retention period and size" }
        require(settings.speed in 0.5..2.0) { "Playback speed must be between 0.5 and 2" }
        require(settings.pitch in 0.5..2.0) { "Playback pitch must be between 0.5 and 2" }
        require(settings.marqueeSpeed in 0.5..3.0) { "Title scroll speed must be between 0.5 and 3" }
        settings.audioEffects.validate()
        settings.replayGain.validate()
        require(settings.crossfadeDurationMs in 0..12_000) { "Crossfade must be between 0 and 12 seconds" }
        require(settings.resumeLongSongsMinutes in RESUME_LONG_SONG_MINUTES) { "Choose a listed song length" }
        require(settings.previousQueueTrackLimit in 1..100) { "Choose between 1 and 100 previous tracks" }
        require(settings.queueRecoveryIntervalMinutes in 1..60) { "Choose a recovery interval between 1 and 60 minutes" }
        require(settings.scrobblePercent in 1..100) { "Choose a scrobbling percentage between 1 and 100" }
        require(settings.scrobbleMaxSeconds in 0..600) { "Choose a scrobbling time limit between 0 and 600 seconds" }
        require(settings.sourcePriority.size == SourceKind.prioritized.size && settings.sourcePriority.toSet() == SourceKind.prioritized.toSet()) {
            "Choose each audio source once"
        }
        store.put("settings:music", "settings", settings)
        settings
    }
}
