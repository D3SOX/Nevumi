package me.d3sox.nevumi.ui

import me.d3sox.nevumi.settings.bitPerfect
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MAX_SLEEP_TIMER_MINUTES
import me.d3sox.nevumi.app.MusicController
import kotlinx.coroutines.delay
import kotlin.math.roundToInt
import kotlin.time.Clock
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun PlaybackQuickSettings(state: AppState, controller: MusicController, audioEffects: () -> Unit, customize: () -> Unit, close: () -> Unit) {
    // Opt out of the platform's narrow default width so the sliders get room on phones.
    AlertDialog(onDismissRequest = close, modifier = Modifier.padding(horizontal = 16.dp).widthIn(max = 560.dp).fillMaxWidth(),
        properties = DialogProperties(usePlatformDefaultWidth = false), title = { Text(stringResource(Res.string.player_playback_settings)) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            OutlinedButton(onClick = audioEffects, modifier = Modifier.fillMaxWidth()) {
                Icon(AppIcon.EQUALIZER.vector, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(12.dp))
                Text(stringResource(Res.string.audio_effects))
            }
            OutlinedButton(onClick = customize, modifier = Modifier.fillMaxWidth()) {
                Icon(AppIcon.LAYOUT.vector, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(12.dp))
                Text(stringResource(Res.string.customize_now_playing))
            }
            if (!state.preferences.bitPerfect(controller.engine.supportsBitPerfectOutput)) {
                SettingsToggle(SettingDefs.automix, automixDescription(state.preferences),
                    state.preferences.automix) { enabled -> controller.updatePreferences { it.copy(automix = enabled) } }
                SettingsSlider(SettingDefs.crossfade, state.preferences.crossfadeDurationMs / 1_000f, 0f..12f, 11,
                    format = { crossfadeLabel(it) }) { seconds ->
                    controller.updatePreferences { it.copy(crossfadeDurationMs = seconds.roundToInt() * 1_000L) }
                }
            }
            SettingsToggle(SettingDefs.gapless, stringResource(Res.string.settings_gapless_playback_description),
                state.preferences.gaplessPlayback) { enabled -> controller.updatePreferences { it.copy(gaplessPlayback = enabled) } }
            SettingsToggle(SettingDefs.smartShuffle, stringResource(Res.string.settings_smart_shuffle_description),
                state.preferences.smartShuffle) { enabled -> controller.updatePreferences { it.copy(smartShuffle = enabled) } }
            if (milkDropBackgroundSupported) {
                val milkDrop = state.preferences.milkDrop
                fun visualizer(update: (me.d3sox.nevumi.visualizer.MilkDropSettings) -> me.d3sox.nevumi.visualizer.MilkDropSettings) =
                    controller.updatePreferences { it.copy(milkDrop = update(it.milkDrop)) }
                SettingsToggle(stringResource(Res.string.player_visualizer_background), AppIcon.VISUALIZER, stringResource(Res.string.player_visualizer_background_text),
                    milkDrop.background) { enabled -> visualizer { it.copy(background = enabled) } }
                if (milkDrop.background) {
                    SettingsSlider(stringResource(Res.string.player_dim_background), AppIcon.DARK_THEME, milkDrop.backgroundDim, 0f..1f, 19,
                        input = SliderInput.Percent, format = { "${(it * 100).roundToInt()}%" }) { dim -> visualizer { it.copy(backgroundDim = dim) } }
                    SettingsSlider(stringResource(Res.string.player_blur_background), AppIcon.THEME, milkDrop.backgroundBlur, 0f..1f, 19,
                        input = SliderInput.Percent, format = { "${(it * 100).roundToInt()}%" }) { blur -> visualizer { it.copy(backgroundBlur = blur) } }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(Res.string.player_sleep_timer), style = MaterialTheme.typography.titleSmall)
                SleepTimerControls(state, controller)
            }
        }
    }, confirmButton = { TextButton(onClick = close) { Text(stringResource(Res.string.done)) } })
}

