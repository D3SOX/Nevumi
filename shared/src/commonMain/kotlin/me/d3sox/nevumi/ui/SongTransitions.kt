package me.d3sox.nevumi.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.playback.speedKeepsBeat
import me.d3sox.nevumi.resources.*
import me.d3sox.nevumi.settings.MusicSettings
import me.d3sox.nevumi.settings.bitPerfect
import me.d3sox.nevumi.settings.forEngine
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

/** What the listener hears between two songs that Automix doesn't blend. Gapless playback only works without a crossfade. */
private enum class Transition(val label: StringResource) {
    PAUSE(Res.string.pause), GAPLESS(Res.string.player_transition_gapless), CROSSFADE(Res.string.crossfade)
}

/** The crossfade that choosing it starts with, unless there was another one before. */
private const val DEFAULT_CROSSFADE_SECONDS = 5

private val MusicSettings.transition get() = when {
    crossfadeDurationMs > 0 -> Transition.CROSSFADE
    gaplessPlayback -> Transition.GAPLESS
    else -> Transition.PAUSE
}

private fun MusicSettings.withTransition(choice: Transition, crossfadeSeconds: Int, bitPerfect: Boolean) = when {
    choice == Transition.CROSSFADE -> copy(crossfadeDurationMs = crossfadeSeconds * 1_000L)
    // The crossfade waits for bit-perfect output to end, so it must survive this choice.
    bitPerfect -> copy(gaplessPlayback = choice == Transition.GAPLESS)
    else -> copy(gaplessPlayback = choice == Transition.GAPLESS, crossfadeDurationMs = 0)
}

/** Chooses how one song passes into the next. */
@Composable
internal fun TransitionSection(state: AppState, controller: MusicController) {
    val bitPerfect = state.preferences.bitPerfect(controller.engine.supportsBitPerfectOutput)
    val settings = state.preferences.forEngine(controller.engine.supportsBitPerfectOutput)
    val crossfade = (settings.crossfadeDurationMs / 1_000f).roundToInt()
    val transition = settings.transition
    // Trying another transition and coming back keeps the chosen length.
    var lastCrossfade by rememberSaveable { mutableIntStateOf(DEFAULT_CROSSFADE_SECONDS) }
    LaunchedEffect(crossfade) { if (crossfade > 0) lastCrossfade = crossfade }
    val blends = settings.automix && speedKeepsBeat(settings.speed, settings.pitch)
    SettingsSection(stringResource(Res.string.player_between_songs)) {
        Surface(shape = RoundedCornerShape(4.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.padding(16.dp).animateContentSize()) {
                val choices = if (bitPerfect) Transition.entries - Transition.CROSSFADE else Transition.entries
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    choices.forEachIndexed { index, choice ->
                        SegmentedButton(choice == transition, {
                            controller.updatePreferences { it.withTransition(choice, lastCrossfade, bitPerfect) }
                        }, SegmentedButtonDefaults.itemShape(index, choices.size), icon = {}, label = { Text(stringResource(choice.label), maxLines = 1) })
                    }
                }
                Spacer(Modifier.height(12.dp))
                if (transition == Transition.CROSSFADE) CrossfadeLength(crossfade, controller)
                else Text(stringResource(when {
                    blends -> Res.string.player_transition_without_automix
                    transition == Transition.GAPLESS -> Res.string.player_transition_gapless_description
                    else -> Res.string.player_transition_pause_description
                }), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (!bitPerfect) SettingsToggle(SettingDefs.automix, automixDescription(settings, Res.string.player_automix_description), settings.automix) { enabled ->
            controller.updatePreferences { it.copy(automix = enabled) }
        }
    }
}

@Composable
private fun CrossfadeLength(seconds: Int, controller: MusicController) {
    var value by remember(seconds) { mutableFloatStateOf(seconds.toFloat()) }
    PreciseSlider(stringResource(Res.string.crossfade), crossfadeLabel(value), value, 1f..12f, 10, change = { value = it }, finish = {
        controller.updatePreferences { it.copy(crossfadeDurationMs = value.roundToInt() * 1_000L) }
    })
}
