package me.d3sox.nevumi.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.queue.QueueEntry
import me.d3sox.nevumi.queue.QueueSection
import me.d3sox.nevumi.queue.QueueSnapshot
import me.d3sox.nevumi.queue.QueueClear
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import androidx.compose.ui.input.nestedscroll.*
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.toSize
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.all
import me.d3sox.nevumi.resources.cancel
import me.d3sox.nevumi.resources.clear
import me.d3sox.nevumi.resources.export_queue
import me.d3sox.nevumi.resources.move_down
import me.d3sox.nevumi.resources.move_up
import me.d3sox.nevumi.resources.next
import me.d3sox.nevumi.resources.player_clear_all_text
import me.d3sox.nevumi.resources.player_clear_all_title
import me.d3sox.nevumi.resources.player_clear_duplicates_text
import me.d3sox.nevumi.resources.player_clear_duplicates_title
import me.d3sox.nevumi.resources.player_clear_next_text
import me.d3sox.nevumi.resources.player_clear_next_title
import me.d3sox.nevumi.resources.player_clear_previous_text
import me.d3sox.nevumi.resources.player_clear_previous_title
import me.d3sox.nevumi.resources.player_clear_queue
import me.d3sox.nevumi.resources.player_clear_queue_text
import me.d3sox.nevumi.resources.player_duplicated_tracks
import me.d3sox.nevumi.resources.player_jump_to_song
import me.d3sox.nevumi.resources.player_manage_saved_queues
import me.d3sox.nevumi.resources.player_show_queue_details
import me.d3sox.nevumi.resources.player_selected
import me.d3sox.nevumi.resources.player_manual_queue_time_remaining
import me.d3sox.nevumi.resources.player_new_empty_queue
import me.d3sox.nevumi.resources.player_now_playing
import me.d3sox.nevumi.resources.player_buffering
import me.d3sox.nevumi.resources.player_paused
import me.d3sox.nevumi.resources.player_play_now
import me.d3sox.nevumi.resources.player_play_song_now_title
import me.d3sox.nevumi.resources.player_playing
import me.d3sox.nevumi.resources.player_playing_from_context
import me.d3sox.nevumi.resources.player_previously_played
import me.d3sox.nevumi.resources.player_queue_artwork
import me.d3sox.nevumi.resources.player_queue_mini_player_artwork
import me.d3sox.nevumi.resources.player_queue_play_pause
import me.d3sox.nevumi.resources.player_reorder
import me.d3sox.nevumi.resources.player_scroll_queue
import me.d3sox.nevumi.resources.player_show_all
import me.d3sox.nevumi.resources.player_show_less
import me.d3sox.nevumi.resources.player_sort
import me.d3sox.nevumi.resources.player_sort_for_mixing
import me.d3sox.nevumi.resources.player_sort_up_next_text
import me.d3sox.nevumi.resources.player_sort_up_next_title
import me.d3sox.nevumi.resources.player_this_song
import me.d3sox.nevumi.resources.player_time_remaining
import me.d3sox.nevumi.resources.player_track_options
import me.d3sox.nevumi.resources.player_unavailable_track
import me.d3sox.nevumi.resources.queue_export_up_next
import me.d3sox.nevumi.resources.player_use_temporary_queue
import me.d3sox.nevumi.resources.previous
import me.d3sox.nevumi.resources.queue
import me.d3sox.nevumi.resources.saved_queues
import me.d3sox.nevumi.resources.songs
import org.jetbrains.compose.resources.stringResource
import androidx.compose.foundation.lazy.LazyListState
import me.d3sox.nevumi.settings.MusicSettings

internal data class QueueRow(val key: String, val entry: QueueEntry? = null, val label: String = "", val section: QueueSection? = null)

/** Resolved queue section headings, so the rows can be built outside of composition. */
private data class QueueLabels(val previous: String, val current: String, val upNext: String, val context: String)

