package me.d3sox.nevumi.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import me.d3sox.nevumi.navidrome.ServerRefreshProgress
import me.d3sox.nevumi.navidrome.ServerRefreshStage
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun ServerRefreshStatus(progress: ServerRefreshProgress, cancel: () -> Unit, dismiss: () -> Unit,
    modifier: Modifier = Modifier) {
    var slow by remember(progress) { mutableStateOf(false) }
    LaunchedEffect(progress) {
        if (progress.running) { delay(10_000); slow = true }
    }
    val title = when (progress.stage) {
        ServerRefreshStage.CONNECTING -> stringResource(Res.string.sources_refresh_stage_connecting)
        ServerRefreshStage.SCANNING -> stringResource(Res.string.sources_refresh_stage_scanning)
        ServerRefreshStage.WAITING -> stringResource(Res.string.sources_refresh_stage_waiting)
        ServerRefreshStage.SONGS -> stringResource(Res.string.sources_refresh_stage_songs)
        ServerRefreshStage.FILES -> stringResource(Res.string.sources_refresh_stage_files)
        ServerRefreshStage.IMPORTING -> stringResource(Res.string.sources_refresh_stage_importing)
        ServerRefreshStage.PLAYLISTS -> stringResource(Res.string.sources_refresh_stage_playlists)
        ServerRefreshStage.ARTWORK -> stringResource(Res.string.sources_refresh_stage_artwork)
        ServerRefreshStage.MATCHING -> stringResource(Res.string.sources_refresh_stage_matching)
        ServerRefreshStage.COMPLETE -> stringResource(Res.string.sources_refresh_stage_complete)
        ServerRefreshStage.CANCELLED -> stringResource(Res.string.sources_refresh_stage_cancelled)
        ServerRefreshStage.FAILED -> stringResource(Res.string.sources_refresh_stage_failed)
    }
    val count = when (progress.stage) {
        ServerRefreshStage.SONGS -> stringResource(Res.string.sources_refresh_received, countLabel(progress.processed, Res.plurals.songs))
        ServerRefreshStage.FILES -> stringResource(Res.string.sources_refresh_received, countLabel(progress.processed, Res.plurals.sources_files))
        ServerRefreshStage.IMPORTING -> stringResource(Res.string.sources_refresh_saved, progress.processed, countLabel(progress.total ?: 0, Res.plurals.songs))
        ServerRefreshStage.PLAYLISTS -> progress.total?.let { stringResource(Res.string.sources_refresh_checked, progress.processed, countLabel(it, Res.plurals.playlists)) }
        // Covers the device already holds are only checked, so the downloads show how much of the step is network time.
        ServerRefreshStage.ARTWORK -> progress.total?.let { stringResource(Res.string.sources_refresh_checked_downloaded, progress.processed,
            countLabel(it, Res.plurals.sources_covers), progress.downloaded) }
        ServerRefreshStage.COMPLETE -> stringResource(Res.string.sources_refresh_updated, countLabel(progress.processed, Res.plurals.songs))
        ServerRefreshStage.CANCELLED -> stringResource(Res.string.sources_refresh_cancelled_description)
        else -> null
    }
    val skippedPlaylists = progress.skippedPlaylists.takeIf { it > 0 }?.let { countLabel(it, Res.plurals.playlists) }
    val skippedCovers = progress.skippedCovers.takeIf { it > 0 }?.let { countLabel(it, Res.plurals.sources_covers) }
    val skipped = if (skippedPlaylists != null && skippedCovers != null)
        stringResource(Res.string.sources_refresh_skipped_both, skippedPlaylists, skippedCovers) else skippedPlaylists ?: skippedCovers
    Surface(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium,
        color = if (progress.stage == ServerRefreshStage.FAILED) MaterialTheme.colorScheme.errorContainer
            else MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            count?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            skipped?.let { Text(stringResource(Res.string.sources_refresh_skipped, it), style = MaterialTheme.typography.bodyMedium) }
            progress.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            if (progress.running) {
                val barDescription = stringResource(Res.string.sources_library_refresh_progress)
                val bar = Modifier.fillMaxWidth().semantics { contentDescription = barDescription }
                val total = progress.total
                if (total != null && total > 0) LinearProgressIndicator(
                    progress = { (progress.processed.toFloat() / total).coerceIn(0f, 1f) }, modifier = bar)
                else LinearProgressIndicator(bar)
                if (slow) Text(stringResource(Res.string.sources_refresh_slow),
                    style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = cancel) { Text(stringResource(Res.string.sources_cancel_refresh)) }
            } else TextButton(onClick = dismiss) { Text(stringResource(Res.string.sources_dismiss)) }
        }
    }
}
