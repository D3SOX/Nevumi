package me.d3sox.nevumi.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.app.SongRadio
import me.d3sox.nevumi.app.SongRadioController
import me.d3sox.nevumi.app.YOUTUBE_SOURCE
import me.d3sox.nevumi.library.LibraryTab
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.library.inLibrary
import me.d3sox.nevumi.library.isPodcastEpisode
import me.d3sox.nevumi.library.isRadio
import me.d3sox.nevumi.library.youTubeVideoId
import me.d3sox.nevumi.queue.QueueOrigin
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.stringResource

/** What a song radio's page ID on Home starts with, before the ID of the song it starts from. */
internal const val SONG_RADIO_ORIGIN = "song-radio:"

/** Songs similar to [seedId], to browse, play or save as a playlist; nothing plays until the listener picks something. */
@Composable
internal fun SongRadioPage(seedId: String, state: AppState, controller: MusicController, back: () -> Unit) {
    val songRadio = controller.songRadioController
    LaunchedEffect(seedId, state.preferences.youTube, state.preferences.youTubeRadio) { songRadio.open(seedId) }
    val radios by songRadio.radios.collectAsState()
    val radio = radios[seedId]
    val seed = radio?.seed
    val title = seed?.let { stringResource(Res.string.discovery_radio_named, it.title) } ?: stringResource(Res.string.discovery_radio)
    val tracks = remember(radio, state.tracks) { radio?.tracks(state.tracks).orEmpty() }
    if (tracks.isEmpty()) {
        ReportLibraryHeader(title, onBack = back)
        Column(Modifier.fillMaxSize().padding(24.dp).testTag("song-radio"), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (radio?.songs == null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(stringResource(Res.string.discovery_radio_loading), color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Text(stringResource(Res.string.discovery_radio_empty), style = MaterialTheme.typography.titleMedium)
                if (!state.preferences.youTube) Text(stringResource(Res.string.discovery_radio_youtube_hint),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                YouTubeRadioSwitch(seedId, radio, state, controller)
                ActionButton(stringResource(Res.string.retry), AppIcon.REFRESH) { songRadio.open(seedId) }
            }
        }
        return
    }
    val origin = SONG_RADIO_ORIGIN + seedId
    val streamed = stringResource(Res.string.discovery_radio_streamed)
    CompositionLocalProvider(LocalLibraryOrigin provides QueueOrigin(LibraryTab.HOME, origin), LocalLibraryScrollKey provides "home:$origin") {
        SongList(tracks, controller, Modifier.testTag("song-radio"), contextName = title, headerBack = back,
            extraInfo = remember(tracks, streamed) { tracks.filter { !it.inLibrary && it.youTubeVideoId != null }.associate { it.id to streamed } },
            header = {
                Box {
                    Column {
                        CollectionHero(TrackCollection(origin, title, tracks, seed?.artist.orEmpty()), LibraryTab.HOME, state, controller,
                            // Another song's cover would name the wrong song.
                            stringResource(Res.string.discovery_radio), AppIcon.RECOMMENDATIONS, state.artwork[tracks.first().id])
                        YouTubeRadioSwitch(seedId, radio, state, controller)
                    }
                    // The songs so far stay until those with or without YouTube replace them.
                    if (radio?.loading == true) LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.BottomCenter))
                }
            })
    }
}

/** Lets YouTube Music add songs to radios. YouTube suggests songs for its own streams anyway, so a radio of one has nothing to choose. */
@Composable
private fun YouTubeRadioSwitch(seedId: String, radio: SongRadio?, state: AppState, controller: MusicController) {
    val streams = remember(seedId, state.tracks) {
        SongRadioController.streamsFromYouTube(seedId, SongRadio.find(listOf(seedId), state.tracks).singleOrNull())
    }
    if (!state.preferences.youTube || streams) return
    val added = state.preferences.youTubeRadio
    ListItem({ Text(stringResource(Res.string.discovery_radio_youtube)) },
        Modifier.toggleable(added, role = Role.Switch) { enabled -> controller.updatePreferences { it.copy(youTubeRadio = enabled) } }
            // In line with the songs and the heading.
            .padding(horizontal = 8.dp),
        supportingContent = {
            Text(stringResource(if (added && radio?.youTubeSilent == true) Res.string.discovery_radio_youtube_silent else Res.string.discovery_radio_youtube_description))
        }, trailingContent = { Switch(added, null) }, colors = ListItemDefaults.colors(containerColor = Color.Transparent))
}

/** Adds "Go to song radio" to a song's menu; stations and podcast episodes have no similar songs. */
@Composable
internal fun MutableList<TrackOption>.songRadioOption(track: Track) {
    track.songRadioSeed?.let { songRadioOption(it) }
}

/** What this song's radio starts from, or null for stations and episodes, which have none. */
internal val Track.songRadioSeed: String?
    get() = if (isRadio || isPodcastEpisode) null else youTubeVideoId?.takeIf { !inLibrary }?.let { YOUTUBE_SOURCE + it } ?: id

/** Adds "Go to song radio" for the song [seedId], the ID of a track or of a song's source. */
@Composable
internal fun MutableList<TrackOption>.songRadioOption(seedId: String) {
    val navigate = LocalLibraryNavigate.current
    option(stringResource(Res.string.discovery_go_to_radio), AppIcon.RECOMMENDATIONS) { navigate(LibraryTab.HOME, SONG_RADIO_ORIGIN + seedId) }
}
