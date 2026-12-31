package me.d3sox.nevumi.ui

import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.key
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.downloads.DownloadRecord
import me.d3sox.nevumi.downloads.DownloadStatus
import me.d3sox.nevumi.downloads.PlaylistDownloadProgress
import me.d3sox.nevumi.library.TrackMetadata
import me.d3sox.nevumi.library.inLibrary
import me.d3sox.nevumi.playlists.folder
import me.d3sox.nevumi.playlists.title
import me.d3sox.nevumi.settings.TrackAction
import me.d3sox.nevumi.sftp.ServerUpload
import me.d3sox.nevumi.downloads.DownloadProblem
import me.d3sox.nevumi.soundcloud.ScGateBrowser
import me.d3sox.nevumi.soundcloud.SoundCloudJobState
import me.d3sox.nevumi.youtube.YouTubeJobState
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun TransfersScreen(state: AppState, controller: MusicController, focus: TransfersFocus? = null,
    showInSongs: (String) -> Unit = {}, dismiss: () -> Unit) {
    fun count(group: TransferGroup) = when (group) {
        TransferGroup.PLAYLISTS -> state.playlistDownloads.size
        TransferGroup.SOUNDCLOUD -> state.soundCloudJobs.size
        TransferGroup.YOUTUBE -> state.youTubeJobs.size
        TransferGroup.UPLOADS -> state.allUploads.size
        TransferGroup.SONGS -> state.downloads.size
    }
    val groups = TransferGroup.entries.filter { count(it) > 0 }
    // Open where something needs the user; the choice stays put while downloads finish so the page does not jump.
    // It is kept above the tag editors so returning from one stays on its group. A notice's action picks its group instead.
    var selected by rememberSaveable {
        mutableStateOf(focus?.group ?: when {
            state.soundCloudJobs.any { it.attention || it.state in SOUNDCLOUD_NEEDS_USER } -> TransferGroup.SOUNDCLOUD
            state.youTubeJobs.any { it.state == YouTubeJobState.NEEDS_TAGS || it.state == YouTubeJobState.FAILED } -> TransferGroup.YOUTUBE
            state.allUploads.any { it.failure != null } -> TransferGroup.UPLOADS
            state.downloads.values.any { it.status == DownloadStatus.FAILED } -> TransferGroup.SONGS
            else -> groups.firstOrNull()
        })
    }
    var tagging by rememberSaveable { mutableStateOf<String?>(null) }
    // A newer request also applies when the page is open or comes back with its saved state.
    var appliedFocus by rememberSaveable { mutableIntStateOf(focus?.revision ?: 0) }
    if (focus != null && focus.revision != appliedFocus) { appliedFocus = focus.revision; selected = focus.group; tagging = null }
    val taggedJob = tagging?.let { id -> state.soundCloudJobs.firstOrNull { it.id == id && it.state == SoundCloudJobState.NEEDS_TAGS } }
    val taggedVideo = tagging?.let { id -> state.youTubeJobs.firstOrNull { it.id == id && it.state == YouTubeJobState.NEEDS_TAGS } }
    val editing = tagging?.takeIf { taggedJob != null || taggedVideo != null }
    // The tags were written or the download was canceled elsewhere, so a later wait for tags does not open the editor by itself.
    if (tagging != null && editing == null) SideEffect { tagging = null }
    // Playlists that still download come first, like unfinished songs.
    val playlists = remember(state.playlistDownloads) { state.playlistDownloads.sortedBy { it.complete } }
    // Progress updates arrive several times a second, so avoid scanning the library for each song.
    val metadata = remember(state.tracks) { state.tracks.associate { it.id to it.metadata } }
    // A finished download's song may since have been deleted, and only songs still in the library can be shown or added to playlists.
    val libraryIds = remember(state.tracks) { state.tracks.filter { it.inLibrary }.mapTo(HashSet()) { it.id } }
    val sortTitles = remember(metadata) { metadata.mapValues { it.value.title.lowercase() } }
    // Running downloads come first, then failures, so neither is buried under hundreds of queued and thousands of finished songs.
    val downloads = remember(state.downloads, sortTitles) {
        state.downloads.values.sortedWith(compareBy({ LIST_ORDER.indexOf(it.status) }, { sortTitles[it.trackId] }))
    }
    var query by rememberSaveable { mutableStateOf("") }
    val shownSongs = remember(downloads, metadata, query) {
        if (query.isBlank()) downloads else downloads.filter { record ->
            metadata[record.trackId]?.let { it.title.contains(query, true) || it.artist.contains(query, true) } == true
        }
    }
    val group = selected?.takeIf { it in groups } ?: groups.firstOrNull()
    // Remember the group on screen, so groups that appear later do not take over the page.
    if (group != selected) SideEffect { selected = group }
    AnimatedNavigation(editing, null, canGoBack = editing != null, onBack = { tagging = null }, depth = { if (it == null) 0 else 1 }) { editedId ->
    // An editor that slides away after its tags were written still shows the job it edited.
    val editedJob = editedId?.let { id -> state.soundCloudJobs.firstOrNull { it.id == id } }
    val editedVideo = editedId?.let { id -> state.youTubeJobs.firstOrNull { it.id == id } }
    if (editedJob != null) SoundCloudTagEditor(editedJob, controller) { tagging = null }
    else if (editedVideo != null) YouTubeTagEditor(editedVideo, controller) { tagging = null }
    else if (editedId == null) SettingsScreen(onDismissRequest = dismiss, title = { Text(stringResource(Res.string.settings_transfers)) }, text = {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (group == TransferGroup.UPLOADS) ServerUploadActions(state.allUploads.filter { it.failure != null && it.connected(state) },
                state.uploads.filter { it.waiting }, controller)
            else DownloadsStatus(state, controller)
            if (groups.size > 1) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                groups.forEach { item ->
                    val label = stringResource(item.label)
                    FilterChip(group == item, { selected = item }, label = { Text("$label · ${count(item)}") },
                        modifier = Modifier.semantics { contentDescription = label })
                }
            }
            if (group == TransferGroup.SONGS && (downloads.size > SONG_SEARCH_THRESHOLD || query.isNotEmpty()))
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(Res.string.player_search_songs)) },
                    leadingIcon = { Icon(AppIcon.SEARCH.vector, null) }, singleLine = true)
            LazyColumn(Modifier.fillMaxWidth().weight(1f), state = key(group) { rememberLazyListState() }, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                when (group) {
                    TransferGroup.PLAYLISTS -> items(playlists, key = { "playlist:${it.playlist.id}" }) { PlaylistDownloadItem(it) }
                    TransferGroup.SOUNDCLOUD -> items(state.soundCloudJobs, key = { "soundcloud:${it.id}" }) { job ->
                        // Settings only know the viewer of the server they use now, which may not be the one running this job.
                        val server = state.soundCloud?.takeIf { it.baseUrl == job.baseUrl }
                        // A mode the job did not just fail in, from the one most likely to get past a gate, like sc-gate-dl's web interface.
                        val retryModes = RETRY_ORDER.filter { it in server?.browserModes.orEmpty() && it != (job.browserMode ?: server?.browser) }
                        SoundCloudJobItem(job, controller, server?.browserViewer == true, job.trackId?.takeIf { it in libraryIds }, showInSongs,
                            retryModes) { tagging = job.id }
                    }
                    TransferGroup.YOUTUBE -> items(state.youTubeJobs, key = { "youtube:${it.id}" }) { job ->
                        YouTubeJobItem(job, controller, job.trackId?.takeIf { job.state == YouTubeJobState.COMPLETE && it in libraryIds }, showInSongs) { tagging = job.id }
                    }
                    TransferGroup.UPLOADS -> items(state.allUploads, key = { "upload:${it.id}" }) { ServerUploadItem(it, it.connected(state), controller) }
                    TransferGroup.SONGS -> items(shownSongs, key = { it.trackId }) { record ->
                        SongDownloadItem(record, metadata[record.trackId], controller)
                    }
                    null -> item { Text(stringResource(Res.string.sources_downloads_empty)) }
                }
            }
        }
    })
    }
}

