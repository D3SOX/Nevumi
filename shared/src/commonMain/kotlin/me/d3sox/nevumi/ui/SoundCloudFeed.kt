package me.d3sox.nevumi.ui

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.app.SoundCloudFeed
import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.releases.releaseDate
import me.d3sox.nevumi.soundcloud.SoundCloudFeedItem
import me.d3sox.nevumi.soundcloud.SoundCloudPlayback
import me.d3sox.nevumi.soundcloud.SoundCloudTrack
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.retry
import me.d3sox.nevumi.resources.sources_soundcloud_feed
import me.d3sox.nevumi.resources.sources_soundcloud_feed_days
import me.d3sox.nevumi.resources.sources_soundcloud_feed_empty
import me.d3sox.nevumi.resources.sources_soundcloud_feed_hours
import me.d3sox.nevumi.resources.sources_soundcloud_feed_minutes
import me.d3sox.nevumi.resources.sources_soundcloud_feed_now
import me.d3sox.nevumi.resources.sources_soundcloud_feed_refresh
import me.d3sox.nevumi.resources.sources_soundcloud_feed_reposted
import me.d3sox.nevumi.resources.sources_soundcloud_feed_sign_in_hint
import me.d3sox.nevumi.resources.sources_soundcloud_song_description
import org.jetbrains.compose.resources.stringResource
import kotlin.time.Clock

/** The SoundCloud track a library song streams, to download it like a search result. */
internal fun Track.asSoundCloudTrack(): SoundCloudTrack? = sources.firstOrNull { it.kind == SourceKind.SOUNDCLOUD }?.let { source ->
    SoundCloudTrack(source.id.substringAfter(':').toLongOrNull() ?: return null, source.location, metadata.title, metadata.artist,
        durationMs = metadata.durationMs, genre = metadata.genres.firstOrNull())
}

/** How long ago a song was posted, or after a week the date. */
@Composable
private fun postedAgo(postedAt: Long): String {
    val minutes = (Clock.System.now().toEpochMilliseconds() - postedAt) / 60_000
    return when {
        minutes < 1 -> stringResource(Res.string.sources_soundcloud_feed_now)
        minutes < 60 -> stringResource(Res.string.sources_soundcloud_feed_minutes, minutes)
        minutes < 24 * 60 -> stringResource(Res.string.sources_soundcloud_feed_hours, minutes / 60)
        minutes < 7 * 24 * 60 -> stringResource(Res.string.sources_soundcloud_feed_days, minutes / (24 * 60))
        else -> formatReleaseDate(releaseDate(postedAt))
    }
}

/** When the song appeared in the feed and who reposted it. */
@Composable
private fun SoundCloudFeedItem.reason(): String? = listOfNotNull(postedAt?.let { postedAgo(it) },
    repostedBy?.let { stringResource(Res.string.sources_soundcloud_feed_reposted, it) }).joinToString(" · ").ifEmpty { null }

/** Plays the feed from [item] on, or returns false when SoundCloud or sc-gate-dl does not stream it. */
private fun MusicController.playFeed(item: SoundCloudFeedItem, feed: SoundCloudFeed, name: String): Boolean {
    if (state.value.soundCloud?.streaming != true || item.track.playback == SoundCloudPlayback.NONE) return false
    val tracks = feed.items.map { it.track }.filter { it.playback != SoundCloudPlayback.NONE }
    soundCloudController.playSoundCloud(tracks, tracks.indexOf(item.track), name)
    return true
}

/** The Home section: the newest songs of the feed, or how to get them. */
@Composable
internal fun HomeSoundCloudFeed(title: String, state: AppState, controller: MusicController, all: () -> Unit) {
    val feed by controller.soundCloudController.feed.collectAsState()
    var picked by remember { mutableStateOf<SoundCloudTrack?>(null) }
    val error = feed.error
    HomeSection(title, all) {
        when {
            state.soundCloud?.feed == false -> FeedHint(stringResource(Res.string.sources_soundcloud_feed_sign_in_hint), all)
            feed.items.isNotEmpty() -> LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                items(feed.items.take(20), key = { it.track.id }) { item ->
                    SoundCloudFeedCard(item, controller, { picked = item.track }) { if (!controller.playFeed(item, feed, title)) picked = item.track }
                }
            }
            error != null -> FeedHint(error, all)
            feed.loadedAt != null -> FeedHint(stringResource(Res.string.sources_soundcloud_feed_empty), all)
            else -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp))
        }
    }
    picked?.let { track -> SoundCloudDownloadSheet(track, state, controller) { picked = null } }
}

