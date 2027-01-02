package me.d3sox.nevumi.playback

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Mixes two decoders for crossfades. [soundEdges] reads where a song's sound starts and ends from analysis that already ran,
 * or returns null, so a crossfade ends where the outgoing song falls silent and the incoming song starts at its first sound.
 * [rhythms] analyzes a song's beat for Automix, or returns null when it cannot, as for a stream.
 */
@OptIn(ExperimentalAtomicApi::class)
class CrossfadePlaybackEngine(soundEdges: suspend (PlayableTrack) -> SoundEdges? = { null },
    rhythms: suspend (PlayableTrack) -> SongRhythm? = { null }, private val factory: () -> PlaybackEngine) : PlaybackEngine {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val commands = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val closing = MutableStateFlow(false)
    private val requestedPlaying = MutableStateFlow(false)
    private val mutableStatus = MutableStateFlow(PlaybackStatus())
    override val status = mutableStatus.asStateFlow()
    private val mutableAudioLevel = MutableStateFlow(0f)
    override val audioLevel = mutableAudioLevel.asStateFlow()
    private var audioLevelEnabled = false
    private var active = factory()
    private var standby: PlaybackEngine? = null
    private var outgoing: PlaybackEngine? = null
    private var tracks = emptyList<PlayableTrack>()
    private var prepared: PlayableTrack? = null
    /** Where the standby decoder was asked to start [prepared]. */
    private var preparedStartMs = 0L
    private var selectedEntry: String? = null
    /** Android's decoder reports a load only once its main thread runs it, so until then the worker uses the loaded entry. */
    private var loadingEntry: String? = null
    // Set by callers and cleared by the worker once the decoder reports the requested entry.
    private val pendingLoad = AtomicReference<PendingLoad?>(null)
    private val requestedRepeat = Requested<Pair<RepeatMode, Int?>>()
    private val requestedSpeed = Requested<Double>()
    private val requestedPitch = Requested<Double>()
    private var crossfadeMs = 0L
    /** Bit-perfect output plays one decoder at a time, so it keeps the chosen crossfade for later and plays without it. */
    private val activeCrossfadeMs get() = if (bitPerfect) 0L else crossfadeMs
    private var gapless = true
    private var automix = false
    /** Speed and pitch chosen apart from each other blur the beat too much to match it, and bit-perfect output cannot change the tempo. */
    private val mixes get() = automix && !bitPerfect && speedKeepsBeat(speed, pitch)
    private var mix: BeatMix? = null
    /** How much faster than chosen the current song plays, to match another song's beat or on its way back from it. */
    private var tempo = 1.0
    /** How long before its beat a song is started, learned from how late decoders were. */
    private var startLeadMs: Double? = null
    private var startLeadLearned = false
    /** The tempo each decoder was last told to play at. */
    private val tempos = mutableMapOf<PlaybackEngine, Double>()
    /** The song the decoder continues with by itself, as Automix leaves the two unmixed. */
    private var chained: String? = null
    private var masterVolume = 1.0
    private var speed = 1.0
    private var pitch = 1.0
    private var effects = AudioEffects()
    private var replayGain = ReplayGain()
    private var bitPerfect = false
    /** What callers last chose for [bitPerfect], which the worker may still have to apply. */
    @kotlin.concurrent.Volatile private var requestedBitPerfect = false
    private var playPauseFade = false
    private var skipSilence = false
    /** The play/pause fade's share of the volume: 0 while paused with the fade on, otherwise 1 once a fade-in finishes. */
    private var transportGain = 1.0
    /** A pause with the fade on waits until the fade-out ends before it pauses the decoders. */
    private var pausePending = false
    /** The song a pending pause fades out; a gapless queue that moves on meanwhile pauses at once instead. */
    private var pausingEntry: String? = null
    /** Whether the worker last told the decoders to play; callers change [requestedPlaying] before their command runs. */
    private var decodersPlaying = false
    private var repeatMode = RepeatMode.OFF
    private var repeatPlays: Int? = null
    /** See [setEndAfterCurrent]: the decoder gets no later song and no repeat, while the status keeps the listener's repeat. */
    private var endAfterCurrent = false
    private var fadeElapsedMs = 0.0
    private var fadeDurationMs = 0.0
    private var crossfadeOnSkip = false
    /** Set while the outgoing song fades out because the listener skipped it, instead of at its end. */
    private var skip: SkipFade? = null
    /** The shares of the volume the two songs of a fade get. */
    private var activeFade = 1.0
    private var outgoingFade = 0.0
    private val clock = TimeSource.Monotonic.markNow()
    private var lastTickMs = 0L
    // Starts before the recent-command window; Long.MIN_VALUE would overflow the subtraction and keep the fast cadence.
    private var commandedAtMs = -COMMAND_CADENCE_MS
    /** Fades and loads need the fast cadence; a paused or idle player only has to notice commands, which wake it at once. */
    private fun tickDelayMs(): Long = if (requestedPlaying.value || pausePending || outgoing != null || pendingLoad.load() != null || active.status.value.playing ||
        clock.elapsedNow().inWholeMilliseconds - commandedAtMs < COMMAND_CADENCE_MS) TICK_MS else 250
    // A closed player just drops the answers.
    private val edges = SongLookup(scope, timeout = 5.seconds, retry = 10.seconds, onWorker = { commands.trySend { it() } }, soundEdges)
    // Finding the beat decodes the whole song, so it may take a while and a failure is not repeated soon.
    private val rhythms = SongLookup(scope, timeout = 3.minutes, retry = 1.minutes, onWorker = { commands.trySend { it() } }, rhythms)
    private val worker = scope.launch {
        try {
            while (isActive) {
                // A select never loses a command that arrives as the wait ends, unlike cancelling a receive.
                @OptIn(ExperimentalCoroutinesApi::class)
                var operation = select<(suspend () -> Unit)?> { commands.onReceive { it }; onTimeout(tickDelayMs()) { null } }
                while (operation != null) {
                    commandedAtMs = clock.elapsedNow().inWholeMilliseconds
                    try { operation() }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) {
                        logPlaybackFailure(error)
                        mutableStatus.update { it.copy(error = "Could not complete this playback operation") }
                    }
                    operation = commands.tryReceive().getOrNull()
                }
                try { tick() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) {
                    logPlaybackFailure(error)
                    mutableStatus.update { it.copy(error = "Could not continue playback") }
                }
            }
        } finally {
            active.close()
            standby?.close()
            outgoing?.close()
            commands.close()
        }
    }

    private fun command(operation: suspend () -> Unit) {
        check(!closing.value) { "The audio player is closed" }
        check(commands.trySend(operation).isSuccess) { "The audio player is closed" }
    }

    override fun setAudioLevelEnabled(enabled: Boolean) {
        if (closing.value) return
        if (!enabled) mutableAudioLevel.value = 0f
        command { audioLevelEnabled = enabled; engines().forEach { it.setAudioLevelEnabled(enabled) } }
    }

    override fun setAutomix(enabled: Boolean) = command {
        if (automix == enabled) return@command
        cancelFade()
        automix = enabled
        engines().forEach { it.setAutomix(enabled) }
        applyCrossfade()
    }

    override fun setCrossfadeDuration(milliseconds: Long) {
        require(milliseconds in 0..12_000) { "Crossfade must be between 0 and 12 seconds" }
        command {
            cancelFade()
            crossfadeMs = milliseconds
            applyCrossfade()
        }
    }

    override fun setCrossfadeOnSkip(enabled: Boolean) = command { crossfadeOnSkip = enabled }

    /** Gives the playing decoder the whole queue when it plays without crossfade, and only the current song when it crossfades. */
    private suspend fun applyCrossfade() {
        chained = null
        val index = currentIndex()
        if (index >= 0) {
            // A native queue may have moved on without the worker, so a single song becomes the selected one again.
            if (!nativeQueue()) selectedEntry = tracks[index].entryId
            active.updateQueue(decoderQueue(index))
        }
        applyRepeat()
    }

    /** The songs the playing decoder holds when the song at [index] plays. */
    private fun decoderQueue(index: Int) = when {
        !nativeQueue() -> listOfNotNull(tracks[index], nextTrack()?.takeIf { it.entryId == chained })
        endAfterCurrent -> tracks.subList(0, index + 1).toList()
        else -> tracks
    }

    private fun nativeQueue() = activeCrossfadeMs == 0L && gapless && !mixes

    override fun setGaplessPlayback(enabled: Boolean) = command {
        if (gapless != enabled) {
            gapless = enabled
            if (activeCrossfadeMs > 0) return@command
            cancelFade()
            applyCrossfade()
        }
    }

    override fun setReplayGain(replayGain: ReplayGain) {
        replayGain.validate()
        command { this.replayGain = replayGain; engines().forEach { it.setReplayGain(replayGain) } }
    }

    override fun setBitPerfectOutput(enabled: Boolean) {
        requestedBitPerfect = enabled
        command { applyBitPerfectOutput(enabled) }
    }

    private suspend fun applyBitPerfectOutput(enabled: Boolean) {
        bitPerfect = enabled
        if (enabled) {
            // Android reserves a bit-perfect mixer for the app, not for one decoder, so a waiting decoder must not claim it.
            cancelFade()
            standby?.close()
            standby = null
            prepared = null
            speed = 1.0
            pitch = 1.0
            tempo = 1.0
            engines().forEach { it.playAt(1.0); it.setSpeed(1.0); it.setPitch(1.0) }
        }
        engines().forEach { it.setBitPerfectOutput(enabled) }
        if (crossfadeMs > 0 || automix) applyCrossfade()
    }

    override fun setPlayPauseFade(enabled: Boolean) = command {
        if (playPauseFade == enabled) return@command
        if (pausePending) pauseDecoders()
        playPauseFade = enabled
        // Paused with the fade on, the next play starts silent; with it off, nothing lowers the volume.
        transportGain = if (enabled && !decodersPlaying) 0.0 else 1.0
        applyGains()
    }

    override fun setSkipSilence(enabled: Boolean) = command {
        // A decoder that rejects it keeps the previous state, so the standby player is never prepared with a failing setting.
        active.setSkipSilence(enabled)
        skipSilence = enabled
        engines().filter { it !== active }.forEach { it.setSkipSilence(enabled) }
    }

    override fun loadQueue(tracks: List<PlayableTrack>, startIndex: Int, positionMs: Long, play: Boolean) {
        require(startIndex in tracks.indices)
        requestedPlaying.value = play
        val pending = PendingLoad(tracks[startIndex], positionMs.coerceAtLeast(0))
        pendingLoad.store(pending)
        // Report the requested song immediately so observers never see the previous song selected again.
        mutableStatus.update { pendingStatus(it, pending).copy(playWhenReady = play) }
        command {
            // Another song replaces one that is fading out; one loaded paused starts silent, ready to fade in.
            pausePending = false
            // A song that starts while nothing is heard, such as after the queue ended, fades in like a resume.
            val audible = active.status.value.playing || outgoing?.status?.value?.playing == true
            if (playPauseFade && (!play || !audible)) transportGain = 0.0
            decodersPlaying = play
            val fades = play && audible && crossfadeOnSkip && (activeCrossfadeMs > 0 || mixes) &&
                (loadingEntry ?: active.status.value.entryId) != tracks[startIndex].entryId
            try {
                if (fades) fadeTo(tracks, startIndex, positionMs) else replace(tracks, startIndex, positionMs, play)
            } catch (failure: Exception) {
                // The decoder never adopts the entry, so stop reporting it as loading and let the failure surface.
                pendingLoad.clear(pending)
                loadingEntry = null
                // The song that was to fade out plays on as before.
                if (fades) { cancelFade(); applyRepeat() }
                throw failure
            }
        }
    }

    /** Loads the song at [startIndex] into the playing decoder, in place of the one it plays. */
    private suspend fun replace(tracks: List<PlayableTrack>, startIndex: Int, positionMs: Long, play: Boolean) {
        cancelFade()
        this.tracks = tracks.toList()
        selectedEntry = tracks[startIndex].entryId
        loadingEntry = selectedEntry
        prepared = null
        chained = null
        standby?.pause()
        tempo = 1.0
        active.playAt(1.0)
        applyRepeat()
        active.loadQueue(decoderQueue(startIndex), if (nativeQueue()) startIndex else 0, positionMs, play)
    }

    /** Loads the song at [startIndex] into the second decoder; the one that is heard plays on and fades out once the chosen one plays. */
    private suspend fun fadeTo(tracks: List<PlayableTrack>, startIndex: Int, positionMs: Long) {
        val level = keepLouder()
        // The skipped song must neither go on to the next one nor start over while it fades.
        if (chained != null) active.updateQueue(this.tracks.filter { it.entryId == active.status.value.entryId })
        chained = null
        active.setRepeat(RepeatMode.OFF)
        this.tracks = tracks.toList()
        val chosen = tracks[startIndex]
        prepare(chosen, positionMs, tempo = 1.0, MixSound.WHOLE)
        handOver(chosen, requireNotNull(standby))
        loadingEntry = chosen.entryId
        tempo = 1.0
        skip = SkipFade(level)
        fadeElapsedMs = 0.0
        fadeDurationMs = SkipFade.MAX_MS
        applyRepeat()
        applyGains()
        active.play()
    }

    /** Leaves one song to fade out, as only two play at once: the quieter one of a running fade or mix stops. Returns the other's level. */
    private fun keepLouder(): Double {
        joining()?.let { it.pause(); prepared = null }
        if (standby?.status?.value?.error != null) prepared = null
        val tail = outgoing
        val level = if (tail != null && mix == null) maxOf(activeFade, outgoingFade) else 1.0
        if (tail != null) {
            val quieter = if (mix == null && outgoingFade > activeFade) active.also { active = tail } else tail
            quieter.pause()
            quieter.setVolume(0.0)
            standby = quieter
            outgoing = null
        }
        mix = null
        return level
    }

    override fun updateQueue(tracks: List<PlayableTrack>) {
        // Looked up now, because a later load may replace it before the command runs.
        val removed = pendingLoad.load()?.takeIf { pending -> tracks.none { it.entryId == pending.track.entryId } }
        command {
            if (removed != null) pendingLoad.clear(removed)
            applyQueue(tracks)
        }
    }

    private suspend fun applyQueue(tracks: List<PlayableTrack>) {
        this.tracks = tracks.toList()
        // A skipped song may belong to the queue before this one, and still fades out.
        val fadesOn = skip != null && tracks.isNotEmpty()
        if (outgoing != null && !fadesOn && tracks.none { it.entryId == outgoing?.status?.value?.entryId }) cancelFade()
        // The incoming song is no longer next; one that is already heard keeps playing even when its source changes.
        mix?.let { if (outgoing == null && it.next.entryId != nextTrack()?.entryId) cancelFade() }
        // A removed song may never be reported, and waiting for it would stop crossfades until the next load. Clearing it first
        // keeps the song the decoder still plays, which also advances to the next song again when it ends.
        if (tracks.none { it.entryId == loadingEntry }) {
            loadingEntry = null
            selectedEntry = active.status.value.entryId ?: selectedEntry
        }
        val index = currentIndex()
        if (index >= 0) active.updateQueue(decoderQueue(index))
        else active.updateQueue(emptyList())
        // A finished download or a new server route changes the next song's source, so the standby player loads it again.
        if (prepared != nextTrack() && mix?.joined != true) { standby?.pause(); prepared = null; mix = null }
        applyRepeat()
    }

    override fun play() {
        requestedPlaying.value = true
        mutableStatus.update { it.copy(playWhenReady = true) }
        // A play during the fade-out turns it around; the tick fades in from the current volume once audio runs.
        command { pausePending = false; decodersPlaying = true; active.play(); outgoing?.play(); joining()?.play() }
    }

    override fun pause() = pause(fade = true)

    /** Pauses; without [fade], at once even with the play/pause fade on, as when headphones are unplugged. */
    fun pause(fade: Boolean) {
        requestedPlaying.value = false
        mutableAudioLevel.value = 0f
        mutableStatus.update { it.copy(playing = false, playWhenReady = false,
            fadingOut = it.fadingOut?.copy(playing = false, playWhenReady = false)) }
        command {
            val audible = active.status.value.playing || outgoing?.status?.value?.playing == true
            // A song that would end during the fade pauses at once, so a gapless queue never starts the next one meanwhile.
            val current = active.status.value
            val endsDuringFade = current.durationMs > 0 && (current.durationMs - current.positionMs) / speed < PLAY_PAUSE_FADE_MS + 100
            if (fade && playPauseFade && audible && transportGain > 0 && !endsDuringFade) {
                pausePending = true
                pausingEntry = active.status.value.entryId
            } else pauseDecoders()
        }
    }

    private fun pauseDecoders() {
        pausePending = false
        decodersPlaying = false
        active.pause()
        outgoing?.pause()
        joining()?.pause()
        if (playPauseFade) { transportGain = 0.0; applyGains() }
    }

    override fun seek(positionMs: Long) = command {
        // Seeking while a pause fades out finishes the pause first, so the new position is not heard faintly.
        if (pausePending) pauseDecoders()
        cancelFade()
        standby?.pause()
        prepared = null
        active.seek(positionMs)
    }

    override fun resume(entryId: String, positionMs: Long) = command {
        if ((loadingEntry ?: active.status.value.entryId) != entryId) return@command
        if (pausePending) pauseDecoders()
        // During a crossfade the song fading in is the active one, so it moves on while the previous song still fades out.
        // The previous song keeps fading out, but its beats no longer meet those of this one.
        if (outgoing == null) cancelFade() else mix?.release()
        active.seek(positionMs)
    }

    override fun setVolume(volume: Double) {
        require(volume.isFinite()) { "Volume must be finite" }
        command { masterVolume = volume.coerceIn(0.0, 1.0); applyGains() }
    }

    override fun setSpeed(speed: Double) {
        require(speed in 0.5..2.0) { "Playback speed must be between 0.5 and 2" }
        // A headset or watch reaches the engine without the app's settings, so bit-perfect output keeps the neutral speed here.
        if (requestedBitPerfect) return
        val apply = requestedSpeed.ask(speed)
        mutableStatus.update { it.copy(speed = speed) }
        command { apply(); if (!bitPerfect) changeSpeed { this.speed = speed; engines().forEach { it.setSpeed(speed) } } }
    }

    override fun setPitch(pitch: Double) {
        require(pitch in 0.5..2.0) { "Playback pitch must be between 0.5 and 2" }
        if (requestedBitPerfect) return
        val apply = requestedPitch.ask(pitch)
        mutableStatus.update { it.copy(pitch = pitch) }
        command { apply(); if (!bitPerfect) changeSpeed { this.pitch = pitch; engines().forEach { it.setPitch(pitch) } } }
    }

    /** Speed and pitch arrive one after the other, and Automix only works while they match. */
    private suspend fun changeSpeed(change: () -> Unit) {
        val mixed = mixes
        if (mix != null) cancelFade()
        change()
        if (mixes != mixed) applyCrossfade()
    }

    override suspend fun setAudioEffects(effects: AudioEffects) {
        effects.validate()
        // Without a parent, so a rejected filter fails only this call; a stopped worker drops the command, so it fails the wait.
        val completed = CompletableDeferred<Unit>()
        val stopped = worker.invokeOnCompletion { completed.completeExceptionally(IllegalStateException("The audio player is closed")) }
        try {
            command {
                try {
                    engines().forEach { it.setAudioEffects(effects) }
                    this.effects = effects
                    completed.complete(Unit)
                } catch (failure: Exception) { completed.completeExceptionally(failure) }
            }
            completed.await()
        } finally { stopped.dispose() }
    }

    override fun setRepeat(mode: RepeatMode, playCount: Int?) {
        require(playCount == null || mode == RepeatMode.ONE && playCount > 0) { "A repeat count requires song repeat and at least one play" }
        val apply = requestedRepeat.ask(mode to playCount)
        mutableStatus.update { it.copy(repeatMode = mode, repeatPlays = playCount) }
        command {
            apply()
            if (mode == RepeatMode.ONE) cancelFade()
            repeatMode = mode
            repeatPlays = playCount
            applyRepeat()
        }
    }

    private suspend fun applyRepeat() {
        val nativeMode = when {
            endAfterCurrent -> RepeatMode.OFF
            !nativeQueue() && repeatMode == RepeatMode.ALL -> if (tracks.size > 1) RepeatMode.OFF else RepeatMode.ONE
            else -> repeatMode
        }
        val nativePlays = repeatPlays.takeIf { !endAfterCurrent }
        active.setRepeat(nativeMode, nativePlays)
        // A timeout is a CancellationException, which would stop the worker; a slow decoder only delays the repeat state.
        withTimeoutOrNull(5_000) { active.status.first { it.repeatMode == nativeMode && it.repeatPlays == nativePlays } }
    }

    override fun setEndAfterCurrent(enabled: Boolean) = command {
        if (endAfterCurrent == enabled) return@command
        endAfterCurrent = enabled
        // A crossfade into the next song may already run; the song fading in is then the one to end after.
        if (enabled && outgoing == null) cancelFade()
        if (enabled) chained = null
        val index = currentIndex()
        if (index >= 0) active.updateQueue(decoderQueue(index))
        if (enabled) { standby?.pause(); prepared = null }
        applyRepeat()
    }

    private fun currentIndex(): Int = tracks.indexOfFirst { it.entryId == (loadingEntry ?: active.status.value.entryId ?: selectedEntry) }

    private fun loadNext(next: PlayableTrack) {
        val previous = selectedEntry
        selectedEntry = next.entryId
        loadingEntry = next.entryId
        // The decoder keeps the old song when it cannot load, so a later tick can try again.
        try { active.load(next) } catch (failure: Exception) { selectedEntry = previous; loadingEntry = null; throw failure }
    }

    private fun nextTrack(): PlayableTrack? {
        if (repeatMode == RepeatMode.ONE || endAfterCurrent) return null
        val index = currentIndex()
        if (index < 0) return null
        return tracks.getOrNull(index + 1) ?: tracks.firstOrNull().takeIf { repeatMode == RepeatMode.ALL && tracks.size > 1 }
    }

    private fun engines() = listOfNotNull(active, standby, outgoing).distinct()

    /** The incoming song's decoder while it already plays along but the outgoing song is still the current one. */
    private fun joining() = standby.takeIf { mix?.joined == true && outgoing == null }

    private fun PlaybackEngine.playAt(factor: Double) {
        if (tempos.put(this, factor) != factor) setTempo(factor)
    }

    private suspend fun tick() {
        val now = clock.elapsedNow().inWholeMilliseconds
        val elapsed = (now - lastTickMs).coerceAtLeast(0)
        lastTickMs = now
        if (playPauseFade) {
            // A late tick must not skip most of the fade.
            val step = elapsed.coerceAtMost(50).toDouble() / PLAY_PAUSE_FADE_MS
            if (pausePending) {
                transportGain = (transportGain - step).coerceAtLeast(0.0)
                if (transportGain == 0.0 || active.status.value.entryId != pausingEntry) pauseDecoders() else applyGains()
            } else if (requestedPlaying.value && transportGain < 1.0 &&
                (active.status.value.playing || outgoing?.status?.value?.playing == true)) {
                // Only while audio runs: a stream that is still opening would otherwise start at full volume.
                transportGain = (transportGain + step).coerceAtMost(1.0)
                applyGains()
            }
        }
        val current = active.status.value
        if (current.entryId == loadingEntry) loadingEntry = null
        // Ending after the current song, the decoder repeats nothing, so its repeat says nothing about the listener's.
        if (!endAfterCurrent) {
            if (repeatPlays != null && current.repeatPlays == null && current.repeatMode == RepeatMode.OFF && current.durationMs > 0) {
                repeatPlays = null
                repeatMode = RepeatMode.OFF
            } else if (repeatPlays != null) repeatPlays = current.repeatPlays
        }
        val playing = tracks.getOrNull(currentIndex())
        // Until the decoder reports the song it loads, an error is that of the song before.
        val failed = current.error != null && loadingEntry == null
        if ((activeCrossfadeMs > 0 || mixes) && !failed) {
            val running = mix
            if (running?.joined == true) continueMix(running, elapsed)
            else if (outgoing != null) {
                advanceFade(current, elapsed)
                applyGains()
                // During a pause's fade-out, ending the crossfade would raise the incoming song to the full volume; it ends after the pause.
                if (!pausePending && (fadeElapsedMs >= fadeDurationMs || outgoing?.status?.value?.ended == true)) cancelFade()
            } else if (loadingEntry == null) approachNext(playing, current)
        } else if (outgoing != null || joining() != null) {
            // The current song cannot go on, and the queue decides whether another source or the next song follows. The other song of
            // the fade would play on under it until then.
            cancelFade()
        }
        if (mix?.joined != true && active.status.value.playing) glide(active, elapsed)
        if (!gapless && activeCrossfadeMs == 0L && current.ended && current.entryId == selectedEntry && requestedPlaying.value) {
            nextTrack()?.let(::loadNext)
        }
        pendingLoad.load()?.takeIf { it.track.entryId == active.status.value.entryId }?.let(pendingLoad::clear)
        // A song that fades out here played to its end, for the listening history and for songs that resume; a skipped one did not.
        val tail = outgoing?.status?.value?.takeIf { !it.ended && skip == null }
        val rhythm = if (mixes && pendingLoad.load() == null) tracks.getOrNull(currentIndex())?.let(rhythms::known) else null
        fun PlaybackEngine.beat(fade: Double) = if (status.value.playing) audioLevel.value * fade else 0.0
        mutableAudioLevel.value = if (audioLevelEnabled && requestedPlaying.value)
            maxOf(active.beat(activeFade), outgoing?.beat(outgoingFade) ?: 0.0).toFloat() else 0f
        // Runs again when a request changed the status meanwhile.
        mutableStatus.update {
            val playback = reported(active.status.value)
            val repeat = requestedRepeat.value ?: (repeatMode to repeatPlays)
            playback.copy(volume = masterVolume, speed = requestedSpeed.value ?: speed, pitch = requestedPitch.value ?: pitch, audioEffects = effects,
                playWhenReady = requestedPlaying.value, playing = playback.playing && requestedPlaying.value,
                repeatMode = repeat.first, repeatPlays = repeat.second, fadingOut = tail, crossfadeDurationMs = activeCrossfadeMs,
                bpm = rhythm?.bpm, key = rhythm?.key)
        }
    }

    private fun advanceFade(current: PlaybackStatus, elapsedMs: Long) {
        if (!requestedPlaying.value) return
        val heard = current.playing && loadingEntry == null
        val skip = skip
        if (skip?.started ?: heard) fadeElapsedMs += elapsedMs
        else if (skip?.start(heard, elapsedMs) == true)
            fadeDurationMs = skip.durationMs(activeCrossfadeMs, outgoing?.status?.value, current.takeIf { heard }, speed)
    }

    /** Prepares the next song and starts its mix or crossfade when the current one gets there. */
    private suspend fun approachNext(playing: PlayableTrack?, current: PlaybackStatus) {
        // The old song's ended state would otherwise advance past the requested song.
        val next = nextTrack()
        lookUp(playing, next)
        if (current.entryId == chained) { chained = null; selectedEntry = current.entryId }
        mix = if (mixes) nextMix(playing, next, current) else null
        // A transition that no longer happens may already have begun to filter the song.
        if (mix == null) active.setMix(MixSound.WHOLE)
        if (mixes && activeCrossfadeMs == 0L) chain(next.takeIf { mix == null && gapless && !current.ended })
        if (next == null || chained != null) return
        if (playing != null && current.durationMs > 0) approach(playing, next, current)
        if (current.ended && requestedPlaying.value) goOn(next)
    }

    /** Forgets what was found out about other songs, and asks for the rhythm of [playing] even when nothing follows, as it is shown. */
    private fun lookUp(playing: PlayableTrack?, next: PlayableTrack?) {
        edges.keepOnly(playing, next)
        rhythms.keepOnly(playing, next)
        if (mixes && playing != null && requestedPlaying.value) rhythms[playing]
    }

    /** Plays [next] after a song that ended before its mix or crossfade could start, such as while the next one was still loading. */
    private fun goOn(next: PlayableTrack) {
        val overlapping = outgoing != null || mix?.joined == true
        if (overlapping || !gapless && activeCrossfadeMs == 0L) return
        mix = null
        loadNext(next)
        prepared = null
    }

    private suspend fun approach(playing: PlayableTrack, next: PlayableTrack, current: PlaybackStatus) {
        val mix = mix
        if (mix != null) {
            // What the decoder prepares before it starts already has to sound as it should.
            val waiting = prepare(next, mix.plan.incomingFromMs.toLong(), mix.plan.outgoingTempo * mix.plan.stretch,
                mix.plan.levels(mix.plan.startMs, openedAtMs = null).incoming) ?: return
            if (!mix.cued) { mix.cued = true; waiting.cue() }
            join(mix, waiting)
        } else if (activeCrossfadeMs > 0) {
            val ending = edges[playing]?.takeIf { it.startMs < current.durationMs }
            val opening = edges[next]
            prepare(next, opening?.startMs ?: 0, tempo = 1.0, MixSound.WHOLE)?.let { crossfade(next, it, current, ending, opening) }
        }
    }

    /**
     * Loads [next] into the second decoder, paused at [startMs] and silent, and returns that decoder once it is ready to play. A mix
     * changes its [sound] itself, while a crossfade only changes the volume.
     */
    private suspend fun prepare(next: PlayableTrack, startMs: Long, tempo: Double, sound: MixSound): PlaybackEngine? {
        if (prepared == next && preparedStartMs == startMs) {
            standby?.playAt(tempo)
            standby?.setMix(sound)
            return standby?.takeIf { decoder -> decoder.status.value.let { it.entryId == next.entryId && it.durationMs > 0 && it.error == null } }
        }
        val waiting = standby ?: factory().also { standby = it }
        waiting.setAudioLevelEnabled(audioLevelEnabled)
        waiting.setAutomix(automix)
        waiting.setVolume(0.0)
        waiting.setFade(0.0)
        waiting.setMix(sound)
        waiting.setSpeed(speed)
        waiting.setPitch(pitch)
        waiting.playAt(tempo)
        waiting.setAudioEffects(effects)
        waiting.setReplayGain(replayGain)
        waiting.setBitPerfectOutput(bitPerfect)
        waiting.setSkipSilence(skipSilence)
        waiting.setRepeat(RepeatMode.OFF)
        waiting.load(next, startMs, play = false)
        prepared = next
        preparedStartMs = startMs
        return null
    }

    /** Lets [next] fade in once the current song has only the fade left, and [waiting] take over as the current song. */
    private fun crossfade(next: PlayableTrack, waiting: PlaybackEngine, current: PlaybackStatus, ending: SoundEdges?, opening: SoundEdges?) {
        // The fade ends where the song falls silent, so its trailing silence is never heard.
        val endMs = ending?.endMs?.coerceAtMost(current.durationMs) ?: current.durationMs
        val remaining = (endMs - current.positionMs).coerceAtLeast(0) / speed
        // The incoming song only has its sound after the start it was prepared at, so a long silence leaves a shorter fade.
        val duration = waiting.status.value.durationMs
        val incomingMs = ((opening?.endMs?.coerceAtMost(duration) ?: duration) - preparedStartMs).coerceAtLeast(0)
        // Likewise the outgoing song only has its sound between its analyzed edges.
        val outgoingMs = ending?.let { endMs - it.startMs } ?: current.durationMs
        val fadeLimit = minOf(activeCrossfadeMs.toDouble(), outgoingMs / speed / 2, incomingMs / speed / 2)
        val due = remaining <= fadeLimit && (current.playing || current.ended)
        if (!due || !requestedPlaying.value) return
        handOver(next, waiting)
        fadeElapsedMs = 0.0
        fadeDurationMs = remaining.coerceAtLeast(25.0)
        active.play()
        applyGains()
    }

    private fun handOver(next: PlayableTrack, incoming: PlaybackEngine) {
        outgoing = active
        active = incoming
        standby = null
        selectedEntry = next.entryId
        prepared = null
    }

    /** Lets the decoder go on to [next] by itself, or stop after the current song. */
    private fun chain(next: PlayableTrack?) {
        if (chained == next?.entryId) return
        chained = next?.entryId
        prepared = null
        val index = currentIndex()
        if (index >= 0) active.updateQueue(decoderQueue(index))
    }

    /** The mix from [playing] into [next], or null when the two do not go together. A plan stays until its start has passed. */
    private fun nextMix(playing: PlayableTrack?, next: PlayableTrack?, current: PlaybackStatus): BeatMix? {
        if (playing == null || next == null || current.durationMs <= 0) return null
        mix?.takeIf { it.playing == playing.entryId && it.next == next && current.positionMs <= it.plan.startMs + LATE_START_MS }?.let { return it }
        if (!requestedPlaying.value) return null
        return plan(playing, next, fromMs = current.positionMs + PREPARE_MS)?.let { BeatMix(it, playing.entryId, next) }
    }

    private fun plan(playing: PlayableTrack, next: PlayableTrack, fromMs: Double): MixPlan? {
        val ending = edges[playing]
        val opening = edges[next]
        if (!edges.answered(playing) || !edges.answered(next)) return null
        val outgoing = rhythms[playing] ?: return null
        val incoming = rhythms[next] ?: return null
        // An album that runs on without a break is meant to be heard that way.
        if (next.continuesAlbum && outgoing.beats?.endsLoud == true && incoming.beats?.opensLoud == true) return null
        return planMix(outgoing, incoming, fromMs, soundEndMs = ending?.endMs?.toDouble() ?: Double.MAX_VALUE, soundStartMs = opening?.startMs?.toDouble() ?: 0.0)
    }

    /** Starts the incoming song silently at the moment that puts its beats on those of the outgoing one. */
    private suspend fun join(mix: BeatMix, waiting: PlaybackEngine) {
        if (!requestedPlaying.value || pausePending) return
        // The exact position takes some work to read, so the reported one does until the start is near.
        if (active.status.value.positionMs < min(mix.plan.startMs, mix.plan.changesFromMs) - LOOK_CLOSER_MS) return
        val position = active.position()?.now() ?: return
        active.setMix(mix.before(active, position, speed))
        val lead = startLeadMs ?: waiting.startLatencyMs.toDouble().also { startLeadMs = it }
        val waitMs = (mix.plan.startMs - position) / (speed * tempo) - lead
        if (waitMs > TICK_MS) return
        // A song started late, as after a seek, begins further in.
        if (waitMs < -LATE_START_MS / 4) waiting.seek(mix.plan.incomingAt(position + lead).roundToLong().coerceAtLeast(0))
        else delay(waitMs.coerceAtLeast(0.0).toLong())
        startLeadLearned = false
        mix.join(waiting, speed, clock.elapsedNow().inWholeMicroseconds / 1_000.0)
        applyGains()
        waiting.play()
    }

    private suspend fun continueMix(mix: BeatMix, elapsedMs: Long) {
        val leader = outgoing ?: active
        val follower = if (outgoing != null) active else requireNotNull(standby)
        if (follower.status.value.error != null) return cancelFade()
        if (requestedPlaying.value) keepTogether(mix, leader, follower, elapsedMs)
        val led = leader.status.value
        // The current song broke since this tick began. The next tick stops the mix and leaves the error to the queue.
        if (outgoing == null && led.error != null) return
        val finished = led.ended || led.error != null || mix.positionMs >= mix.plan.silentMs
        val over = finished && !pausePending
        if (outgoing == null && (over || mix.positionMs >= mix.plan.handOverMs)) handOver(mix.next, follower)
        applyGains()
        if (over) cancelFade()
    }

    private suspend fun keepTogether(mix: BeatMix, leader: PlaybackEngine, follower: PlaybackEngine, elapsedMs: Long) {
        glide(leader, elapsedMs)
        val together = tempos.getValue(leader) * mix.plan.stretch
        follower.playAt(together * (mix.follow(leader, follower, speed * together, clock.elapsedNow().inWholeMicroseconds / 1_000.0) ?: 1.0))
        // One slow start says little about the next, so this only follows halfway.
        if (!startLeadLearned) mix.startErrorMs?.let { startLeadLearned = true; startLeadMs = ((startLeadMs ?: 0.0) - it / 2).coerceIn(0.0, 150.0) }
    }

    /** Moves the [leader]'s tempo towards the one the mix needs, or back to its own, too slowly to notice. */
    private fun glide(leader: PlaybackEngine, elapsedMs: Long) {
        val target = mix?.let { mix ->
            val glideMs = abs(mix.plan.outgoingTempo - 1) / TEMPO_PER_MS * speed
            mix.plan.outgoingTempo.takeIf { mix.joined || leader.status.value.positionMs >= mix.plan.joinMs - glideMs }
        } ?: 1.0
        val step = TEMPO_PER_MS * elapsedMs.coerceAtMost(100)
        tempo += (target - tempo).coerceIn(-step, step)
        if (abs(target - tempo) < 1e-6) tempo = target
        // Each change interrupts the decoder a little, so they come in small steps instead of continuously.
        leader.playAt(if (tempo == target) target else (tempo * 1_000).roundToLong() / 1_000.0)
    }

    /** The [playback] of the decoder, or the song it was asked to load until it reports that. */
    private fun reported(playback: PlaybackStatus) = pendingLoad.load()?.takeIf { it.track.entryId != playback.entryId }?.let { pendingStatus(playback, it) } ?: playback

    private fun applyGains() {
        val volume = masterVolume * transportGain
        val joining = joining()
        val running = mix?.takeIf { it.joined }
        // The fade comes first, so a decoder that was silent never plays a moment at the full volume.
        if (running != null) {
            val levels = running.levels
            val leader = outgoing ?: active
            val follower = joining ?: active
            leader.setMix(levels.outgoing)
            follower.setMix(levels.incoming)
            follower.setFade(if (running.heard) 1.0 else 0.0)
            // The decoders measure what they put out, which these levels already changed.
            activeFade = 1.0
            outgoingFade = 1.0
        } else if (outgoing != null) {
            val progress = (fadeElapsedMs / fadeDurationMs.coerceAtLeast(1.0)).coerceIn(0.0, 1.0)
            activeFade = sin(progress * PI / 2)
            outgoingFade = (skip?.level ?: 1.0) * cos(progress * PI / 2)
            active.setFade(activeFade)
            outgoing?.setFade(outgoingFade)
        }
        listOfNotNull(active, outgoing, joining).forEach { it.setVolume(volume) }
    }

    private fun cancelFade() {
        joining()?.pause()
        // The song that came in keeps the tempo of the mix and glides back to its own.
        if (outgoing != null) mix?.let { tempo *= it.plan.stretch }
        mix = null
        outgoing?.let { old -> old.pause(); old.setVolume(0.0); standby?.close(); standby = old }
        outgoing = null
        skip = null
        tempos.keys.retainAll(engines().toSet())
        prepared = null
        fadeElapsedMs = 0.0
        activeFade = 1.0
        active.setVolume(masterVolume * transportGain)
        active.setFade(1.0)
        active.setMix(MixSound.WHOLE)
    }

    override fun close() {
        if (closing.compareAndSet(false, true)) {
            requestedPlaying.value = false
            worker.cancel()
            active.close()
            standby?.close()
            outgoing?.close()
            scope.cancel()
        }
    }
}

