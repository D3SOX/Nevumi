package me.d3sox.nevumi.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.library.isRadio
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import androidx.compose.ui.input.nestedscroll.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import kotlin.math.abs
import kotlin.math.roundToInt
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.audio_effects
import me.d3sox.nevumi.resources.next_track
import me.d3sox.nevumi.resources.player_album_artwork
import me.d3sox.nevumi.resources.player_audio_output
import me.d3sox.nevumi.resources.player_bpm
import me.d3sox.nevumi.resources.player_elapsed_time
import me.d3sox.nevumi.resources.player_mini_player_position
import me.d3sox.nevumi.resources.player_playback_position
import me.d3sox.nevumi.resources.player_playback_settings
import me.d3sox.nevumi.resources.player_remaining_time
import me.d3sox.nevumi.resources.player_shuffle
import me.d3sox.nevumi.resources.previous_track
import me.d3sox.nevumi.resources.queue
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun PlayerCover(state: AppState, controller: MusicController, track: Track, modifier: Modifier, motion: PlayerMotion) {
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        if (PlayerLyrics.shown(controller)) LyricsCover(state, controller, motion.anchor(PlayerPanel.PLAYING, PlayerElement.ARTWORK)) else
        Surface(Modifier.size(minOf(maxWidth, maxHeight, 420.dp)).then(motion.anchor(PlayerPanel.PLAYING, PlayerElement.ARTWORK)), shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
            MusicArtwork(state, track.id, track.metadata.title, stringResource(Res.string.player_album_artwork, track.metadata.title), maxDimension = 1024)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlayerControls(state: AppState, controller: MusicController, current: Track, requested: Boolean, buffering: Boolean,
    modifier: Modifier, motion: PlayerMotion, visible: Boolean, artworkSwipe: PlayingArtworkSwipe,
    onRepeatCount: () -> Unit, onQueue: () -> Unit, onTitle: () -> Unit, onArtist: (() -> Unit)?, onOutput: () -> Unit, onVisualizer: () -> Unit, onAudioEffects: () -> Unit, onPlaybackSettings: () -> Unit) {
    var seeking by remember(state.playback.entryId) { mutableStateOf<Float?>(null) }
    var seekRequest by remember(state.playback.entryId) { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val positionFlow = remember(controller) { controller.state.map { it.playback.positionMs }.distinctUntilChanged() }
    val positionMs by positionFlow.collectAsState(controller.state.value.playback.positionMs)
    val durationMs = state.playback.durationMs.takeIf { it > 0 } ?: current.metadata.durationMs
    val duration = durationMs.coerceAtLeast(1).toFloat()
    val waveforms = LocalAudioWaveforms.current ?: rememberAudioWaveforms()
    val source = current.sources.firstOrNull { it.id == state.playback.sourceId && !it.kind.streams }
        ?: current.sources.firstOrNull { it.available && !it.kind.streams }
    val peaks by produceState<List<Float>>(emptyList(), source, durationMs > 0) {
        value = emptyList()
        if (source != null) value = waveforms.load(source, durationMs)
    }
    val sliderColors = appSliderColors()
    val activeWave = MaterialTheme.colorScheme.primary
    val inactiveWave = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .28f)
    val waveformReveal = animateFloatAsState(if (peaks.isEmpty()) 0f else 1f,
        tween(320, easing = FastOutSlowInEasing), label = "Waveform entrance")
    val waveformHeights = remember(peaks) {
        val highest = peaks.maxOrNull()?.coerceAtLeast(.001f) ?: 1f
        peaks.map { kotlin.math.sqrt((it / highest).coerceIn(0f, 1f)) }
    }
    val controlsScroll = rememberScrollState()
    // Controls that don't fit fade out at the scrolling edge instead of ending in a hard cut.
    Column(modifier.widthIn(max = 640.dp).fillMaxWidth().graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
        drawContent()
        val edge = 24.dp.toPx()
        if (controlsScroll.canScrollBackward) drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black), 0f, edge), blendMode = BlendMode.DstIn)
        if (controlsScroll.canScrollForward) drawRect(Brush.verticalGradient(listOf(Color.Black, Color.Transparent), size.height - edge, size.height), blendMode = BlendMode.DstIn)
    }.verticalScroll(controlsScroll, enabled = controlsScroll.maxValue > 0).padding(vertical = 24.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        PlayingTrackDetails(state, controller, current, motion, visible, artworkSwipe, onTitle, onArtist)
        if (current.isRadio) LiveIndicator(Modifier.fillMaxWidth())
        else Column(Modifier.fillMaxWidth()) {
            val playbackPosition = stringResource(Res.string.player_playback_position)
            val seekbar = remember(duration) { SliderState(trackRange = 0f..duration) }
            seekbar.value = (seeking ?: positionMs.toFloat()).coerceIn(0f, duration)
            Slider(state = seekbar, colors = sliderColors,
                enabled = durationMs > 0 && state.playback.entryId != null, onValueChange = { seekRequest++; seeking = it },
                onValueChangeFinished = {
                    val entry = state.playback.entryId
                    val request = seekRequest
                    seeking?.let { position -> scope.launch {
                        try { if (entry != null) controller.seekAndConfirm(entry, position.toLong()) }
                        finally { if (request == seekRequest) seeking = null }
                    } }
                }, modifier = Modifier.semantics { contentDescription = playbackPosition }
                    .then(if (peaks.isNotEmpty()) Modifier.testTag("audio-waveform") else Modifier),
                track = { slider ->
                    if (peaks.isEmpty()) SliderDefaults.Track(slider, colors = sliderColors)
                    else Canvas(Modifier.fillMaxWidth().height(48.dp)) {
                        val fraction = slider.value / duration
                        val step = size.width / waveformHeights.size
                        waveformHeights.forEachIndexed { index, height ->
                            val x = (index + .5f) * step
                            val minimum = 1.5.dp.toPx()
                            val half = minimum + (height * (size.height / 2 - minimum)) * waveformReveal.value
                            drawLine(if (x / size.width <= fraction) activeWave else inactiveWave,
                                Offset(x, size.height / 2 - half), Offset(x, size.height / 2 + half),
                                (step * .6f).coerceAtLeast(1f), StrokeCap.Round)
                        }
                    }
                })
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                val position = (seeking ?: positionMs.toFloat()).toLong()
                val remaining = state.preferences.showRemainingTime
                val timeDescription = stringResource(if (remaining) Res.string.player_remaining_time else Res.string.player_elapsed_time)
                Surface(onClick = { controller.updatePreferences { it.copy(showRemainingTime = !it.showRemainingTime) } },
                    modifier = Modifier.semantics { contentDescription = timeDescription },
                    color = androidx.compose.ui.graphics.Color.Transparent, shape = RoundedCornerShape(12.dp)) {
                    Box(Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp).padding(horizontal = 8.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
                        Text(if (remaining) "−${playbackTime((durationMs - position).coerceAtLeast(0))}" else playbackTime(position),
                            style = MaterialTheme.typography.labelMedium)
                    }
                }
                Text(playbackTime(durationMs), style = MaterialTheme.typography.labelMedium)
            }
        }
        Row(Modifier.widthIn(max = 400.dp).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            FilledIconToggleButton(state.queue.unshuffledEntryIds != null, { controller.setQueueShuffled(it) },
                modifier = Modifier.size(48.dp).semantics { selected = state.queue.unshuffledEntryIds != null },
                colors = IconButtonDefaults.filledIconToggleButtonColors(containerColor = androidx.compose.ui.graphics.Color.Transparent,
                    contentColor = MaterialTheme.colorScheme.onSurface, checkedContainerColor = MaterialTheme.colorScheme.primary,
                    checkedContentColor = MaterialTheme.colorScheme.onPrimary)) { Icon(AppIcon.SHUFFLE.vector, stringResource(Res.string.player_shuffle)) }
            AppIconButton(AppIcon.PREVIOUS, stringResource(Res.string.previous_track), Modifier.size(48.dp).then(motion.anchor(PlayerPanel.PLAYING, PlayerElement.PREVIOUS, visible))) { controller.skip(-1) }
            FilledIconButton(onClick = { controller.togglePlayback() }, modifier = Modifier.size(72.dp).then(motion.anchor(PlayerPanel.PLAYING, PlayerElement.PLAY, visible)),
                colors = IconButtonDefaults.filledIconButtonColors(containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary)) {
                PlayPauseIcon(requested, buffering, 36.dp)
            }
            AppIconButton(AppIcon.NEXT, stringResource(Res.string.next_track), Modifier.size(48.dp).then(motion.anchor(PlayerPanel.PLAYING, PlayerElement.NEXT, visible))) { controller.skip(1) }
            PlayerRepeatControl(state.queue, controller, onRepeatCount, Modifier.size(48.dp))
        }
        PlayerToolbar(controller, state.playback.audioInfo?.takeIf { state.preferences.showAudioInfo }?.let { audioInfoLabel(it, state.playback) },
            onOutput, onVisualizer, onAudioEffects, onPlaybackSettings, onQueue)
        AppVolume(controller)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlayerToolbar(controller: MusicController, audioInfo: String?, onOutput: () -> Unit, onVisualizer: () -> Unit,
    onAudioEffects: () -> Unit, onPlaybackSettings: () -> Unit, onQueue: () -> Unit, modifier: Modifier = Modifier) {
    val measurer = rememberTextMeasurer()
    val style = MaterialTheme.typography.labelMedium
    val density = LocalDensity.current
    val leftButtons: @Composable () -> Unit = {
        AppIconButton(AppIcon.DEVICES, stringResource(Res.string.player_audio_output), onClick = onOutput)
        MilkDropButton(onVisualizer)
        AppIconButton(AppIcon.EQUALIZER, stringResource(Res.string.audio_effects), onClick = onAudioEffects)
    }
    val rightButtons: @Composable () -> Unit = {
        AppIconButton(AppIcon.SETTINGS, stringResource(Res.string.player_playback_settings), onClick = onPlaybackSettings)
        LyricsButton(controller)
        AppIconButton(AppIcon.QUEUE, stringResource(Res.string.queue), onClick = onQueue)
    }
    val info: @Composable (Int, Modifier) -> Unit = { width, textModifier ->
        if (audioInfo != null) Text(measurer.wrapAudioInfo(audioInfo, style, width), style = style,
            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = textModifier.testTag("playing-audio-info"))
    }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val groupWidth = 48.dp * 3
        val fullWidth = constraints.maxWidth
        val infoWidth = with(density) { fullWidth - groupWidth.roundToPx() * 2 - 8.dp.roundToPx() * 2 }
        // The tempo and key can arrive while a song plays, so this reserves space for them. Rare codecs can still be longer.
        val inline = audioInfo != null && maxOf(measurer.lineWidth(LONG_AUDIO_INFO, style), measurer.lineWidth(audioInfo, style)) <= infoWidth
        val actionsPerRow = if (maxWidth < groupWidth * 2) 3 else 6
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (inline) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.width(groupWidth)) { leftButtons() }
                    info(infoWidth, Modifier.weight(1f).padding(horizontal = 8.dp))
                    Row(Modifier.width(groupWidth), horizontalArrangement = Arrangement.End) { rightButtons() }
                }
            } else {
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalArrangement = Arrangement.spacedBy(8.dp),
                    maxItemsInEachRow = actionsPerRow) {
                    leftButtons()
                    rightButtons()
                }
            }
            if (!inline) info(fullWidth, Modifier.fillMaxWidth())
        }
    }
}