/** How far the offline downloads are, with the actions for all of them. */
@Composable
private fun DownloadsStatus(state: AppState, controller: MusicController) {
    val paused = state.preferences.downloadsPaused
    val batch = state.downloadBatch
    val waiting = state.downloads.values.any { it.status != DownloadStatus.COMPLETE } || batch.total > 0
    Text(when {
        paused -> stringResource(Res.string.sources_downloads_paused)
        waiting && !state.downloadNetwork.connected -> stringResource(Res.string.sources_waiting_for_network)
        waiting && state.downloadNetwork.metered && !state.preferences.downloadOnMetered -> stringResource(Res.string.sources_waiting_for_unmetered_network)
        else -> stringResource(Res.string.sources_count_downloaded, countLabel(state.downloads.count { it.value.status == DownloadStatus.COMPLETE }, Res.plurals.songs))
    })
    if (batch.total > 0) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(Res.string.sources_progress_downloaded, batch.downloaded, countLabel(batch.total, Res.plurals.songs)),
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        val progressDescription = stringResource(Res.string.sources_download_progress)
        LinearProgressIndicator(progress = { batch.fraction },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = progressDescription })
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ActionButton(if (paused) stringResource(Res.string.sources_resume_downloads) else stringResource(Res.string.sources_pause_downloads), if (paused) AppIcon.PLAY else AppIcon.PAUSE) {
            controller.setDownloadsPaused(!paused)
        }
        if (state.downloads.values.any { it.status == DownloadStatus.FAILED })
            ActionButton(stringResource(Res.string.sources_retry_failed_downloads), AppIcon.REFRESH, style = ActionStyle.OUTLINED, onClick = controller::retryDownloads)
    }
}

