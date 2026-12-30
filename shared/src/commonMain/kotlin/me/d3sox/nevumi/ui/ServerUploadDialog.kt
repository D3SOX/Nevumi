package me.d3sox.nevumi.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.sftp.isServerPath
import kotlinx.coroutines.CancellationException
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun ServerUploadDialog(track: Track, controller: MusicController, dismiss: () -> Unit) {
    var original by remember { mutableStateOf<String?>(null) }
    var path by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val readFailed = stringResource(Res.string.sources_local_file_read_failed)
    LaunchedEffect(track.id) {
        try {
            path = controller.uploadController.defaultPath(track)
            original = path
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message ?: readFailed }
    }
    val loading = original == null && error == null
    val valid = original != null && isServerPath(path) && path.substringAfterLast('.').equals(original?.substringAfterLast('.'), ignoreCase = true)
    UploadDialog(track.metadata.title, controller, valid, { controller.uploadController.upload(listOf(track), path); dismiss() }, dismiss) {
        Text(stringResource(Res.string.sources_upload_intro))
        OutlinedTextField(path, { path = it }, label = { Text(stringResource(Res.string.sources_server_filename)) }, enabled = !loading,
            isError = !loading && !valid, singleLine = true,
            supportingText = { Text(stringResource(Res.string.sources_server_filename_hint)) }, modifier = Modifier.fillMaxWidth())
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

/** Asks before uploading several [tracks] to their default paths; [skipped] others were selected but cannot be uploaded. */
@Composable
internal fun ServerUploadsDialog(tracks: List<Track>, skipped: Int, controller: MusicController, upload: () -> Unit, dismiss: () -> Unit) {
    val folder = (LocalSteadyState.current ?: controller.state).collectAsState().value.preferences.uploadFolder
    UploadDialog(countLabel(tracks.size, Res.plurals.songs), controller, valid = true, upload, dismiss) {
        Text(if (folder.isEmpty()) stringResource(Res.string.sources_uploads_intro_no_folder) else stringResource(Res.string.sources_uploads_intro, folder))
        if (skipped > 0) Text(pluralStringResource(Res.plurals.sources_uploads_skipped, skipped, skipped))
    }
}

@Composable
private fun UploadDialog(heading: String, controller: MusicController, valid: Boolean, upload: () -> Unit, dismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit) {
    val state by (LocalSteadyState.current ?: controller.state).collectAsState()
    KeyboardAlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(Res.string.upload_to_server)) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(heading, style = MaterialTheme.typography.titleMedium)
            state.sftp?.let { Text("${it.libraryName} · ${it.connection.host}") }
            content()
        }
    }, confirmButton = { TextButton(enabled = valid, onClick = upload) { Text(stringResource(Res.string.sources_upload)) } },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(Res.string.cancel)) } })
}
