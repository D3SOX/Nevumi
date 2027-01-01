package me.d3sox.nevumi.ui

import androidx.compose.animation.core.spring
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.LyricsState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.LibraryTab
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.library.inLibrary
import me.d3sox.nevumi.library.isRadio
import me.d3sox.nevumi.library.youTubeVideoId
import me.d3sox.nevumi.settings.PlayerButton
import me.d3sox.nevumi.settings.PlayerLayout
import me.d3sox.nevumi.settings.TrackAction
import me.d3sox.nevumi.youtube.YouTubeCollectionKind
import me.d3sox.nevumi.playback.RepeatMode
import me.d3sox.nevumi.queue.QueueSection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import androidx.compose.ui.input.nestedscroll.*
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.toSize
import kotlin.math.abs
import kotlin.math.roundToInt
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.stringResource

internal enum class PlayerPanel { MINI, PLAYING, QUEUE }

/** Moves the [sheet] in [sheetScope], which has to live as long as the sheet: leaving the page must not stop it between two panels. */
@Composable
internal fun PlayerPanels(state: AppState, controller: MusicController, sheet: AnchoredDraggableState<PlayerPanel>, sheetScope: CoroutineScope, navigationHeight: androidx.compose.ui.unit.Dp = 80.dp,
    onPairedDevices: () -> Unit = {}, onAudioEffects: () -> Unit = {}, onCustomize: () -> Unit = {}, docked: Boolean = false, lyrics: LyricsState?, savedQueues: (String?) -> Unit) {
    val current = state.tracks.firstOrNull { it.id == (state.playback.trackId ?: state.queue.currentTrackId) } ?: return
    val requested = state.playback.playWhenReady && !state.playback.ended && state.playback.error == null
    val buffering = rememberBuffering(state.playback)
    val scope = rememberCoroutineScope()
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    fun dismissSearchInput() { focus.clearFocus(force = true); keyboard?.hide() }
    // A docked player sits beside the page instead of covering it, so it leaves the keyboard alone.
    LaunchedEffect(sheet.targetValue) {
        if (!docked && sheet.targetValue != PlayerPanel.MINI) dismissSearchInput()
    }
    val navigateContext = LocalPlayingContextNavigate.current
    val openYouTubeLinkedPage = LocalOpenYouTubeLinkedPage.current
    val motion = remember(sheet, scope) { PlayerMotion(scope) }
    var playingArtworkBounds by remember(current.id) { mutableStateOf<Rect?>(null) }
    var showRepeatCount by remember { mutableStateOf(false) }
    var repeatCount by remember { mutableStateOf("2") }
    var choosingOutput by remember { mutableStateOf(false) }
    // Opening the preset keyboard can move the player controls between portrait and landscape layouts.
    var showingMilkDrop by remember { mutableStateOf(false) }
    var showingLyrics by remember { mutableStateOf(false) }
    var showingPlaybackSettings by remember { mutableStateOf(false) }
    var showingSleepTimer by remember { mutableStateOf(false) }
    val layout = state.preferences.playerLayout
    // While the next song's lyrics load, they keep their place, so the cover doesn't jump between two songs that both have some.
    val hasLyrics = remember { mutableStateOf(false) }
    if (lyrics != LyricsState.Loading) hasLyrics.value = lyrics is LyricsState.Available
    val coverForm = when (layout) {
        PlayerLayout.LYRICS -> if (hasLyrics.value) CoverForm.SMALL else CoverForm.CARD
        PlayerLayout.DISC -> CoverForm.DISC
        PlayerLayout.FULL_COVER -> CoverForm.BACKDROP
        PlayerLayout.STANDARD, PlayerLayout.CENTERED, PlayerLayout.TITLE_ON_TOP -> CoverForm.CARD
    }
    val centeredDetails = layout == PlayerLayout.CENTERED || layout == PlayerLayout.DISC
    val navigate = LocalLibraryNavigate.current
    val queueScroll = rememberLazyListState()
    val queueList = rememberQueueListState(state, controller, queueScroll)
    val previousTrackLimit = queueList.previousTrackLimit(state.preferences)
    val catalog = rememberDerived(null, emptyList(), listOf(state.tracks)) { state.tracks.associateBy { it.id } }
    val panelThreshold = with(LocalDensity.current) { 120.dp.toPx() }
    var panelAnimation by remember { mutableStateOf<Job?>(null) }
    fun show(panel: PlayerPanel) {
        if (!docked && panel != PlayerPanel.MINI) dismissSearchInput()
        panelAnimation?.cancel()
        panelAnimation = sheetScope.launch { sheet.animateTo(panel, spring()) }
    }
    var backPanel by remember { mutableStateOf<PlayerPanel?>(null) }
    var backStart by remember { mutableFloatStateOf(0f) }
    val trackSwipeThreshold = with(LocalDensity.current) { 56.dp.toPx() }
    val touchSlop = androidx.compose.ui.platform.LocalViewConfiguration.current.touchSlop
    val artworkSwipe = remember(controller) { PlayingArtworkSwipe() }
    var dragAxis by remember { mutableStateOf<Orientation?>(null) }
    var dragOrigin by remember { mutableStateOf(PlayerPanel.MINI) }
    var dragDistance by remember { mutableFloatStateOf(0f) }
    var artworkDragAllowed by remember { mutableStateOf(false) }
    val panelDrag = rememberDraggable2DState { delta ->
        if (dragAxis == null) {
            dragAxis = if (abs(delta.x) > abs(delta.y)) Orientation.Horizontal else Orientation.Vertical
            if (dragAxis == Orientation.Vertical && delta.y < 0 && sheet.currentValue == PlayerPanel.MINI) dismissSearchInput()
            if (dragAxis == Orientation.Horizontal && artworkDragAllowed) {
                val latest = controller.state.value
                artworkSwipe.begin(latest, latest.tracks.firstOrNull { it.id == latest.playback.trackId } ?: current)
            }
        }
        if (dragAxis == Orientation.Vertical) { dragDistance += delta.y; sheet.dispatchRawDelta(delta.y) }
        else if (artworkDragAllowed) artworkSwipe.drag(delta.x)
    }
    // A song queued again from the player or queue keeps where it first came from.
    SongActionHost(current, state, controller, artworkOrigin = { playingArtworkBounds }, artworkCornerRadius = when (coverForm) {
        CoverForm.CARD -> 28.dp
        CoverForm.SMALL -> 12.dp
        CoverForm.DISC -> with(LocalDensity.current) { ((playingArtworkBounds?.width ?: 0f) / 2).toDp() }
        CoverForm.BACKDROP -> 0.dp
    },
        rightClickMenu = false, queueOrigin = state.queue.originOf(state.playback.entryId ?: state.queue.currentEntryId)) { songActionAvailable, performSongAction, openPlayingMenu, playingMenuOpen ->
    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds().onGloballyPositioned { motion.origin = it.positionInRoot() }) {
        val height = maxHeight
        val heightPx = with(LocalDensity.current) { height.toPx() }
        val miniHeight = 96.dp
        val miniBottomInset = with(LocalDensity.current) { navigationHeight.toPx() }
        val miniPx = with(LocalDensity.current) { miniHeight.toPx() }
        val miniAnchor = (heightPx - miniPx - miniBottomInset).coerceAtLeast(1f)
        motion.miniAnchor = miniAnchor
        motion.height = heightPx
        val previousMiniAnchor = sheet.anchors.positionOf(PlayerPanel.MINI)
        val rawOffset = sheet.offset
        // Insets change before AnchoredDraggable updates its anchors. Keep a resting mini
        // player collapsed during that frame, while preserving actual drag progress.
        val offset = if (sheet.targetValue == PlayerPanel.MINI && previousMiniAnchor.isFinite() &&
            rawOffset.isFinite() && abs(rawOffset - previousMiniAnchor) < .5f) miniAnchor
            else rawOffset.takeIf { it.isFinite() } ?: if (docked) 0f else miniAnchor
        motion.layoutOffset = offset
        val expansion = (1 - offset / miniAnchor).coerceIn(0f, 1f)
        val queueProgress = (-offset / heightPx).coerceIn(0f, 1f)
        // Back goes to the handler registered last, so register this one when the player opens, after any page it covers.
        // A docked player is not a layer above the page, so back keeps navigating the page.
        if (!docked && LocalNavigationActive.current && (backPanel != null || sheet.targetValue != PlayerPanel.MINI)) PlatformPredictiveBackHandler(enabled = true,
            onStarted = { backPanel = sheet.targetValue; backStart = sheet.requireOffset() },
            onProgress = { progress ->
                val destination = if (backPanel == PlayerPanel.QUEUE) 0f else heightPx - miniPx - miniBottomInset
                sheet.dispatchRawDelta(backStart + (destination - backStart) * progress - sheet.requireOffset())
            }, onCancelled = {
                val origin = backPanel ?: sheet.targetValue
                sheetScope.launch { sheet.animateTo(origin, spring()); backPanel = null }
            }, onBack = {
                val origin = backPanel ?: sheet.targetValue
                backPanel = null
                show(if (origin == PlayerPanel.QUEUE) PlayerPanel.PLAYING else PlayerPanel.MINI)
            })
        val queueVisible by remember(sheet) { derivedStateOf { sheet.offset < 0f || sheet.targetValue == PlayerPanel.QUEUE } }
        // Removing earlier tracks shifts the current row; that must not pull a scrolled history back to it.
        LaunchedEffect(queueVisible, state.queue.currentEntryId, previousTrackLimit) {
            if (queueVisible && state.queue.entries.isNotEmpty()) {
                withFrameNanos { }
                queueScroll.scrollToItem(queueList.rows.indexOfFirst { it.key == "queue:current" }.coerceAtLeast(0))
            }
        }
        SideEffect {
            val anchors = DraggableAnchors {
                if (!docked) PlayerPanel.MINI at heightPx - miniPx - miniBottomInset
                PlayerPanel.PLAYING at 0f
                PlayerPanel.QUEUE at -heightPx
            }
            if (anchors != sheet.anchors) {
                // Resizing for the IME must not snap a held custom drag to a resting anchor.
                val heldOffset = sheet.offset.takeIf { dragAxis == Orientation.Vertical && it.isFinite() }
                sheet.updateAnchors(anchors, newTarget = sheet.targetValue)
                if (heldOffset != null) sheet.dispatchRawDelta(heldOffset - sheet.requireOffset())
            }
        }
        val fling = AnchoredDraggableDefaults.flingBehavior(sheet, positionalThreshold = { minOf(it * .3f, panelThreshold) })
        val drag = Modifier.draggable2D(panelDrag, startDragImmediately = sheet.isAnimationRunning,
            onDragStarted = {
                panelAnimation?.cancel()
                dragAxis = null
                dragOrigin = sheet.targetValue
                dragDistance = 0f
                artworkDragAllowed = sheet.targetValue == PlayerPanel.PLAYING && abs(sheet.requireOffset()) < 1f
            }, onDragStopped = { velocity ->
                if (dragAxis == Orientation.Vertical) panelAnimation = sheetScope.launch {
                    // A retraced gesture returns to its origin even if IME dismissal moved that anchor.
                    if (abs(dragDistance) <= touchSlop + 1f && abs(velocity.y) < 800f) {
                        sheet.animateTo(dragOrigin, spring())
                        return@launch
                    }
                    sheet.anchoredDrag { anchors ->
                        with(fling) {
                            object : ScrollScope {
                                override fun scrollBy(pixels: Float): Float {
                                    val before = sheet.requireOffset()
                                    dragTo((before + pixels).coerceIn(anchors.minPosition(), anchors.maxPosition()))
                                    return sheet.requireOffset() - before
                                }
                            }.performFling(velocity.y)
                        }
                    }
                    // Insets that change in the fling's last frame, such as on returning to the app, move the anchor it just reached.
                    sheet.settle(spring())
                }
                else if (artworkDragAllowed) scope.launch { artworkSwipe.settle(controller, trackSwipeThreshold, true) }
                dragAxis = null
            })
        val collapsed = sheet.targetValue == PlayerPanel.MINI && expansion <= .001f
        var coverBeside by remember { mutableStateOf(false) }
        // Unlike the desktop's own window, the visualizer covers the player on Android.
        val artworkCovered = showingMilkDrop && milkDropBackgroundSupported
        val artworkModifier = Modifier.onGloballyPositioned { playingArtworkBounds = Rect(it.positionOnScreen(), it.size.toSize()) }
            .graphicsLayer { alpha = if (playingMenuOpen) 0f else 1f }
        Box(Modifier.fillMaxWidth().offset {
            IntOffset(0, offset.roundToInt())
        }.wrapContentHeight(unbounded = true, align = Alignment.Top).height(if (collapsed) miniHeight else height * 2).clipToBounds().then(drag)) {
        Column(Modifier.fillMaxWidth().wrapContentHeight(unbounded = true, align = Alignment.Top)) {
            Surface(Modifier.height(height).fillMaxWidth(), color = MaterialTheme.colorScheme.surface) {
                Box {
                    // The cover moves above the controls, but its glow belongs behind all player content.
                    Box(Modifier.fillMaxSize().offset { IntOffset(0, -offset.roundToInt()) }) {
                        val milkDropBackground = state.preferences.milkDrop.background && milkDropBackgroundSupported
                        // The opaque visualizer hides the glow once open, so drawing it only flashes it while the sheet moves.
                        if (!milkDropBackground && coverForm != CoverForm.BACKDROP) PlayerMotionGlow(motion, state.artwork[current.id], expansion, queueProgress)
                        // The full visualizer reads the same audio, so the background stops while it's open.
                        if (milkDropBackground && !showingMilkDrop &&
                            expansion > 0f && queueProgress < 1f)
                            MilkDropBackground(state, controller, Modifier.fillMaxSize().graphicsLayer { alpha = expansion * (1 - queueProgress) })
                        if (coverForm == CoverForm.BACKDROP && !collapsed) PlayerBackdrop(motion, state, controller, current, expansion, queueProgress,
                            artworkSwipe, covered = artworkCovered, beside = coverBeside, lyricsHeight = lyricsOverCoverHeight(lyrics), modifier = artworkModifier)
                    }
                    // A restored queue starts collapsed; measuring the hidden controls delays the first window.
                    if (!collapsed) Column(Modifier.fillMaxSize().testTag("now-playing").graphicsLayer {
                        translationY = (-offset).coerceAtLeast(0f)
                        val visible = 1 - queueProgress
                        alpha = expansion * visible * visible * visible * visible
                    }
                        .then(if (collapsed || queueProgress >= .999f) Modifier.clearAndSetSemantics {} else Modifier)) {
                        // The title opens where this song was played or added from, which differs from the queue's for a song queued later.
                        val openSongOrigin = {
                            val origin = state.queue.originOf(state.playback.entryId ?: state.queue.currentEntryId)
                            val videoId = current.youTubeVideoId?.takeIf { state.preferences.youTube }
                            // A YouTube song played from search has no page, and the Songs tab leaves it out, so its album stands in.
                            if ((origin ?: me.d3sox.nevumi.queue.QueueOrigin()) == me.d3sox.nevumi.queue.QueueOrigin() && videoId != null && !current.inLibrary)
                                openYouTubeLinkedPage(videoId, YouTubeCollectionKind.ALBUM)
                            else navigateContext(origin ?: me.d3sox.nevumi.queue.QueueOrigin(), current.id)
                        }
                        // A YouTube song whose artist has no library page opens the artist's YouTube Music page instead.
                        // A station's line names what it plays now rather than an artist, so it opens nothing.
                        val artistVideoId = current.youTubeVideoId?.takeIf { state.preferences.youTube }
                        val openArtist: (() -> Unit)? = when {
                            current.isRadio -> null
                            songActionAvailable(TrackAction.GO_ARTIST) -> ({ performSongAction(TrackAction.GO_ARTIST) })
                            artistVideoId != null -> ({ openYouTubeLinkedPage(artistVideoId, YouTubeCollectionKind.ARTIST) })
                            else -> null
                        }
                        fun press(button: PlayerButton) {
                            when (button) {
                                PlayerButton.OUTPUT -> choosingOutput = true
                                PlayerButton.VISUALIZER -> showingMilkDrop = true
                                PlayerButton.AUDIO_EFFECTS -> onAudioEffects()
                                PlayerButton.PLAYBACK_SETTINGS -> showingPlaybackSettings = true
                                PlayerButton.LYRICS -> showingLyrics = true
                                PlayerButton.QUEUE -> show(PlayerPanel.QUEUE)
                                PlayerButton.SLEEP_TIMER -> showingSleepTimer = true
                                PlayerButton.SONG_RADIO -> current.songRadioSeed?.let { navigate(LibraryTab.HOME, SONG_RADIO_ORIGIN + it) }
                                PlayerButton.GO_ARTIST -> openArtist?.invoke()
                                else -> button.action?.let(performSongAction)
                            }
                        }
                        fun enabled(button: PlayerButton) = when (button) {
                            PlayerButton.SONG_RADIO -> current.songRadioSeed != null
                            PlayerButton.GO_ARTIST -> openArtist != null
                            else -> button.action?.let(songActionAvailable) ?: true
                        }
                        var headerHeight by remember { mutableIntStateOf(0) }
                        Row(Modifier.fillMaxWidth().onSizeChanged { headerHeight = it.height }.padding(horizontal = 8.dp).heightIn(min = 64.dp), verticalAlignment = Alignment.CenterVertically) {
                            // The docked player cannot collapse; the space keeps the context centered between the buttons.
                            if (docked) Spacer(Modifier.width(48.dp))
                            else AppIconButton(AppIcon.DOWN, stringResource(Res.string.player_collapse)) { show(PlayerPanel.MINI) }
                            val playingContext = stringResource(Res.string.player_playing_context)
                            val liveQueue = state.savedQueues.firstOrNull { it.id == state.queue.selectedSavedQueueId }
                            val manualTrack = state.queue.entries.getOrNull(state.queue.currentIndex)?.section == QueueSection.MANUAL
                            Column(Modifier.weight(1f).clickable {
                                if (liveQueue != null || manualTrack) show(PlayerPanel.QUEUE)
                                else navigateContext(state.queue.origin ?: me.d3sox.nevumi.queue.QueueOrigin(), current.id)
                            }.semantics { contentDescription = playingContext }, horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(stringResource(Res.string.player_playing_from), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                PlayerMarquee(liveQueue?.name ?: if (manualTrack) stringResource(Res.string.queue_export_up_next) else state.queue.contextName,
                                    MaterialTheme.typography.titleSmall, centerProgress = 1f)
                            }
                            AppIconButton(AppIcon.MORE, stringResource(Res.string.track_options, current.metadata.title), onClick = openPlayingMenu)
                        }
                        // The controls pad themselves vertically, so content scrolled into the margin fades instead of being cut at it.
                        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 24.dp)) {
                            val controlsVisible = expansion >= .999f && queueProgress == 0f
                            val contentHeight = maxHeight - 48.dp
                            val minimumCover = 120.dp
                            val minimumCoverPx = with(LocalDensity.current) { minimumCover.roundToPx() }
                            // Beside the cover, the controls keep the width their transport row and toolbar need.
                            val sideControlsWidth = maxOf((maxWidth - 32.dp) / 2, 288.dp)
                            val side = maxWidth > contentHeight && maxWidth - 32.dp - sideControlsWidth >= minimumCover
                            // Above the controls, the cover shrinks to the room they leave. In a short window, such as split screen,
                            // it gives that room up when too little is left. A new size or layout, or other controls, try it again.
                            var coverless by remember(maxWidth, maxHeight, layout, coverForm, state.preferences.playerButtons.size, state.preferences.showAudioInfo) { mutableStateOf(false) }
                            SideEffect { coverBeside = side }
                            // Switching between these layouts moves the cover and controls, so a dialog or sheet they opened stays open.
                            val movableCover = remember { movableContentOf<@Composable () -> Unit> { it() } }
                            val movableDetails = remember { movableContentOf<@Composable () -> Unit> { it() } }
                            val movableControls = remember { movableContentOf<@Composable () -> Unit> { it() } }
                            val cover: @Composable (Modifier) -> Unit = { modifier -> movableCover {
                                when (coverForm) {
                                    CoverForm.SMALL -> LyricsPanel(state, controller, modifier)
                                    CoverForm.BACKDROP -> Box(modifier) {
                                        // The cover reaches from behind the header to below the song's details, and to the edges of the player.
                                        Box(Modifier.fillMaxSize().outset(start = 24.dp, top = with(LocalDensity.current) { headerHeight.toDp() },
                                            end = if (side) 32.dp else 24.dp, bottom = if (side) 0.dp else BackdropOverlap)
                                            .then(motion.anchor(PlayerPanel.PLAYING, PlayerElement.ARTWORK)))
                                        LyricsOverCover(lyrics, controller, { showingLyrics = true }, Modifier.fillMaxSize())
                                    }
                                    else -> PlayerCover(state, controller, current, lyrics, modifier, motion) { showingLyrics = true }
                                }
                            } }
                            val details: @Composable () -> Unit = { movableDetails {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                    if (coverForm == CoverForm.SMALL) Box(Modifier.size(64.dp).then(motion.anchor(PlayerPanel.PLAYING, PlayerElement.ARTWORK)))
                                    PlayingTrackDetails(state, controller, current, motion, controlsVisible, artworkSwipe, openSongOrigin, openArtist,
                                        centeredDetails, Modifier.weight(1f))
                                }
                            } }
                            val controls: @Composable (Modifier, Boolean) -> Unit = { modifier, withDetails -> movableControls {
                                PlayerControls(state, controller, current, requested, buffering, modifier, motion, controlsVisible,
                                    onRepeatCount = { repeatCount = (state.queue.repeatPlays ?: 2).toString(); showRepeatCount = true },
                                    button = { PlayerButtonView(it, state, current, enabled(it)) { press(it) } }, details = details.takeIf { withDetails })
                            } }
                            // The cover's top padding keeps its glow and bounce away from the header, which a backdrop lies behind.
                            val coverPadding = if (coverForm == CoverForm.BACKDROP || coverForm == CoverForm.SMALL) 0.dp else 24.dp
                            if (!side && coverless) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                // The moving artwork shrinks into this empty anchor instead of covering the controls.
                                if (coverForm != CoverForm.SMALL)
                                    Box(Modifier.align(Alignment.TopCenter).size(0.dp).then(motion.anchor(PlayerPanel.PLAYING, PlayerElement.ARTWORK)))
                                controls(Modifier.fillMaxWidth(), true)
                            } else if (side) Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(32.dp)) {
                                cover(Modifier.weight(1f).fillMaxHeight().padding(vertical = coverPadding))
                                controls(Modifier.width(sideControlsWidth), true)
                            } else Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                                // The lyrics belong below the small cover, which sits beside the title.
                                val detailsOnTop = layout == PlayerLayout.TITLE_ON_TOP || coverForm == CoverForm.SMALL
                                if (detailsOnTop) Box(Modifier.widthIn(max = 640.dp).padding(top = 8.dp)) { details() }
                                cover(Modifier.weight(1f).fillMaxWidth().padding(top = coverPadding)
                                    .onSizeChanged { if (it.height < minimumCoverPx) coverless = true })
                                controls(Modifier.fillMaxWidth(), !detailsOnTop)
                            }
                        }

                    }
                    if (expansion < .999f) Surface(
                        Modifier.height(miniHeight).fillMaxWidth().padding(8.dp).testTag("mini-player")
                            .graphicsLayer { alpha = (offset / miniAnchor).coerceIn(0f, 1f) },
                        shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                        Box {
                            MiniPlayerCarousel(state, controller, current, buffering, motion, collapsed) { show(PlayerPanel.PLAYING) }
                            // A live station has no length to show or seek in.
                            if (!current.isRadio) MiniPlayerSeekBar(controller, Modifier.align(Alignment.BottomCenter).offset(y = 6.dp))
                        }
                    }
                }
            }
            if (!collapsed) QueuePanel(state, controller, queueList, queueScroll, catalog, sheet, motion, current, requested, buffering,
                queueProgress, docked, heightPx, panelThreshold, ::show, savedQueues, Modifier.height(height).fillMaxWidth())
        }
        Box(Modifier.fillMaxSize().offset { IntOffset(0, -offset.roundToInt()) }) {
            if (!collapsed && queueProgress < .999f) {
                PlayerMotionElements(motion, state, controller, current, buffering, expansion, queueProgress, artworkSwipe,
                    artworkCovered, coverForm, centeredDetails, artworkModifier)
            }
        }
        }
    }
    }
    if (choosingOutput) AudioOutputPicker(controller, { choosingOutput = false }, onPairedDevices)
    if (showingMilkDrop) MilkDropVisualizer(state, controller) { showingMilkDrop = false }
    if (showingPlaybackSettings) PlaybackQuickSettings(state, controller,
        audioEffects = { showingPlaybackSettings = false; onAudioEffects() },
        customize = { showingPlaybackSettings = false; onCustomize() }, close = { showingPlaybackSettings = false })
    if (showingSleepTimer) SleepTimerDialog(state, controller) { showingSleepTimer = false }
    if (showingLyrics) LyricsSheet(state, controller, current, requested, buffering) { showingLyrics = false }
    QueueDialogs(state, controller, queueList, catalog)
    if (showRepeatCount) {
        val plays = repeatCount.toIntOrNull()?.takeIf { it > 0 }
        KeyboardAlertDialog(onDismissRequest = { showRepeatCount = false }, title = { Text(stringResource(Res.string.player_repeat_this_song)) }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(Res.string.player_repeat_this_song_text))
                OutlinedTextField(repeatCount, { repeatCount = it }, label = { Text(stringResource(Res.string.player_total_plays)) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), isError = plays == null,
                    supportingText = { if (plays == null) Text(stringResource(Res.string.player_enter_positive_number)) }, modifier = Modifier.fillMaxWidth())
            }
        }, confirmButton = { TextButton(enabled = plays != null, onClick = {
            controller.setQueueRepeat(RepeatMode.ONE, requireNotNull(plays)); showRepeatCount = false
        }) { Text(stringResource(Res.string.player_set_repeat_count)) } }, dismissButton = { TextButton(onClick = { showRepeatCount = false }) { Text(stringResource(Res.string.cancel)) } })
    }
}