private const val LONG_AUDIO_INFO = "FLAC · 9216 kb/s · 176.4 kHz · 188 BPM · G♯m"

private fun TextMeasurer.lineWidth(text: String, style: TextStyle) = measure(text, style, softWrap = false).size.width

/** Breaks [info] that doesn't fit [width] between two details, never inside one, into the narrowest two lines. */
private fun TextMeasurer.wrapAudioInfo(info: String, style: TextStyle, width: Int): String =
    if (lineWidth(info, style) <= width) info
    else Regex(" · ").findAll(info).map { info.replaceRange(it.range, "\n") }.minByOrNull { lineWidth(it, style) } ?: info

internal fun playbackTime(milliseconds: Long): String {
    val seconds = milliseconds.coerceAtLeast(0) / 1_000
    return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
}

@Composable
private fun audioInfoLabel(info: me.d3sox.nevumi.playback.AudioInfo, playback: me.d3sox.nevumi.playback.PlaybackStatus) = buildList {
    add(info.format)
    info.bitrateBitsPerSecond?.takeIf { it > 0 }?.let { add("${(it / 1_000.0).roundToInt()} kb/s") }
    info.sampleRateHz?.takeIf { it > 0 }?.let { rate ->
        val fraction = (rate % 1_000).toString().padStart(3, '0').trimEnd('0')
        add("${rate / 1_000}${if (fraction.isEmpty()) "" else ".$fraction"} kHz")
    }
    playback.bpm?.let { add(stringResource(Res.string.player_bpm, it.roundToInt())) }
    playback.key?.let { add(it.toString()) }
}.joinToString(" · ")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MiniPlayerSeekBar(controller: MusicController, modifier: Modifier) {
    val playbackFlow = remember(controller) { controller.state.map { it.playback }.distinctUntilChanged() }
    val playback by playbackFlow.collectAsState(controller.state.value.playback)
    var seeking by remember(playback.entryId) { mutableStateOf<Float?>(null) }
    var seekRequest by remember(playback.entryId) { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val duration = playback.durationMs.coerceAtLeast(1).toFloat()
    val value = (seeking ?: playback.positionMs.toFloat()).coerceIn(0f, duration)
    val active = MaterialTheme.colorScheme.primary
    val inactive = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .6f)
    val interaction = remember { MutableInteractionSource() }
    val dragging by interaction.collectIsDraggedAsState()
    val description = stringResource(Res.string.player_mini_player_position)
    val seekbar = remember(duration) { SliderState(trackRange = 0f..duration) }
    seekbar.value = value
    Slider(state = seekbar, onValueChange = { seekRequest++; seeking = it },
        enabled = playback.durationMs > 0, interactionSource = interaction,
        onValueChangeFinished = {
            val entry = playback.entryId
            val request = seekRequest
            seeking?.let { position -> scope.launch {
                try { if (entry != null) controller.seekAndConfirm(entry, position.toLong()) }
                finally { if (request == seekRequest) seeking = null }
            } }
        }, modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp).height(24.dp).semantics { contentDescription = description },
        thumb = { Spacer(Modifier.size(10.dp)) },
        track = { Canvas(Modifier.fillMaxWidth().height(10.dp)) {
            val center = Offset(size.width * value / duration, size.height / 2)
            drawLine(inactive, Offset(0f, center.y), Offset(size.width, center.y), 3.dp.toPx(), StrokeCap.Round)
            drawLine(active, Offset(0f, center.y), center, 3.dp.toPx(), StrokeCap.Round)
            if (dragging) drawCircle(active, 5.dp.toPx(), center)
        } })
}

private suspend fun MusicController.seekAndConfirm(entryId: String, positionMs: Long) {
    seekCurrentEntry(entryId, positionMs).join()
    withTimeoutOrNull(3_000) {
        state.first { it.playback.entryId != entryId || it.playback.error != null || abs(it.playback.positionMs - positionMs) <= 250 }
    }
}