private fun queueRows(queue: QueueSnapshot, previousTrackLimit: Int, labels: QueueLabels): List<QueueRow> = buildList {
    fun songs(entries: List<QueueEntry>) { addAll(entries.map { QueueRow(it.id, it) }) }
    if (queue.currentIndex > 0 && previousTrackLimit > 0) {
        add(QueueRow("queue:previous", label = labels.previous))
        songs(queue.entries.take(queue.currentIndex).takeLast(previousTrackLimit))
    }
    queue.entries.getOrNull(queue.currentIndex)?.let {
        add(QueueRow("queue:current", label = labels.current))
        songs(listOf(it))
    }
    add(QueueRow("queue:manual", label = if (queue.upNext.isEmpty()) "" else labels.upNext, section = QueueSection.MANUAL))
    songs(queue.upNext)
    add(QueueRow("queue:context", label = labels.context, section = QueueSection.CONTEXT))
    songs(queue.context)
}

private fun queueEntries(rows: List<QueueRow>, queue: QueueSnapshot): List<QueueEntry> {
    val visibleIds = rows.mapNotNull { it.entry?.id }.toSet()
    val hiddenPrevious = queue.entries.take(queue.currentIndex.coerceAtLeast(0)).filterNot { it.id in visibleIds }
    val current = rows.indexOfFirst { it.entry?.id == queue.currentEntryId }
    var section = QueueSection.MANUAL
    return hiddenPrevious + rows.mapIndexedNotNull { index, row ->
        row.section?.let { section = it }
        row.entry?.let { if (index > current) it.copy(section = section) else it }
    }
}

/** The queue list's state. The player keeps it while it is collapsed and the queue panel leaves the composition. */
@Stable
internal class QueueListState(rows: List<QueueRow>, replacements: Int, historyLimit: Int,
    /** Commits a dragged row even when the queue panel leaves the composition first. */
    val scope: CoroutineScope) {
    var rows by mutableStateOf(rows)
    // A replaced queue gets a fresh list, because cross-fading every row can leave stale rows drawn over the new queue.
    // It changes together with the rows, so the fresh list never animates the old rows away.
    var rowsReplacement by mutableIntStateOf(replacements)
    // Showing or hiding the history moves every row after it at once, and rows animating that far stay drawn over the list, so it gets a fresh list too.
    var rowsHistoryLimit by mutableIntStateOf(historyLimit)
    var top by mutableFloatStateOf(0f)
    var pointerHeld by mutableStateOf(false)
    var draggingEntry by mutableStateOf<String?>(null)
    var committingDrag by mutableStateOf(false)
    var expandedHistory by mutableStateOf(false)
    var clearing by mutableStateOf<QueueClear?>(null)
    var jump by mutableStateOf<String?>(null)
    var exporting by mutableStateOf<QueueSnapshot?>(null)
    var clearMenu by mutableStateOf(false)
    var sortingUpNext by mutableStateOf(false)

    fun previousTrackLimit(preferences: MusicSettings) = previousTrackLimit(preferences, expandedHistory)
}

private fun previousTrackLimit(preferences: MusicSettings, expandedHistory: Boolean) = if (!preferences.showPreviousQueueTracks) 0
    else if (expandedHistory) Int.MAX_VALUE else preferences.previousQueueTrackLimit

