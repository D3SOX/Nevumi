package me.d3sox.nevumi.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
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
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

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
                TransitionPreview(transition, crossfade, blends)
                Row(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 12.dp), Arrangement.SpaceBetween) {
                    Text(stringResource(Res.string.player_transition_this_song), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    Text(stringResource(Res.string.player_transition_next_song), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.tertiary)
                }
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

private const val PREVIEW_BARS = 56

/** Draws the end of one song and the start of the next: apart, touching, or fading into each other, on shared beats when Automix [blends] them. */
@Composable
private fun TransitionPreview(transition: Transition, crossfadeSeconds: Int, blends: Boolean) {
    val outgoing = MaterialTheme.colorScheme.primary
    val incoming = MaterialTheme.colorScheme.tertiary
    val beat = MaterialTheme.colorScheme.onSurfaceVariant
    // In bars: how far the songs overlap, or how far they are apart when negative.
    val overlap by animateFloatAsState(when {
        blends -> 20f
        transition == Transition.CROSSFADE -> 4f + 2 * crossfadeSeconds
        transition == Transition.GAPLESS -> 0f
        else -> -8f
    })
    val beats by animateFloatAsState(if (blends) 1f else 0f)
    Canvas(Modifier.fillMaxWidth().height(76.dp)) {
        val pitch = size.width / PREVIEW_BARS
        val width = pitch * .44f
        val waveHeight = 60.dp.toPx()
        fun bar(x: Float, level: Float, color: Color) {
            val height = level * waveHeight
            if (height > 0) drawRoundRect(color, Offset(x, (waveHeight - height) / 2), Size(width, height), CornerRadius(width / 2))
        }
        repeat(PREVIEW_BARS) { index ->
            val progress = previewProgress(index + .5f - PREVIEW_BARS / 2f, overlap)
            val x = index * pitch
            bar(x, previewVolume(progress) * previewLevel(index), outgoing)
            bar(x + pitch / 2, previewVolume(1 - progress) * previewLevel(index + 40), incoming)
            if (index % 4 == 1) drawCircle(beat, 2.dp.toPx(), Offset(x + width / 2, size.height - 3.dp.toPx()), alpha = beats)
        }
    }
}

/** How far the transition has come at a bar: up to 0 only the outgoing song plays, from 1 only the next one, and NaN is the silence between them. */
private fun previewProgress(fromCenter: Float, overlap: Float) = when {
    overlap > 0 -> fromCenter / overlap + .5f
    abs(fromCenter) < -overlap / 2 -> Float.NaN
    fromCenter < 0 -> 0f
    else -> 1f
}

/** A song's volume once its part of the fade has come to [progress]. */
private fun previewVolume(progress: Float) = when {
    progress.isNaN() || progress >= 1 -> 0f
    else -> cos(progress.coerceAtLeast(0f) * PI.toFloat() / 2)
}

/** An even mix of loud and quiet bars that looks like music and stays the same each time. */
private fun previewLevel(index: Int) = .42f + .58f * abs(sin(index * 1.7f) * cos(index * .53f + 1))
