package me.d3sox.nevumi.playback

import me.d3sox.nevumi.library.TrackSource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** How many of the [total] songs have a waveform, and how many of those were [analyzed]. [analyzing] tells which of the two is [running]. */
data class WaveformPreparation(val total: Int = 0, val prepared: Int = 0, val failed: Int = 0, val analyzed: Int = 0,
    val running: Boolean = false, val analyzing: Boolean = false, val currentSourceId: String? = null) {
    /** Songs without a waveform cannot be analyzed either. */
    val analyzable get() = total - failed
}

/** Bounded low-priority decoders share their persistent cache with Now Playing. */
class PreparedAudioWaveforms(private val reader: AudioWaveforms, private val idleDelayMs: Long = 1_000,
    private val parallelism: Int = waveformPreparationParallelism(),
    /** Listened to once the waveforms are prepared, for song radios. */
    private val sounds: SongSounds? = null) : AudioWaveforms, AutoCloseable {
    private data class Work(val sources: List<Pair<TrackSource, Long>>, val allowed: Boolean, val rhythms: Boolean = false)
    private val work = MutableStateFlow(Work(emptyList(), false))
    private val foreground = MutableStateFlow(0)
    private class ManualRequest
    private val requested = MutableStateFlow<ManualRequest?>(null)
    private val paused = MutableStateFlow(false)
    private val progress = MutableStateFlow(WaveformPreparation())
    val preparation: StateFlow<WaveformPreparation> = progress.asStateFlow()
    init { require(parallelism in 1..8) { "Choose between one and eight waveform workers" } }
    private val thread = WaveformPreparationThread(parallelism)
    // Coordination must remain runnable while a native decoder occupies its dedicated thread.
    private val coordinator = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + coordinator + WaveformPreparationContext(thread.dispatcher))
    private val completed = mutableSetOf<TrackSource>()
    private val failed = mutableSetOf<TrackSource>()
    /** Kept apart from [completed], so that analyzing songs for a new feature does not make their waveforms look lost. */
    private val analyzed = mutableSetOf<TrackSource>()
    /** Those of [analyzed] whose analysis failed, which a manual request tries again. */
    private val unanalyzable = mutableSetOf<TrackSource>()
    // Sources already looked up on disk, so later passes do not probe them again.
    private val checked = mutableSetOf<TrackSource>()
    private val decoding = MutableStateFlow<Map<TrackSource, CompletableDeferred<List<Float>>>>(emptyMap())
    private var lastManualRequest: ManualRequest? = null
    /** Whether [analyzed] counts only songs whose rhythm is known. */
    private var withRhythms = false
    /** What stops and restarts the workers. Everything else, such as a changed song list, reaches them while they run. */
    private data class Control(val running: Boolean, val foreground: Int, val manual: ManualRequest?, val rhythms: Boolean)
    private val worker = scope.launch {
        // Moving the queue's songs to the front only reorders the work, which the running workers pick up as well.
        val members = work.distinctUntilChanged { old, new -> old.sources.size == new.sources.size && old.sources.toSet() == new.sources.toSet() }
        combine(work, foreground, requested, paused) { pending, requests, manual, stopped ->
            Control(requests == 0 && !stopped && (pending.allowed || manual != null), requests, manual, pending.rhythms)
        }.distinctUntilChanged().collectLatest { control ->
            val manual = control.manual
            if (manual != null && manual !== lastManualRequest) {
                failed.clear(); analyzed -= unanalyzable; unanalyzable.clear()
                lastManualRequest = manual
            }
            if (withRhythms != control.rhythms) {
                withRhythms = control.rhythms
                failed.clear(); analyzed.clear(); unanalyzable.clear(); checked.clear()
            }
            val pass = Pass(control.rhythms)
            // Each finished download adds a song, so a new list must not cancel a decoder: a long song would start over every time.
            members.collect { pending ->
                pass.refresh()
                pass.publish(false)
                if (!control.running) return@collect
                if (manual == null) delay(idleDelayMs)
                try { pass.run() } finally { pass.publish(false) }
                // A request made right after the start may meet the still empty list, and has to wait for the songs that follow.
                if (pending.sources.isNotEmpty() || work.value.sources.isEmpty()) requested.compareAndSet(manual, null)
            }
        }
    }

    /** Learns from the disk what was prepared before. */
    private suspend fun check(source: TrackSource) {
        if (reader.cached(source)?.isNotEmpty() == true) {
            completed += source; failed -= source
            if ((!withRhythms || reader.rhythm(source) != null) && sounds?.prepared(source) != false) analyzed += source
        }
        checked += source
    }

    /** Works through the current songs in two steps: their waveforms, then the analysis of the songs that have one. */
    private inner class Pass(private val rhythms: Boolean) {
        private var list = Work(emptyList(), false)
        private var members = emptySet<TrackSource>()
        private var preparedCount = 0
        private var failedCount = 0
        private var analyzedCount = 0

        fun publish(running: Boolean, analyzing: Boolean = false) {
            progress.value = WaveformPreparation(members.size, preparedCount, failedCount, analyzedCount, running, analyzing,
                decoding.value.keys.firstOrNull()?.id)
        }

        /** Reads the current list. The disk is checked once per song, and workers then update the counts in constant time. */
        suspend fun refresh() {
            while (list !== work.value) {
                val current = work.value
                for ((source, _) in current.sources) if (source !in checked) check(source)
                if (current !== work.value) continue
                list = current
                members = current.sources.mapTo(HashSet()) { it.first }
                preparedCount = members.count { it in completed }
                failedCount = members.count { it in failed }
                analyzedCount = members.count { it in analyzed }
            }
        }

        private fun missing(source: TrackSource, analyzing: Boolean) = if (analyzing) source in completed && source !in analyzed
            else source !in completed && source !in failed

        private fun anyMissing(analyzing: Boolean) = list.sources.any { missing(it.first, analyzing) }

        suspend fun run() {
            // Songs that arrive during the analysis get their waveforms before it goes on.
            do { step(analyzing = false); step(analyzing = true) } while (anyMissing(false) || anyMissing(true))
        }

        private suspend fun step(analyzing: Boolean) {
            val songs = Songs(analyzing)
            coroutineScope { repeat(parallelism) { launch { work(songs, analyzing) } } }
        }

        /** Hands the songs of one step to its workers. It runs on the single coordinator thread, so they share the cursor safely. */
        private inner class Songs(private val analyzing: Boolean) {
            private var ordered: Work? = null
            private var remaining = emptyList<Pair<TrackSource, Long>>()
            private var next = 0

            suspend fun take(): Pair<TrackSource, Long>? {
                refresh()
                if (list !== ordered) {
                    ordered = list
                    remaining = if (analyzing && anyMissing(false)) emptyList() else list.sources.filter { missing(it.first, analyzing) }
                    next = 0
                }
                while (true) {
                    val candidate = remaining.getOrNull(next++) ?: return null
                    if (missing(candidate.first, analyzing) && candidate.first !in decoding.value) return candidate
                }
            }
        }

        private suspend fun work(songs: Songs, analyzing: Boolean) {
            while (true) {
                // Playback goes first; it also cancels this pass.
                foreground.first { it == 0 }
                // Coordination runs on one dispatcher; blocking decodes run in the pool.
                val song = songs.take()
                if (song != null) {
                    process(song.first, song.second, analyzing)
                    yield()
                } else if (decoding.value.isEmpty()) break
                else {
                    // While another worker is busy with a long song, this one takes the songs that arrive meanwhile.
                    val seen = list
                    combine(work, decoding) { current, busy -> current !== seen || busy.isEmpty() }.first { it }
                }
            }
        }

        private suspend fun process(source: TrackSource, durationMs: Long, analyzing: Boolean) {
            val request = CompletableDeferred<List<Float>>()
            decoding.value = decoding.value + (source to request)
            publish(true, analyzing)
            try {
                if (analyzing) analyze(source, durationMs) else request.complete(prepare(source, durationMs))
            } finally {
                request.complete(emptyList())
                decoding.value = decoding.value - source
            }
            publish(true, analyzing)
        }

        private suspend fun prepare(source: TrackSource, durationMs: Long): List<Float> {
            val points = try { reader.load(source, durationMs) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { emptyList() }
            // A song can leave the list while it is decoded.
            if (points.isNotEmpty()) { if (completed.add(source) && source in members) preparedCount++ }
            else if (failed.add(source) && source in members) failedCount++
            return points
        }

        /** Counts songs whose sound cannot be analyzed as well, since trying again right away would not help. */
        private suspend fun analyze(source: TrackSource, durationMs: Long) {
            try {
                if (rhythms && reader.rhythm(source, durationMs) == null) unanalyzable += source
                sounds?.prepare(source, durationMs)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { unanalyzable += source }
            if (analyzed.add(source) && source in members) analyzedCount++
        }
    }
    /** Prepares [sources] in their order, and finds their [rhythms] afterwards when Automix needs them. */
    fun prepare(sources: List<Pair<TrackSource, Long>>, allowed: Boolean, rhythms: Boolean = false) {
        work.value = Work(sources.distinctBy { it.first }, allowed, rhythms)
    }
    fun prepareAll() { paused.value = false; requested.value = ManualRequest() }
    fun pause() { paused.value = true; requested.value = null }
    override suspend fun cached(source: TrackSource) = reader.cached(source)
    override suspend fun soundEdges(source: TrackSource) = reader.soundEdges(source)
    override suspend fun rhythm(source: TrackSource, durationMs: Long?) = reader.rhythm(source, durationMs)
    override suspend fun load(source: TrackSource, durationMs: Long): List<Float> {
        reader.cached(source)?.let { return it }
        decoding.value[source]?.let { request ->
            request.await().takeIf { it.isNotEmpty() }?.let { return it }
        }
        var registered = false
        return try {
            withContext(coordinator) {
                foreground.update { it + 1 }
                registered = true
                // Let collectLatest cancel every native decoder before giving playback priority.
                decoding.first { it.isEmpty() }
            }
            reader.load(source, durationMs).also { points ->
                if (points.isNotEmpty()) withContext(coordinator) { completed += source; failed -= source }
            }
        } finally {
            if (registered) withContext(NonCancellable + coordinator) { foreground.update { it - 1 } }
        }
    }
    override fun close() { worker.cancel(); scope.cancel(); thread.close() }
}