@Composable
internal fun rememberQueueListState(state: AppState, controller: MusicController, queueScroll: LazyListState): QueueListState {
    val queueLabels = QueueLabels(stringResource(Res.string.player_previously_played), stringResource(Res.string.player_now_playing),
        stringResource(Res.string.queue_export_up_next), stringResource(Res.string.player_playing_from_context, state.queue.contextName))
    val scope = rememberCoroutineScope()
    val queueList = remember {
        val limit = previousTrackLimit(state.preferences, expandedHistory = false)
        QueueListState(queueRows(state.queue, limit, queueLabels), controller.queue.replacements, limit, scope)
    }
    val previousTrackLimit = queueList.previousTrackLimit(state.preferences)
    LaunchedEffect(state.queue.entries, state.queue.currentEntryId, state.queue.contextName, previousTrackLimit, queueList.draggingEntry, queueList.committingDrag, queueLabels) {
        if (queueList.draggingEntry == null && !queueList.committingDrag) {
            queueList.rows = queueRows(state.queue, previousTrackLimit, queueLabels)
            // The fresh list opens at the current song instead of showing the top of the history for a frame.
            if (queueList.rowsHistoryLimit != previousTrackLimit) queueScroll.requestScrollToItem(queueList.rows.indexOfFirst { it.key == "queue:current" }.coerceAtLeast(0))
            queueList.rowsHistoryLimit = previousTrackLimit
            // The queue counts a replacement before the controller publishes it.
            val replacement = controller.queue.replacements
            // What was asked about the previous queue does not apply to the one that replaced it.
            if (queueList.rowsReplacement != replacement) { queueList.clearing = null; queueList.sortingUpNext = false }
            queueList.rowsReplacement = replacement
        }
    }
    return queueList
}

