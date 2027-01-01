package me.d3sox.nevumi.settings

import kotlinx.serialization.Serializable

/** How Now Playing arranges the cover, the song's details and the controls. */
@Serializable
enum class PlayerLayout { STANDARD, CENTERED, TITLE_ON_TOP, FULL_COVER, DISC, LYRICS }

/** A button under the playback controls of Now Playing. Those with an [action] do the same as it does in the song's menu. */
@Serializable
enum class PlayerButton(val action: TrackAction? = null) {
    OUTPUT, VISUALIZER, AUDIO_EFFECTS, PLAYBACK_SETTINGS, LYRICS, QUEUE, SLEEP_TIMER, SONG_RADIO,
    RATE(TrackAction.RATE), DOWNLOAD(TrackAction.DOWNLOAD), GO_ARTIST(TrackAction.GO_ARTIST), GO_ALBUM(TrackAction.GO_ALBUM),
    GO_PLAYLIST(TrackAction.GO_PLAYLIST), SHOW_SOURCES(TrackAction.SHOW_SOURCES)
}

/** As many buttons as fit next to each other on a phone. */
const val MAX_PLAYER_BUTTONS = 6
val DEFAULT_PLAYER_BUTTONS = listOf(PlayerButton.OUTPUT, PlayerButton.VISUALIZER, PlayerButton.AUDIO_EFFECTS,
    PlayerButton.PLAYBACK_SETTINGS, PlayerButton.LYRICS, PlayerButton.QUEUE)