internal enum class TransferGroup(val label: StringResource) {
    PLAYLISTS(Res.string.playlists), SOUNDCLOUD(Res.string.soundcloud), YOUTUBE(Res.string.youtube), UPLOADS(Res.string.sources_uploads), SONGS(Res.string.songs),
}

/** An upload can only continue in the SFTP directory it was started for. */
private fun ServerUpload.connected(state: AppState) = configurationId == state.sftp?.id

/** Asks the transfers page to show [group]; a new [revision] repeats the request while the page is open. */
internal data class TransfersFocus(val group: TransferGroup, val revision: Int)

/**
 * The title of a SoundCloud or YouTube download. Once it added [librarySong] to the library, a menu beside the title shows the song
 * in the library or adds it to playlists, so the job's buttons below keep their room.
 */
@Composable
internal fun DownloadedSongHeader(title: String, details: String, librarySong: String?, controller: MusicController, showInSongs: (String) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(details, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (librarySong != null) DownloadedSongMenu(librarySong, title, controller, showInSongs)
    }
}

@Composable
private fun DownloadedSongMenu(trackId: String, title: String, controller: MusicController, showInSongs: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    Box {
        AppIconButton(AppIcon.MORE, stringResource(Res.string.track_options, title)) { expanded = true }
        DropdownMenu(expanded, { expanded = false }) {
            AppMenuItem(stringResource(Res.string.sources_show_in_songs), AppIcon.MUSIC) { expanded = false; showInSongs(trackId) }
            AppMenuItem(TrackAction.ADD_TO_PLAYLIST.displayLabel(), TrackAction.ADD_TO_PLAYLIST.icon()) { expanded = false; picking = true }
        }
    }
    if (picking) PlaylistPicker(controller, listOf(trackId)) { picking = false }
}

