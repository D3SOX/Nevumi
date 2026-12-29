package me.d3sox.nevumi.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.d3sox.nevumi.downloads.OfflineMusic
import me.d3sox.nevumi.history.ListeningHistory
import me.d3sox.nevumi.history.Scrobbling
import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.library.SourceResolver
import me.d3sox.nevumi.navidrome.NavidromeClient
import me.d3sox.nevumi.navidrome.NavidromeConnection
import me.d3sox.nevumi.playback.PlayableTrack
import me.d3sox.nevumi.playback.PlaybackEngine
import me.d3sox.nevumi.playback.PlaybackStatus
import me.d3sox.nevumi.playback.RepeatMode
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.queue.QueueSection
import me.d3sox.nevumi.queue.QueueSnapshot
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.library.TrackSource
import me.d3sox.nevumi.queue.QueueEntry
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.getString
import me.d3sox.nevumi.settings.MusicSettings
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.settings.bitPerfect
import me.d3sox.nevumi.settings.forEngine
import me.d3sox.nevumi.sync.PairedDevices
import me.d3sox.nevumi.sync.PlaybackReceiver
import me.d3sox.nevumi.sync.PlaybackTransfer
import me.d3sox.nevumi.sync.withAvailableEntries
import kotlin.math.abs
import kotlin.uuid.Uuid

