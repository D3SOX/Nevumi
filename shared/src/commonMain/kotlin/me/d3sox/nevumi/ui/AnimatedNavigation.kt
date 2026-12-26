package me.d3sox.nevumi.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal val LocalNavigationActive = compositionLocalOf { true }
internal val LocalPageBackHandled = compositionLocalOf { false }

/**
 * The same transition is driven by navigation clicks and Android's back-gesture progress. Pages are [opaque] unless they
 * leave what lies below the navigation in view. The [parent] stays composed below its page unless [keepParent] is off.
 */
@Composable
internal fun <T> AnimatedNavigation(target: T, parent: T, canGoBack: Boolean,
    onBack: () -> Unit, modifier: Modifier = Modifier, depth: (T) -> Int, opaque: (T) -> Boolean = { true },
    keepParent: Boolean = true, content: @Composable (T) -> Unit) {
    val navigationActive = LocalNavigationActive.current
    val state = remember { SeekableTransitionState(target) }
    val transition = rememberTransition(state, "Page navigation")
    val holder = rememberSaveableStateHolder()
    val scope = rememberCoroutineScope()
    var gesture by remember { mutableStateOf(false) }
    var fromRightEdge by remember { mutableStateOf(false) }
    var seeking by remember { mutableStateOf<Job?>(null) }
    LaunchedEffect(target, gesture) {
        if (!gesture) {
            // Forward navigation opens a fresh page; only going back restores saved state.
            if (depth(target) > depth(state.currentState)) holder.removeState(target.toString())
            if (state.currentState == target && state.targetState != target) {
                // Reverse the existing back preview; retargeting would start a new entrance.
                coroutineScope {
                    animate(state.fraction, 0f, animationSpec = tween((state.fraction * 250).roundToInt())) { fraction, _ ->
                        launch { state.seekTo(fraction) }
                    }
                }
                state.snapTo(target)
            } else state.animateTo(target)
        }
    }
    PlatformPredictiveBackHandler(enabled = navigationActive && canGoBack,
        onStarted = { fromRightEdge = it; gesture = true },
        onProgress = { progress ->
            seeking?.cancel()
            seeking = scope.launch {
                if (state.currentState != target) state.snapTo(target)
                state.seekTo(progress, parent)
            }
        },
        onCancelled = { seeking?.cancel(); gesture = false },
        onBack = { seeking?.cancel(); gesture = false; onBack() })
    val settled = state.currentState == state.targetState
    // Composing a page blocks the frame it first appears in, so the parent stays composed below its page, ready for the way back.
    // Pages a transition passes through stay until it ends.
    val pages = remember { mutableSetOf<T>() }
    if (settled && state.targetState == target) {
        pages.clear()
        if (keepParent) pages += parent
    }
    pages += listOf(state.currentState, state.targetState)
    // Seeking keeps a segment's transitions, so a gesture's page still follows it after the finger is lifted.
    val segment = transition.segment
    val forward = remember(segment) { depth(segment.targetState) > depth(segment.initialState) }
    val held = remember(segment) { gesture && !forward }
    Box(modifier.fillMaxSize().graphicsLayer { clip = !settled }.onKeyEvent {
        if (navigationActive && canGoBack && it.key == Key.Escape && it.type == KeyEventType.KeyUp) { onBack(); true } else false
    }) {
        // Deeper pages always cover their parents, so the back gesture cannot draw a parent over its page.
        for (page in pages.sortedBy(depth)) key(page) {
            val above = when (page) {
                segment.targetState -> forward
                segment.initialState -> !forward
                else -> depth(page) > depth(segment.targetState)
            }
            holder.SaveableStateProvider(page.toString()) {
                NavigationPage(transition.pageMotion(page, above, held), above, held, fromRightEdge = { fromRightEdge },
                    covered = settled && page != state.targetState, active = navigationActive && page == target, opaque(page)) { content(page) }
            }
        }
    }
}

/** One page of the navigation, drawn as far on its way as its [motion]. A [covered] one is only composed and measured. */
@Composable
private fun NavigationPage(motion: PageMotion, above: Boolean, held: Boolean, fromRightEdge: () -> Boolean, covered: Boolean,
    active: Boolean, opaque: Boolean, content: @Composable () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    // A field in a covered page would keep the keyboard open.
    LaunchedEffect(covered, focused) { if (covered && focused) focus.clearFocus(force = true) }
    CompositionLocalProvider(LocalNavigationActive provides active, LocalPageBackHandled provides true) {
        Box(Modifier.fillMaxSize().layout { measurable, constraints ->
            val placeable = measurable.measure(constraints)
            layout(placeable.width, placeable.height) {
                // Not placing a covered page keeps it from being drawn, touched or focused.
                if (!covered) {
                    // A gesture can continue a cancelled one from the other edge, so the edge is read as the page moves.
                    val side = if (held && fromRightEdge()) -1 else 1
                    val distance = placeable.width * side * if (above) 1f else -.25f
                    placeable.placeWithLayer((distance * motion.hidden.value).roundToInt(), 0) {
                        val scale = if (held) 1f - .1f * motion.shrunk.value else 1f
                        scaleX = scale
                        scaleY = scale
                        alpha = 1f - motion.faded.value * if (held) .25f else 1f
                    }
                }
            }
        }.onFocusChanged { focused = it.hasFocus }
            // Opaque, so the gesture's unfaded pages do not show through each other.
            .then(if (opaque) Modifier.background(MaterialTheme.colorScheme.surface) else Modifier)
            .then(if (active) Modifier else Modifier.clearAndSetSemantics {})) { content() }
    }
}

/** How far a page has left, from 0 in view to 1 out of view, for its position, size and opacity. */
private class PageMotion(val hidden: State<Float>, val shrunk: State<Float>, val faded: State<Float>)

/**
 * A page enters and leaves from the right if it lies [above] the other one, and moves a quarter of the width to the left below
 * it. While a back gesture has [held] them, the page shrinks as it follows the finger away from the edge the gesture started
 * from, and its parent grows in behind it from that edge. A covered parent starts its next transition from the values it was
 * left with, so they are 1 however it was covered.
 */
@Composable
private fun <T> Transition<T>.pageMotion(page: T, above: Boolean, held: Boolean): PageMotion {
    val entering = segment.targetState == page
    return PageMotion(
        animateFloat({ if (held) tween(if (entering) 350 else 200) else tween(250) }, "Page slide") { if (it == page) 0f else 1f },
        animateFloat({ when {
            !held -> tween(250)
            entering -> tween(350, 66, LinearEasing)
            else -> tween(250, easing = LinearEasing)
        } }, "Page scale") { if (it == page) 0f else 1f },
        animateFloat({ if (held && entering) tween(75, 66, LinearEasing) else tween(180) }, "Page fade") {
            if (it == page || held && above) 0f else 1f
        })
}
