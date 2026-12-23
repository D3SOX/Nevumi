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
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.audio_effects
import me.d3sox.nevumi.resources.automix
import me.d3sox.nevumi.resources.cancel
import me.d3sox.nevumi.resources.crossfade
import me.d3sox.nevumi.resources.done
import me.d3sox.nevumi.resources.off
import me.d3sox.nevumi.resources.player_add_minutes
import me.d3sox.nevumi.resources.player_blur_background
import me.d3sox.nevumi.resources.player_cancel_timer
import me.d3sox.nevumi.resources.player_custom_sleep_timer
import me.d3sox.nevumi.resources.player_end_of_song
import me.d3sox.nevumi.resources.player_dim_background
import me.d3sox.nevumi.resources.player_gapless_playback
import me.d3sox.nevumi.resources.player_gapless_playback_text
import me.d3sox.nevumi.resources.player_minutes_short
import me.d3sox.nevumi.resources.player_playback_settings
import me.d3sox.nevumi.resources.player_playback_stops_after_song
import me.d3sox.nevumi.resources.player_playback_stops_in
import me.d3sox.nevumi.resources.player_seconds
import me.d3sox.nevumi.resources.player_sleep_timer
import me.d3sox.nevumi.resources.player_sleep_timer_fade
import me.d3sox.nevumi.resources.player_sleep_timer_minutes
import me.d3sox.nevumi.resources.player_sleep_timer_range
import me.d3sox.nevumi.resources.player_start_timer
import me.d3sox.nevumi.resources.player_visualizer_background
import me.d3sox.nevumi.resources.player_visualizer_background_text
import me.d3sox.nevumi.resources.settings_smart_shuffle
import me.d3sox.nevumi.resources.settings_smart_shuffle_description
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun PlaybackQuickSettings(state: AppState, controller: MusicController, audioEffects: () -> Unit, close: () -> Unit) {
    val deadline = state.sleepTimerEndsAt
    val remaining by produceState(0L, deadline) {
        while (deadline != null) {
            value = (deadline - Clock.System.now().toEpochMilliseconds()).coerceAtLeast(0)
            delay(1_000)
        }
    }
    val off = stringResource(Res.string.off)
    val crossfadeSeconds = (0..12).map { stringResource(Res.string.player_seconds, it) }
    // Opt out of the platform's narrow default width so the sliders get room on phones.
    AlertDialog(onDismissRequest = close, modifier = Modifier.padding(horizontal = 16.dp).widthIn(max = 560.dp).fillMaxWidth(),
        properties = DialogProperties(usePlatformDefaultWidth = false), title = { Text(stringResource(Res.string.player_playback_settings)) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            OutlinedButton(onClick = audioEffects, modifier = Modifier.fillMaxWidth()) {
                Icon(AppIcon.EQUALIZER.vector, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(12.dp))
                Text(stringResource(Res.string.audio_effects))
            }
            if (!state.preferences.bitPerfect(controller.engine.supportsBitPerfectOutput)) {
                SettingsToggle(stringResource(Res.string.automix), AppIcon.AUTOMIX, automixDescription(state.preferences),
                    state.preferences.automix) { enabled -> controller.updatePreferences { it.copy(automix = enabled) } }
                SettingsSlider(stringResource(Res.string.crossfade), AppIcon.CROSSFADE, state.preferences.crossfadeDurationMs / 1_000f, 0f..12f, 11,
                    format = { if (it == 0f) off else crossfadeSeconds[it.roundToInt()] }) { seconds ->
                    controller.updatePreferences { it.copy(crossfadeDurationMs = seconds.roundToInt() * 1_000L) }
                }
            }
            SettingsToggle(stringResource(Res.string.player_gapless_playback), AppIcon.MUSIC, stringResource(Res.string.player_gapless_playback_text),
                state.preferences.gaplessPlayback) { enabled -> controller.updatePreferences { it.copy(gaplessPlayback = enabled) } }
            SettingsToggle(stringResource(Res.string.settings_smart_shuffle), AppIcon.SHUFFLE, stringResource(Res.string.settings_smart_shuffle_description),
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
            SleepTimerControls(state, controller, deadline, remaining)
        }
    }, confirmButton = { TextButton(onClick = close) { Text(stringResource(Res.string.done)) } })
}

@Composable
private fun SleepTimerControls(state: AppState, controller: MusicController, deadline: Long?, remaining: Long) {
    var customMinutes by remember { mutableStateOf<String?>(null) }
    // Fixed rows of equal buttons fit a phone's dialog without wrapping.
    val compact = PaddingValues(horizontal = 4.dp)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(Res.string.player_sleep_timer), style = MaterialTheme.typography.titleSmall)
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