/** Drives the playback engine: transport, seeking, skipping, playback settings, the sleep timer and playback transfers to paired devices. */
class PlaybackController internal constructor(private val context: ControllerContext, private val library: MusicLibrary,
    private val queue: PlaybackQueue, private val engine: PlaybackEngine, private val navidrome: NavidromeConnection?,
    private val sourceAccessible: (String) -> Boolean, private val preferences: MusicPreferences?, private val offline: OfflineMusic?,
    private val listeningHistory: ListeningHistory?, private val scrobbling: Scrobbling?, private val pairedDevices: PairedDevices?,
    private val youTube: me.d3sox.nevumi.youtube.YouTubeSource? = null,
    private val soundCloud: me.d3sox.nevumi.soundcloud.SoundCloudDownloads? = null) {
    private var sleepTimer: Job? = null
    /** The listener's volume while the sleep timer's fade-out lowers it, restored once the timer pauses or changes. */
    private var sleepFadeVolume: Double? = null
    /** The share of [sleepFadeVolume] the fade-out lets through. */
    private var sleepFadeGain = 1.0
    /** A volume sent to the engine that its status does not show yet, so a fade starting meanwhile does not take the old one. */
    private var requestedVolume: Double? = null
    /** Guards the fade's volume against a volume change made at the same time, which does not wait for other operations. */
    private val volumeLock = Mutex()
    private val transport = Mutex()
    private data class TransportIntent(val revision: Long = 0, val play: Boolean = false)
    private val transportIntent = MutableStateFlow(TransportIntent())
    private data class IncomingPlayback(val peerId: String, val id: String, val previous: PlaybackTransfer,
        val preparedQueue: QueueSnapshot, val revision: Long, val activated: Boolean = false)
    private var incomingPlayback: IncomingPlayback? = null
    private suspend fun IncomingPlayback.queueUnchanged() = queue.snapshot().copy(positionMs = preparedQueue.positionMs) == preparedQueue
    /** Whether the prepared queue is still as it was received, so the previous one may come back. */
    private suspend fun IncomingPlayback.untouched() = transportIntent.value.revision == revision && queueUnchanged()
    /** Whether the listener's own queue was playing when an interlude took over. */
    internal var playingBeforeInterlude = false
    private var cachedEntryId: String? = null
    private var observedStatus: PlaybackStatus? = null
    private val clock = kotlin.time.TimeSource.Monotonic.markNow()
    // Starts one interval in the past so the first checkpoint is not delayed; Long.MIN_VALUE would overflow the subtraction.
    private var positionCheckpointAt = -POSITION_CHECKPOINT_MS
    /** Whether the engine holds the queue; until it does, a transport request loads the queue first. */
    internal var queueLoaded = false
        private set
    /** Sources that failed per queue entry; they are left out until the song is chosen again. */
    internal val failedSources = mutableMapOf<String, MutableSet<String>>()
    /** Queued songs as last resolved, so the playing one stays in queue updates while its source cannot be resolved, such as during a network drop. */
    private val lastResolved = mutableMapOf<String, PlayableTrack>()

    init {
        // Upcoming server songs pick up a changed streaming quality; the playing song keeps its stream.
        context.scope.launch {
            context.state.map { state -> if (state.downloadNetwork.metered) state.preferences.meteredStreamBitRate else state.preferences.streamBitRate }
                .distinctUntilChanged().drop(1).collect {
                    // A song that cannot resolve now, such as a YouTube stream, must not end the refreshes that follow.
                    orNull { context.operations.withLock { syncPlayer() } }
                }
        }
        pairedDevices?.setPlaybackReceiver(object : PlaybackReceiver {
            override suspend fun receive(peerId: String, playback: PlaybackTransfer) = context.operations.withLock {
                require(playback.id.isNotBlank() && playback.queue.entries.isNotEmpty() && playback.queue.currentIndex >= 0 &&
                    playback.queue.entries.map { it.id }.distinct().size == playback.queue.entries.size && playback.queue.positionMs >= 0 &&
                    playback.speed.isFinite() && playback.speed in 0.5..2.0 && playback.pitch.isFinite() && playback.pitch in 0.5..2.0) { "Invalid playback transfer" }
                val playableIds = playableQueue(playback.queue, checkAllSources = true).map { it.entryId }.toSet()
                require(playback.queue.entries.withIndex().all { (index, entry) -> entry.id in playableIds ||
                    (entry.id != playback.queue.currentEntryId && (index < playback.queue.currentIndex ||
                        entry.section != QueueSection.MANUAL)) }) {
                    "The current song or a manually queued song has no available audio source on this device"
                }
                val prepared = playback.copy(queue = playback.queue.copy(selectedSavedQueueId = null))
                    .withAvailableEntries(playback.queue.entries.filter { it.id in playableIds })
                val interlude = queue.snapshot().interlude
                queue.endInterlude()
                val previous = capturePlayback(Uuid.random().toString(), includeSavedSelection = true)
                    .let { it.copy(playWhenReady = it.playWhenReady && (!interlude || playingBeforeInterlude)) }
                try {
                    applyTransferredPlayback(prepared.copy(playWhenReady = false))
                    incomingPlayback = IncomingPlayback(peerId, playback.id, previous, prepared.queue, transportIntent.value.revision)
                } catch (error: Exception) {
                    restoreTransferredPlayback(previous)
                    throw error
                }
                // A sender that crashes or loses the network before activating cannot cancel, so the prepared queue expires.
                context.scope.launch {
                    delay(TRANSFER_ACTIVATION_TIMEOUT_MS)
                    context.operations.withLock {
                        val incoming = incomingPlayback
                        if (incoming != null && incoming.peerId == peerId && incoming.id == playback.id && !incoming.activated) try {
                            if (incoming.untouched()) restoreTransferredPlayback(incoming.previous)
                        } catch (error: Exception) {
                            rethrowCancellation(error)
                            context.update { it.copy(error = error.message ?: "Operation failed") }
                        } finally { incomingPlayback = null }
                    }
                }
                prepared.skippedSongs
            }
            override suspend fun activate(peerId: String, transferId: String, positionMs: Long, playWhenReady: Boolean) = context.operations.withLock {
                val incoming = requireNotNull(incomingPlayback) { "Playback transfer was canceled" }
                require(positionMs >= 0 && incoming.peerId == peerId && incoming.id == transferId &&
                    incoming.untouched()) { "Playback changed on the receiving device" }
                engine.seek(positionMs)
                seekedPlay = engine.status.value.playbackId
                // A timeout must fail like any other error, so the sender is told why instead of seeing a closed connection.
                withTimeoutOrNull(5_000) { engine.status.first { it.entryId == incoming.preparedQueue.currentEntryId && abs(it.positionMs - positionMs) < 250 } }
                    ?: error("Playback did not reach the transferred position in time")
                queue.setPosition(positionMs)
                // This holds the operation lock, so a reload for an errored or ended player runs here instead of waiting for it.
                if (applyTransport(playWhenReady) && transportIntent.value.play) resumePlayback()
                incomingPlayback = incoming.copy(revision = transportIntent.value.revision, activated = true)
                context.update { it.copy(queue = it.queue.copy(positionMs = positionMs), playback = engine.status.value) }
            }
            override suspend fun release(peerId: String, transferId: String): PlaybackTransfer = context.operations.withLock {
                require(incomingPlayback?.let { it.peerId == peerId && it.id == transferId } == true) { "Playback has changed on the other device" }
                val current = capturePlayback(transferId)
                pause().join()
                incomingPlayback = null
                current
            }
            override suspend fun cancel(peerId: String, transferId: String) = context.operations.withLock {
                val incoming = incomingPlayback
                if (incoming != null && incoming.peerId == peerId && incoming.id == transferId) {
                    if (incoming.untouched()) restoreTransferredPlayback(incoming.previous)
                    incomingPlayback = null
                }
            }
        })
        context.scope.launch { engine.status.collect {
            // One failed update must not stop the collector, which keeps the player, the history and scrobbling current.
            try { context.operations.withLock {
                val playback = engine.status.value
                val previous = observedStatus
                observedStatus = playback
                var snapshot = queue.snapshot()
                // A changed engine value that the queue does not hold came from the engine itself (a finished repeat play) or
                // another controller (a headset or watch). An unchanged one may only lag behind a request, so it is left alone.
                val repeatChanged = previous != null && (previous.repeatMode != playback.repeatMode || previous.repeatPlays != playback.repeatPlays)
                if (snapshot.indexOf(playback.entryId) >= 0) {
                    if (snapshot.currentEntryId != playback.entryId) queue.select(requireNotNull(playback.entryId))
                    // Also when the song changed with it, as when a finite repeat ends or a controller skips right after; selecting
                    // first keeps the selection from resetting what was adopted.
                    val selected = queue.snapshot()
                    if (repeatChanged && (selected.repeatMode != playback.repeatMode || selected.repeatPlays != playback.repeatPlays))
                        queue.setRepeat(playback.repeatMode, playback.repeatPlays)
                    // Every write wakes every database observer, so a playing song checkpoints its position only every
                    // half minute; a pause or a song change saves it at once, and so does closing the app.
                    val now = clock.elapsedNow().inWholeMilliseconds
                    if (snapshot.currentEntryId != playback.entryId || !playback.playing && snapshot.positionMs != playback.positionMs ||
                        abs(snapshot.positionMs - playback.positionMs) >= 1_000 && now - positionCheckpointAt >= POSITION_CHECKPOINT_MS) {
                        queue.setPosition(playback.positionMs)
                        positionCheckpointAt = now
                    }
                    snapshot = queue.snapshot()
                }
                // The same applies to speed and pitch, which a headset or watch can change; Android reports them as floats.
                // Bit-perfect output plays at the neutral values, which must not replace the listener's.
                val settings = context.state.value.preferences
                if (preferences != null && previous != null && (previous.speed != playback.speed || previous.pitch != playback.pitch) &&
                    !settings.bitPerfect(engine.supportsBitPerfectOutput)) {
                    fun rounded(value: Double) = kotlin.math.round(value * 100) / 100
                    val speed = rounded(playback.speed)
                    val pitch = rounded(playback.pitch)
                    if (speed in 0.5..2.0 && pitch in 0.5..2.0 && (abs(settings.speed - speed) > 0.001 || abs(settings.pitch - pitch) > 0.001))
                        preferences.update { it.copy(speed = speed, pitch = pitch) }.let { saved -> context.update { it.copy(preferences = saved) } }
                }
                var recovered = false
                val failedEntry = playback.entryId
                val failedSource = playback.sourceId
                if (playback.error != null && failedEntry != null && failedSource != null && snapshot.currentEntryId == failedEntry &&
                    failedSources.getOrPut(failedEntry) { mutableSetOf() }.add(failedSource)) {
                    val playable = playableQueue(snapshot)
                    val index = playable.indexOfFirst { it.entryId == failedEntry }
                    if (index >= 0) {
                        engine.loadQueue(playable, index, snapshot.positionMs, playback.playWhenReady)
                        queueLoaded = true
                        recovered = true
                    }
                }
                if (offline != null && playback.playing && playback.entryId != cachedEntryId && snapshot.currentEntryId == playback.entryId) {
                    cachedEntryId = playback.entryId
                    offline.useTrack(playback.trackId)
                    val track = playback.trackId?.let { library.findTrack(it) }
                    if (track?.sources?.any { it.id == playback.sourceId && it.kind == SourceKind.SERVER } == true)
                        offline.request(listOf(track.id), owner = null)
                }
                val preferences = context.state.value.preferences
                listeningHistory?.record(playback, enabled = preferences.recordListeningHistory, scrobbling = preferences)
                scrobbling?.onPlayback(playback)
                val error = if (playback.error != null && !recovered) youTubeError(playback) ?: playback.error else null
                context.update { it.copy(playback = playback, queue = snapshot, error = error ?: it.error) }
                // The song the sleep timer waited for has ended. Waiting at the start of the next song, a later play continues the queue.
                if (context.state.value.sleepAfterSong && playback.ended && previous?.ended != true) {
                    // Paused first, so the engine does not move on by itself once it may again.
                    pause().join()
                    context.update { it.copy(sleepAfterSong = false) }
                    engine.setEndAfterCurrent(false)
                    skip(1)
                }
                // The sleep timer's fade-out kept the volume low while paused; playing again in any way restores it.
                if (playback.playWhenReady && context.state.value.sleepTimerEndsAt == null) restoreSleepVolume()
                // Read again under the lock: a request made since this update was captured is newer than its volume.
                volumeLock.withLock { if (requestedVolume?.let { abs(it - engine.status.value.volume) < 0.001 } == true) requestedVolume = null }
            } } catch (error: Exception) {
                rethrowCancellation(error)
                context.update { it.copy(playback = engine.status.value, error = error.message ?: "Playback update failed") }
            }
        } }
    }

    /** YouTube's own reason why its song cannot play; the player only knows that the stream did not open. */
    private suspend fun youTubeError(playback: PlaybackStatus): String? = playback.trackId?.let { library.findTrack(it) }?.sources
        ?.firstOrNull { it.id == playback.sourceId && it.kind == SourceKind.YOUTUBE }?.let { youTube?.audioError(it.location) }

    fun play() = requestPlayback(true)
    fun pause() = requestPlayback(false)
    fun togglePlayback() = requestPlayback(null)
    private fun requestPlayback(play: Boolean?) = context.action(serialized = false) {
        if (applyTransport(play)) context.operations.withLock { if (transportIntent.value.play) resumePlayback() }
    }

    /** Records a transport request and applies it to the loaded player; returns whether the queue must be loaded first. */
    private suspend fun applyTransport(play: Boolean?): Boolean = transport.withLock {
        val playback = engine.status.value
        val requested = play ?: !playback.playRequested
        transportIntent.update { TransportIntent(it.revision + 1, requested) }
        val needsLoad = requested && (!queueLoaded || playback.error != null || playback.ended)
        if (!requested) engine.pause() else if (!needsLoad) engine.play()
        context.update { it.copy(playback = engine.status.value.copy(playWhenReady = requested)) }
        needsLoad
    }

    private suspend fun resumePlayback() {
        val playback = engine.status.value
        if (!queueLoaded || playback.error != null || playback.ended) {
            if (playback.ended) queue.setPosition(0)
            val snapshot = queue.snapshot()
            if (playback.error != null) snapshot.currentEntryId?.let { failedSources.remove(it) }
            context.update { it.copy(error = null) }
            loadSnapshot(snapshot)
        } else transport.withLock {
            if (transportIntent.value.play) engine.play()
            context.update { it.copy(playback = engine.status.value) }
        }
    }

    fun setVolume(volume: Double) = context.action(serialized = false) {
        volumeLock.withLock {
            // During the sleep timer's fade-out, the chosen volume is the one the fade lowers and later restores.
            val faded = sleepFadeVolume != null
            if (faded) sleepFadeVolume = volume.coerceIn(0.0, 1.0) else requestedVolume = volume.coerceIn(0.0, 1.0)
            engine.setVolume(if (faded) volume * sleepFadeGain else volume)
        }
    }
    fun setSpeed(speed: Double) = context.action {
        engine.setSpeed(context.state.value.preferences.copy(speed = speed).forEngine(engine.supportsBitPerfectOutput).speed)
        preferences?.update { it.copy(speed = speed) }?.let { settings ->
            context.update { it.copy(preferences = settings) }
        }
    }
    fun setPitch(pitch: Double) = context.action {
        engine.setPitch(context.state.value.preferences.copy(pitch = pitch).forEngine(engine.supportsBitPerfectOutput).pitch)
        preferences?.update { it.copy(pitch = pitch) }?.let { settings ->
            context.update { it.copy(preferences = settings) }
        }
    }
    fun stop() = context.action {
        engine.pause()
        queue.setPosition(0)
        engine.seek(0)
        publishSeek(0)
    }
    fun seekCurrentEntry(entryId: String, positionMs: Long) = context.action {
        val playback = engine.status.value
        // A stream of unknown length can still be sought forward.
        if (entryId == playback.entryId && positionMs >= 0 && (playback.durationMs <= 0 || positionMs <= playback.durationMs)) {
            queue.setPosition(positionMs)
            engine.seek(positionMs)
            publishSeek(positionMs)
        }
    }
    /**
     * Continues the current [entryId] where it was left, like [seekCurrentEntry] but keeping a crossfade into it. A song that
     * already moved past its first seconds, such as by a seek made meanwhile, stays where it is, and so does every song once the
     * positions read under [generation] were forgotten, as when the setting is turned off. [startMs] is where the song started,
     * past the beginning when a crossfade started it at its first sound. A seek in this play, even one into its first seconds,
     * keeps its position.
     */
    internal fun resumeCurrentEntry(entryId: String, positionMs: Long, generation: Long, startMs: Long = 0) = context.action {
        val playback = engine.status.value
        if (generation == library.songPositionGeneration && (playback.playbackId == null || playback.playbackId != seekedPlay) && context.state.value.preferences.resumeLongSongsMinutes > 0 && entryId == playback.entryId && positionMs >= 0 && (playback.durationMs <= 0 || positionMs < playback.durationMs) &&
            playback.positionMs - startMs < RESUME_WINDOW_MS && queue.snapshot().positionMs - startMs < RESUME_WINDOW_MS) {
            queue.setPosition(positionMs)
            engine.resume(entryId, positionMs)
            publishSeek(positionMs)
        }
    }
    fun seek(positionMs: Long) = context.action {
        queue.setPosition(positionMs)
        engine.seek(positionMs)
        publishSeek(positionMs.coerceAtLeast(0))
    }
    fun skip(direction: Int, restartPrevious: Boolean = true) = context.action {
        val snapshot = queue.snapshot()
        val playing = engine.status.value.playRequested
        // A live station has no start to return to, so Previous goes to the previous station.
        val live = snapshot.currentEntryId?.let { lastResolved[it] }?.live == true
        if (restartPrevious && direction < 0 && engine.status.value.positionMs > 3_000 && !live) {
            queue.setPosition(0); engine.seek(0)
            publishSeek(0)
        } else {
            val wraps = snapshot.repeatMode == RepeatMode.ALL && snapshot.currentIndex >= 0 && snapshot.entries.isNotEmpty()
            fun step(index: Int) = (index + direction).let { if (wraps) it.mod(snapshot.entries.size) else it }
            // Pass over songs that cannot play right now, such as server songs while offline or files marked missing.
            // Without a current entry no file access is checked here; loading the chosen song still verifies its file.
            val unchecked = snapshot.copy(currentEntryId = null)
            val lookup = SourceLookup(library.tracks().associateBy { it.id })
            // Pruned once here; going through playableQueue() per candidate rebuilt the whole queue's ID set each time.
            lastResolved.keys.retainAll(snapshot.entries.mapTo(mutableSetOf()) { it.id } + listOfNotNull(engine.status.value.entryId))
            suspend fun playable(index: Int) = playable(snapshot.entries[index], unchecked, false, lookup) != null
            var destination = step(snapshot.currentIndex)
            var passed = 0
            while (destination in snapshot.entries.indices && !playable(destination) && passed < snapshot.entries.size) {
                destination = step(destination); passed++
            }
            if (destination in snapshot.entries.indices) {
                require(playable(destination)) { "No upcoming song has an available audio source" }
                queue.select(snapshot.entries[destination].id)
                loadSnapshot(queue.snapshot(), play = playing)
            } else require(passed == 0) { "No upcoming song has an available audio source" }
        }
    }
    fun setSleepTimer(minutes: Int?) = context.action {
        require(minutes == null || minutes in 1..MAX_SLEEP_TIMER_MINUTES) { "Choose a sleep timer between 1 and $MAX_SLEEP_TIMER_MINUTES minutes" }
        startSleepTimer(minutes?.let { now() + it * 60_000L })
    }
    /** Starts a sleep timer of [durationMs]; [setSleepTimer] takes whole minutes. */
    internal fun setSleepTimerMs(durationMs: Long) = context.action {
        require(durationMs > 0)
        startSleepTimer(now() + durationMs)
    }
    fun extendSleepTimer(minutes: Int) = context.action {
        require(minutes > 0) { "Add at least one minute" }
        val deadline = requireNotNull(context.state.value.sleepTimerEndsAt) { "No sleep timer is running" }
        startSleepTimer((deadline + minutes * 60_000L).coerceAtMost(now() + MAX_SLEEP_TIMER_MINUTES * 60_000L))
    }
    /** Pauses once the current song ends, also when it would repeat. */
    fun setSleepAfterSong() = context.action {
        require(queue.snapshot().currentIndex >= 0) { "Choose a song first" }
        startSleepTimer(null, afterSong = true)
    }

    private suspend fun startSleepTimer(deadline: Long?, afterSong: Boolean = false) {
        sleepTimer?.cancel()
        sleepTimer = null
        restoreSleepVolume()
        val wasAfterSong = context.state.value.sleepAfterSong
        context.update { it.copy(sleepTimerEndsAt = deadline, sleepAfterSong = afterSong) }
        if (wasAfterSong != afterSong) engine.setEndAfterCurrent(afterSong)
        if (deadline == null) return
        sleepTimer = context.scope.launch {
            // The music fades out over the last minute, and each step holds the lock so a changed timer cannot be overridden.
            val fadeMs = minOf(SLEEP_FADE_MS, deadline - now())
            delay(deadline - fadeMs - now())
            while (true) {
                val remaining = deadline - now()
                if (remaining <= 0) break
                context.operations.withLock {
                    if (context.state.value.sleepTimerEndsAt != deadline) return@launch
                    volumeLock.withLock {
                        val from = sleepFadeVolume ?: (requestedVolume ?: engine.status.value.volume).also { sleepFadeVolume = it; requestedVolume = null }
                        // Loudness follows the square of the amplitude more closely than the amplitude itself.
                        sleepFadeGain = (remaining.toDouble() / fadeMs).let { it * it }
                        engine.setVolume(from * sleepFadeGain)
                    }
                }
                delay(minOf(SLEEP_FADE_STEP_MS, remaining))
            }
            // The volume stays low while paused: restored during the play/pause fade, which still plays, it would be heard again.
            context.operations.withLock {
                if (context.state.value.sleepTimerEndsAt != deadline) return@launch
                pause().join()
                context.update { it.copy(sleepTimerEndsAt = null) }
            }
        }
    }

    private suspend fun restoreSleepVolume() = volumeLock.withLock {
        sleepFadeVolume?.let { requestedVolume = it; engine.setVolume(it) }
        sleepFadeVolume = null
        sleepFadeGain = 1.0
    }

    private fun now() = kotlin.time.Clock.System.now().toEpochMilliseconds()

    fun transferPlayback(deviceId: String): Job = context.action(serialized = false) {
        val devices = requireNotNull(pairedDevices) { "Device pairing is unavailable" }
        context.update { it.copy(error = null) }
        val revision: Long
        val transfer = context.operations.withLock {
            restoreAfterInterlude()
            revision = transportIntent.value.revision
            capturePlayback(Uuid.random().toString()).also { require(it.queue.currentIndex >= 0) { "Choose a song first" } }
        }
        val skippedSongs: Int
        try {
            // Inside the cleanup: a lost reply still leaves the other device holding the prepared queue.
            skippedSongs = devices.preparePlayback(deviceId, transfer)
            val position = context.operations.withLock {
                require(queue.snapshot().copy(positionMs = transfer.queue.positionMs, selectedSavedQueueId = null) == transfer.queue && transportIntent.value.revision == revision) {
                    "Playback changed while connecting. The transfer was canceled."
                }
                capturePlayback(transfer.id).queue.positionMs
            }
            devices.activatePlaybackTransfer(deviceId, transfer.id, position, transfer.playWhenReady)
            context.operations.withLock {
                require(queue.snapshot().copy(positionMs = transfer.queue.positionMs, selectedSavedQueueId = null) == transfer.queue && transportIntent.value.revision == revision) {
                    "Playback changed while connecting. The transfer was canceled."
                }
                pause().join(); incomingPlayback = null
            }
        } catch (error: Exception) {
            try { devices.cancelPlaybackTransfer(deviceId, transfer.id) } catch (_: Exception) { }
            throw error
        }
        val name = devices.state.value.peers.firstOrNull { it.deviceId == deviceId }?.name ?: getString(Res.string.notice_paired_device)
        val (message, arguments) = when {
            skippedSongs <= 0 -> Res.string.notice_playback_moved to listOf(name)
            skippedSongs == 1 -> Res.string.notice_playback_moved_skipped_song to listOf(name, skippedSongs)
            else -> Res.string.notice_playback_moved_skipped_songs to listOf(name, skippedSongs)
        }
        context.confirm(message, serializedUndo = false, redoCreatesNotice = true, arguments = arguments, redo = { transferPlayback(deviceId).join() }, undo = {
            suspend fun requireUnchanged() = require(!engine.status.value.playWhenReady && queue.snapshot().currentEntryId == transfer.queue.currentEntryId) {
                "Playback has changed on this device"
            }
            requireUnchanged()
            val returned = devices.returnPlayback(deviceId, transfer.id)
            // The other device can take minutes to answer, in which another song may have been chosen here.
            context.operations.withLock { requireUnchanged(); applyTransferredPlayback(returned) }
        })
    }

    private suspend fun capturePlayback(id: String, includeSavedSelection: Boolean = false): PlaybackTransfer {
        val snapshot = queue.snapshot()
        val playing = engine.status.value
        // Bit-perfect output plays at the neutral values, so the listener's own speed and pitch travel instead.
        val settings = context.state.value.preferences
        val listened = if (settings.bitPerfect(engine.supportsBitPerfectOutput)) settings else null
        return PlaybackTransfer(id, snapshot.copy(selectedSavedQueueId = snapshot.selectedSavedQueueId.takeIf { includeSavedSelection },
            positionMs = if (playing.entryId == snapshot.currentEntryId) playing.positionMs else snapshot.positionMs),
            playing.playWhenReady, listened?.speed ?: playing.speed, listened?.pitch ?: playing.pitch)
    }

    private suspend fun applyTransferredPlayback(playback: PlaybackTransfer) {
        setSpeedOf(playback)
        queue.restore(playback.queue)
        loadSnapshot(playback.queue, playback.playWhenReady)
        // A live station never reports a length, so loading it is enough.
        val live = playback.queue.currentEntryId?.let { lastResolved[it] }?.live == true
        val ready = withTimeoutOrNull(10_000) { engine.status.first { it.entryId == playback.queue.currentEntryId && (it.durationMs > 0 || live || it.error != null) } }
            ?: error("Playback did not start in time")
        require(ready.error == null) { ready.error ?: "Playback could not start" }
        saveSpeedOf(playback)
        context.update { it.copy(queue = playback.queue, playback = engine.status.value) }
    }

    private fun setSpeedOf(playback: PlaybackTransfer) =
        context.state.value.preferences.copy(speed = playback.speed, pitch = playback.pitch).forEngine(engine.supportsBitPerfectOutput).let {
            engine.setSpeed(it.speed); engine.setPitch(it.pitch)
        }

    private suspend fun saveSpeedOf(playback: PlaybackTransfer) {
        preferences?.update { it.copy(speed = playback.speed, pitch = playback.pitch) }?.let { settings ->
            context.update { it.copy(preferences = settings) }
        }
    }

    private suspend fun restoreTransferredPlayback(previous: PlaybackTransfer) {
        if (previous.queue.currentIndex >= 0) { pause().join(); applyTransferredPlayback(previous) }
        else {
            queue.restore(previous.queue)
            unloadQueue()
            setSpeedOf(previous)
            saveSpeedOf(previous)
            context.update { it.copy(queue = previous.queue) }
        }
    }

    /** Empties the player, so it does not go on with a song the queue no longer holds; the next play loads the queue again. */
    internal suspend fun unloadQueue() {
        pause().join()
        engine.updateQueue(emptyList())
        queueLoaded = false
    }

    /** Brings the listener's own queue back if an interlude plays in its place. */
    internal suspend fun restoreAfterInterlude() {
        if (!queue.snapshot().interlude) return
        // Also after the interlude played to its end, which is no pause.
        val play = playingBeforeInterlude && engine.status.value.playWhenReady
        queue.endInterlude()
        val snapshot = queue.snapshot()
        context.update { it.copy(queue = snapshot) }
        try { if (snapshot.currentIndex >= 0) return loadSnapshot(snapshot, play) }
        catch (error: Exception) {
            // A song that cannot play now must not stop the queue change that ended the interlude.
            rethrowCancellation(error)
            context.update { it.copy(error = error.message ?: "Operation failed") }
        }
        unloadQueue()
    }

    /** A play request on this device voids a playback transfer that is still being received. */
    internal fun discardIncomingPlayback() { incomingPlayback = null }

    /**
     * Like [discardIncomingPlayback], but puts the previous queue back into the store, unless this device already plays or changed
     * the received one. The caller loads other music; returns whether the previous queue would play on, or null if it stays gone.
     */
    internal suspend fun revokeIncomingPlayback(): Boolean? {
        val incoming = incomingPlayback?.takeUnless { it.activated }
        incomingPlayback = null
        // Playing the received queue accepts it, while a pause, such as the sleep timer's, does not.
        val accepted = transportIntent.value.let { it.play && it.revision != incoming?.revision }
        if (incoming == null || accepted || !incoming.queueUnchanged()) return null
        queue.restore(incoming.previous.queue)
        setSpeedOf(incoming.previous)
        saveSpeedOf(incoming.previous)
        return incoming.previous.playWhenReady && transportIntent.value.revision == incoming.revision
    }

    /** Applies the playback settings to the engine: all of them at startup, or those that differ from the [previous] settings. */
    internal suspend fun applyPreferences(previous: MusicSettings? = null) {
        if (preferences == null) return
        val settings = context.state.value.preferences.forEngine(engine.supportsBitPerfectOutput)
        val applied = previous?.forEngine(engine.supportsBitPerfectOutput)
        suspend fun <T> send(setting: (MusicSettings) -> T, to: suspend (T) -> Unit) {
            if (applied == null || setting(settings) != setting(applied)) to(setting(settings))
        }
        // Bit-perfect output starts before the neutral values reach the engine and stops before the listener's return, so a
        // setting the engine rejects can't keep it on.
        send({ it.bitPerfectOutput }) { engine.setBitPerfectOutput(it) }
        send({ it.speed }) { engine.setSpeed(it) }
        send({ it.pitch }) { engine.setPitch(it) }
        send({ it.audioEffects }) { engine.setAudioEffects(it) }
        send({ it.crossfadeDurationMs }) { engine.setCrossfadeDuration(it) }
        send({ it.crossfadeOnSkip }) { engine.setCrossfadeOnSkip(it) }
        send({ it.gaplessPlayback }) { engine.setGaplessPlayback(it) }
        send({ it.automix }) { engine.setAutomix(it) }
        send({ it.replayGain }) { engine.setReplayGain(it) }
        send({ it.fadePlayPause }) { engine.setPlayPauseFade(it) }
        send({ it.skipSilence }) { engine.setSkipSilence(it) }
    }

    /** Loads the persisted queue paused at startup, so the player shows the last song. */
    internal suspend fun loadPersistedQueue() {
        val saved = queue.snapshot()
        if (saved.currentIndex >= 0 && !queueLoaded) loadSnapshot(saved, play = false)
    }

    /** Hands the changed queue to the player, unless it does not hold one yet. */
    internal suspend fun syncPlayer(snapshot: QueueSnapshot? = null) {
        if (queueLoaded) engine.updateQueue(playableQueue(snapshot ?: queue.snapshot()))
    }

    /**
     * Fails like [loadSnapshot] would when [trackId] cannot play, before the caller replaces or moves the stored queue,
     * so a missing file or an unreachable server leaves the queue and the playing song as they were.
     */
    internal suspend fun requirePlayable(trackId: String) {
        val track = requireNotNull(library.findTrack(trackId)) { "Track is missing" }
        val probe = QueueEntry(Uuid.random().toString(), trackId)
        requireNotNull(resolve(track, probe, QueueSnapshot(listOf(probe), probe.id), false, SourceLookup(mapOf(trackId to track)))) {
            "This track has no available audio source"
        }
    }

    internal suspend fun loadSnapshot(snapshot: QueueSnapshot, play: Boolean = true) {
        val intention = transportIntent.value
        val playable = playableQueue(snapshot)
        val index = playable.indexOfFirst { it.entryId == snapshot.currentEntryId }
        require(index >= 0) { "This track has no available audio source" }
        transport.withLock {
            val requested = transportIntent.value.let { if (it.revision != intention.revision) it.play else play }
            engine.setRepeat(snapshot.repeatMode, snapshot.repeatPlays)
            engine.loadQueue(playable, index, snapshot.positionMs, requested)
            queueLoaded = true
            val status = engine.status.value
            context.update { it.copy(queue = snapshot, playback = status.copy(trackId = playable[index].id,
                entryId = playable[index].entryId, sourceId = playable[index].sourceId, playWhenReady = requested)) }
        }
    }

    /** Resolves sources against one library catalogue and one server connection lookup for a whole pass. */
    internal inner class SourceLookup(val catalog: Map<String, Track>) {
        private var connection: NavidromeClient? = null
        private var checked = false
        suspend fun connection(): NavidromeClient? {
            if (!checked) {
                checked = true
                connection = orNull { navidrome?.client() }
            }
            return connection
        }
    }

    internal suspend fun playableQueue(snapshot: QueueSnapshot, entries: List<QueueEntry> = snapshot.entries,
        checkAllSources: Boolean = false, lookup: SourceLookup? = null): List<PlayableTrack> {
        val sources = lookup ?: SourceLookup(library.tracks().associateBy { it.id })
        // Other snapshots are only checked against, so the song the player holds keeps its fallback.
        val kept = snapshot.entries.mapTo(mutableSetOf()) { it.id } + listOfNotNull(engine.status.value.entryId)
        lastResolved.keys.retainAll(kept)
        val playable = entries.mapNotNull { entry -> playable(entry, snapshot, checkAllSources, sources) }
        return playable.mapIndexed { index, track ->
            val previous = playable.getOrNull(index - 1)?.let { sources.catalog[it.id] }
            if (previous != null && sources.catalog[track.id]?.metadata?.follows(previous.metadata) == true) track.copy(continuesAlbum = true) else track
        }
    }

    private suspend fun playable(entry: QueueEntry, snapshot: QueueSnapshot, checkAllSources: Boolean, lookup: SourceLookup): PlayableTrack? {
        val track = lookup.catalog[entry.trackId] ?: return null
        val resolved = resolve(track, entry, snapshot, checkAllSources, lookup)
        if (resolved != null) { lastResolved[entry.id] = resolved; return resolved }
        if (entry.id != snapshot.currentEntryId) return null
        // Leaving out the song the player holds would remove it from the player, so it stays until its source is gone or fails.
        val status = engine.status.value
        return lastResolved[entry.id]?.takeIf { current -> status.entryId == entry.id &&
            status.sourceId == current.sourceId && status.error == null && track.sources.any { it.id == current.sourceId && it.kind != SourceKind.YOUTUBE } }
    }

    /**
     * Where each of [track]'s SoundCloud sources streams from, by source ID; linking songs can give one several. They stream
     * through sc-gate-dl, so without a server that can there are none.
     */
    private suspend fun soundCloudStreams(track: Track): Map<String, String> = buildMap {
        track.sources.filter { it.kind == SourceKind.SOUNDCLOUD }.forEach { source ->
            // Another source may play instead of one that fails here.
            orNull { soundCloud?.streamUrl(source.location) }?.let { put(source.id, it) }
        }
    }

    private suspend fun resolve(track: Track, entry: QueueEntry, snapshot: QueueSnapshot, checkAllSources: Boolean, lookup: SourceLookup): PlayableTrack? {
        // Turning YouTube off in Settings also stops this device from streaming the YouTube songs still queued.
        val streams = youTube != null && context.state.value.preferences.youTube
        val soundCloudStreams = soundCloudStreams(track)
        val sources = track.sources.filterNot { it.id in failedSources[entry.id].orEmpty() || it.kind == SourceKind.YOUTUBE && !streams ||
            it.kind == SourceKind.SOUNDCLOUD && it.id !in soundCloudStreams }.map { source ->
            if (source.kind.streams) source
            else source.copy(available = source.available && ((!checkAllSources && entry.id != snapshot.currentEntryId) || withContext(Dispatchers.IO) { sourceAccessible(source.location) }))
        }
        var source = SourceResolver.resolve(sources, context.state.value.preferences.sourcePriority) ?: return null
        // Server songs, stations and episodes belong to one server, so only the connected server's sources can play.
        fun SourceKind.onServer() = this == SourceKind.SERVER || this == SourceKind.RADIO || this == SourceKind.PODCAST
        fun streamed(source: TrackSource): String = when (source.kind) {
            SourceKind.YOUTUBE -> requireNotNull(youTube).playbackLocation(source.location)
            SourceKind.SOUNDCLOUD -> soundCloudStreams.getValue(source.id)
            else -> source.location
        }
        val location = if (source.kind.onServer()) {
            val connection = lookup.connection()
            val connectedSources = sources.filter { candidate ->
                !candidate.kind.onServer() || connection != null && candidate.id.startsWith("${candidate.kind.name.lowercase()}:${connection.serverId}:")
            }
            source = SourceResolver.resolve(connectedSources, context.state.value.preferences.sourcePriority) ?: return null
            when (source.kind) {
                SourceKind.SERVER, SourceKind.PODCAST -> requireNotNull(connection).streamUrl(source.location, context.state.value.let { state ->
                    if (state.downloadNetwork.metered) state.preferences.meteredStreamBitRate else state.preferences.streamBitRate
                })
                else -> streamed(source)
            }
        } else streamed(source)
        return PlayableTrack(track.id, location, track.metadata.title, track.metadata.artist, entry.id, source.id, live = source.kind == SourceKind.RADIO)
    }

    /** The play the last seek moved, so an automatic resume that waited behind the seek leaves the position the listener chose. */
    private var seekedPlay: String? = null

    private suspend fun publishSeek(positionMs: Long) {
        seekedPlay = engine.status.value.playbackId
        queue.snapshot().currentEntryId?.let { context.mutableSeeks.emit(PlaybackSeek(it, positionMs)) }
    }

    private companion object {
        const val POSITION_CHECKPOINT_MS = 30_000L
        /** How far into a song a remembered position can still be resumed. */
        const val RESUME_WINDOW_MS = 5_000L
        const val TRANSFER_ACTIVATION_TIMEOUT_MS = 60_000L
        const val SLEEP_FADE_MS = 60_000L
        const val SLEEP_FADE_STEP_MS = 250L
    }
}

/** The longest sleep timer [PlaybackController.setSleepTimer] accepts, in minutes. */
const val MAX_SLEEP_TIMER_MINUTES = 180

/** Whether the player is meant to play: asked to, and neither finished nor failed. Unlike [PlaybackStatus.playing] it holds while buffering. */
internal val PlaybackStatus.playRequested: Boolean get() = playWhenReady && !ended && error == null