private val SOUNDCLOUD_NEEDS_USER = setOf(SoundCloudJobState.NEEDS_LINK, SoundCloudJobState.NEEDS_TRACK, SoundCloudJobState.NEEDS_TAGS,
    SoundCloudJobState.FAILED, SoundCloudJobState.LOST)
private val LIST_ORDER = listOf(DownloadStatus.DOWNLOADING, DownloadStatus.FAILED, DownloadStatus.PAUSED, DownloadStatus.PENDING, DownloadStatus.COMPLETE)
private const val SONG_SEARCH_THRESHOLD = 20
private val RETRY_ORDER = listOf(ScGateBrowser.HEADED, ScGateBrowser.XVFB, ScGateBrowser.HEADLESS)
private const val MEBIBYTE = 1_048_576L

internal fun mebibytes(bytes: Long): String {
    val tenths = (bytes * 10 + MEBIBYTE / 2) / MEBIBYTE
    return "${tenths / 10}.${tenths % 10} MiB"
}

@Composable
private fun PlaylistDownloadItem(progress: PlaylistDownloadProgress) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            progress.playlist.folder?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            Text(progress.playlist.title, style = MaterialTheme.typography.titleMedium)
            Text(if (progress.complete) stringResource(Res.string.sources_count_downloaded, countLabel(progress.total, Res.plurals.songs))
                else stringResource(Res.string.sources_progress_downloaded, progress.downloaded, countLabel(progress.total, Res.plurals.songs)),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (!progress.complete) {
                val playlistDescription = stringResource(Res.string.sources_playlist_download_progress, progress.playlist.name)
                LinearProgressIndicator(progress = { progress.fraction },
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = playlistDescription })
            }
        }
        if (progress.complete) Icon(AppIcon.CHECK.vector, stringResource(Res.string.downloaded), tint = MaterialTheme.colorScheme.primary)
    }
}

private fun failure(problem: DownloadProblem?) = when (problem) {
    DownloadProblem.INSUFFICIENT_SPACE -> Res.string.sources_download_status_insufficient_space
    DownloadProblem.NOT_ON_SERVER -> Res.string.sources_download_status_not_on_server
    null -> Res.string.sources_download_status_failed
}

@Composable
private fun SongDownloadItem(record: DownloadRecord, metadata: TrackMetadata?, controller: MusicController) {
    val title = metadata?.title ?: stringResource(Res.string.sources_unavailable_song)
    val complete = record.status == DownloadStatus.COMPLETE
    // Finished songs only show their size; the status is spelled out while it still needs attention.
    val status = when (record.status) {
        DownloadStatus.COMPLETE -> null
        DownloadStatus.DOWNLOADING -> stringResource(Res.string.sources_download_status_downloading)
        DownloadStatus.PENDING -> stringResource(Res.string.sources_download_status_pending)
        DownloadStatus.PAUSED -> stringResource(Res.string.sources_download_status_paused)
        DownloadStatus.FAILED -> stringResource(failure(record.problem))
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(listOfNotNull(metadata?.artist?.ifBlank { null }, record.sizeBytes.takeIf { it > 0 }?.let(::mebibytes)).joinToString(" · "),
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            status?.let { Text(it, color = if (record.status == DownloadStatus.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant) }
            if (record.status == DownloadStatus.DOWNLOADING) {
                if (record.sizeBytes > 0) LinearProgressIndicator(progress = {
                    (record.bytesDownloaded.toFloat() / record.sizeBytes).coerceIn(0f, 1f)
                }, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
        val removal = if (complete) stringResource(Res.string.sources_remove_download) else stringResource(Res.string.sources_cancel_download)
        AppIconButton(if (complete) AppIcon.REMOVE else AppIcon.CLOSE, stringResource(Res.string.sources_action_for_item, removal, title)) {
            controller.removeDownload(record.trackId)
        }
    }
}
