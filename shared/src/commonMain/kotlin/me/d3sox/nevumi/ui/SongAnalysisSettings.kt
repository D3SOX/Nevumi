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
import me.d3sox.nevumi.resources.settings_pause_analysis
import me.d3sox.nevumi.resources.settings_pause_preparation
import me.d3sox.nevumi.resources.settings_prepare_all_songs
import me.d3sox.nevumi.resources.settings_prepare_automatically_description
import me.d3sox.nevumi.resources.settings_song_analysis_note
import me.d3sox.nevumi.resources.settings_songs_analyzed
import me.d3sox.nevumi.resources.settings_sound
import me.d3sox.nevumi.resources.settings_sound_description
import me.d3sox.nevumi.resources.settings_waveforms
import me.d3sox.nevumi.resources.settings_waveforms_description
import me.d3sox.nevumi.resources.settings_waveforms_failed
import me.d3sox.nevumi.resources.settings_waveforms_prepared
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun SongAnalysisSettings(state: AppState, controller: MusicController) {
    val waveforms = LocalAudioWaveforms.current as? PreparedAudioWaveforms ?: return
    val progress by waveforms.preparation.collectAsState()
    SettingsSection(null) {
        SettingsToggle(SettingDefs.prepareAutomatically, stringResource(Res.string.settings_prepare_automatically_description),
            state.preferences.precomputeWaveforms) { enabled ->
            controller.updatePreferences { it.copy(precomputeWaveforms = enabled) }
        }
        AnalysisStep(AppIcon.WAVEFORM, stringResource(Res.string.settings_waveforms), stringResource(Res.string.settings_waveforms_description),
            stringResource(Res.string.settings_waveforms_prepared, progress.prepared, progress.total),
            if (progress.running && !progress.analyzing) progress.prepared.toFloat() / progress.total.coerceAtLeast(1) else null, currentTitle(state, progress)) {
            if (progress.failed > 0) Text(stringResource(Res.string.settings_waveforms_failed, progress.failed),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        }
        AnalysisStep(AppIcon.RADIO, stringResource(Res.string.settings_sound), stringResource(Res.string.settings_sound_description),
            stringResource(Res.string.settings_songs_analyzed, progress.analyzed, progress.analyzable),
            if (progress.analyzing) progress.analyzed.toFloat() / progress.analyzable.coerceAtLeast(1) else null, currentTitle(state, progress))
        SettingsCard(if (progress.running) AppIcon.PAUSE else SettingDefs.prepareAllSongs.icon,
            onClick = { if (progress.running) waveforms.pause() else waveforms.prepareAll() }, def = SettingDefs.prepareAllSongs, settingRow = true) {
            Text(stringResource(when {
                progress.analyzing -> Res.string.settings_pause_analysis
                progress.running -> Res.string.settings_pause_preparation
                else -> Res.string.settings_prepare_all_songs
            }), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        }
    }
    SettingsNote(stringResource(Res.string.settings_song_analysis_note))
}

/** The title of the song that is being worked on. */
private fun currentTitle(state: AppState, progress: WaveformPreparation): String? = progress.currentSourceId?.let { id ->
    state.tracks.firstOrNull { track -> track.sources.any { it.id == id } }?.metadata?.title
}

/** What one step of the analysis is for and how far it is, with a bar and the [song] being worked on while it runs. */
@Composable
private fun AnalysisStep(icon: AppIcon, title: String, description: String, count: String, done: Float?, song: String?, extra: @Composable () -> Unit = {}) {
    SettingsCard(icon) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(count, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodyMedium)
            if (done != null) {
                LinearProgressIndicator(progress = { done }, Modifier.fillMaxWidth().padding(vertical = 8.dp))
                Text(song.orEmpty(), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            extra()
        }
    }
}
