package me.d3sox.nevumi.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.*
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.LibraryTab
import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.queue.QueueOrigin
import kotlinx.coroutines.launch
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun CollectionActionHost(entry: CollectionItem, tab: LibraryTab, state: AppState, controller: MusicController,
    open: () -> Unit, content: @Composable (openMenu: () -> Unit) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    var picker by remember { mutableStateOf(false) }
    var dialog by remember { mutableStateOf<PlaylistDialog?>(null) }
    var overwriting by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val playlist = state.playlists.firstOrNull { tab == LibraryTab.PLAYLISTS && it.id == entry.id }
    val saved = state.savedQueues.firstOrNull { tab == LibraryTab.HOME && it.id == entry.id }
    // Resolving songs is costly for large playlists and folders, so only an open menu or picker does it.
    @Composable fun rememberTracks() = remember(playlist, entry.trackIds, state.tracks) {
        val catalog = state.tracks.associateBy { it.id }
        val tracks = playlist?.orderedTracks(catalog)?.map { it.value } ?: entry.trackIds.mapNotNull(catalog::get)
        (if (playlist != null) tracks.map { it.id } else entry.trackIds) to tracks
    }
    val scope = rememberCoroutineScope()
    val openMenu = { menu = true }
    fun close(action: () -> Unit) { menu = false; action() }
    Box(Modifier.onSecondaryClick(openMenu)) {
        content(openMenu)
        DropdownMenu(menu, { menu = false }) {
            val (trackIds, tracks) = rememberTracks()
            AppMenuItem(stringResource(if (saved != null) Res.string.select_queue else Res.string.play), AppIcon.PLAY,
                enabled = if (saved != null) trackIds.isNotEmpty() else tracks.isNotEmpty()) { close {
                    if (saved != null) controller.loadSavedQueue(saved.id)
                    else {
                        // Songs the library no longer has would shift the index playTrack checks.
                        val ids = tracks.map { it.id }
                        val shuffle = playlist?.shuffle == true || tab == LibraryTab.HOME
                        val index = if (shuffle) controller.shuffleStart(ids) else 0
                        controller.playTrack(ids[index], ids, index, entry.title, shuffleContext = shuffle, origin = QueueOrigin(tab, entry.id))
                    }
                } }
            QueueActionMenuItems(trackIds, controller, if (saved != null) QueueOrigin(tab) else QueueOrigin(tab, entry.id)) { menu = false }
            AppMenuItem(stringResource(Res.string.manage_playlists), AppIcon.PLAYLIST_PLUS, enabled = trackIds.isNotEmpty()) { close { picker = true } }
            if (tracks.isNotEmpty()) {
                val favorite = tracks.all { it.favorite }
                AppMenuItem(stringResource(if (favorite) Res.string.library_remove_favorites else Res.string.add_to_favorites),
                    if (favorite) AppIcon.FAVORITE_FILLED else AppIcon.FAVORITE) { close { controller.setFavorite(trackIds, !favorite) } }
            }
            // Albums and playlists share as links; artists, genres and folders are no single item to share.
            if (tab == LibraryTab.ALBUMS || playlist != null) rememberShareLink(controller, shareIds(controller, tracks), entry.title)?.let { share ->
                AppMenuItem(stringResource(Res.string.shares_share_link), AppIcon.SHARE) { close(share) }
            }
            if (tracks.any { it.sources.any { source -> source.kind == SourceKind.SERVER } })
                AppMenuItem(stringResource(Res.string.download), AppIcon.DOWNLOAD) { close {
                    // A downloaded playlist also keeps up with songs added later and shows its progress in Downloads. YouTube playlists
                    // cannot, and downloading one that already does brings back songs removed from its downloads.
                    if (playlist != null && playlist.youTube == null && !playlist.autoDownload) controller.setPlaylistDownload(playlist.id, true)
                    else controller.downloadTracks(trackIds)
                } }
            if (playlist != null) {
                HorizontalDivider()
                val files = LocalPlaylistFiles.current
                PlaylistMenuItems(playlist, tracks, state, controller, exporting, ::close, open = { dialog = it },
                    unfollow = { controller.unfollowYouTubePlaylist(playlist.id) }, export = {
                        scope.launch {
                            exporting = true
                            files.export(playlist, controller) { error = it }
                            exporting = false
                        }
                    })
            }
            if (saved != null) {
                AppMenuItem(stringResource(Res.string.library_overwrite_saved_queue), AppIcon.SAVE,
                    enabled = controller.state.value.queue.entries.isNotEmpty()) { close { overwriting = true } }
                AppMenuItem(stringResource(Res.string.library_remove_saved_queue), AppIcon.REMOVE) { close { controller.removeSavedQueue(saved.id) } }
            }
            AppMenuItem(stringResource(Res.string.library_open), AppIcon.FORWARD) { close(open) }
        }
    }
    if (picker) PlaylistPicker(controller, rememberTracks().first) { picker = false }
    if (playlist != null) PlaylistDialogs(dialog, playlist, state, controller) { dialog = null }
    if (overwriting && saved != null) OverwriteQueueDialog(saved, controller) { overwriting = false }
    // An export can fail behind another page, which the message must not cover.
    if (LocalNavigationActive.current) error?.let { message -> AlertDialog(onDismissRequest = { error = null }, title = { Text(stringResource(Res.string.library_playlist_export)) }, text = { Text(message) },
        confirmButton = { TextButton(onClick = { error = null }) { Text(stringResource(Res.string.done)) } }) }
}
