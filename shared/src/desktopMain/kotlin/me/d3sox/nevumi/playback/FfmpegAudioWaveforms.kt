package me.d3sox.nevumi.playback

import me.d3sox.nevumi.library.TrackSource
import me.d3sox.nevumi.system.cacheDirectory
import me.d3sox.nevumi.system.ffmpegCommand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

internal actual fun waveformPreparationParallelism(): Int = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)

/** Waveforms, sound edges and rhythms cached in the user's cache directory, shared by the waveform view, crossfades and Automix. */
class FfmpegAudioWaveforms(directory: String = File(cacheDirectory(), "waveforms").path) : AudioWaveforms {
    private val cached = CachedAudioWaveforms(directory) { location, durationMs, rhythm ->
        // Only the rhythm needs the sound itself.
        val measured = if (rhythm) null else File(location).takeIf { it.isFile }?.inputStream()?.use { mp3Loudness(it, durationMs) }
        measured ?: decode(location, durationMs, rhythm)
    }
    override suspend fun load(source: TrackSource, durationMs: Long) = cached.load(source, durationMs)
    override suspend fun cached(source: TrackSource) = cached.cached(source)
    override suspend fun soundEdges(source: TrackSource) = cached.soundEdges(source)
    override suspend fun rhythm(source: TrackSource, durationMs: Long?) = cached.rhythm(source, durationMs)
    override suspend fun sound(source: TrackSource, durationMs: Long): SoundProfile? {
        if (source.kind.streams || !source.available) return null
        return withContext(currentCoroutineContext()[WaveformPreparationContext]?.dispatcher ?: Dispatchers.IO) { listen(source.location, durationMs) }
    }
    private suspend fun listen(location: String, durationMs: Long): SoundProfile? {
        File(location).takeIf { it.isFile }?.inputStream()?.use { mp3Sound(it, durationMs) }?.let { return it.finish() }
        val start = ((durationMs - SOUND_EXCERPT_MS) / 2).coerceAtLeast(0)
        val process = ProcessBuilder(ffmpegCommand, "-v", "error", "-ss", "${start}ms", "-t", "${SOUND_EXCERPT_MS}ms", "-i", location,
            "-map", "0:a:0", "-ac", "1", "-ar", SAMPLE_RATE.toString(), "-f", "f32le", "pipe:1").redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            val listener = SoundListener(SAMPLE_RATE)
            process.inputStream.use { pcm ->
                do {
                    currentCoroutineContext().ensureActive()
                    val floats = ByteBuffer.wrap(pcm.readNBytes(64 * 1024)).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                    listener.add(FloatArray(floats.remaining()) { floats.get().takeIf(Float::isFinite) ?: 0f })
                } while (floats.limit() > 0)
            }
            check(process.waitFor() == 0)
            return listener.finish()
        } finally { if (process.isAlive) process.destroyForcibly() }
    }
    private suspend fun decode(location: String, durationMs: Long, rhythm: Boolean): AudioAnalysis {
        val process = ProcessBuilder(ffmpegCommand, "-v", "error", "-i", location, "-ac", "2", "-ar", SAMPLE_RATE.toString(), "-f", "f32le", "pipe:1")
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            val energy = DoubleArray(128)
            val counts = LongArray(128)
            val envelope = SoundEnvelope()
            val analyzer = if (rhythm) RhythmAnalyzer(SAMPLE_RATE) else null
            val mono = FloatArray(8 * 1024)
            var left = 0f
            val total = (durationMs * 16).coerceAtLeast(1)
            var sample = 0L
            val buffer = ByteBuffer.allocate(64 * 1024).order(ByteOrder.LITTLE_ENDIAN)
            process.inputStream.use { pcm ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = pcm.read(buffer.array(), buffer.position(), buffer.remaining())
                    if (read < 0) break
                    buffer.limit(buffer.position() + read).position(0)
                    val floats = buffer.asFloatBuffer()
                    if (analyzer != null) {
                        val samples = floats.duplicate()
                        val first = sample
                        var frames = 0
                        for (index in 0 until samples.remaining()) {
                            val value = samples.get()
                            if ((first + index) % 2 == 0L) left = value else mono[frames++] = (left + value) / 2
                        }
                        analyzer.add(mono, frames)
                    }
                    while (floats.hasRemaining()) {
                        val band = (sample * 128 / total).coerceIn(0, 127).toInt()
                        val end = if (band == 127) Long.MAX_VALUE else ((band + 1) * total + 127) / 128
                        val window = sample / SAMPLES_PER_WINDOW
                        val count = minOf(floats.remaining().toLong(), end - sample, (window + 1) * SAMPLES_PER_WINDOW - sample).toInt()
                        var squares = 0.0
                        var finite = 0L
                        repeat(count) {
                            val value = floats.get()
                            if (value.isFinite()) { squares += value.toDouble() * value; finite++ }
                        }
                        energy[band] += squares
                        counts[band] += finite
                        envelope.add(window, squares, finite)
                        sample += count
                    }
                    // Pipe reads may end between the four bytes of a PCM float.
                    buffer.position(floats.position() * 4).compact()
                }
            }
            check(process.waitFor() == 0 && sample > 0)
            return AudioAnalysis(energy.indices.map { sqrt(energy[it] / counts[it].coerceAtLeast(1)).toFloat().coerceIn(0f, 1f) },
                envelope.edges(), analyzer?.finish())
        } finally { if (process.isAlive) process.destroyForcibly() }
    }
}

private const val SAMPLE_RATE = 8_000
/** Two channels. */
private const val SAMPLES_PER_WINDOW = 2 * SAMPLE_RATE * SOUND_WINDOW_MS / 1_000
