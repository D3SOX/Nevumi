package me.d3sox.nevumi.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.lerp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.Track
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.CoroutineScope
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.stringResource

internal enum class PlayerElement { ARTWORK, TITLE, ARTIST, PREVIOUS, PLAY, NEXT }

/** How Now Playing shows the cover. The mini player and the queue always show it as a small card. */
internal enum class CoverForm {
    CARD, SMALL, DISC,
    /** Fills the space behind the header and the song's details, and fades out towards the controls. */
    BACKDROP
}

/** How far a backdrop reaches below the top of the song's details. */
internal val BackdropOverlap = 72.dp

/** Measures each destination once; the same elements follow the panel's drag progress. */
@Stable
internal class PlayerMotion(private val scope: CoroutineScope) {
    var origin by mutableStateOf(Offset.Zero)
    var miniAnchor = 0f
    var height = 0f
    var layoutOffset = 0f
    private val targets = mutableStateMapOf<Pair<PlayerPanel, PlayerElement>, Rect>()
    private val marquees = mutableMapOf<PlayerElement, Pair<String, PlayerMarqueeState>>()

    fun marquee(element: PlayerElement, text: String): PlayerMarqueeState {
        val previous = marquees[element]
        if (previous?.first == text) return previous.second
        return PlayerMarqueeState(scope).also { marquees[element] = text to it }
    }

    fun anchor(panel: PlayerPanel, element: PlayerElement, visible: Boolean = false): Modifier = Modifier
        .onGloballyPositioned { coordinates ->
            val translation = layoutOffset
            val correction = when (panel) {
                PlayerPanel.MINI -> miniAnchor - translation
                PlayerPanel.PLAYING -> -translation.coerceAtLeast(0f)
                PlayerPanel.QUEUE -> -translation - height
            }
            val position = coordinates.positionInRoot() - origin + Offset(0f, correction)
            val rect = Rect(position, coordinates.size.toSize())
            val key = panel to element
            val before = targets[key]
            if (before == null || abs(rect.left - before.left) > .5f || abs(rect.top - before.top) > .5f || rect.size != before.size) targets[key] = rect
        }.then(if (visible) Modifier else Modifier.graphicsLayer { alpha = 0f }.clearAndSetSemantics {})

    fun bounds(element: PlayerElement, expansion: Float, queueProgress: Float): Rect? {
        val mini = targets[PlayerPanel.MINI to element]
        val playing = targets[PlayerPanel.PLAYING to element] ?: mini ?: return null
        if (queueProgress == 0f) return lerp(mini ?: playing, playing, expansion)
        val queue = targets[PlayerPanel.QUEUE to element] ?: targets[PlayerPanel.QUEUE to PlayerElement.ARTWORK] ?: playing
        return lerp(playing, queue, queueProgress)
    }
}

@Composable
internal fun PlayerMotionGlow(motion: PlayerMotion, path: String?, expansion: Float, queueProgress: Float,
    modifier: Modifier = Modifier) {
    if (expansion <= .001f || queueProgress >= .999f) return
    val bounds = motion.bounds(PlayerElement.ARTWORK, expansion, queueProgress) ?: return
    val density = LocalDensity.current
    Box(modifier.offset { IntOffset(bounds.left.roundToInt(), bounds.top.roundToInt()) }
        .size(with(density) { bounds.width.toDp() }, with(density) { bounds.height.toDp() })) {
        PlayerArtworkGlow(path, expansion * (1 - queueProgress))
    }
}

@Composable
private fun BouncingArtwork(state: AppState, controller: MusicController, track: Track, covered: Boolean, expansion: Float, queueProgress: Float,
    swipe: PlayingArtworkSwipe, form: CoverForm) {
    PulsingArtwork(controller.engine,
        state.preferences.bounceCover && state.playback.playing && !covered && expansion > .9f && queueProgress < .1f,
        expansion * (1 - queueProgress)) { PlayingArtwork(state, track, swipe, expansion, queueProgress, form) }
}

/** The cover as [CoverForm.BACKDROP], drawn behind the open player. It fades out towards the controls, which are [beside] it in wide windows, and towards lyrics at its lower edge. */
@Composable
internal fun PlayerBackdrop(motion: PlayerMotion, state: AppState, controller: MusicController, track: Track, expansion: Float, queueProgress: Float,
    swipe: PlayingArtworkSwipe, covered: Boolean, beside: Boolean, lyricsHeight: Dp, modifier: Modifier = Modifier) {
    if (expansion <= .001f || queueProgress >= .999f) return
    val bounds = motion.bounds(PlayerElement.ARTWORK, expansion, queueProgress) ?: return
    val density = LocalDensity.current
    Box(Modifier.offset { IntOffset(bounds.left.roundToInt(), bounds.top.roundToInt()) }
        .size(with(density) { bounds.width.toDp() }, with(density) { bounds.height.toDp() })
        .graphicsLayer { alpha = expansion * (1 - queueProgress); compositingStrategy = CompositingStrategy.Offscreen; clip = true }
        .drawWithContent {
            drawContent()
            // The cover gives way to the background below all text, so that any cover stays readable in light and dark mode.
            fun fade(vararg stops: Pair<Float, Float>) = drawRect(Brush.verticalGradient(
                *stops.map { (y, alpha) -> (y / size.height).coerceIn(0f, 1f) to Color.Black.copy(alpha = alpha) }.toTypedArray()), blendMode = BlendMode.DstIn)
            fade(0f to .3f, 48.dp.toPx() to .35f, 112.dp.toPx() to 1f)
            val details = size.height - if (beside) 0f else BackdropOverlap.toPx()
            val text = details - lyricsHeight.toPx()
            if (beside) drawRect(Brush.horizontalGradient(.5f to Color.Black, 1f to Color.Transparent), blendMode = BlendMode.DstIn)
            if (!beside || lyricsHeight > 0.dp) fade(text - 80.dp.toPx() to 1f, text to .3f, details to .15f, size.height to if (beside) .15f else 0f)
        }.then(modifier)) { BouncingArtwork(state, controller, track, covered, expansion, queueProgress, swipe, CoverForm.BACKDROP) }
}

