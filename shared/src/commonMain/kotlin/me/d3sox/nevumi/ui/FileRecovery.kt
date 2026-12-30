package me.d3sox.nevumi.ui

import kotlinx.coroutines.Job
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import kotlinx.coroutines.launch
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun FileRecovery(state: AppState, controller: MusicController, dismiss: () -> Unit) {
    var working by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun run(action: () -> Job) {
        working = true
        scope.launch {
            action().join()
            working = false
            if (!controller.state.value.fileEdits.needsReview()) dismiss()
        }
    }
    SettingsScreen(onDismissRequest = { if (!working) dismiss() }, title = { Text(stringResource(Res.string.sources_file_recovery)) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(stringResource(Res.string.sources_file_recovery_intro))
            Text(stringResource(Res.string.sources_file_recovery_restore_hint))
            state.fileEdits.filter { it.needsReview }.forEach { edit ->
                val track = state.tracks.firstOrNull { it.id == edit.trackId }
                Text(track?.metadata?.title ?: stringResource(Res.string.sources_music_file), style = MaterialTheme.typography.titleMedium)
                track?.metadata?.artist?.takeIf { it.isNotBlank() }?.let { Text(it) }
                track?.metadata?.folder?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                if (edit.needsRecovery) ActionButton(stringResource(Res.string.sources_restore_original_file), AppIcon.UNDO, enabled = !working) {
                    run { controller.restoreOriginalFile(edit.id) }
                }
                else {
                    Text(stringResource(Res.string.sources_file_unchanged))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ActionButton(stringResource(Res.string.sources_apply_prepared_edit), AppIcon.CHECK, enabled = !working) {
                            run { controller.applyFileEdit(edit.id) }
                        }
                        ActionButton(stringResource(Res.string.sources_discard_prepared_edit), AppIcon.REMOVE, enabled = !working, style = ActionStyle.DESTRUCTIVE) {
                            run { controller.discardFileEdit(edit.id) }
                        }
                    }
                }
            }
            if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }, busy = working)
}
