package me.d3sox.nevumi.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.center
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.recap_next
import me.d3sox.nevumi.resources.recap_page
import me.d3sox.nevumi.resources.recap_previous
import org.jetbrains.compose.resources.stringResource
import kotlin.math.hypot

/** True when the system asks for no animations; pages then show their final state and wait for the user. */
@Composable
internal fun rememberStillMotion(): Boolean = rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor == 0f

/** Moves [playback] on while [running], and opens the next page once one is over. */
@Composable
private fun RecapClock(playback: RecapPlayback, pages: List<RecapPage>, running: Boolean, still: Boolean) {
    // Someone who needs longer to read, or who uses a screen reader, turns the pages themselves.
    val accessibility = LocalAccessibilityManager.current
    val screenReader by rememberUpdatedState(rememberScreenReader())
    fun advances() = !screenReader && (accessibility == null || accessibility.calculateRecommendedTimeoutMillis(TIMEOUT, containsText = true, containsControls = true) <= TIMEOUT)
    LaunchedEffect(playback.index, running, still) {
        if (still) { playback.time = RECAP_SETTLED; return@LaunchedEffect }
        if (!running) return@LaunchedEffect
        val page = pages[playback.index]
        var last = withFrameNanos { it }
        while (playback.time < RECAP_SETTLED) {
            withFrameNanos { now ->
                // A page that takes long to appear starts late rather than halfway through.
                playback.time += ((now - last) / 1e9f).coerceIn(0f, .05f)
                last = now
            }
            if (playback.time >= page.seconds && playback.index < playback.last && advances()) { playback.open(playback.index + 1); break }
        }
    }
}

/** Plays [pages]. Tapping the right or left turns the page, and holding stops the time; [top] and [bottom] are the pixels its controls cover. */
@Composable
internal fun RecapPlayer(playback: RecapPlayback, pages: List<RecapPage>, painter: RecapPainter, active: Boolean, top: Int, bottom: Int,
    controls: @Composable BoxScope.() -> Unit) {
    var held by remember { mutableStateOf(false) }
    val still = rememberStillMotion()
    RecapClock(playback, pages, active && !held && !playback.paused, still)
    val page = pages[playback.index]
    val position = stringResource(Res.string.recap_page, playback.index + 1, pages.size)
    val next = stringResource(Res.string.recap_next)
    val previous = stringResource(Res.string.recap_previous)
    Box(Modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize().testTag("recap-page").pointerInput(playback) {
            detectTapGestures(onPress = { held = true; tryAwaitRelease(); held = false }, onLongPress = {}) { playback.turn(it.x > size.width * .3f, it) }
        }.semantics {
            contentDescription = page.description
            stateDescription = position
            liveRegion = LiveRegionMode.Polite
            if (playback.index < playback.last) onClick(next) { playback.turn(true); true }
            if (playback.index > 0) customActions = listOf(CustomAccessibilityAction(previous) { playback.turn(false); true })
        }) { if (still) paintRecapPage(page, painter, RECAP_SETTLED, top.toFloat(), bottom.toFloat())
            else paintRecap(playback, pages, painter, top.toFloat(), bottom.toFloat()) }
        controls()
    }
}

/** Draws the open page. It arrives as a growing record, whose grooves run ahead of it over the page before. */
private fun DrawScope.paintRecap(playback: RecapPlayback, pages: List<RecapPage>, painter: RecapPainter, top: Float, bottom: Float) {
    val page = pages[playback.index]
    val left = playback.left
    val opened = progress(playback.time, 0f, OPENING)
    if (left == null || opened >= 1f) return paintRecapPage(page, painter, playback.time, top, bottom)
    val origin = playback.origin ?: size.center
    val farthest = hypot(maxOf(origin.x, size.width - origin.x), maxOf(origin.y, size.height - origin.y))
    val radius = farthest * 1.1f * smooth(opened)
    paintRecapPage(pages[left.first], painter, left.second, top, bottom)
    for (groove in 1..4) drawCircle(RecapColors.ink, radius + groove * groove * 7.dp.toPx(), origin, style = Stroke((6 - groove).dp.toPx()))
    clipPath(Path().apply { addOval(Rect(origin, radius)) }) { paintRecapPage(page, painter, playback.time, top, bottom) }
}

/** One bar for each page, which fills while the page plays. */
@Composable
internal fun RecapProgress(playback: RecapPlayback, pages: List<RecapPage>, modifier: Modifier = Modifier) = Canvas(modifier) {
    val gap = 4.dp.toPx()
    val width = (size.width - gap * (pages.size - 1)) / pages.size
    val ink = pages[playback.front].ink
    pages.forEachIndexed { index, page ->
        val filled = when {
            index < playback.index -> 1f
            index > playback.index -> 0f
            page.seconds.isInfinite() -> 1f
            else -> (playback.time / page.seconds).coerceIn(0f, 1f)
        }
        val start = Offset((width + gap) * index, 0f)
        drawRect(ink.copy(alpha = .28f), start, Size(width, size.height))
        drawRect(ink, start, Size(width * filled, size.height))
    }
}

/** About as long as a page plays, in milliseconds. */
private const val TIMEOUT = 8_000L