@Composable
internal fun QueuePanel(state: AppState, controller: MusicController, queueList: QueueListState, queueScroll: LazyListState,
    catalog: Map<String, Track>, sheet: AnchoredDraggableState<PlayerPanel>, motion: PlayerMotion, current: Track, requested: Boolean,
    buffering: Boolean, queueProgress: Float, docked: Boolean, heightPx: Float, panelThreshold: Float, show: (PlayerPanel) -> Unit,
    savedQueues: (String?) -> Unit, modifier: Modifier) {
    val displayedEntries = remember(queueList.rows, state.queue) { queueEntries(queueList.rows, state.queue) }
    val reorderable = rememberReorderableLazyListState(queueScroll) { from, to ->
        val source = queueList.rows.indexOfFirst { it.key == from.key }
        val manualHeader = queueList.rows.indexOfFirst { it.key == "queue:manual" }
        val target = queueList.rows.indexOfFirst { it.key == to.key }
        val destination = target.coerceAtLeast(manualHeader + 1)
        if (source > manualHeader && target >= manualHeader && destination in (manualHeader + 1)..queueList.rows.lastIndex && queueList.rows[source].entry != null) {
            queueList.rows = queueList.rows.toMutableList().apply { add(destination, removeAt(source)) }
        }
    }
    fun finishDrag(entryId: String, atBoundary: Boolean) {
        if (atBoundary) {
            val source = queueList.rows.indexOfFirst { it.key == entryId }
            val firstManual = queueList.rows.indexOfFirst { it.key == "queue:manual" } + 1
            if (source > firstManual) queueList.rows = queueList.rows.toMutableList().apply { add(firstManual, removeAt(source)) }
        }
        val finalEntries = queueEntries(queueList.rows, controller.state.value.queue)
        val destination = finalEntries.indexOfFirst { it.id == entryId }
        queueList.committingDrag = true
        queueList.draggingEntry = null
        queueList.scope.launch {
            try {
                if (destination >= 0) {
                    controller.moveQueueEntry(entryId, destination, finalEntries[destination].section).join()
                }
            }
            finally { queueList.committingDrag = false }
        }
    }
    val queuePull = remember(sheet, heightPx, panelThreshold) {
        object : NestedScrollConnection {
            var pulling = false
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (!pulling || source != NestedScrollSource.UserInput || available.y >= 0f) return Offset.Zero
                return Offset(0f, sheet.dispatchRawDelta(available.y))
            }
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (!queueList.pointerHeld || source != NestedScrollSource.UserInput || available.y <= 0f || sheet.offset >= 0f) return Offset.Zero
                pulling = true
                return Offset(0f, sheet.dispatchRawDelta(available.y.coerceAtMost(-sheet.requireOffset())))
            }
            override suspend fun onPreFling(available: Velocity): Velocity {
                if (!pulling) return Velocity.Zero
                pulling = false
                val destination = if (heightPx + sheet.requireOffset() >= panelThreshold || available.y > 800f)
                    PlayerPanel.PLAYING else PlayerPanel.QUEUE
                show(destination)
                return Velocity(0f, available.y)
            }
        }
    }
    Surface(modifier, color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize().then(if (sheet.currentValue != PlayerPanel.QUEUE && sheet.targetValue != PlayerPanel.QUEUE) Modifier.clearAndSetSemantics {} else Modifier)) {
                Row(Modifier.fillMaxWidth().heightIn(min = 88.dp).testTag("queue-mini-player")
                    .clickable(onClickLabel = stringResource(Res.string.player_now_playing)) { show(PlayerPanel.PLAYING) }.padding(horizontal = 24.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Surface(Modifier.size(56.dp).then(motion.anchor(PlayerPanel.QUEUE, PlayerElement.ARTWORK, queueProgress >= .999f))
                        .then(if (queueProgress >= .999f) Modifier.testTag("player-artwork") else Modifier),
                        shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
                        MusicArtwork(state, current.id, current.metadata.title, stringResource(Res.string.player_queue_mini_player_artwork, current.metadata.title))
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        PlayerMarquee(current.metadata.title, MaterialTheme.typography.titleSmall,
                            motion.anchor(PlayerPanel.QUEUE, PlayerElement.TITLE, queueProgress >= .999f),
                            marqueeState = motion.marquee(PlayerElement.TITLE, current.metadata.title), active = queueProgress >= .999f)
                        PlayerMarquee(artistLine(current, state), MaterialTheme.typography.bodySmall,
                            motion.anchor(PlayerPanel.QUEUE, PlayerElement.ARTIST, queueProgress >= .999f), color = MaterialTheme.colorScheme.onSurfaceVariant,
                            marqueeState = motion.marquee(PlayerElement.ARTIST, artistLine(current, state)), active = queueProgress >= .999f)
                    }
                    // The docked player is too narrow for a second volume slider; its controls have one.
                    if (!docked) AppVolume(controller, Modifier.width(240.dp))
                    val playState = stringResource(if (buffering) Res.string.player_buffering else if (requested) Res.string.player_playing else Res.string.player_paused)
                    FilledIconButton(onClick = { controller.togglePlayback() },
                        modifier = Modifier.size(48.dp).then(motion.anchor(PlayerPanel.QUEUE, PlayerElement.PLAY, queueProgress >= .999f))
                            .semantics { stateDescription = playState },
                        colors = IconButtonDefaults.filledIconButtonColors(containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary)) {
                        PlayPauseIcon(requested, buffering, 24.dp, stringResource(Res.string.player_queue_play_pause))
                    }
                }
                Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).testTag("queue-header").padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(state.savedQueues.firstOrNull { it.id == state.queue.selectedSavedQueueId }?.name ?: stringResource(Res.string.queue),
                            style = MaterialTheme.typography.titleLarge)
                        Text(countLabel(state.queue.entries.size, Res.plurals.songs), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Box {
                        var selectingQueue by remember { mutableStateOf(false) }
                        // Icons take the covers' width, so every label in the menu lines up.
                        val queueMenuIcon: @Composable (AppIcon) -> Unit = { icon -> Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) { Icon(icon.vector, null) } }
                        AppIconButton(AppIcon.QUEUE, stringResource(Res.string.saved_queues), onClick = { selectingQueue = true })
                        DropdownMenu(selectingQueue, { selectingQueue = false }) {
                            state.savedQueues.filter { it.kind == me.d3sox.nevumi.queue.SavedQueueKind.LIVE }.forEach { saved ->
                                AppMenuItem(text = { Text(saved.name) }, leadingIcon = { SavedQueueArtwork(saved, state, Modifier.size(32.dp)) },
                                    trailingIcon = if (saved.id == state.queue.selectedSavedQueueId) {{ Icon(AppIcon.CHECK.vector, stringResource(Res.string.player_selected)) }} else null,
                                    onClick = { selectingQueue = false; controller.loadSavedQueue(saved.id) },
                                    onLongClick = { selectingQueue = false; savedQueues(saved.id) }, onLongClickLabel = stringResource(Res.string.player_show_queue_details))
                            }
                            if (state.queue.selectedSavedQueueId != null)
                                AppMenuItem(text = { Text(stringResource(Res.string.player_use_temporary_queue)) }, leadingIcon = { queueMenuIcon(AppIcon.UNLINK) }, onClick = { selectingQueue = false; controller.detachSavedQueue() })
                            AppMenuItem(text = { Text(stringResource(Res.string.player_new_empty_queue)) }, leadingIcon = { queueMenuIcon(AppIcon.PLUS) }, onClick ={ selectingQueue = false; controller.startEmptyQueue() })
                            AppMenuItem(text = { Text(stringResource(Res.string.player_manage_saved_queues)) }, leadingIcon = { queueMenuIcon(AppIcon.SETTINGS) }, onClick = { selectingQueue = false; savedQueues(null) })
                        }
                    }
                    AppIconButton(AppIcon.SAVE, stringResource(Res.string.export_queue), enabled = state.queue.entries.isNotEmpty()) {
                        queueList.exporting = state.queue.copy(positionMs = controller.state.value.playback.positionMs)
                    }
                    Box {
                        AppIconButton(AppIcon.CLEAR_QUEUE, stringResource(Res.string.player_clear_queue), enabled = state.queue.entries.size > 1) { queueList.clearMenu = true }
                        DropdownMenu(queueList.clearMenu, { queueList.clearMenu = false }) {
                            QueueClear.entries.forEach { selection ->
                                AppMenuItem(text = { Text(selection.label()) }, leadingIcon = { Icon(selection.icon().vector, null) },
                                    onClick = { queueList.clearMenu = false; queueList.clearing = selection })
                            }
                        }
                    }
                    AppIconButton(AppIcon.DOWN, stringResource(Res.string.player_now_playing)) { show(PlayerPanel.PLAYING) }
                }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                key(queueList.rowsReplacement, queueList.rowsHistoryLimit) {
                LazyColumn(Modifier.fillMaxSize().clipToBounds().onGloballyPositioned { queueList.top = it.positionInRoot().y }
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                queueList.pointerHeld = event.type != PointerEventType.Scroll && event.changes.any { it.pressed }
                            }
                        }
                    }.nestedScroll(queuePull), state = queueScroll) {
                    itemsIndexed(queueList.rows, key = { _, row -> row.key }) { _, row ->
                        val entry = row.entry
                        if (entry == null) {
                            ReorderableItem(reorderable, row.key, enabled = row.section != null) { _ ->
                            // A nonzero layout target keeps reordering stable while the heading is hidden.
                            if (row.label.isEmpty()) Spacer(Modifier.fillMaxWidth().height(1.dp).testTag(row.key))
                            else {
                            val sortable = row.section != null && state.preferences.automix && state.queue.upcoming(row.section).size > 1
                            Row(Modifier.fillMaxWidth().testTag(row.key).padding(horizontal = 24.dp, vertical = if (sortable) 0.dp else 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(row.label, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
                                        maxLines = if (sortable) 1 else Int.MAX_VALUE, overflow = TextOverflow.Ellipsis)
                                    // Beside the button there is no room for the time on narrow screens.
                                    if (sortable && row.section == QueueSection.MANUAL) ManualQueueTime(controller)
                                }
                                if (row.key == "queue:previous" && (queueList.expandedHistory || state.queue.currentIndex > state.preferences.previousQueueTrackLimit)) {
                                    TextButton(onClick = { queueList.expandedHistory = !queueList.expandedHistory }) {
                                        Text(if (queueList.expandedHistory) stringResource(Res.string.player_show_less) else stringResource(Res.string.player_show_all, state.queue.currentIndex))
                                    }
                                }
                                if (!sortable && row.section == QueueSection.MANUAL) ManualQueueTime(controller)
                                if (sortable) TextButton(onClick = {
                                    // The listener put Up next in this order, so it only changes after asking.
                                    if (row.section == QueueSection.MANUAL) queueList.sortingUpNext = true else controller.sortQueueForMixing(QueueSection.CONTEXT)
                                }) { Text(stringResource(Res.string.player_sort_for_mixing)) }
                            }
                            }
                            }
                            return@itemsIndexed
                        }
                        val index = displayedEntries.indexOfFirst { it.id == entry.id }
                        val track = catalog[entry.trackId]
                        val upcoming = index > state.queue.currentIndex
                        var rowTop by remember(entry.id) { mutableFloatStateOf(0f) }
                        var artworkBounds by remember(entry.id) { mutableStateOf<Rect?>(null) }
                        val boundary = remember(entry.id, queueScroll) { DragBoundary({ rowTop }, {
                            val layout = queueScroll.layoutInfo
                            val header = layout.visibleItemsInfo.firstOrNull { it.key == "queue:manual" }
                            val manualIndex = queueList.rows.indexOfFirst { it.key == "queue:manual" }
                            val bottom = header?.let { it.offset + it.size }
                                ?: if (queueScroll.firstVisibleItemIndex > manualIndex) 0 else layout.viewportEndOffset
                            queueList.top + bottom.coerceAtLeast(0)
                        }) }
                        val nowPlaying = stringResource(Res.string.player_now_playing)
                        val moveUp = stringResource(Res.string.move_up)
                        val moveDown = stringResource(Res.string.move_down)
                        val reorderDescription = stringResource(Res.string.player_reorder, track?.metadata?.title.toString())
                        ReorderableItem(reorderable, entry.id, enabled = upcoming) { isDragging ->
                        QueueSwipe(entry.id, { controller.removeQueueEntry(entry.id) }) {
                        val item: @Composable ((() -> Unit)?, Boolean) -> Unit = { openMenu, menuOpen ->
                        val highlighted = !isDragging && entry.id == state.queue.currentEntryId
                        val foreground = if (highlighted) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
                        val supporting = if (highlighted) foreground else MaterialTheme.colorScheme.onSurfaceVariant
                        ListItem(modifier = Modifier.onGloballyPositioned { rowTop = it.positionInRoot().y }
                            .testTag("queue-entry:${entry.id}")
                            .semantics {
                                selected = entry.id == state.queue.currentEntryId
                                if (entry.id == state.queue.currentEntryId) stateDescription = nowPlaying
                                customActions = if (!upcoming) emptyList() else listOf(CustomAccessibilityAction(moveUp) {
                                    val allowed = index > state.queue.currentIndex + 1
                                    if (allowed) controller.moveQueueEntry(entry.id, index - 1); allowed
                                }, CustomAccessibilityAction(moveDown) {
                                    val allowed = upcoming && index < state.queue.entries.lastIndex
                                    if (allowed) controller.moveQueueEntry(entry.id, index + 1)
                                    allowed
                                })
                            }.combinedClickable(onLongClick = openMenu, onClick = {
                                if (entry.id != state.queue.currentEntryId) {
                                    if (state.preferences.confirmQueueJumps && index != state.queue.currentIndex + 1) queueList.jump = entry.id
                                    else controller.selectQueueEntry(entry.id)
                                }
                            }),
                            headlineContent = { Text(track?.metadata?.title ?: stringResource(Res.string.player_unavailable_track), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            supportingContent = { Text(track?.metadata?.artist.orEmpty(), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            leadingContent = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (upcoming) Box(Modifier.size(48.dp).semantics { contentDescription = reorderDescription }
                                        .pointerInput(Unit) {
                                            // Holding the grip belongs to reordering; the row owns its context menu.
                                            awaitEachGesture {
                                                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                                if (!currentEvent.buttons.isSecondaryPressed) down.consume()
                                                waitForUpOrCancellation()
                                            }
                                        }
                                        .holdDrag().draggableHandle(enabled = !queueList.committingDrag,
                                            dragGestureDetector = boundary,
                                            onDragStarted = { queueList.draggingEntry = entry.id },
                                            onDragStopped = { finishDrag(entry.id, boundary.atBoundary) }),
                                        contentAlignment = Alignment.Center) { Icon(AppIcon.DRAG.vector, null) }
                                    Surface(Modifier.size(48.dp).onGloballyPositioned { artworkBounds = Rect(it.positionOnScreen(), it.size.toSize()) }
                                        .graphicsLayer { alpha = if (menuOpen) 0f else 1f },
                                        shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
                                        MusicArtwork(state, entry.trackId, track?.metadata?.title.orEmpty(), stringResource(Res.string.player_queue_artwork, entry.id))
                                    }
                                }
                            }, trailingContent = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (track != null && track.metadata.durationMs > 0) Text(playbackTime(track.metadata.durationMs),
                                    style = MaterialTheme.typography.labelMedium, color = supporting)
                                if (openMenu != null && state.preferences.showMoreButtons) AppIconButton(AppIcon.MORE, stringResource(Res.string.player_track_options, track?.metadata?.title.toString()), onClick = openMenu)
                            }
                        },
                            colors = ListItemDefaults.colors(headlineColor = foreground, supportingColor = supporting,
                                leadingIconColor = supporting, trailingIconColor = supporting, containerColor = when {
                                isDragging -> MaterialTheme.colorScheme.surfaceContainerHighest
                                entry.id == state.queue.currentEntryId -> MaterialTheme.colorScheme.primaryContainer
                                else -> MaterialTheme.colorScheme.surface
                            }))
                        }
                        if (track != null) SongActionHost(track, state, controller, queueEntryId = entry.id, queueOrigin = state.queue.originOf(entry.id),
                            artworkOrigin = { artworkBounds }, artworkCornerRadius = 12.dp) { _, _, openMenu, menuOpen -> item(openMenu, menuOpen) }
                        else item(null, false)
                        }
                        }
                    }
                }
                }
                val scrollRows = queueList.rows
                LibraryScrollbar(queueScroll, scrollRows.size, stringResource(Res.string.player_scroll_queue)) { index ->
                    scrollRows.getOrNull(index)?.let { row -> row.entry?.let { catalog[it.trackId]?.metadata?.title } ?: row.label }.orEmpty()
                }
                }
            }
    }
}