@Composable
private fun FeedHint(text: String, open: () -> Unit) {
    Card(open, Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("soundcloud-feed-hint")) {
        Row(Modifier.padding(16.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Icon(AppIcon.CLOUD.vector, null, tint = MaterialTheme.colorScheme.primary)
            Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun SoundCloudFeedCard(item: SoundCloudFeedItem, controller: MusicController, options: () -> Unit, play: () -> Unit) {
    val track = item.track
    val description = stringResource(Res.string.sources_soundcloud_song_description, track.title, track.artist)
    Card(Modifier.width(152.dp).clip(RoundedCornerShape(16.dp)).combinedClickable(onClick = play, onLongClick = options).onSecondaryClick(options)
        .semantics { contentDescription = description }.testTag("home-soundcloud:${track.id}")) {
        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SoundCloudCover(track, controller, Modifier.fillMaxWidth().aspectRatio(1f))
            Text(track.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(track.artist, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            // Blank rather than missing, so the cards stay equally high.
            Text(item.reason().orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** What follows the loaded songs: the next ones once they scroll into view, or why there are none. */
private fun LazyListScope.feedEnd(feed: SoundCloudFeed, more: suspend () -> Unit, refresh: () -> Unit) {
    val error = feed.error
    when {
        error != null -> item(key = "error") {
            val scope = rememberCoroutineScope()
            Column(Modifier.padding(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(error, color = MaterialTheme.colorScheme.error)
                ActionButton(stringResource(Res.string.retry), AppIcon.REFRESH, style = ActionStyle.TONAL) {
                    if (feed.nextCursor != null) scope.launch { more() } else refresh()
                }
            }
        }
        feed.nextCursor != null -> item(key = "more") {
            LaunchedEffect(feed.nextCursor) { more() }
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 16.dp))
        }
        feed.loadedAt == null -> item(key = "loading") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        feed.items.isEmpty() -> item(key = "empty") {
            Text(stringResource(Res.string.sources_soundcloud_feed_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The whole feed, which loads on while scrolling, or the sign-in it needs. */
@Composable
internal fun SoundCloudFeedPage(state: AppState, controller: MusicController, back: () -> Unit) {
    val soundCloud = controller.soundCloudController
    val feed by soundCloud.feed.collectAsState()
    val title = stringResource(Res.string.sources_soundcloud_feed)
    val scope = rememberCoroutineScope()
    val signedIn = state.soundCloud?.feed == true
    var picked by remember { mutableStateOf<SoundCloudTrack?>(null) }
    val owned = rememberOwnedSongs(state)
    val jobs = rememberSoundCloudJobs(state)
    LaunchedEffect(signedIn) { if (signedIn) soundCloud.refreshFeed() }
    SettingsScreen(back, title = { Text(title) }, actions = {
        if (signedIn) AppIconButton(AppIcon.REFRESH, stringResource(Res.string.sources_soundcloud_feed_refresh), enabled = !feed.loading) {
            scope.launch { soundCloud.refreshFeed(force = true) }
        }
    }, text = {
        LazyColumn(Modifier.fillMaxSize().testTag("soundcloud-feed"), contentPadding = PaddingValues(bottom = 24.dp)) {
            if (!signedIn) item(key = "account") { SoundCloudFeedAccount(controller) }
            // A refresh shows above the songs it replaces.
            if (feed.loading && feed.items.isNotEmpty() && feed.nextCursor == null) item(key = "refreshing") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            items(feed.items, key = { it.track.id }) { item ->
                SoundCloudTrackRow(item.track, jobs[item.track.url], owned, controller, item.reason(), AppIcon.MORE, { picked = item.track }) {
                    if (!controller.playFeed(item, feed, title)) picked = item.track
                }
            }
            if (signedIn) feedEnd(feed, { soundCloud.loadMoreFeed() }) { scope.launch { soundCloud.refreshFeed(force = true) } }
        }
    })
    picked?.let { track -> SoundCloudDownloadSheet(track, state, controller) { picked = null } }
}
