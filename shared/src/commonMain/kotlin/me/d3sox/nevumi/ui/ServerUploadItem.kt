package me.d3sox.nevumi.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.resources.*
import me.d3sox.nevumi.sftp.ServerUpload
import org.jetbrains.compose.resources.stringResource

/** One upload to the music server in the Transfers page; [connected] while its SFTP directory is the one in use. */
@Composable
internal fun ServerUploadItem(upload: ServerUpload, connected: Boolean, controller: MusicController) {
    var discarding by remember { mutableStateOf(false) }
    val description = stringResource(Res.string.sources_upload_description, upload.title)
    val failure = upload.failure
    Column(Modifier.semantics(mergeDescendants = false) { contentDescription = description }, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(upload.title, style = MaterialTheme.typography.titleMedium)
        upload.path?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        Text(when {
            failure == null -> stringResource(if (upload.running) Res.string.sources_upload_running else Res.string.sources_upload_waiting)
            !connected -> stringResource(Res.string.sources_upload_reconnect_hint)
            else -> failure.ifBlank { stringResource(Res.string.sources_upload_unfinished) }
        }, color = if (failure.isNullOrBlank()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
        if (upload.running) LinearProgressIndicator(Modifier.fillMaxWidth())
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (upload.waiting) JobButton(stringResource(Res.string.sources_cancel_upload), upload.title, AppIcon.CLOSE) { controller.uploadController.cancel(listOf(upload)) }
            if (failure != null && connected) JobButton(stringResource(Res.string.sources_retry_upload), upload.title, AppIcon.REFRESH, ActionStyle.TONAL) {
                controller.uploadController.retry(listOf(upload))
            }
            if (failure != null) JobButton(stringResource(Res.string.sources_discard_upload), upload.title, AppIcon.REMOVE) { discarding = true }
        }
    }
    if (discarding) AlertDialog(onDismissRequest = { discarding = false }, title = { Text(stringResource(Res.string.sources_discard_unfinished_upload_question)) },
        text = { Text(stringResource(Res.string.sources_discard_unfinished_upload_description)) },
        confirmButton = { TextButton(onClick = { discarding = false; controller.uploadController.discard(upload) }) { Text(stringResource(Res.string.sources_discard_upload)) } },
        dismissButton = { TextButton(onClick = { discarding = false }) { Text(stringResource(Res.string.cancel)) } })
}

/** Handles all uploads at once, while there are several to retry or cancel. */
@Composable
internal fun ServerUploadActions(retryable: List<ServerUpload>, waiting: List<ServerUpload>, controller: MusicController) {
    if (retryable.size > 1 || waiting.size > 1) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (retryable.size > 1) ActionButton(stringResource(Res.string.sources_retry_failed_uploads), AppIcon.REFRESH, style = ActionStyle.OUTLINED) { controller.uploadController.retry(retryable) }
        if (waiting.size > 1) ActionButton(stringResource(Res.string.sources_cancel_waiting_uploads), AppIcon.CLOSE, style = ActionStyle.OUTLINED) { controller.uploadController.cancel(waiting) }
    }
}
