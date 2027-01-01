package me.d3sox.nevumi.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.library.isPodcastEpisode
import me.d3sox.nevumi.library.isRadio
import kotlin.math.abs
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun PlayingTrackDetails(state: AppState, controller: MusicController, current: Track,
    motion: PlayerMotion, visible: Boolean, swipe: PlayingArtworkSwipe, onTitle: () -> Unit,
    /** Opens the artist's page, or a chooser when the song credits several; null when no page exists. */
    onArtist: (() -> Unit)? = null,
    /** Centers the text between the two buttons. */
    centered: Boolean = false, modifier: Modifier = Modifier) {
    var managingPlaylist by remember { mutableStateOf<String?>(null) }
    val preview = swipe.preview
    val openOrigin = stringResource(Res.string.player_open_song_origin)
    val goToArtist = stringResource(Res.string.player_go_to_artist)
    val tracks = remember(state.tracks) { state.tracks.associateBy { it.id } }
    val entries = buildList {
        add(0 to (preview?.current ?: current))
        if (preview != null) {
            preview.previous?.let { add(-1 to it.track) }
            preview.next?.let { add(1 to it.track) }
        }
    }
    Box(modifier.fillMaxWidth().clipToBounds()) {
        entries.forEach { (direction, candidate) ->
            val track = tracks[candidate.id] ?: candidate
            val role = when { direction < 0 -> "previous"; direction > 0 -> "next"; else -> "current" }
            Row((if (direction == 0) Modifier.fillMaxWidth() else Modifier.matchParentSize())
                .testTag("now-playing-details:$role").graphicsLayer {
                    val progress = swipe.offset / swipe.width.coerceAtLeast(1f) + direction
                    translationX = progress * size.width
                    alpha = (1f - abs(progress)).coerceIn(0f, 1f)
                }, verticalAlignment = Alignment.CenterVertically) {
                // Stations and episodes stay outside the library, so they are neither favorites nor in playlists.
                val buttons = !track.isRadio && !track.isPodcastEpisode
                val favorite: @Composable () -> Unit = { if (buttons) FavoriteButton(track, controller) }
                if (centered) favorite()
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    PlayerMarquee(track.metadata.title, MaterialTheme.typography.headlineSmall,
                        if (direction == 0) motion.anchor(PlayerPanel.PLAYING, PlayerElement.TITLE, visible).testTag("now-playing-title")
                            .clickable(onClickLabel = openOrigin, onClick = onTitle) else Modifier,
                        centerProgress = if (centered) 1f else 0f,
                        marqueeState = if (direction == 0) motion.marquee(PlayerElement.TITLE, track.metadata.title) else null, active = visible)
                    PlayerMarquee(artistLine(track, state), MaterialTheme.typography.titleMedium,
                        if (direction == 0) motion.anchor(PlayerPanel.PLAYING, PlayerElement.ARTIST, visible).testTag("now-playing-artist")
                            .then(if (onArtist != null) Modifier.clickable(onClickLabel = goToArtist, onClick = onArtist) else Modifier) else Modifier,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, centerProgress = if (centered) 1f else 0f,
                        marqueeState = if (direction == 0) motion.marquee(PlayerElement.ARTIST, artistLine(track, state)) else null, active = visible)
                }
                if (!centered) favorite()
                if (buttons) {
                    val member = track.id in state.playlistTrackIds
                    val membership = stringResource(if (member) Res.string.player_in_a_playlist else Res.string.player_not_in_a_playlist)
                    AppIconButton(if (member) AppIcon.PLAYLIST_CHECK else AppIcon.PLAYLIST_PLUS, stringResource(Res.string.manage_playlists),
                        Modifier.semantics { selected = member; stateDescription = membership }) {
                        managingPlaylist = track.id
                    }
                }
            }
        }
    }
    managingPlaylist?.let { PlaylistPicker(controller, listOf(it)) { managingPlaylist = null } }
}

@Composable
private fun FavoriteButton(track: Track, controller: MusicController) = IconToggleButton(track.favorite, { controller.setFavorite(track.id, it) }) {
    Icon((if (track.favorite) AppIcon.FAVORITE_FILLED else AppIcon.FAVORITE).vector,
        stringResource(if (track.favorite) Res.string.player_remove_favorite else Res.string.player_favorite),
        tint = if (track.favorite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
}
