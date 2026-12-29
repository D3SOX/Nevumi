package me.d3sox.nevumi.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.playlists.Playlist
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

/** What a playlist's menu opens. Only one of them is open at a time. */
internal enum class PlaylistDialog { EDIT, RULES, DELETE, PUBLISH, CONFLICT }

/** Whether the connected server can take over this playlist: it has every one of its songs, [tracks]. */
private fun Playlist.publishable(tracks: List<Track>, state: AppState): Boolean {
    val server = state.server ?: return false
    return this.server == null && rule == null && youTube == null && tracks.size == trackIds.size &&
        tracks.all { track -> track.sources.any { it.isOnServer(server.serverId) } }
}

/** The actions for a playlist and its [tracks], in the list's menu and on the open playlist. [close] closes the menu before an action runs. */
@Composable
internal fun PlaylistMenuItems(playlist: Playlist, tracks: List<Track>, state: AppState, controller: MusicController, exporting: Boolean, close: (() -> Unit) -> Unit,
    export: () -> Unit, open: (PlaylistDialog) -> Unit, unfollow: () -> Unit, rearrange: (() -> Unit)? = null) {
    val youTube = playlist.youTube
    if (youTube != null) {
        val openLink = rememberLinkOpener(controller)
        AppMenuItem(stringResource(Res.string.sources_open_on_youtube_music), AppIcon.OPEN_EXTERNAL) { close { openLink(youTube.url) } }
        // Removing a followed playlist offers to undo it instead of asking first; YouTube Music keeps it either way.
        AppMenuItem(stringResource(Res.string.sources_remove_from_library), AppIcon.REMOVE) { close(unfollow) }
    } else if (playlist.server?.canEditMetadata(state.server) != false) {
        AppMenuItem(stringResource(Res.string.library_edit_playlist), AppIcon.EDIT) { close { open(PlaylistDialog.EDIT) } }
        AppMenuItem(stringResource(Res.string.library_delete_playlist), AppIcon.REMOVE) { close { open(PlaylistDialog.DELETE) } }
    }
    AppMenuItem(stringResource(Res.string.export_m3u), AppIcon.DOWNLOAD, enabled = !exporting) { close(export) }
    if (rearrange != null) AppMenuItem(stringResource(Res.string.library_rearrange), AppIcon.DRAG) { close(rearrange) }
    if (playlist.rule != null) AppMenuItem(stringResource(Res.string.edit_rules), AppIcon.EDIT) { close { open(PlaylistDialog.RULES) } }
    if (playlist.publishable(tracks, state))
        AppMenuItem(stringResource(Res.string.library_publish_to_server), AppIcon.CLOUD) { close { open(PlaylistDialog.PUBLISH) } }
    if (playlist.conflict != null) AppMenuItem(stringResource(Res.string.library_resolve_conflict), AppIcon.UNDO) { close { open(PlaylistDialog.CONFLICT) } }
}

@Composable
internal fun PlaylistDialogs(dialog: PlaylistDialog?, playlist: Playlist, state: AppState, controller: MusicController, deleted: () -> Unit = {}, dismiss: () -> Unit) {
    when (dialog) {
        null -> Unit
        PlaylistDialog.EDIT -> EditPlaylistDialog(playlist, state, controller, dismiss)
        PlaylistDialog.RULES -> SmartPlaylistDialog(state, controller, playlist, dismiss)
        PlaylistDialog.DELETE -> AlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(Res.string.library_delete_named, playlist.name)) },
            text = { Text(stringResource(if (playlist.server != null) Res.string.library_delete_server_playlist_description else Res.string.library_delete_playlist_description)) },
            confirmButton = { TextButton(onClick = { controller.deletePlaylist(playlist.id); dismiss(); deleted() }) { Text(stringResource(Res.string.delete)) } },
            dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(Res.string.cancel)) } })
        PlaylistDialog.PUBLISH -> AlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(Res.string.library_publish_named, playlist.name)) },
            text = { Text(stringResource(Res.string.library_publish_description)) },
            confirmButton = { TextButton(onClick = { controller.publishPlaylist(playlist.id); dismiss() }) { Text(stringResource(Res.string.library_publish)) } },
            dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(Res.string.cancel)) } })
        PlaylistDialog.CONFLICT -> playlist.conflict?.let { conflict ->
            fun resolve(keepLocal: Boolean) { controller.resolvePlaylistConflict(playlist.id, keepLocal); dismiss() }
            AlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(Res.string.library_playlist_changed_on_server)) }, text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(if (conflict.deletionRequested) stringResource(Res.string.library_deletion_requested)
                        else stringResource(Res.string.library_your_version, playlist.name, countLabel(playlist.trackIds.size, Res.plurals.songs)))
                    Text(stringResource(Res.string.library_server_version, conflict.name, countLabel(conflict.trackIds.size, Res.plurals.songs)))
                    Text(stringResource(Res.string.library_choose_version))
                }
            }, confirmButton = { TextButton(onClick = { resolve(true) }) {
                Text(stringResource(if (conflict.deletionRequested) Res.string.library_delete_server_playlist else Res.string.library_keep_my_version))
            } }, dismissButton = { TextButton(onClick = { resolve(false) }) { Text(stringResource(Res.string.library_use_server_version)) } })
        }
    }
}

/** Saves [playlist] as an M3U file and returns whether there is one now. [failed] gets a message to show. */
internal suspend fun PlaylistFiles.export(playlist: Playlist, controller: MusicController, failed: (String) -> Unit): Boolean = try {
    val filename = playlist.name.map { if (it in "/\\" || it.code < 32) '_' else it }.joinToString("").take(120) + ".m3u8"
    save(filename, controller.exportM3u(playlist.id))
} catch (cancelled: CancellationException) { throw cancelled }
catch (error: Exception) { failed(error.message ?: getString(Res.string.library_playlist_export_failed)); false }
