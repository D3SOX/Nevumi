package me.d3sox.nevumi.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.queue.QueueAction
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.compose.resources.pluralStringResource

internal class SongSelection {
    var selectedIds by mutableStateOf(emptyList<String>())
        private set
    private var visibleIds = emptyList<String>()
    var active by mutableStateOf(false)
        private set
    /** The page the songs are selected on, which the header above it may not know. */
    var origin = me.d3sox.nevumi.queue.QueueOrigin()
        private set
    val allSelected get() = visibleIds.isNotEmpty() && visibleIds.all { it in selectedIds }
    fun toggle(id: String, visible: List<String>, origin: me.d3sox.nevumi.queue.QueueOrigin) {
        // A song from another page, such as an album opened from search, starts a new selection.
        if (origin != this.origin) selectedIds = emptyList()
        visibleIds = visible.distinct()
        this.origin = origin
        active = true
        selectedIds = if (id in selectedIds) selectedIds - id else selectedIds + id
    }
    fun selectAll() { selectedIds = if (allSelected) emptyList() else visibleIds }
    fun clear() { selectedIds = emptyList(); active = false }
}

internal val LocalSongSelection = compositionLocalOf<SongSelection?> { null }

/** The header while [count] songs are selected; [menuItems] adds to its menu, which each item closes with the given function. */
@Composable
internal fun SelectionHeader(count: Int, allSelected: Boolean, clear: () -> Unit, selectAll: () -> Unit, enqueue: (QueueAction) -> Unit,
    menuItems: @Composable (close: () -> Unit) -> Unit) {
    var actions by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        AppIconButton(AppIcon.CLOSE, stringResource(Res.string.player_clear_selection), onClick = clear)
        Text(pluralStringResource(Res.plurals.player_songs_selected, count, count), Modifier.weight(1f),
            style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        AppIconButton(if (allSelected) AppIcon.SELECT_NONE else AppIcon.SELECT_ALL,
            stringResource(if (allSelected) Res.string.player_select_none else Res.string.select_all), onClick = selectAll)
        AppIconButton(QueueAction.PLAY_NEXT.icon(), stringResource(Res.string.play_next), enabled = count > 0) { enqueue(QueueAction.PLAY_NEXT) }
        AppIconButton(QueueAction.APPEND.icon(), stringResource(Res.string.add_to_queue), enabled = count > 0) { enqueue(QueueAction.APPEND) }
        Box {
            AppIconButton(AppIcon.MORE, stringResource(Res.string.player_selection_actions), enabled = count > 0) { actions = true }
            DropdownMenu(actions, { actions = false }) {
                AppMenuItem(text = { Text(stringResource(Res.string.play_after)) }, leadingIcon = { Icon(AppIcon.PLAY_AFTER.vector, null) },
                    onClick = { actions = false; enqueue(QueueAction.PLAY_AFTER) })
                menuItems { actions = false }
            }
        }
    }
}

@Composable
internal fun SongSelectionHeader(selection: SongSelection, controller: MusicController) {
    val state by (LocalSteadyState.current ?: controller.state).collectAsState()
    val catalog = rememberDerived(null, emptyList(), listOf(state.tracks)) { state.tracks.associateBy { it.id } }
    val tracks = selection.selectedIds.mapNotNull(catalog::get)
    var editing by remember { mutableStateOf(false) }
    var playlistPicker by remember { mutableStateOf(false) }
    fun enqueue(operation: QueueAction) { controller.enqueue(tracks.map { it.id }, operation, selection.origin); selection.clear() }
    SelectionHeader(tracks.size, selection.allSelected, selection::clear, selection::selectAll, ::enqueue) { close ->
        AppMenuItem(text = { Text(stringResource(Res.string.player_add_to_playlist)) }, leadingIcon = { Icon((if (tracks.all { track ->
            track.id in state.playlistTrackIds }) AppIcon.PLAYLIST_CHECK else AppIcon.PLAYLIST_PLUS).vector, null) },
            onClick = { playlistPicker = true; close() })
        val favorite = !tracks.all { it.favorite }
        AppMenuItem(text = { Text(stringResource(if (favorite) Res.string.add_to_favorites else Res.string.player_remove_from_favorites)) },
            leadingIcon = { Icon(AppIcon.FAVORITE.vector, null) }, onClick = {
                controller.setFavorite(tracks.map { it.id }, favorite); close(); selection.clear()
            })
        if (tracks.all { controller.editableCopies(it).isNotEmpty() })
            AppMenuItem(text = { Text(stringResource(Res.string.edit_tags)) }, leadingIcon = { Icon(AppIcon.EDIT.vector, null) },
                onClick = { editing = true; close() })
        if (tracks.any { track -> track.sources.any { it.kind == SourceKind.SERVER } })
            AppMenuItem(text = { Text(stringResource(Res.string.download)) }, leadingIcon = { Icon(AppIcon.DOWNLOAD.vector, null) }, onClick = {
                controller.downloadTracks(tracks.filter { track -> track.sources.any { it.kind == SourceKind.SERVER } }.map { it.id })
                close(); selection.clear()
            })
    }
    if (editing) BulkTagEditor(tracks, controller) { editing = false }
    if (playlistPicker) PlaylistPicker(controller, tracks.map { it.id }) { playlistPicker = false }
}
