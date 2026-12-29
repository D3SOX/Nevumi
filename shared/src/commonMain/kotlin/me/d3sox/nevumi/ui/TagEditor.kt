package me.d3sox.nevumi.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.app.FileEditTarget
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.library.TrackMetadata
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.compose.resources.getString

@Composable
internal fun TagEditor(track: Track, controller: MusicController, dismiss: () -> Unit) {
    val state by (LocalSteadyState.current ?: controller.state).collectAsState()
    var saving by remember { mutableStateOf(false) }
    var original by remember(track.id) { mutableStateOf<TrackMetadata?>(null) }
    var loadError by remember(track.id) { mutableStateOf<String?>(null) }
    // The library's tags show until the file's are read; only then can the fields change.
    val shown = original ?: track.metadata
    var title by remember(track.id, shown) { mutableStateOf(shown.title) }
    var artist by remember(track.id, shown) { mutableStateOf(shown.artist) }
    var album by remember(track.id, shown) { mutableStateOf(shown.album) }
    var albumArtist by remember(track.id, shown) { mutableStateOf(shown.albumArtist) }
    var genres by remember(track.id, shown) { mutableStateOf(shown.genres.joinToString("; ")) }
    var number by remember(track.id, shown) { mutableStateOf(shown.trackNumber.takeIf { it > 0 }?.toString().orEmpty()) }
    var disc by remember(track.id, shown) { mutableStateOf(shown.discNumber.toString()) }
    var year by remember(track.id, shown) { mutableStateOf(shown.year.takeIf { it > 0 }?.toString().orEmpty()) }
    LaunchedEffect(track.id) {
        try { original = controller.fileTags(track.id) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { loadError = error.message ?: getString(Res.string.library_music_file_unreadable) }
    }
    val scope = rememberCoroutineScope()
    val yearValid = year.isBlank() || year.toIntOrNull() in 1..9999
    val editable = original != null && !saving
    val valid = original != null && title.isNotBlank() && (number.isBlank() || (number.toIntOrNull() ?: -1) >= 0) && (disc.toIntOrNull() ?: 0) > 0 && yearValid
    KeyboardAlertDialog(onDismissRequest = { if (!saving) dismiss() }, title = { Text(stringResource(Res.string.edit_tags)) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val copies = controller.editableCopies(track)
            Text(stringResource(when {
                copies.size > 1 -> Res.string.library_save_all_tags_description
                FileEditTarget.SERVER in copies -> Res.string.library_save_server_tags_description
                else -> Res.string.library_save_tags_description
            }))
            if (controller.hasReadOnlyServerCopy(track)) Text(stringResource(Res.string.library_server_copy_unchanged))
            if (original == null && loadError == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            loadError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            OutlinedTextField(title, { title = it }, label = { Text(stringResource(Res.string.title)) }, singleLine = true,
                enabled = editable, isError = title.isBlank(), modifier = Modifier.fillMaxWidth())
            OutlinedTextField(artist, { artist = it }, label = { Text(stringResource(Res.string.artist)) }, singleLine = true, enabled = editable, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(album, { album = it }, label = { Text(stringResource(Res.string.album)) }, singleLine = true, enabled = editable, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(albumArtist, { albumArtist = it }, label = { Text(stringResource(Res.string.album_artist)) }, singleLine = true, enabled = editable, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(year, { year = it }, label = { Text(stringResource(Res.string.year)) }, singleLine = true, enabled = editable,
                isError = !yearValid, supportingText = { Text(stringResource(Res.string.library_year_hint)) }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(genres, { genres = it }, label = { Text(stringResource(Res.string.genres)) },
                supportingText = { Text(stringResource(Res.string.library_genres_hint)) }, singleLine = true, enabled = editable, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(number, { number = it }, label = { Text(stringResource(Res.string.library_track_number)) }, singleLine = true, enabled = editable,
                isError = number.isNotBlank() && (number.toIntOrNull() ?: -1) < 0, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(disc, { disc = it }, label = { Text(stringResource(Res.string.library_disc_number)) }, singleLine = true, enabled = editable,
                isError = (disc.toIntOrNull() ?: 0) <= 0, modifier = Modifier.fillMaxWidth())
            if (saving) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }, confirmButton = {
        TextButton(enabled = valid && !saving, onClick = {
            saving = true
            scope.launch {
                val saved = controller.editTags(track.id, requireNotNull(original).copy(title = title.trim(), artist = artist.trim(), album = album.trim(),
                    albumArtist = albumArtist.trim(), genres = genres.split(';').map { it.trim() }.filter { it.isNotEmpty() },
                    trackNumber = number.toIntOrNull() ?: 0, discNumber = disc.toInt(), year = year.toIntOrNull() ?: 0)).await()
                saving = false
                if (saved) dismiss()
            }
        }) { Text(stringResource(Res.string.library_save_changes)) }
    }, dismissButton = { TextButton(enabled = !saving, onClick = dismiss) { Text(stringResource(Res.string.cancel)) } })
}
