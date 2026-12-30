package me.d3sox.nevumi.playback

import me.d3sox.nevumi.app.orNull
import me.d3sox.nevumi.library.TrackSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.ByteString.Companion.encodeUtf8
import kotlin.uuid.Uuid

/** Keeps what [decode] learned about each song on disk. It gets a location, the length and whether to analyze the rhythm too. */
class CachedAudioWaveforms(private val directory: String, private val decode: suspend (String, Long, Boolean) -> AudioAnalysis) : AudioWaveforms {
    private val lock = Mutex()
    private val memory = linkedMapOf<String, AudioAnalysis>()
    private suspend fun remembered(key: String): AudioAnalysis? = lock.withLock {
        memory.remove(key)?.also { memory[key] = it }
    }
    private suspend fun remember(key: String, analysis: AudioAnalysis) = lock.withLock {
        memory.remove(key)
        memory[key] = analysis
        if (memory.size > 256) memory.remove(memory.keys.first())
    }
    private fun key(source: TrackSource) = "${source.id}|${source.location}|${source.modifiedAt}|${source.indexedSize}".encodeUtf8().sha256().hex()
    override suspend fun cached(source: TrackSource): List<Float>? = analysis(source)?.peaks
    override suspend fun soundEdges(source: TrackSource): SoundEdges? = analysis(source)?.edges
    override suspend fun rhythm(source: TrackSource, durationMs: Long?): SongRhythm? = analysis(source, rhythm = true)?.rhythm
        ?: durationMs?.let { analyze(source, it, rhythm = true)?.rhythm }
    private suspend fun analysis(source: TrackSource, rhythm: Boolean = false): AudioAnalysis? {
        if (source.kind.streams || !source.available) return null
        val key = key(source)
        remembered(key)?.takeIf { !rhythm || it.rhythm != null }?.let { return it }
        // Atomic cache writes allow readers to bypass an unrelated long-running decoder.
        return withContext(Dispatchers.IO) { readCached(key, rhythm) }
    }
    /** Reads the saved result, also when the remembered one lacks the [rhythm], as another instance may have added it to the file. */
    private suspend fun readCached(key: String, rhythm: Boolean): AudioAnalysis? {
        remembered(key)?.takeIf { !rhythm || it.rhythm != null }?.let { return it }
        val path = directory.toPath() / "$key.json"
        val saved = runCatching { Json.decodeFromString<AudioAnalysis>(FileSystem.SYSTEM.read(path) { readUtf8() }) }.getOrNull()
        val current = if (saved?.rhythmVersion == RHYTHM_VERSION) saved else saved?.copy(rhythm = null)
        return current?.takeIf { it.valid() }?.also { analysis -> remember(key, analysis) }
    }
    override suspend fun load(source: TrackSource, durationMs: Long): List<Float> = analyze(source, durationMs, rhythm = false)?.peaks.orEmpty()

    /** Decodes [source] unless a prepared result already has what is asked for; results without a [rhythm] are replaced. */
    private suspend fun analyze(source: TrackSource, durationMs: Long, rhythm: Boolean): AudioAnalysis? {
        if (source.kind.streams || !source.available || durationMs <= 0) return null
        val dispatcher = currentCoroutineContext()[WaveformPreparationContext]?.dispatcher ?: Dispatchers.IO
        val key = key(source)
        val sourceLock = SourceLocks.enter("$directory/$key")
        return try { sourceLock.withLock { withContext(dispatcher) {
            val fs = FileSystem.SYSTEM
            val root = directory.toPath()
            val path = root / "$key.json"
            orNull {
                readCached(key, rhythm)?.takeIf { !rhythm || it.rhythm != null }?.let { return@withContext it }
                val analysis = decode(source.location, durationMs, rhythm).copy(rhythmVersion = RHYTHM_VERSION)
                require(analysis.valid())
                fs.createDirectories(root)
                val temporary = root / "${Uuid.random()}.part"
                try {
                    fs.write(temporary) { writeUtf8(Json.encodeToString(analysis)) }
                    fs.atomicMove(temporary, path)
                    remember(key, analysis)
                    // Versions before sound edges kept only the waveform, which this analysis replaces.
                    fs.delete(root / "$key.rms.json", mustExist = false)
                } finally { fs.delete(temporary, mustExist = false) }
                analysis
            }
        } } } finally { withContext(NonCancellable) { SourceLocks.leave("$directory/$key") } }
    }
}

/** Raised whenever the analysis finds something else in the same song. Version 1 also finds outros and intros that are only a little calmer. */
private const val RHYTHM_VERSION = 1

private fun AudioAnalysis.valid(): Boolean {
    val validEdges = edges == null || edges.startMs in 0 until edges.endMs
    return peaks.size == 128 && peaks.all { it.isFinite() && it in 0f..1f } && validEdges && rhythm?.beats?.valid() != false
}

/**
 * Loads of one source share a lock, dropped once no load holds or awaits it so the registry stays bounded. The player and the
 * waveform view read the same files through their own instances, so the locks are shared between them.
 */
private object SourceLocks {
    private class Entry { val mutex = Mutex(); var users = 0 }
    private val lock = Mutex()
    private val entries = mutableMapOf<String, Entry>()
    suspend fun enter(key: String): Mutex = lock.withLock { entries.getOrPut(key) { Entry() }.apply { users++ }.mutex }
    suspend fun leave(key: String) = lock.withLock { entries[key]?.let { if (--it.users == 0) entries.remove(key) } }
}
