package me.d3sox.nevumi.app

import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import me.d3sox.nevumi.library.LibraryTab
import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.playback.PlaybackEngine
import me.d3sox.nevumi.playback.RepeatMode
import me.d3sox.nevumi.playback.SongRhythm
import me.d3sox.nevumi.playlists.Playlists
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.queue.QueueAction
import me.d3sox.nevumi.queue.QueueClear
import me.d3sox.nevumi.queue.QueueOrigin
import me.d3sox.nevumi.queue.QueueSection
import me.d3sox.nevumi.queue.QueueSnapshot
import me.d3sox.nevumi.queue.arranged
import me.d3sox.nevumi.queue.mixOrder
import me.d3sox.nevumi.queue.SavedQueueKind
import me.d3sox.nevumi.queue.smartShuffleWeights
import me.d3sox.nevumi.queue.weightedIndex
import me.d3sox.nevumi.resources.*
import me.d3sox.nevumi.settings.QueueRecoveryMode
import me.d3sox.nevumi.sync.PairedDevices
import kotlin.random.Random

/** Keeps the queue and the saved queues: what plays next, shuffle and repeat, saved queues and the undo of queue changes. */
class QueueController internal constructor(private val context: ControllerContext, private val playback: PlaybackController,
    private val library: MusicLibrary, private val queue: PlaybackQueue, private val engine: PlaybackEngine,
    private val playlists: Playlists?, private val pairedDevices: PairedDevices?,
    /** What is known of a song's beat so far, without analyzing it. */
    private val rhythm: suspend (Track) -> SongRhythm? = { null }) {
    init {
        context.scope.launch { queue.observeSaved().collect { context.operations.withLock {
            val saved = queue.saved()
            val snapshot = queue.snapshot()
            if (snapshot.selectedSavedQueueId != null && saved.none { it.id == snapshot.selectedSavedQueueId }) {
                queue.detachSaved()
                context.update { it.copy(queue = it.queue.copy(selectedSavedQueueId = null)) }
            }
            context.update { it.copy(savedQueues = saved) }
        } } }
        context.scope.launch {
            context.state.map { Triple(it.libraryReady && it.preferences.queueRecoveryEnabled, it.preferences.queueRecoveryMode,
                it.preferences.queueRecoveryIntervalMinutes) }.distinctUntilChanged().collectLatest { (enabled, mode, minutes) ->
                if (enabled && mode == QueueRecoveryMode.TIMER) {
                    while (currentCoroutineContext().isActive) {
                        delay(minutes * 60_000L)
                        context.operations.withLock { persistPlaybackPosition(); queue.captureRecovery() }
                    }
                }
            }
        }
        pairedDevices?.let { devices -> context.scope.launch {
            devices.state.map { it.receivedLibraries }.distinctUntilChanged().drop(1).collect {
                // One failed update must not stop the collector, or later syncs would not reach the queue.
                try { context.operations.withLock {
                    val saved = queue.saved()
                    val snapshot = queue.snapshot()
                    try {
                        if (playback.queueLoaded) {
                            if (snapshot.currentIndex >= 0 && snapshot.currentEntryId != engine.status.value.entryId)
                                playback.loadSnapshot(snapshot, engine.status.value.playWhenReady)
                            else {
                                engine.updateQueue(playback.playableQueue(snapshot))
                                // Another device may have changed repeat for this queue without changing the song.
                                val status = engine.status.value
                                if (status.repeatMode != snapshot.repeatMode || status.repeatPlays != snapshot.repeatPlays)
                                    engine.setRepeat(snapshot.repeatMode, snapshot.repeatPlays)
                            }
                        }
                    } catch (error: Exception) {
                        // The synced queue still shows, but the player must not go on with a song it may no longer hold.
                        rethrowCancellation(error)
                        context.update { it.copy(error = error.message ?: "Operation failed") }
                        playback.unloadQueue()
                    }
                    context.update { it.copy(savedQueues = saved, queue = snapshot) }
                } } catch (error: Exception) {
                    rethrowCancellation(error)
                    context.update { it.copy(error = error.message ?: "Operation failed") }
                }
            }
        } }
    }

    fun playTrack(trackId: String, contextTrackIds: List<String>? = null, contextIndex: Int? = null, contextName: String = "Library", shuffleContext: Boolean = false,
        origin: QueueOrigin = QueueOrigin(), preserveManualQueue: Boolean = false, confirmed: Boolean = false,
        /** A play request counted earlier, such as a YouTube Play while its video was looked up; the queue only changes while it is the latest. */
        request: Long? = null): Job = context.also { if (request == null) it.playRequests++ }.action {
        if (request != null && request != context.playRequests) return@action
        if (requestPlaybackConfirmation(
                context.state.value.tracks.firstOrNull { it.id == trackId }?.metadata?.title ?: "this music", confirmed) {
                playTrack(trackId, contextTrackIds, contextIndex, contextName, shuffleContext, origin, preserveManualQueue, confirmed = true)
            }) return@action
        context.update { it.copy(playbackConfirmation = null) }
        playback.failedSources.clear()
        context.update { it.copy(error = null) }
        val available = context.state.value.tracks.associateBy { it.id }
        val tracks = contextTrackIds?.mapNotNull { available[it] } ?: context.state.value.tracks
        val index = contextIndex ?: tracks.indexOfFirst { it.id == trackId }
        require(tracks.getOrNull(index)?.id == trackId) { "Track is missing" }
        playback.requirePlayable(trackId)
        playback.discardIncomingPlayback()
        persistPlaybackPosition()
        queue.endInterlude()
        val currentQueue = queue.snapshot()
        val manualQueue = currentQueue.upNext.isNotEmpty() || currentQueue.entries.getOrNull(currentQueue.currentIndex)?.section == QueueSection.MANUAL
        if (preserveManualQueue && manualQueue) queue.playNow(trackId, origin)
        else queue.replace(tracks.map { it.id }, index, contextName, shuffle = shuffleContext, origin = origin,
            weight = if (shuffleContext) shuffleWeights() else null)
        playback.loadSnapshot(queue.snapshot())
        // Only a successful load counts as a play.
        if (origin.tab == LibraryTab.PLAYLISTS) origin.collectionId?.let { playlists?.markPlayed(it) }
        playback.queueLoaded = true
    }

    /** Plays [trackIds] in place of the queue, which comes back as it was with [endInterlude]. */
    fun playInterlude(trackIds: List<String>, name: String): Job = context.also { it.playRequests++ }.action {
        playback.failedSources.clear()
        context.update { it.copy(error = null) }
        playback.requirePlayable(trackIds.first())
        val revoked = playback.revokeIncomingPlayback()
        // The player still holds the revoked queue, which can share its entries with this one after an earlier move.
        if (revoked == null) persistPlaybackPosition()
        if (!queue.snapshot().interlude) playback.playingBeforeInterlude = revoked ?: engine.status.value.playRequested
        queue.startInterlude(trackIds, name)
        playback.loadSnapshot(queue.snapshot())
    }

    /** Brings the queue back after an interlude; its music goes on if it was playing before and the interlude was not paused. */
    fun endInterlude(): Job = context.action { playback.restoreAfterInterlude() }

    fun selectQueueEntry(entryId: String) = context.also { it.playRequests++ }.action {
        playback.failedSources.remove(entryId)
        queue.snapshot().entries.firstOrNull { it.id == entryId }?.let { playback.requirePlayable(it.trackId) }
        queue.select(entryId)
        val snapshot = queue.snapshot()
        playback.loadSnapshot(snapshot)
        playback.queueLoaded = true
        context.update { it.copy(queue = snapshot) }
    }
    fun saveQueue(name: String, kind: SavedQueueKind = SavedQueueKind.LIVE) = context.action {
        persistPlaybackPosition()
        queue.save(name, select = kind == SavedQueueKind.LIVE, kind = kind)
        val saved = queue.saved()
        val snapshot = queue.snapshot()
        context.update { it.copy(savedQueues = saved, queue = snapshot) }
    }
    private suspend fun persistPlaybackPosition() {
        val status = engine.status.value
        if (status.entryId != null && status.entryId == queue.snapshot().currentEntryId) queue.setPosition(status.positionMs)
    }
    fun overwriteSavedQueue(id: String) = context.action {
        persistPlaybackPosition()
        queue.overwriteSaved(id)
        val snapshot = queue.snapshot()
        val saved = queue.saved()
        context.update { it.copy(queue = snapshot, savedQueues = saved) }
    }
    fun detachSavedQueue() = context.action {
        persistPlaybackPosition()
        queue.detachSaved()
        context.update { it.copy(queue = it.queue.copy(selectedSavedQueueId = null)) }
    }
    fun startEmptyQueue() = context.also { it.playRequests++ }.action {
        playback.discardIncomingPlayback()
        persistPlaybackPosition()
        queue.startEmpty()
        val snapshot = queue.snapshot()
        context.update { it.copy(queue = snapshot) }
        if (playback.queueLoaded) engine.updateQueue(playback.playableQueue(snapshot))
    }
    /** Smart shuffle's weight for each song ID, or null when the setting is off and shuffling stays uniform. */
    private fun shuffleWeights(): ((String) -> Double)? = context.state.value.takeIf { it.preferences.smartShuffle }?.let { state ->
        smartShuffleWeights(state.tracks, state.listens, kotlin.time.Clock.System.now().toEpochMilliseconds())
    }
    /** The index a shuffled play of [trackIds] starts at: any song, or one picked by its weight with smart shuffle. */
    fun shuffleStart(trackIds: List<String>): Int {
        require(trackIds.isNotEmpty()) { "There is nothing to shuffle" }
        val weight = shuffleWeights() ?: return Random.nextInt(trackIds.size)
        return trackIds.weightedIndex(Random.Default, weight)
    }
    fun setQueueShuffled(enabled: Boolean) = context.action {
        queue.shuffle(enabled, weight = if (enabled) shuffleWeights() else null)
        val snapshot = queue.snapshot()
        if (playback.queueLoaded) engine.updateQueue(playback.playableQueue(snapshot))
        context.update { it.copy(queue = snapshot) }
    }
    fun setQueueRepeat(mode: RepeatMode, playCount: Int? = null) = context.action {
        queue.setRepeat(mode, playCount)
        engine.setRepeat(mode, playCount)
        context.update { it.copy(queue = queue.snapshot()) }
    }
    fun shuffleQueueAlbums() = context.action {
        val albums = context.state.value.tracks.groupBy { track ->
            if (track.metadata.album.isBlank()) listOf(track.id)
            else listOf(track.metadata.album, track.metadata.albumArtist.ifBlank { track.metadata.artist })
        }.values.map { tracks -> tracks.sortedWith(compareBy<Track> { it.metadata.discNumber }
            .thenBy { it.metadata.trackNumber }.thenBy { it.metadata.title }).map { it.id } }
        queue.shuffleAlbums(albums)
        val snapshot = queue.snapshot()
        if (playback.queueLoaded) engine.updateQueue(playback.playableQueue(snapshot))
        context.update { it.copy(queue = snapshot) }
    }
    /** Orders the upcoming songs of [section] so each mixes well into the next, by what is known of their beats so far. */
    fun sortQueueForMixing(section: QueueSection) = context.action(serialized = false) {
        val catalog = context.state.value.tracks.associateBy { it.id }
        // The queue the listener sees: a moved one is stored before it is shown, and nobody asked to sort that.
        val asked = context.state.value.queue
        // Reading them takes a moment, in which the next song may start, so the queue is only locked afterwards.
        val rhythms = (asked.upcoming(section).map { it.trackId } + listOfNotNull(asked.trackBefore(section))).distinct()
            .mapNotNull { id -> catalog[id]?.let { track -> rhythm(track)?.let { id to it } } }.toMap()
        context.operations.withLock {
            val now = queue.snapshot()
            require(now.selectedSavedQueueId == asked.selectedSavedQueueId && asked.upcoming(section).toSet().containsAll(now.upcoming(section))) { "The queue changed meanwhile" }
            arrangeForMixing(now, section, rhythms)
        }
    }
    /** The song that plays right before the upcoming songs of [section]; those of Up next play before the others. */
    private fun QueueSnapshot.trackBefore(section: QueueSection) =
        (if (section == QueueSection.CONTEXT) upNext.lastOrNull()?.trackId else null) ?: currentTrackId
    private suspend fun arrangeForMixing(before: QueueSnapshot, section: QueueSection, rhythms: Map<String, SongRhythm>) {
        val songs = before.upcoming(section)
        val first = rhythms[before.trackBefore(section)]
        val unknown = songs.count { rhythms[it.trackId]?.beats == null }
        if (songs.size - unknown < 2) return context.confirm(Res.string.notice_mix_order_unknown)
        val order = mixOrder(first, songs) { rhythms[it.trackId] }
        val playable = if (playback.queueLoaded) playback.playableQueue(before.arranged(order, section)) else null
        // Both take a while in a long queue. A song that started meanwhile is no longer one of those to sort.
        val started = engine.status.value.entryId?.takeIf { id -> playable != null && songs.any { it.id == id } }
        if (started != null) { queue.select(started); return arrangeForMixing(queue.snapshot(), section, rhythms) }
        // The player comes first: a song that starts while the queue is being stored then already follows the new order.
        playable?.let(engine::updateQueue)
        try { queue.arrange(order, section) }
        catch (error: Exception) {
            if (playable != null) engine.updateQueue(playback.playableQueue(before))
            throw error
        }
        val snapshot = queue.snapshot()
        context.update { it.copy(queue = snapshot) }
        val (message, arguments) = when (unknown) {
            0 -> Res.string.notice_mix_order to emptyList()
            1 -> Res.string.notice_mix_order_one_left to emptyList()
            else -> Res.string.notice_mix_order_some_left to listOf(unknown)
        }
        context.confirm(message, undo = { restoreQueue(before) }, redo = { restoreQueue(snapshot) }, arguments = arguments)
    }
    private suspend fun requestPlaybackConfirmation(title: String, confirmed: Boolean, play: () -> Job): Boolean {
        val snapshot = queue.stored()
        val manual = snapshot.upNext.isNotEmpty() || snapshot.entries.getOrNull(snapshot.currentIndex)?.section == QueueSection.MANUAL
        if (!confirmed && context.state.value.preferences.confirmNextUpInterruption && manual) {
            context.update { it.copy(playbackConfirmation = PlaybackConfirmation(title, play)) }
            return true
        }
        return false
    }
    fun cancelPlaybackConfirmation() { context.update { it.copy(playbackConfirmation = null) } }
    fun acceptPlaybackConfirmation() {
        val request = context.state.value.playbackConfirmation ?: return
        cancelPlaybackConfirmation()
        request.play()
    }
    fun loadSavedQueue(id: String, confirmed: Boolean = false): Job = context.also { it.playRequests++ }.action {
        if (queue.snapshot().selectedSavedQueueId == id) return@action
        if (requestPlaybackConfirmation(context.state.value.savedQueues.firstOrNull { it.id == id }?.name ?: "this saved queue", confirmed) {
                loadSavedQueue(id, confirmed = true)
            }) return@action
        val playing = engine.status.value.playRequested
        persistPlaybackPosition()
        playback.failedSources.clear()
        val saved = requireNotNull(queue.saved().firstOrNull { it.id == id }) { "Saved queue is missing" }
        if (saved.snapshot.currentIndex >= 0) require(playback.playableQueue(saved.snapshot, listOf(saved.snapshot.entries[saved.snapshot.currentIndex])).isNotEmpty()) {
            "This saved queue's current track has no available audio source"
        }
        // Another queue now plays here, so the sending device can no longer take back what it transferred.
        playback.discardIncomingPlayback()
        queue.restoreSaved(id)
        val snapshot = queue.snapshot()
        context.update { it.copy(queue = snapshot) }
        if (snapshot.currentIndex >= 0) {
            playback.loadSnapshot(snapshot, play = playing)
            playback.queueLoaded = true
        } else {
            engine.updateQueue(emptyList())
        }
    }
    fun removeSavedQueue(id: String) = context.action {
        queue.deleteSaved(id)
        val saved = queue.saved()
        val snapshot = queue.snapshot()
        context.update { it.copy(savedQueues = saved, queue = snapshot) }
    }
    fun renameSavedQueue(id: String, name: String) = context.action { queue.renameSaved(id, name) }
    fun duplicateSavedQueue(id: String, name: String) = context.action { persistPlaybackPosition(); queue.duplicateSaved(id, name) }
    fun convertSavedQueue(id: String, kind: SavedQueueKind) = context.action {
        persistPlaybackPosition(); queue.convertSaved(id, kind)
        context.update { it.copy(queue = queue.snapshot(), savedQueues = queue.saved()) }
    }
    fun removeQueueEntry(entryId: String) = context.action {
        val before = queue.snapshot()
        val playing = engine.status.value.playRequested
        queue.remove(entryId)
        val after = queue.snapshot()
        context.update { it.copy(queue = after) }
        context.confirm(Res.string.notice_removed_from_queue, undo = { restoreQueue(before) }, redo = { restoreQueue(after) })
        if (before.currentEntryId == entryId && after.currentIndex >= 0)
            playback.loadSnapshot(after, play = playing)
        else if (playback.queueLoaded) engine.updateQueue(playback.playableQueue(after))
    }
    fun moveQueueEntry(entryId: String, destination: Int, section: QueueSection? = null) = context.action {
        queue.reorder(entryId, destination, section)
        val snapshot = queue.snapshot()
        context.update { it.copy(queue = snapshot) }
        if (playback.queueLoaded) engine.updateQueue(playback.playableQueue(snapshot))
    }
    fun clearQueue(selection: QueueClear = QueueClear.ALL) = context.also { it.playRequests++ }.action {
        persistPlaybackPosition()
        val before = queue.snapshot()
        queue.clear(selection)
        val snapshot = queue.snapshot()
        context.update { it.copy(queue = snapshot) }
        context.confirm(Res.string.notice_queue_cleared, undo = { restoreQueue(before) }, redo = { restoreQueue(snapshot) })
        if (playback.queueLoaded) engine.updateQueue(playback.playableQueue(snapshot))
    }
    fun moveQueueEntryToSection(entryId: String, section: QueueSection) = context.action {
        val before = queue.snapshot()
        val entry = requireNotNull(before.entries.firstOrNull { it.id == entryId }) { "Queue entry is missing" }
        require(before.entries.indexOf(entry) > before.currentIndex) { "Only upcoming songs can change section" }
        val destination = before.currentIndex + 1 + before.upNext.count { it.id != entryId }
        queue.reorder(entryId, destination.coerceAtMost(before.entries.lastIndex), section)
        val snapshot = queue.snapshot()
        context.update { it.copy(queue = snapshot) }
        if (playback.queueLoaded) engine.updateQueue(playback.playableQueue(snapshot))
        context.confirm(if (section == QueueSection.MANUAL) Res.string.notice_moved_to_up_next else Res.string.notice_moved_to_context,
            undo = { restoreQueue(before) }, redo = { restoreQueue(snapshot) })
    }
    fun enqueue(trackIds: List<String>, operation: QueueAction, origin: QueueOrigin? = null) = context.action {
        trackIds.forEach { requireNotNull(library.findTrack(it)) { "Track is missing" } }
        playback.restoreAfterInterlude()
        val before = queue.snapshot()
        queue.enqueue(trackIds, operation, origin)
        val snapshot = queue.snapshot()
        context.update { it.copy(queue = snapshot) }
        confirmQueueAction(operation, before, snapshot)
        if (playback.queueLoaded) engine.updateQueue(playback.playableQueue(snapshot))
    }

    private fun confirmQueueAction(operation: QueueAction, before: QueueSnapshot, after: QueueSnapshot) = context.confirm(when (operation) {
        QueueAction.PLAY_NEXT -> Res.string.notice_added_to_play_next
        QueueAction.PLAY_AFTER -> Res.string.notice_added_to_play_after
        QueueAction.APPEND -> Res.string.notice_added_to_queue
    }, ActionDestination.QUEUE, undo = { restoreQueue(before) }, redo = { restoreQueue(after) })

    private suspend fun restoreQueue(before: QueueSnapshot) {
        playback.restoreAfterInterlude()
        val active = queue.snapshot()
        val inactiveSaved = before.selectedSavedQueueId?.takeIf { it != active.selectedSavedQueueId }
        require(before.selectedSavedQueueId != null || active.selectedSavedQueueId == null) {
            "The queue changed. This action cannot be undone in the selected saved queue."
        }
        val live = if (inactiveSaved == null) active else requireNotNull(queue.saved().firstOrNull { it.id == inactiveSaved }) {
            "The saved queue was removed. This action cannot be undone."
        }.snapshot
        // Every queue has entries of its own, so without a common one another queue took its place.
        val known = before.entries.mapTo(mutableSetOf()) { it.id }
        require(live.entries.isEmpty() || known.isEmpty() || live.entries.any { it.id in known }) {
            "Another queue plays now. This action cannot be undone."
        }
        val playing = live.entries.getOrNull(live.currentIndex)
        val entries = before.entries.toMutableList()
        var original = before.unshuffledEntryIds
        if (playing != null && entries.none { it.id == playing.id }) {
            val previous = live.entries.take(live.currentIndex).lastOrNull { entry -> entries.any { it.id == entry.id } }?.id
            val index = entries.indexOfFirst { it.id == previous } + 1
            entries.add(index, playing)
            original = original?.toMutableList()?.apply { add(indexOf(previous) + 1, playing.id) }
        }
        val current = playing?.id ?: before.currentEntryId
        val restored = before.copy(entries = entries, unshuffledEntryIds = original, currentEntryId = current,
            selectedSavedQueueId = before.selectedSavedQueueId,
            positionMs = if (current == live.currentEntryId) live.positionMs else before.positionMs)
        if (inactiveSaved != null) {
            queue.updateSavedSnapshot(inactiveSaved, restored)
            val saved = queue.saved()
            context.update { it.copy(savedQueues = saved) }
            return
        }
        queue.restore(restored)
        context.update { it.copy(queue = restored) }
        if (playback.queueLoaded) {
            if (current != live.currentEntryId && restored.currentIndex >= 0) playback.loadSnapshot(restored, engine.status.value.playWhenReady)
            else engine.updateQueue(playback.playableQueue(restored))
        }
    }
}
