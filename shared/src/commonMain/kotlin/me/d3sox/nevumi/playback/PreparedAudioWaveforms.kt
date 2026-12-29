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
    private data class Decoding(val source: TrackSource, val result: CompletableDeferred<List<Float>>)
    private val decoding = MutableStateFlow<Map<TrackSource, Decoding>>(emptyMap())
    private var lastManualRequest: ManualRequest? = null
    /** Whether [analyzed] counts only songs whose rhythm is known. */
    private var withRhythms = false
    private val worker = scope.launch {
        // Moving the queue's songs to the front only reorders the work, which the running workers pick up without a restart.
        val members = work.distinctUntilChanged { old, new -> old.allowed == new.allowed && old.rhythms == new.rhythms &&
            old.sources.size == new.sources.size && old.sources.toSet() == new.sources.toSet() }
        combine(members, foreground, requested, paused) { pending, requests, manual, stopped ->
            Triple(pending, requests == 0 && !stopped && (pending.allowed || manual != null), manual)
        }.collectLatest { (pending, allowed, manual) ->
            if (manual != null && manual !== lastManualRequest) {
                failed.clear(); analyzed -= unanalyzable; unanalyzable.clear()
                lastManualRequest = manual
            }
            if (withRhythms != pending.rhythms) {
                withRhythms = pending.rhythms
                failed.clear(); analyzed.clear(); unanalyzable.clear(); checked.clear()
            }
            // Check disk once per pass, then update counts in constant time as workers finish.
            for ((source, _) in pending.sources) {
                if (source in checked) continue
                if (reader.cached(source)?.isNotEmpty() == true) {
                    completed += source; failed -= source
                    if ((!pending.rhythms || reader.rhythm(source) != null) && sounds?.prepared(source) != false) analyzed += source
                }
                checked += source
            }
            val pass = Pass(pending)
            pass.publish(false)
            if (!allowed) return@collectLatest
            if (manual == null) delay(idleDelayMs)
            try {
                pass.run(analyzing = false)
                pass.run(analyzing = true)
            } finally { pass.publish(false) }
            // A request made right after the start may meet the still empty list, and has to wait for the songs that follow.
            if (pending.sources.isNotEmpty() || work.value.sources.isEmpty()) requested.compareAndSet(manual, null)
        }
    }
    /** Works through the songs of [pending], in two steps: their waveforms, then the analysis of the songs that have one. */
    private inner class Pass(private val pending: Work) {
        private var preparedCount = pending.sources.count { it.first in completed }
        private var failedCount = pending.sources.count { it.first in failed }
        private var analyzedCount = pending.sources.count { it.first in analyzed }

        fun publish(running: Boolean, analyzing: Boolean = false) {
            progress.value = WaveformPreparation(pending.sources.size, preparedCount, failedCount, analyzedCount, running, analyzing,
                decoding.value.keys.firstOrNull()?.id)
        }

        private fun missing(source: TrackSource, analyzing: Boolean) = if (analyzing) source in completed && source !in analyzed
            else source !in completed && source !in failed

        suspend fun run(analyzing: Boolean) {
            var ordered: Work? = null
            var remaining = emptyList<Pair<TrackSource, Long>>()
            var next = 0
            // Runs on the single coordinator thread, so the workers share the cursor safely.
            fun take(): Pair<TrackSource, Long>? {
                val current = work.value
                if (current !== ordered) {
                    ordered = current
                    remaining = current.sources.filter { missing(it.first, analyzing) }
                    next = 0
                }
                while (true) {
                    val candidate = remaining.getOrNull(next++) ?: return null
                    if (missing(candidate.first, analyzing) && candidate.first !in decoding.value) return candidate
                }
            }
            coroutineScope {
                repeat(minOf(parallelism, pending.sources.count { missing(it.first, analyzing) })) {
                    launch {
                        while (true) {
                            ensureActive()
                            if (foreground.value > 0) break
                            // Coordination runs on one dispatcher; blocking decodes run in the pool.
                            val (source, duration) = take() ?: break
                            process(source, duration, analyzing)
                            yield()
                        }
                    }
                }
            }
        }

        private suspend fun process(source: TrackSource, durationMs: Long, analyzing: Boolean) {
            val request = Decoding(source, CompletableDeferred())
            decoding.value = decoding.value + (source to request)
            publish(true, analyzing)
            try {
                if (analyzing) analyze(source, durationMs) else request.result.complete(prepare(source, durationMs))
            } finally {
                request.result.complete(emptyList())
                decoding.value = decoding.value - source
            }
            publish(true, analyzing)
        }

        private suspend fun prepare(source: TrackSource, durationMs: Long): List<Float> {
            val points = try { reader.load(source, durationMs) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { emptyList() }
            if (points.isNotEmpty()) { if (completed.add(source)) preparedCount++ }
            else if (failed.add(source)) failedCount++
            return points
        }

        /** Counts songs whose sound cannot be analyzed as well, since trying again right away would not help. */
        private suspend fun analyze(source: TrackSource, durationMs: Long) {
            try {
                if (pending.rhythms && reader.rhythm(source, durationMs) == null) unanalyzable += source
                sounds?.prepare(source, durationMs)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { unanalyzable += source }
            if (analyzed.add(source)) analyzedCount++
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
            request.result.await().takeIf { it.isNotEmpty() }?.let { return it }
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
