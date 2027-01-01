package me.d3sox.nevumi.ui

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.playback.RepeatMode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.stringResource

internal data class ArtworkNeighbor(val entryId: String, val track: Track)
internal data class ArtworkPreview(val current: Track, val previous: ArtworkNeighbor?, val next: ArtworkNeighbor?)

internal fun artworkPreview(state: AppState, current: Track): ArtworkPreview {
    fun neighbor(direction: Int): ArtworkNeighbor? {
        val candidate = state.queue.currentIndex + direction
        val index = if (state.queue.repeatMode == RepeatMode.ALL && state.queue.entries.isNotEmpty()) candidate.mod(state.queue.entries.size) else candidate
        val entry = state.queue.entries.getOrNull(index) ?: return null
        return state.tracks.firstOrNull { it.id == entry.trackId }?.let { ArtworkNeighbor(entry.id, it) }
    }
    return ArtworkPreview(current, neighbor(-1), neighbor(1))
}

@Stable
internal class PlayingArtworkSwipe {
    var offset by mutableFloatStateOf(0f)
        private set
    var preview by mutableStateOf<ArtworkPreview?>(null)
        private set
    var settling by mutableStateOf(false)
        private set
    var width = 1f
    fun begin(state: AppState, current: Track) { if (!settling) preview = artworkPreview(state, current) }
    fun drag(amount: Float) {
        if (settling || preview == null) return
        val neighbor = if (offset + amount < 0) preview?.next else preview?.previous
        offset = (offset + amount * if (neighbor == null) .25f else 1f).coerceIn(-width, width)
    }
    suspend fun settle(controller: MusicController, threshold: Float, commit: Boolean) {
        if (settling || preview == null) return
        settling = true
        try {
            val neighbor = if (offset < 0) preview?.next else preview?.previous
            if (commit && abs(offset) >= threshold && neighbor != null) {
                val direction = if (offset < 0) 1 else -1
                animate(offset, -direction * width, animationSpec = tween(180, easing = FastOutSlowInEasing)) { value, _ -> offset = value }
                controller.skip(direction, restartPrevious = false).join()
                withTimeoutOrNull(3_000) { controller.state.first { it.playback.entryId == neighbor.entryId || it.playback.error != null } }
            } else animate(offset, 0f, animationSpec = tween(180, easing = FastOutSlowInEasing)) { value, _ -> offset = value }
        } finally { offset = 0f; preview = null; settling = false }
    }
}

/** Goes from the small cover's corners to those of the [form] as the player [open]s. */
private data class CoverCorner(val form: CoverForm, val open: Float) : CornerSize {
    override fun toPx(shapeSize: Size, density: Density): Float = with(density) {
        val small = 12.dp.toPx()
        val full = when (form) {
            CoverForm.CARD -> 28.dp.toPx()
            CoverForm.SMALL -> small
            CoverForm.DISC -> shapeSize.minDimension / 2
            CoverForm.BACKDROP -> 0f
        }
        small + (full - small) * open
    }
}

/** The angle of a disc from -180 to 180 degrees, which turns while [spinning] and otherwise rests where it stopped. */
@Composable
private fun rememberDiscRotation(spinning: Boolean): FloatState {
    val rotation = remember { mutableFloatStateOf(0f) }
    val moves = (rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f) > 0f
    if (spinning && moves) LaunchedEffect(Unit) {
        var previous = 0L
        while (isActive) withInfiniteAnimationFrameNanos { now ->
            if (previous != 0L) rotation.floatValue = (rotation.floatValue + (now - previous) / 1_000_000_000f * DISC_DEGREES_PER_SECOND + 180f).mod(360f) - 180f
            previous = now
        }
    }
    return rotation
}

/** Turns a disc and draws its [hole]. It turns back to upright on its way to the mini player or the queue. */
private fun Modifier.disc(form: CoverForm, open: Float, hole: Color, rotation: () -> Float) = if (form != CoverForm.DISC) this else
    graphicsLayer { rotationZ = rotation() * open }.drawWithContent {
        drawContent()
        drawCircle(Color.Black.copy(alpha = .25f * open), size.minDimension * .09f)
        drawCircle(hole.copy(alpha = open), size.minDimension * .055f)
    }

private const val DISC_DEGREES_PER_SECOND = 24f

@Composable
internal fun PlayingArtwork(state: AppState, current: Track, swipe: PlayingArtworkSwipe, expansion: Float, queueProgress: Float, form: CoverForm) {
    val open = expansion * (1 - queueProgress)
    val rotation = rememberDiscRotation(form == CoverForm.DISC && state.playback.playing && open > .9f)
    val shape = RoundedCornerShape(CoverCorner(form, open))
    val hole = MaterialTheme.colorScheme.surface
    val preview = swipe.preview ?: remember(state.queue.entries, state.queue.currentEntryId, current) { artworkPreview(state, current) }
    Box(Modifier.fillMaxSize().clipToBounds().onSizeChanged { swipe.width = it.width.toFloat() }) {
        val covers = buildList {
            add(0 to preview.current)
            if (expansion > .9f && queueProgress < .1f) {
                preview.previous?.let { add(-1 to it.track) }
                preview.next?.let { add(1 to it.track) }
            }
        }
        covers.forEach { (direction, track) ->
            Surface(Modifier.fillMaxSize().graphicsLayer {
                translationX = swipe.offset + direction * size.width
                alpha = (1f - abs(translationX) / size.width.coerceAtLeast(1f)).coerceIn(0f, 1f)
            }.disc(form, open, hole) { if (direction == 0) rotation.value else 0f }, shape = shape, color = MaterialTheme.colorScheme.secondaryContainer) {
                MusicArtwork(state, track.id, when {
                    direction < 0 -> stringResource(Res.string.player_previous_artwork, track.metadata.title)
                    direction > 0 -> stringResource(Res.string.player_next_artwork, track.metadata.title)
                    else -> stringResource(Res.string.player_album_artwork, track.metadata.title)
                }, maxDimension = 1024)
            }
        }
    }
}