/** Reaches past the space the content gets by these distances, without moving anything around it. */
private fun Modifier.outset(start: Dp, top: Dp, end: Dp, bottom: Dp) = layout { measurable, constraints ->
    val content = measurable.measure(Constraints.fixed(constraints.maxWidth + (start + end).roundToPx(), constraints.maxHeight + (top + bottom).roundToPx()))
    layout(constraints.maxWidth, constraints.maxHeight) { content.placeRelative(-start.roundToPx(), -top.roundToPx()) }
}

@Composable
internal fun MiniTrackInformation(state: AppState, track: Track, modifier: Modifier, preview: String? = null, motion: PlayerMotion? = null, visible: Boolean = true) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Surface(Modifier.size(48.dp).then(motion?.anchor(PlayerPanel.MINI, PlayerElement.ARTWORK, visible) ?: Modifier)
            .then(if (preview == null && visible) Modifier.testTag("player-artwork") else Modifier), shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
            MusicArtwork(state, track.id,
                if (preview == null) stringResource(Res.string.player_mini_player_artwork, track.metadata.title) else stringResource(Res.string.player_track_preview, preview, track.metadata.title))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            PlayerMarquee(track.metadata.title, MaterialTheme.typography.titleSmall,
                if (preview == null) motion?.anchor(PlayerPanel.MINI, PlayerElement.TITLE, visible) ?: Modifier else Modifier.testTag("mini-preview-title"),
                marqueeState = if (preview == null) motion?.marquee(PlayerElement.TITLE, track.metadata.title) else null, active = visible)
            PlayerMarquee(artistLine(track, state), MaterialTheme.typography.bodySmall,
                motion?.anchor(PlayerPanel.MINI, PlayerElement.ARTIST, visible) ?: Modifier, color = MaterialTheme.colorScheme.onSurfaceVariant,
                marqueeState = if (preview == null) motion?.marquee(PlayerElement.ARTIST, artistLine(track, state)) else null, active = visible)
        }
    }
}

