package me.d3sox.nevumi.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.queue.QueueAction
import me.d3sox.nevumi.settings.TrackAction
import me.d3sox.nevumi.soundcloud.ScGateDestination
import me.d3sox.nevumi.soundcloud.SoundCloudDestination
import me.d3sox.nevumi.soundcloud.SoundCloudJob
import me.d3sox.nevumi.soundcloud.SoundCloudPlayback
import me.d3sox.nevumi.soundcloud.SoundCloudSource
import me.d3sox.nevumi.soundcloud.SoundCloudTrack
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.play
import me.d3sox.nevumi.resources.sources_soundcloud_preview
import me.d3sox.nevumi.resources.sources_youtube_options_for
import me.d3sox.nevumi.resources.sources_check_tags_after_download
import me.d3sox.nevumi.resources.sources_check_tags_before_saving
import me.d3sox.nevumi.resources.sources_close_download_options
import me.d3sox.nevumi.resources.sources_download_gate
import me.d3sox.nevumi.resources.sources_download_options_for
import me.d3sox.nevumi.resources.sources_free_download
import me.d3sox.nevumi.resources.sources_in_library
import me.d3sox.nevumi.resources.sources_no_soundcloud_results
import me.d3sox.nevumi.resources.sources_open_on_soundcloud
import me.d3sox.nevumi.resources.sources_save_to_device_description
import me.d3sox.nevumi.resources.sources_save_to_music_server
import me.d3sox.nevumi.resources.sources_save_to_server_description
import me.d3sox.nevumi.resources.sources_save_to_server_keep_offline
import me.d3sox.nevumi.resources.sources_save_to_server_keep_offline_description
import me.d3sox.nevumi.resources.sources_save_to_this_device
import me.d3sox.nevumi.resources.sources_search_soundcloud_description
import me.d3sox.nevumi.resources.sources_search_soundcloud_for
import me.d3sox.nevumi.resources.sources_show_more
import me.d3sox.nevumi.resources.sources_soundcloud_search_failed
import me.d3sox.nevumi.resources.sources_soundcloud_song_description
import org.jetbrains.compose.resources.stringResource

/** The results of one SoundCloud search. */
internal class SoundCloudSearch(val query: String) : CachedSearch() {
    val results = mutableStateListOf<SoundCloudTrack>()
    var nextOffset by mutableStateOf<Int?>(null)
}

/**
 * Searches SoundCloud through sc-gate-dl once [query] stops changing, so typing does not send a request per letter. [searches] keeps
 * the results, so going back to a query does not search again.
 */
