package me.d3sox.nevumi.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.backup.BackupService
import me.d3sox.nevumi.backup.BackupSection
import me.d3sox.nevumi.backup.RestoreSummary
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** The Backup settings group: exporting a backup file and restoring one, each choosing which sections to include, with a summary after a restore. */
@Composable
internal fun BackupSettings(controller: MusicController) {
    val backups = controller.backupController
    val files = LocalBackupFiles.current
    val version = appVersion()
    val status by backups.status.collectAsState()
    val lastExportedAt by backups.lastExportedAt.collectAsState(initial = null)
    var choosingExport by remember { mutableStateOf(false) }
    val working = stringResource(Res.string.backup_in_progress)
    SettingsSection(stringResource(Res.string.settings_section_backup)) {
        SettingsLink(SettingDefs.exportBackup, when {
            status.working -> working
            lastExportedAt != null -> stringResource(Res.string.settings_status_last_backup, formatListenTime(requireNotNull(lastExportedAt)))
            else -> stringResource(Res.string.backup_never_exported)
        }) { if (!status.working) choosingExport = true }
        SettingsLink(SettingDefs.restoreBackup, if (status.working) working else stringResource(Res.string.backup_restore_description)) {
            if (!status.working) backups.open(files)
        }
    }
    if (choosingExport) BackupSectionsDialog(Res.string.backup_choose_export, BackupSection.entries.toSet(), Res.string.backup_export,
        Res.string.backup_export_empty, onDismiss = { choosingExport = false }) { sections ->
        choosingExport = false
        backups.export(files, version, sections)
    }
    status.opened?.let { opened ->
        BackupSectionsDialog(Res.string.backup_choose_restore, opened.sections, Res.string.backup_restore, Res.string.backup_restore_empty,
            description = Res.string.backup_restore_text, onDismiss = backups::cancelRestore, onConfirm = backups::restore)
    }
    status.summary?.let { summary ->
        AlertDialog(onDismissRequest = backups::dismissSummary,
            title = { Text(stringResource(Res.string.backup_notice_restored)) },
            text = { RestoreSummaryContent(summary) },
            confirmButton = { TextButton(onClick = backups::dismissSummary) { Text(stringResource(Res.string.done)) } })
    }
}

/** Chooses which of [available] to export or restore, all of them at first. */
@Composable
private fun BackupSectionsDialog(title: StringResource, available: Set<BackupSection>, confirm: StringResource, empty: StringResource,
    description: StringResource? = null, onDismiss: () -> Unit, onConfirm: (Set<BackupSection>) -> Unit) {
    var selected by remember(available) { mutableStateOf(available) }
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                description?.let { Text(stringResource(it), Modifier.padding(bottom = 8.dp), style = MaterialTheme.typography.bodyMedium) }
                if (available.isEmpty()) Text(stringResource(Res.string.backup_restore_nothing))
                BackupSection.entries.filter { it in available }.forEach { section ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                        value = section in selected, role = Role.Checkbox,
                        onValueChange = { checked -> selected = if (checked) selected + section else selected - section }),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(section.label()), Modifier.weight(1f))
                        Checkbox(section in selected, onCheckedChange = null)
                    }
                }
                if (selected.isEmpty() && available.isNotEmpty()) Text(stringResource(empty),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = { TextButton(enabled = selected.isNotEmpty(), onClick = { onConfirm(selected) }) { Text(stringResource(confirm)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.cancel)) } })
}

private fun BackupSection.label() = when (this) {
    BackupSection.SETTINGS -> Res.string.settings
    BackupSection.PLAYLISTS -> Res.string.playlists
    BackupSection.SAVED_QUEUES -> Res.string.saved_queues
    BackupSection.FAVORITES -> Res.string.favorites
    BackupSection.RATINGS -> Res.string.backup_section_ratings
    BackupSection.LISTENING_HISTORY -> Res.string.backup_section_listening_history
    BackupSection.SERVICE_PROFILES -> Res.string.backup_section_service_profiles
    BackupSection.EQUALIZER_PROFILES -> Res.string.backup_section_equalizer_profiles
    BackupSection.DOWNLOADS -> Res.string.downloads
}

@Composable
private fun RestoreSummaryContent(summary: RestoreSummary) {
    val rows = listOfNotNull(
        if (summary.settings) Res.string.settings to stringResource(Res.string.backup_summary_settings_restored) else null,
        count(Res.string.backup_summary_favorites, summary.favorites),
        count(Res.string.backup_summary_ratings, summary.ratings),
        count(Res.string.backup_summary_playlists_added, summary.playlistsAdded),
        count(Res.string.backup_summary_playlists_merged, summary.playlistsMerged),
        count(Res.string.saved_queues, summary.savedQueues),
        count(Res.string.backup_summary_listens, summary.listens),
        count(Res.string.backup_section_equalizer_profiles, summary.equalizerProfiles),
        count(Res.string.backup_summary_scrobbling, summary.scrobblingProfiles),
        count(Res.string.backup_summary_playlist_downloads, summary.playlistDownloads),
        count(Res.string.backup_summary_song_downloads, summary.songDownloads),
        if (summary.soundCloud) Res.string.sources_soundcloud_downloads to stringResource(Res.string.backup_summary_soundcloud_restored) else null,
    )
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Playlists left out, or kept or restored without some songs, mean the backup is not all here.
        if (rows.isEmpty() && summary.playlistsSkipped == 0 && summary.serverPlaylistsLackingSongs == 0 && summary.unmatchedTracks == 0)
            Text(stringResource(Res.string.backup_summary_nothing))
        rows.forEach { (label, value) -> SummaryRow(stringResource(label), value) }
        ExplainedRow(Res.string.backup_summary_playlists_skipped, Res.string.backup_summary_playlists_skipped_description, summary.playlistsSkipped)
        ExplainedRow(Res.string.backup_summary_server_playlists, Res.string.backup_summary_server_playlists_description,
            summary.serverPlaylistsLackingSongs)
        ExplainedRow(Res.string.backup_summary_unmatched, Res.string.backup_summary_unmatched_description, summary.unmatchedTracks)
        if (summary.signInRequired.isNotEmpty()) {
            Text(stringResource(Res.string.backup_summary_sign_in), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
            summary.signInRequired.forEach { SummaryRow(stringResource(it.service.label()), it.account) }
        }
    }
}

private fun count(label: StringResource, value: Int) = if (value > 0) label to value.toString() else null

/** A count that needs a word on what to do about it. */
@Composable
private fun ExplainedRow(label: StringResource, description: StringResource, value: Int) {
    if (value <= 0) return
    SummaryRow(stringResource(label), value.toString())
    Text(stringResource(description), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun SummaryRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun BackupService.label() = when (this) {
    BackupService.MUSIC_SERVER -> Res.string.music_server
    BackupService.SFTP -> Res.string.server_files_sftp
    BackupService.LISTENBRAINZ -> Res.string.backup_service_listenbrainz
    BackupService.LASTFM -> Res.string.backup_service_lastfm
}