/** The cover above the player's content, at the [bounds] between the panels. */
@Composable
private fun MovingArtwork(state: AppState, controller: MusicController, track: Track, covered: Boolean, expansion: Float, queueProgress: Float,
    swipe: PlayingArtworkSwipe, form: CoverForm, bounds: Modifier, modifier: Modifier) {
    // PlayerBackdrop shows its cover once the player is open. Until then, this copy moves above the page or the queue.
    val moving = ((1 - expansion * (1 - queueProgress)) * 4).coerceAtMost(1f)
    if (form != CoverForm.BACKDROP) Box(bounds.then(modifier)) { BouncingArtwork(state, controller, track, covered, expansion, queueProgress, swipe, form) }
    else if (moving > .004f) Box(bounds.graphicsLayer { alpha = moving }.clearAndSetSemantics {}) {
        PlayingArtwork(state, track, swipe, expansion, queueProgress, form)
    }
}

@Composable
internal fun PlayerMotionElements(motion: PlayerMotion, state: AppState, controller: MusicController, track: Track, buffering: Boolean,
    expansion: Float, queueProgress: Float, artworkSwipe: PlayingArtworkSwipe, artworkCovered: Boolean,
    coverForm: CoverForm, centeredDetails: Boolean,
    artworkModifier: Modifier = Modifier) {
    val density = LocalDensity.current
    val requested = state.playback.playWhenReady && !state.playback.ended && state.playback.error == null
    val theme = MaterialTheme.typography
    PlayerElement.entries.forEach { element ->
        if (expansion >= .999f && queueProgress == 0f && element != PlayerElement.ARTWORK) return@forEach
        val destination = motion.bounds(element, expansion, queueProgress) ?: return@forEach
        // Metadata takes a shallow arc around the shrinking cover instead of crossing it.
        val arc = sin(queueProgress * PI).toFloat()
        val bounds = if (element == PlayerElement.TITLE || element == PlayerElement.ARTIST)
            destination.translate(with(density) { Offset(16.dp.toPx() * arc, 24.dp.toPx() * arc) }) else destination
        val modifier = Modifier.offset { IntOffset(bounds.left.roundToInt(), bounds.top.roundToInt()) }
            .size(with(density) { bounds.width.toDp() }, with(density) { bounds.height.toDp() })
        when (element) {
            PlayerElement.ARTWORK -> MovingArtwork(state, controller, track, artworkCovered, expansion, queueProgress, artworkSwipe, coverForm, modifier, artworkModifier)
            PlayerElement.TITLE, PlayerElement.ARTIST -> {
                val title = element == PlayerElement.TITLE
                val full = if (title) theme.headlineSmall else theme.titleMedium
                val small = if (title) theme.titleSmall else theme.bodySmall
                val style = if (queueProgress > 0) lerp(full, small, queueProgress) else lerp(small, full, expansion)
                Box(modifier, contentAlignment = Alignment.CenterStart) {
                    val text = if (title) track.metadata.title else artistLine(track, state)
                    PlayerMarquee(text, style = style, centerProgress = if (centeredDetails) expansion * (1 - queueProgress) else 0f, marqueeState = motion.marquee(element, text),
                        color = if (title) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            else -> Box(modifier.graphicsLayer {
                val visible = if (element == PlayerElement.PLAY) 1f else (1 - queueProgress * 2).coerceAtLeast(0f)
                alpha = visible * visible
            }, contentAlignment = Alignment.Center) {
                when (element) {
                    PlayerElement.PREVIOUS -> AppIconButton(AppIcon.PREVIOUS, stringResource(Res.string.previous_track), Modifier.fillMaxSize()) { controller.skip(-1) }
                    PlayerElement.NEXT -> AppIconButton(AppIcon.NEXT, stringResource(Res.string.next_track), Modifier.fillMaxSize()) { controller.skip(1) }
                    else -> FilledIconButton(onClick = { controller.togglePlayback() }, modifier = Modifier.fillMaxSize(), shape = CircleShape,
                        colors = IconButtonDefaults.filledIconButtonColors(containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary)) {
                        PlayPauseIcon(requested, buffering, (24 + 12 * expansion * (1 - queueProgress)).dp)
                    }
                }
            }
        }
    }
}
