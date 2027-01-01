package me.d3sox.nevumi.ui

import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.resources.*
import me.d3sox.nevumi.settings.PlayerButton
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

internal fun PlayerButton.label(availableOffline: Boolean = false): StringResource = when (this) {
    PlayerButton.OUTPUT -> Res.string.audio_output
    PlayerButton.VISUALIZER -> Res.string.sources_milkdrop_visualizer
    PlayerButton.AUDIO_EFFECTS -> Res.string.audio_effects
    PlayerButton.PLAYBACK_SETTINGS -> Res.string.player_playback_settings
    PlayerButton.LYRICS -> Res.string.lyrics_title
    PlayerButton.QUEUE -> Res.string.queue
    PlayerButton.SLEEP_TIMER -> Res.string.player_sleep_timer
    PlayerButton.SONG_RADIO -> Res.string.discovery_go_to_radio
    else -> requireNotNull(action).labelResource(availableOffline = availableOffline)
}

internal fun PlayerButton.icon(rating: Int = 0, availableOffline: Boolean = false): AppIcon = when (this) {
    PlayerButton.OUTPUT -> AppIcon.DEVICES
    PlayerButton.VISUALIZER -> AppIcon.VISUALIZER
    PlayerButton.AUDIO_EFFECTS -> AppIcon.EQUALIZER
    PlayerButton.PLAYBACK_SETTINGS -> AppIcon.SETTINGS
    PlayerButton.LYRICS -> AppIcon.LYRICS
    PlayerButton.QUEUE -> AppIcon.QUEUE
    PlayerButton.SLEEP_TIMER -> AppIcon.SLEEP_TIMER
    PlayerButton.SONG_RADIO -> AppIcon.RADIO
    // The song menu's icon is the one of the queue, which has its own button here.
    PlayerButton.GO_PLAYLIST -> AppIcon.PLAYLIST_MEMBER
    else -> requireNotNull(action).icon(rating = rating, availableOffline = availableOffline)
}

/** One of the chosen [button]s in Now Playing. It stays in its place, disabled, while it can do nothing for the playing [track]. */
@Composable
internal fun PlayerButtonView(button: PlayerButton, state: AppState, track: Track, enabled: Boolean, onClick: () -> Unit) {
    val offline = track.sources.any { it.kind == SourceKind.LOCAL && it.available }
    val status = when {
        button == PlayerButton.SLEEP_TIMER && (state.sleepTimerEndsAt != null || state.sleepAfterSong) -> stringResource(Res.string.on)
        button == PlayerButton.RATE && track.rating > 0 -> stringResource(Res.string.player_rating_out_of_five, track.rating)
        else -> null
    }
    IconButton(onClick, if (status == null) Modifier else Modifier.semantics { stateDescription = status }, enabled) {
        Icon(button.icon(track.rating, offline).vector, stringResource(button.label(offline)),
            tint = if (status != null && enabled) MaterialTheme.colorScheme.primary else LocalContentColor.current)
    }
}