@Composable
internal fun SoundCloudSearchResults(query: String, state: AppState, controller: MusicController,
    searches: RecentSearches<String, SoundCloudSearch> = remember { RecentSearches(::SoundCloudSearch) }) {
    // A search without recent results shows that it is loading until it finds them, rather than finding nothing.
    val search = remember(searches, query.trim()) { searches.open(query.trim()).apply { if (!fresh) loading = true } }
    var picked by remember { mutableStateOf<SoundCloudTrack?>(null) }
    val scope = rememberCoroutineScope()
    val searchFailed = stringResource(Res.string.sources_soundcloud_search_failed)
    suspend fun load(offset: Int) {
        search.loading = true; search.error = null
        try {
            val page = controller.searchSoundCloud(query, offset)
            if (offset == 0) search.results.clear()
            search.results += page.results.filter { result -> search.results.none { it.id == result.id } }
            search.nextOffset = page.nextOffset
            if (offset == 0) search.markLoaded()
            searches.keep(search.query, search)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { search.error = failure.message ?: searchFailed }
        finally { search.loading = false }
    }
    LaunchedEffect(search) {
        if (search.fresh) return@LaunchedEffect
        delay(500)
        load(0)
    }
    val results = search.results
    val nextOffset = search.nextOffset
    val error = search.error
    val loading = search.loading
    val owned = rememberOwnedSongs(state)
    val jobs = rememberSoundCloudJobs(state)
    val profile = state.soundCloud
    fun pick(track: SoundCloudTrack) {
        val server = profile?.libraryDestination == true && state.server != null
        when {
            profile?.destination == SoundCloudDestination.SERVER && server -> controller.downloadFromSoundCloud(track, ScGateDestination.LIBRARY)
            profile?.destination == SoundCloudDestination.DEVICE && controller.soundCloudDeviceDownloads ->
                controller.downloadFromSoundCloud(track, ScGateDestination.CLIENT)
            else -> picked = track
        }
    }
    LazyColumn(Modifier.fillMaxSize().testTag("soundcloud-results")) {
        items(results, key = { "soundcloud:${it.id}" }) { track ->
            SoundCloudTrackRow(track, jobs[track.url], owned, controller, options = { picked = track }) { pick(track) }
        }
        if (loading) item { LinearProgressIndicator(Modifier.fillMaxWidth().padding(16.dp)) }
        error?.let { message ->
            item { Text(message, Modifier.padding(24.dp), color = MaterialTheme.colorScheme.error) }
        }
        if (!loading && error == null && results.isEmpty() && nextOffset == null)
            item { Text(stringResource(Res.string.sources_no_soundcloud_results, query.trim()), Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        nextOffset?.let { offset ->
            if (!loading) item { TextButton(onClick = { scope.launch { load(offset) } }, Modifier.padding(horizontal = 8.dp)) { Text(stringResource(Res.string.sources_show_more)) } }
        }
    }
    picked?.let { track -> SoundCloudDownloadSheet(track, state, controller) { picked = null } }
}

/** The downloads of each SoundCloud track, newest first. */
@Composable
internal fun rememberSoundCloudJobs(state: AppState): Map<String, List<SoundCloudJob>> =
    remember(state.soundCloudJobs) { state.soundCloudJobs.groupBy { it.track.url } }

/** A SoundCloud song; [detail] adds a line, such as who reposted it. [click] runs on a tap and [options] opens [SoundCloudDownloadSheet]. */
@Composable
internal fun SoundCloudTrackRow(track: SoundCloudTrack, jobs: List<SoundCloudJob>?, owned: Set<String>, controller: MusicController,
    detail: String? = null, optionsIcon: AppIcon = AppIcon.DOWNLOAD, options: () -> Unit, click: () -> Unit) {
    val job = jobs?.firstOrNull()?.takeIf { !it.finished }
    val songDescription = stringResource(Res.string.sources_soundcloud_song_description, track.title, track.artist)
    ListItem(modifier = Modifier.combinedClickable(onClick = click, onLongClick = options).onSecondaryClick(options)
        .semantics { contentDescription = songDescription },
        headlineContent = { Text(track.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            Column {
                Text(listOfNotNull(track.artist, track.durationMs.takeIf { it > 0 }?.let(::playbackTime), when (track.source) {
                    SoundCloudSource.DOWNLOAD -> stringResource(Res.string.sources_free_download)
                    SoundCloudSource.GATE -> stringResource(Res.string.sources_download_gate)
                    SoundCloudSource.NONE -> null
                }).joinToString(" · "), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (detail != null) Text(detail, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (job != null) Text(job.message, color = MaterialTheme.colorScheme.primary, maxLines = 1)
            }
        },
        leadingContent = { SoundCloudCover(track, controller, Modifier.size(48.dp)) },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (songKey(track.artist, track.title) in owned) Text(stringResource(Res.string.sources_in_library),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                AppIconButton(optionsIcon, stringResource(if (optionsIcon == AppIcon.DOWNLOAD) Res.string.sources_download_options_for
                    else Res.string.sources_youtube_options_for, track.title), onClick = options)
            }
        })
}

// Covers of recent results, so scrolling back does not fetch them again.
private val soundCloudCovers = mutableMapOf<String, ImageBitmap>()

/** Loads the cover through sc-gate-dl, so this device never contacts SoundCloud. */
@Composable
internal fun SoundCloudCover(track: SoundCloudTrack, controller: MusicController, modifier: Modifier) {
    // A row or card needs no more than SoundCloud's 300 px variant.
    val url = track.artworkUrl?.replace("-t500x500.", "-t300x300.")
    fun cached() = url?.let(soundCloudCovers::get).let { ArtworkImage(it, it == null && url != null) }
    val artwork by produceState(cached(), url) {
        value = cached()
        if (url == null || value.image != null) return@produceState
        val fetched = try {
            val bytes = controller.soundCloudArtwork(url)
            withContext(Dispatchers.Default) { decodeArtwork(bytes, 300) }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
        fetched?.let { cover ->
            soundCloudCovers[url] = cover
            if (soundCloudCovers.size > 120) soundCloudCovers.remove(soundCloudCovers.keys.first())
        }
        value = ArtworkImage(fetched, loading = false)
    }
    Surface(modifier, color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(12.dp)) {
        artwork.image?.let { Image(it, null, Modifier.fillMaxSize().testTag("soundcloud-cover"), contentScale = ContentScale.Crop) }
            ?: ArtworkPlaceholder(artwork.loading, AppIcon.CLOUD, null, Modifier.size(28.dp))
    }
}

/** Offers a SoundCloud search for [query] at the end of the library results. */
@Composable
internal fun SearchSoundCloudRow(query: String, open: () -> Unit) {
    ListItem(modifier = Modifier.clickable(onClick = open).testTag("search-soundcloud"),
        headlineContent = { Text(stringResource(Res.string.sources_search_soundcloud_for, query.trim())) },
        supportingContent = { Text(stringResource(Res.string.sources_search_soundcloud_description)) },
        leadingContent = { Icon(AppIcon.CLOUD.vector, null) })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SoundCloudDownloadSheet(track: SoundCloudTrack, state: AppState, controller: MusicController, dismiss: () -> Unit) {
    val soundCloud = controller.soundCloudController
    val browser = LocalUriHandler.current
    val server = state.soundCloud?.libraryDestination == true && state.server != null
    var reviewTags by remember { mutableStateOf(state.soundCloud?.reviewTags == true) }
    fun download(destination: ScGateDestination, keepOffline: Boolean = false) {
        controller.downloadFromSoundCloud(track, destination, keepOffline, reviewTags)
        dismiss()
    }
    AppBottomSheet(onDismissRequest = dismiss) {
        Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(top = 12.dp)) {
                Text(track.title, style = MaterialTheme.typography.titleLarge, maxLines = 2)
                Text(track.artist, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            AppIconButton(AppIcon.CLOSE, stringResource(Res.string.sources_close_download_options), onClick = dismiss)
        }
        if (state.soundCloud?.streaming == true && track.playback != SoundCloudPlayback.NONE) {
            val preview: (@Composable () -> Unit)? = if (track.playback == SoundCloudPlayback.PREVIEW) ({ Text(stringResource(Res.string.sources_soundcloud_preview)) }) else null
            ListItem(headlineContent = { Text(stringResource(Res.string.play)) }, supportingContent = preview, leadingContent = { Icon(AppIcon.PLAY.vector, null) },
                modifier = Modifier.clickable { dismiss(); soundCloud.playSoundCloud(listOf(track), 0, "SoundCloud") })
            listOf(TrackAction.PLAY_NEXT to QueueAction.PLAY_NEXT, TrackAction.PLAY_AFTER to QueueAction.PLAY_AFTER,
                TrackAction.APPEND to QueueAction.APPEND).forEach { (action, queue) ->
                ListItem(headlineContent = { Text(action.displayLabel()) }, leadingContent = { Icon(action.icon().vector, null) },
                    modifier = Modifier.clickable { dismiss(); soundCloud.enqueueSoundCloud(track, queue) })
            }
            HorizontalDivider()
        }
        ListItem(headlineContent = { Text(stringResource(Res.string.sources_check_tags_before_saving)) }, supportingContent = { Text(stringResource(Res.string.sources_check_tags_after_download)) },
            leadingContent = { Icon(AppIcon.TAGS.vector, null) }, trailingContent = { Switch(reviewTags, null) },
            modifier = Modifier.toggleable(reviewTags, role = Role.Switch) { reviewTags = it })
        if (server) {
            ListItem(headlineContent = { Text(stringResource(Res.string.sources_save_to_music_server)) }, supportingContent = { Text(stringResource(Res.string.sources_save_to_server_description, state.server.baseUrl.substringAfter("://"))) },
                leadingContent = { Icon(AppIcon.SERVER.vector, null) }, modifier = Modifier.clickable { download(ScGateDestination.LIBRARY) })
            ListItem(headlineContent = { Text(stringResource(Res.string.sources_save_to_server_keep_offline)) }, supportingContent = { Text(stringResource(Res.string.sources_save_to_server_keep_offline_description)) },
                leadingContent = { Icon(AppIcon.AVAILABLE_OFFLINE.vector, null) }, modifier = Modifier.clickable { download(ScGateDestination.LIBRARY, keepOffline = true) })
        }
        if (controller.soundCloudDeviceDownloads) ListItem(headlineContent = { Text(stringResource(Res.string.sources_save_to_this_device)) },
            supportingContent = { Text(stringResource(Res.string.sources_save_to_device_description)) },
            leadingContent = { Icon(AppIcon.DEVICE.vector, null) }, modifier = Modifier.clickable { download(ScGateDestination.CLIENT) })
        ListItem(headlineContent = { Text(stringResource(Res.string.sources_open_on_soundcloud)) }, leadingContent = { Icon(AppIcon.OPEN_EXTERNAL.vector, null) },
            modifier = Modifier.clickable { dismiss(); browser.openUri(track.url) })
        Spacer(Modifier.height(16.dp))
    }
}