@Composable
internal fun QueueDialogs(state: AppState, controller: MusicController, queueList: QueueListState, catalog: Map<String, Track>) {
    queueList.jump?.let { entryId ->
        val target = state.queue.entries.firstOrNull { it.id == entryId }
        if (target == null) LaunchedEffect(entryId) { queueList.jump = null }
        else AlertDialog(onDismissRequest = { queueList.jump = null }, icon = { Icon(AppIcon.QUEUE.vector, null) },
            title = { Text(stringResource(Res.string.player_play_song_now_title)) },
            text = { Text(stringResource(Res.string.player_jump_to_song, catalog[target.trackId]?.metadata?.title ?: stringResource(Res.string.player_this_song))) },
            confirmButton = { Button(onClick = { controller.selectQueueEntry(entryId); queueList.jump = null }) {
                Icon(AppIcon.PLAY.vector, null); Spacer(Modifier.width(8.dp)); Text(stringResource(Res.string.player_play_now))
            } }, dismissButton = { TextButton(onClick = { queueList.jump = null }) { Text(stringResource(Res.string.cancel)) } })
    }
    queueList.clearing?.let { selection -> AlertDialog(onDismissRequest = { queueList.clearing = null },
        icon = { Icon(selection.icon().vector, null) }, title = { Text(stringResource(selection.clearTitle())) },
        text = { Text(stringResource(Res.string.player_clear_queue_text, stringResource(when (selection) {
            QueueClear.DUPLICATES -> Res.string.player_clear_duplicates_text
            QueueClear.PREVIOUS -> Res.string.player_clear_previous_text
            QueueClear.NEXT -> Res.string.player_clear_next_text
            QueueClear.ALL -> Res.string.player_clear_all_text
        }))) },
        confirmButton = { Button(onClick = { controller.clearQueue(selection); queueList.clearing = null }) {
            Icon(AppIcon.CLEAR_QUEUE.vector, null); Spacer(Modifier.width(8.dp)); Text(stringResource(Res.string.clear))
        } }, dismissButton = { TextButton(onClick = { queueList.clearing = null }) { Text(stringResource(Res.string.cancel)) } }) }
    if (queueList.sortingUpNext) AlertDialog(onDismissRequest = { queueList.sortingUpNext = false }, icon = { Icon(AppIcon.AUTOMIX.vector, null) },
        title = { Text(stringResource(Res.string.player_sort_up_next_title)) }, text = { Text(stringResource(Res.string.player_sort_up_next_text)) },
        confirmButton = { Button(onClick = { controller.sortQueueForMixing(QueueSection.MANUAL); queueList.sortingUpNext = false }) {
            Text(stringResource(Res.string.player_sort))
        } }, dismissButton = { TextButton(onClick = { queueList.sortingUpNext = false }) { Text(stringResource(Res.string.cancel)) } })
    queueList.exporting?.let { QueueExportDialog(it, it.contextName, controller) { queueList.exporting = null } }
}

