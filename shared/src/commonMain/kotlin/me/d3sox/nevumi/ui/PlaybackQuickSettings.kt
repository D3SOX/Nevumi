package me.d3sox.nevumi.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.resources.*
import me.d3sox.nevumi.settings.bitPerfect
import me.d3sox.nevumi.settings.forEngine
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

private enum class OpenTile { SLEEP_TIMER, SPEED }

/** A sheet on phones, and a dialog where a window has room around it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlaybackQuickSettings(state: AppState, controller: MusicController, audioEffects: () -> Unit, customize: () -> Unit, close: () -> Unit) {
    if (LocalWindowLayout.current == WindowLayout.COMPACT) AppBottomSheet(onDismissRequest = close) {
        PlaybackPanel(state, controller, audioEffects, customize)
    } else Dialog(onDismissRequest = close, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(16.dp).widthIn(max = 560.dp), shape = AlertDialogDefaults.shape, color = MaterialTheme.colorScheme.surface) {
            PlaybackPanel(state, controller, audioEffects, customize, Modifier.padding(top = 16.dp), close)
        }
    }
}

@Composable
private fun PlaybackPanel(state: AppState, controller: MusicController, audioEffects: () -> Unit, customize: () -> Unit,
    modifier: Modifier = Modifier, close: (() -> Unit)? = null) {
    Column(modifier.verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth().padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(Res.string.player_playback_settings), Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge)
            TextButton(onClick = customize, contentPadding = ButtonDefaults.TextButtonWithIconContentPadding) {
                Icon(AppIcon.LAYOUT.vector, null, Modifier.size(ButtonDefaults.IconSize))
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Text(stringResource(Res.string.player_customize))
            }
            if (close != null) AppIconButton(AppIcon.CLOSE, stringResource(Res.string.close), onClick = close)
        }
        PlaybackTiles(state, controller, audioEffects)
        if (milkDropBackgroundSupported) SettingsGroup { VisualizerBackgroundSettings(state.preferences.milkDrop, controller) }
        TransitionSection(state, controller)
        if (state.preferences.bitPerfect(controller.engine.supportsBitPerfectOutput)) SettingsNote(stringResource(Res.string.settings_bit_perfect_on_note))
    }
}

@Composable
private fun PlaybackTiles(state: AppState, controller: MusicController, audioEffects: () -> Unit) {
    val settings = state.preferences.forEngine(controller.engine.supportsBitPerfectOutput)
    var open by rememberSaveable { mutableStateOf<OpenTile?>(null) }
    fun toggle(tile: OpenTile) { open = tile.takeIf { it != open } }
    val on = stringResource(Res.string.on)
    val off = stringResource(Res.string.off)
    val speed = speedLabel(settings.speed.toFloat())
    val semitones = pitchSemitones(settings.pitch).roundToInt()
    TileRow {
        PlaybackTile(stringResource(Res.string.player_sleep_timer), AppIcon.SLEEP_TIMER, when {
            state.sleepTimerEndsAt != null -> stringResource(Res.string.player_time_left, playbackTime(sleepTimeLeft(state.sleepTimerEndsAt)))
            state.sleepAfterSong -> stringResource(Res.string.player_after_this_song)
            else -> off
        }, state.sleepTimerEndsAt != null || state.sleepAfterSong, Modifier.expands(open == OpenTile.SLEEP_TIMER) { toggle(OpenTile.SLEEP_TIMER) },
            if (open == OpenTile.SLEEP_TIMER) AppIcon.UP else AppIcon.DOWN)
        PlaybackTile(stringResource(SettingDefs.smartShuffle.title), SettingDefs.smartShuffle.icon, if (settings.smartShuffle) on else off, settings.smartShuffle,
            Modifier.toggleable(settings.smartShuffle, role = Role.Switch) { enabled -> controller.updatePreferences { it.copy(smartShuffle = enabled) } })
    }
    AnimatedVisibility(open == OpenTile.SLEEP_TIMER) { SleepTimerControls(state, controller) { open = null } }
    TileRow {
        // Bit-perfect output plays at the normal speed, so there is nothing to change meanwhile.
        val adjustable = !state.preferences.bitPerfect(controller.engine.supportsBitPerfectOutput)
        PlaybackTile(stringResource(Res.string.player_speed_and_pitch), AppIcon.SPEED,
            if (semitones == 0) speed else stringResource(Res.string.player_speed_with_pitch, speed, if (semitones > 0) "+$semitones" else "$semitones"),
            settings.speed != 1.0 || semitones != 0, Modifier.expands(open == OpenTile.SPEED, adjustable) { toggle(OpenTile.SPEED) },
            if (open == OpenTile.SPEED) AppIcon.UP else AppIcon.DOWN, adjustable)
        PlaybackTile(stringResource(Res.string.audio_effects), AppIcon.EQUALIZER, if (settings.audioEffects.enabled) on else off, settings.audioEffects.enabled,
            Modifier.clickable(role = Role.Button, onClick = audioEffects), AppIcon.FORWARD)
    }
    AnimatedVisibility(open == OpenTile.SPEED) { SettingsGroup { SpeedAndPitchSliders(state.preferences, controller) } }
}

@Composable
private fun TileRow(content: @Composable RowScope.() -> Unit) =
    Row(Modifier.height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(8.dp), content = content)

/** Shows or hides the controls that belong to a tile. */
private fun Modifier.expands(expanded: Boolean, enabled: Boolean = true, toggle: () -> Unit) = clickable(enabled, role = Role.Button, onClick = toggle).semantics {
    if (expanded) collapse { toggle(); true } else expand { toggle(); true }
}

/** One setting with its current [value], filled while it is [on]. [action] makes the whole tile react to taps, and [trailing] hints at what they open. */
@Composable
private fun RowScope.PlaybackTile(label: String, icon: AppIcon, value: String, on: Boolean, action: Modifier, trailing: AppIcon? = null, enabled: Boolean = true) {
    val colors = MaterialTheme.colorScheme
    val container by animateColorAsState(if (on) colors.primary else colors.surfaceContainerHigh)
    val content by animateColorAsState(if (on) colors.onPrimary else colors.onSurface)
    val shape = RoundedCornerShape(24.dp)
    Surface(Modifier.weight(1f).fillMaxHeight().clip(shape).then(action), shape = shape, color = container, contentColor = content) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp).then(if (enabled) Modifier else Modifier.alpha(.38f))) {
            Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                Icon(icon.vector, null)
                if (trailing != null) Icon(trailing.vector, null, Modifier.size(20.dp))
            }
            Text(label, style = MaterialTheme.typography.titleSmall)
            Text(value, style = MaterialTheme.typography.bodySmall, color = if (on) content else colors.onSurfaceVariant)
        }
    }
}