@Composable
internal fun SleepTimerDialog(state: AppState, controller: MusicController, close: () -> Unit) {
    AlertDialog(onDismissRequest = close, modifier = Modifier.padding(horizontal = 16.dp).widthIn(max = 560.dp).fillMaxWidth(),
        properties = DialogProperties(usePlatformDefaultWidth = false), title = { Text(stringResource(Res.string.player_sleep_timer)) },
        text = { Box(Modifier.verticalScroll(rememberScrollState())) { SleepTimerControls(state, controller) } },
        confirmButton = { TextButton(onClick = close) { Text(stringResource(Res.string.done)) } })
}

@Composable
private fun SleepTimerControls(state: AppState, controller: MusicController) {
    val deadline = state.sleepTimerEndsAt
    val remaining by produceState(0L, deadline) {
        while (deadline != null) {
            value = (deadline - Clock.System.now().toEpochMilliseconds()).coerceAtLeast(0)
            delay(1_000)
        }
    }
    var customMinutes by remember { mutableStateOf<String?>(null) }
    // Fixed rows of equal buttons fit a phone's dialog without wrapping.
    val compact = PaddingValues(horizontal = 4.dp)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when {
            deadline != null -> Text(stringResource(Res.string.player_playback_stops_in, playbackTime(remaining)), style = MaterialTheme.typography.bodyMedium)
            state.sleepAfterSong -> Text(stringResource(Res.string.player_playback_stops_after_song), style = MaterialTheme.typography.bodyMedium)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(15, 30, 60, 90).forEach { minutes ->
                OutlinedButton(onClick = { controller.setSleepTimer(minutes) }, Modifier.weight(1f), contentPadding = compact) {
                    Text(stringResource(Res.string.player_minutes_short, minutes), maxLines = 1)
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // A live station never ends, so it has no end to wait for.
            OutlinedButton(onClick = { controller.setSleepAfterSong() }, Modifier.weight(1f), contentPadding = compact,
                enabled = state.queue.currentIndex >= 0 && state.playback.durationMs > 0) { Text(stringResource(Res.string.player_end_of_song), maxLines = 1) }
            OutlinedButton(onClick = { customMinutes = "" }, Modifier.weight(1f), contentPadding = compact) {
                Text(stringResource(Res.string.player_custom_sleep_timer), maxLines = 1)
            }
        }
        if (deadline != null || state.sleepAfterSong) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (deadline != null) OutlinedButton(onClick = { controller.extendSleepTimer(5) }, Modifier.weight(1f), contentPadding = compact) {
                Text(stringResource(Res.string.player_add_minutes, 5), maxLines = 1)
            }
            OutlinedButton(onClick = { controller.setSleepTimer(null) }, Modifier.weight(1f), contentPadding = compact) {
                Text(stringResource(Res.string.player_cancel_timer), maxLines = 1)
            }
        }
    }
    customMinutes?.let { text ->
        val minutes = text.toIntOrNull()?.takeIf { it in 1..MAX_SLEEP_TIMER_MINUTES }
        fun close() { customMinutes = null }
        KeyboardAlertDialog(onDismissRequest = ::close, title = { Text(stringResource(Res.string.player_sleep_timer)) }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(Res.string.player_sleep_timer_fade))
                OutlinedTextField(text, { customMinutes = it }, label = { Text(stringResource(Res.string.player_sleep_timer_minutes)) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), isError = text.isNotEmpty() && minutes == null,
                    supportingText = { Text(stringResource(Res.string.player_sleep_timer_range, MAX_SLEEP_TIMER_MINUTES)) }, modifier = Modifier.fillMaxWidth())
            }
        }, confirmButton = { TextButton(enabled = minutes != null, onClick = { controller.setSleepTimer(requireNotNull(minutes)); close() }) {
            Text(stringResource(Res.string.player_start_timer))
        } }, dismissButton = { TextButton(onClick = ::close) { Text(stringResource(Res.string.cancel)) } })
    }
}
