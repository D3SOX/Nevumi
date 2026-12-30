package me.d3sox.nevumi.ui

import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.Track
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlin.math.roundToInt
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun MiniPlayerCarousel(state: AppState, controller: MusicController, current: Track, buffering: Boolean, motion: PlayerMotion,
    visible: Boolean, expand: () -> Unit) {
    val swipe = remember(controller) { PlayingArtworkSwipe() }
    val latest by rememberUpdatedState(state to current)
    val scope = rememberCoroutineScope()
    val threshold = with(LocalDensity.current) { 56.dp.toPx() }
    val requested = state.playback.playWhenReady && !state.playback.ended && state.playback.error == null
    fun settle(commit: Boolean) { scope.launch { swipe.settle(controller, threshold, commit) } }
    Row(Modifier.fillMaxSize().padding(bottom = 12.dp).holdDrag().pointerInput(controller) {
        detectHorizontalDragGestures(onDragStart = { swipe.begin(latest.first, latest.second) },
            onHorizontalDrag = { change, amount -> change.consume(); swipe.drag(amount) },
            onDragEnd = { settle(true) }, onDragCancel = { settle(false) })
    }.clickable(onClick = expand).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f).fillMaxHeight().clipToBounds().onSizeChanged { swipe.width = it.width.toFloat() }) {
            val forward = swipe.offset < 0
            val neighbor = if (forward) swipe.preview?.next else swipe.preview?.previous
            MiniTrackInformation(state, swipe.preview?.current ?: current, Modifier.fillMaxSize().offset { IntOffset(swipe.offset.roundToInt(), 0) },
                motion = motion, visible = visible)
            if (swipe.offset != 0f && neighbor != null) MiniTrackInformation(state, neighbor.track,
                Modifier.fillMaxSize().offset { IntOffset((swipe.offset + if (forward) swipe.width else -swipe.width).roundToInt(), 0) },
                stringResource(if (forward) Res.string.next else Res.string.previous))
        }
        AppVolume(controller, Modifier.width(200.dp).padding(end = 12.dp))
        AppIconButton(AppIcon.PREVIOUS, stringResource(Res.string.previous_track), motion.anchor(PlayerPanel.MINI, PlayerElement.PREVIOUS, visible)) { controller.skip(-1) }
        FilledIconButton(onClick = { controller.togglePlayback() }, modifier = Modifier.size(48.dp).then(motion.anchor(PlayerPanel.MINI, PlayerElement.PLAY, visible)), shape = CircleShape,
            colors = IconButtonDefaults.filledIconButtonColors(containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary)) {
            PlayPauseIcon(requested, buffering, 24.dp)
        }
        AppIconButton(AppIcon.NEXT, stringResource(Res.string.next_track), motion.anchor(PlayerPanel.MINI, PlayerElement.NEXT, visible)) { controller.skip(1) }
    }
}