@Composable
private fun ManualQueueTime(controller: MusicController) {
    val remainingFlow = remember(controller) {
        // Playback status arrives many times per second; index the library only when it changes.
        var indexed: Pair<List<Track>, Map<String, Track>>? = null
        controller.state.map { state ->
            val tracks = indexed?.takeIf { it.first === state.tracks }?.second
                ?: state.tracks.associateBy { it.id }.also { indexed = state.tracks to it }
            val queued = state.queue.upNext.sumOf { tracks[it.trackId]?.metadata?.durationMs ?: 0 }
            val current = state.queue.entries.getOrNull(state.queue.currentIndex)
            val playing = if (current?.section == QueueSection.MANUAL)
                ((tracks[current.trackId]?.metadata?.durationMs ?: 0) - state.playback.positionMs).coerceAtLeast(0) else 0
            (queued + playing) / 1_000
        }.distinctUntilChanged()
    }
    val seconds by remainingFlow.collectAsState(0)
    val description = stringResource(Res.string.player_manual_queue_time_remaining)
    Text(stringResource(Res.string.player_time_remaining, playbackTime(seconds * 1_000)), Modifier.semantics { contentDescription = description },
        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun QueueClear.label() = stringResource(when (this) {
    QueueClear.DUPLICATES -> Res.string.player_duplicated_tracks
    QueueClear.PREVIOUS -> Res.string.previous
    QueueClear.NEXT -> Res.string.next
    QueueClear.ALL -> Res.string.all
})

private fun QueueClear.clearTitle() = when (this) {
    QueueClear.DUPLICATES -> Res.string.player_clear_duplicates_title
    QueueClear.PREVIOUS -> Res.string.player_clear_previous_title
    QueueClear.NEXT -> Res.string.player_clear_next_title
    QueueClear.ALL -> Res.string.player_clear_all_title
}

private fun QueueClear.icon() = when (this) {
    QueueClear.DUPLICATES -> AppIcon.DUPLICATES
    QueueClear.PREVIOUS -> AppIcon.PREVIOUS
    QueueClear.NEXT -> AppIcon.NEXT
    QueueClear.ALL -> AppIcon.CLEAR_QUEUE
}
