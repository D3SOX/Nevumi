package me.d3sox.nevumi.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sqrt

/** Measures the bass of our decoded PCM for [beats]; no microphone or AudioRecord permission is involved. */
@UnstableApi
class AudioLevelProcessor internal constructor(private val beats: BeatMeter) : BaseAudioProcessor() {
    /** Whether anything shows the beat. The audio passes through unmeasured otherwise. */
    @Volatile internal var measuring = false
    private var bufferUs = 0L
    private var frames = 0L
    private var windowFrames = 0
    private var low = 0.0
    private var bass = 0.0
    private var bassShare = 0.0
    private var energy = 0.0
    private var drained = false

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) throw UnhandledAudioFormatException(inputAudioFormat)
        return inputAudioFormat
    }

    override fun onQueueEndOfStream() { drained = true }

    /** The next audio is for [positionUs] on the output's timeline. Media3 offers a buffer again until all of it is taken. */
    internal fun startBuffer(positionUs: Long) {
        if (positionUs == bufferUs) return
        bufferUs = positionUs
        frames = 0
    }

    override fun onFlush() {
        // Unlike a seek, a gapless next song or a new tempo lets the audio before it finish, and that is still to be heard.
        if (!drained) beats.clear()
        drained = false
        frames = 0
        windowFrames = 0
        energy = 0.0
        bassShare = 1 - exp(-2 * PI * BEAT_BASS_HZ / inputAudioFormat.sampleRate.coerceAtLeast(1))
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        if (measuring) measure(inputBuffer) else {
            frames += inputBuffer.remaining() / inputAudioFormat.bytesPerFrame
            windowFrames = 0
            energy = 0.0
            // The last beat would otherwise show again once measuring goes on, however long ago it was.
            beats.clear()
        }
        replaceOutputBuffer(inputBuffer.remaining()).put(inputBuffer).flip()
    }

    private fun measure(inputBuffer: ByteBuffer) {
        val samples = inputBuffer.duplicate().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val channels = inputAudioFormat.channelCount
        val window = (inputAudioFormat.sampleRate * BEAT_WINDOW_MS / 1_000).coerceAtLeast(1)
        while (samples.remaining() >= channels) {
            var sum = 0
            repeat(channels) { sum += samples.get() }
            low += (sum / 32_768.0 / channels - low) * bassShare
            bass += (low - bass) * bassShare
            energy += bass * bass
            frames++
            if (++windowFrames >= window) {
                beats.add(bufferUs / 1_000.0 + (frames - windowFrames) * 1_000.0 / inputAudioFormat.sampleRate, sqrt(energy / windowFrames))
                windowFrames = 0
                energy = 0.0
            }
        }
    }
}
