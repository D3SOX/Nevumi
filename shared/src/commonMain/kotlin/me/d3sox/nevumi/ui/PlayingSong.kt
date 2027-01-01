package me.d3sox.nevumi.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.stringResource
import kotlin.math.PI
import kotlin.math.sin

/**
 * The IDs of the song in the player and of its sources, so a library song, a search result, a station or an episode can tell
 * whether it is the one playing. Pages get a state without playback, which changes many times a second, so they read this instead.
 */
internal val LocalPlayingIds = compositionLocalOf { emptySet<String>() }

@Composable
internal fun rememberPlayingIds(state: AppState): Set<String> {
    val id = state.playback.trackId ?: state.queue.currentTrackId
    return remember(id, state.tracks) {
        state.tracks.firstOrNull { it.id == id }?.let { track -> track.sources.mapTo(mutableSetOf(track.id)) { it.id } }.orEmpty()
    }
}

/** Whether music plays right now, rather than being paused or loading, and what shows it is not covered by the player. */
internal val LocalMusicPlaying = compositionLocalOf { false }

/** A song's title, which stands out behind a moving waveform while the song is the one playing. */
@Composable
internal fun SongTitle(title: String, playing: Boolean, style: TextStyle = LocalTextStyle.current, maxLines: Int = 1, modifier: Modifier = Modifier) {
    val text = @Composable { textModifier: Modifier ->
        Text(title, textModifier, color = if (playing) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            style = style, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
    }
    if (!playing) text(modifier)
    else Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        // As high as one line, so the waveform stays beside the first line of a longer title.
        Box(Modifier.height(with(LocalDensity.current) { style.lineHeight.toDp() }), contentAlignment = Alignment.Center) {
            PlayingWaveform(Modifier.size(16.dp))
        }
        text(Modifier.weight(1f, fill = false))
    }
}

/** A waveform that moves while music plays and rests while it is paused, on hidden pages and when the system turns animations off. */
@Composable
private fun PlayingWaveform(modifier: Modifier) {
    val color = MaterialTheme.colorScheme.primary
    val still = rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor == 0f
    val moving = LocalMusicPlaying.current && LocalNavigationActive.current && !still
    val movement = animateFloatAsState(if (moving) 1f else 0f, tween(300))
    var phase by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(moving) {
        var previous = 0L
        while (moving) withInfiniteAnimationFrameNanos { now ->
            if (previous != 0L) phase = (phase + (now - previous) / WAVEFORM_LOOP_NANOS) % 1f
            previous = now
        }
    }
    // Read only while drawing, so a frame neither recomposes nor measures the row.
    Canvas(modifier) {
        val step = size.width / RESTING_BARS.size
        RESTING_BARS.forEachIndexed { index, resting ->
            // Whole cycles per loop let the loop repeat without a jump.
            val wave = .6f + .4f * sin(2 * PI.toFloat() * (phase * BAR_CYCLES[index] + index * .37f))
            val half = (size.height * lerp(resting, wave, movement.value) - step / 2) / 2
            val x = (index + .5f) * step
            drawLine(color, Offset(x, center.y - half), Offset(x, center.y + half), step / 2, StrokeCap.Round)
        }
    }
}

private const val WAVEFORM_LOOP_NANOS = 5_000_000_000f
private val RESTING_BARS = listOf(.3f, .65f, 1f, .65f, .3f)
private val BAR_CYCLES = listOf(5, 7, 4, 6, 5)

/** Lets screen readers say that a row or card is the one playing. */
@Composable
internal fun Modifier.playingState(playing: Boolean): Modifier {
    if (!playing) return this
    val nowPlaying = stringResource(Res.string.now_playing)
    return semantics { stateDescription = nowPlaying }
}

/** The background of a list row, which gets a faint tint while it is the one playing. */
@Composable
internal fun playingRowColor(playing: Boolean): Color = MaterialTheme.colorScheme.run { if (playing) primary.copy(alpha = .06f).compositeOver(surface) else surface }