private data class PendingLoad(val track: PlayableTrack, val positionMs: Long)

private fun pendingStatus(current: PlaybackStatus, pending: PendingLoad) = current.copy(trackId = pending.track.id,
    entryId = pending.track.entryId, sourceId = pending.track.sourceId, positionMs = pending.positionMs, durationMs = 0,
    playing = false, ended = false, error = null, playbackId = null, fadingOut = null, audioInfo = null, streamTitle = null, bpm = null, key = null)

/** Removes [value], but leaves a newer one that another thread set meanwhile. */
@OptIn(ExperimentalAtomicApi::class)
private fun <T : Any> AtomicReference<T?>.clear(value: T): Boolean = compareAndSet(value, null)

/**
 * What a caller asked for and the worker has not applied yet. The status reports it at once, as the old value would look like a
 * change by the player, which the queue and the settings would take over.
 */
@OptIn(ExperimentalAtomicApi::class)
private class Requested<T : Any> {
    private class Request<T>(val value: T)
    private val request = AtomicReference<Request<T>?>(null)
    val value: T? get() = request.load()?.value
    /** Notes [value]; the worker calls the result when it applies it, which keeps a later request. */
    fun ask(value: T): () -> Unit = Request(value).let { asked -> request.store(asked); { request.clear(asked) } }
}

/** Whether speed and pitch change together, as on a turntable. A pitch in semitones never matches a speed exactly. */
internal fun speedKeepsBeat(speed: Double, pitch: Double) = abs(speed - pitch) < 0.001

/** How long after a command the worker keeps the fast cadence. */
private const val COMMAND_CADENCE_MS = 500L
private const val TICK_MS = 25L
/** Longer than a decoder takes to report how far it moved on. */
private const val LOOK_CLOSER_MS = 2_000.0
/** How long the second decoder gets to open a song before its mix starts. */
private const val PREPARE_MS = 1_500.0
/** How far past its start a mix can still begin, which only a busy device or a small seek causes. */
private const val LATE_START_MS = 200.0
/** Tempo and pitch change by 0.3 % a second at most, which is a twentieth of a semitone. */
private const val TEMPO_PER_MS = 0.000_003
