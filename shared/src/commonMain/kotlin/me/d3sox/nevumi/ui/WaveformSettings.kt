package me.d3sox.nevumi.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.playback.PreparedAudioWaveforms
import me.d3sox.nevumi.playback.WaveformPreparation
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.settings_analyze_songs
import me.d3sox.nevumi.resources.settings_pause_analysis
import me.d3sox.nevumi.resources.settings_pause_preparation
import me.d3sox.nevumi.resources.settings_prepare_all_waveforms
import me.d3sox.nevumi.resources.settings_prepare_automatically_description
import me.d3sox.nevumi.resources.settings_songs_analyzed
import me.d3sox.nevumi.resources.settings_waveforms_cache_note
import me.d3sox.nevumi.resources.settings_waveforms_failed
import me.d3sox.nevumi.resources.settings_waveforms_prepared
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun WaveformSettings(state: AppState, controller: MusicController) {
    val waveforms = LocalAudioWaveforms.current as? PreparedAudioWaveforms ?: return
    val progress by waveforms.preparation.collectAsState()
    SettingsSection(null) {
        SettingsToggle(SettingDefs.prepareAutomatically, stringResource(Res.string.settings_prepare_automatically_description),
            state.preferences.precomputeWaveforms) { enabled ->
            controller.updatePreferences { it.copy(precomputeWaveforms = enabled) }
        }
        SettingsCard(SettingDefs.prepareAllWaveforms.icon, def = SettingDefs.prepareAllWaveforms, settingRow = true) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(Res.string.settings_waveforms_prepared, progress.prepared, progress.total), style = MaterialTheme.typography.bodyLarge)
                if (progress.running && !progress.analyzing) PreparationProgress(state, progress, progress.prepared, progress.total)
                Text(stringResource(Res.string.settings_songs_analyzed, progress.analyzed, progress.analyzable), style = MaterialTheme.typography.bodyLarge)
                if (progress.analyzing) PreparationProgress(state, progress, progress.analyzed, progress.analyzable)
                if (progress.failed > 0) Text(stringResource(Res.string.settings_waveforms_failed, progress.failed), color = MaterialTheme.colorScheme.error)
                FilledTonalButton(onClick = { if (progress.running) waveforms.pause() else waveforms.prepareAll() }, Modifier.fillMaxWidth()) {
                    Icon((if (progress.running) AppIcon.PAUSE else AppIcon.EQUALIZER).vector, null)
                    Spacer(Modifier.width(8.dp)); Text(stringResource(when {
                        progress.analyzing -> Res.string.settings_pause_analysis
                        progress.running -> Res.string.settings_pause_preparation
                        progress.prepared == progress.total && progress.analyzed < progress.total -> Res.string.settings_analyze_songs
                        else -> Res.string.settings_prepare_all_waveforms
                    }))
                }
            }
        }
    }
    SettingsNote(stringResource(Res.string.settings_waveforms_cache_note))
}

/** A bar for [done] of [total] songs above the title of the song that is being worked on. */
@Composable
private fun PreparationProgress(state: AppState, progress: WaveformPreparation, done: Int, total: Int) {
    LinearProgressIndicator(progress = { if (total == 0) 0f else done.toFloat() / total }, Modifier.fillMaxWidth())
    state.tracks.firstOrNull { track -> track.sources.any { it.id == progress.currentSourceId } }?.let {
        Text(it.metadata.title, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
