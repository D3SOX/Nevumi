package me.d3sox.nevumi.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

@UnstableApi
internal class EffectsAudioProcessor(private val effects: () -> AudioEffects, private val replayGainDb: () -> Double = { 0.0 },
    private val mix: () -> MixSound = { MixSound.WHOLE }, private val songEnds: () -> Boolean) : BaseAudioProcessor() {
    private var applied: Pair<AudioEffects, Double>? = null
    private var processor: AudioFrameProcessor? = null
    private var mixer: MixFilter? = null
    private var format = AudioFormat.NOT_SET
    private var drained = false
    private var frame = DoubleArray(0)

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT || inputAudioFormat.channelCount !in 1..32) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }
        return inputAudioFormat
    }

    override fun onFlush() {
        // A change of tempo flushes the processors in the middle of a song, where filters that start over would click. Unlike a seek,
        // it lets them finish what they have first.
        val continues = drained && format == inputAudioFormat
        drained = false
        if (continues) return
        format = inputAudioFormat
        applied = null
        processor = null
        mixer = null
        frame = DoubleArray(inputAudioFormat.channelCount.coerceAtLeast(0))
    }

    override fun onQueueEndOfStream() {
        drained = true
        // A change of tempo ends the stream as well, but then the song and its echo go on.
        val filter = mixer?.takeIf { songEnds() && it.echoFrames > 0 } ?: return
        val frames = filter.echoFrames
        // The buffer can be larger than asked for.
        val output = replaceOutputBuffer(frames * 2 * frame.size).order(ByteOrder.LITTLE_ENDIAN)
        repeat(frames) { filter.ringOut(frame); output.putFrame() }
        output.flip()
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        // Media3 also calls this without any input, which must not replace the echo after the song.
        if (!inputBuffer.hasRemaining()) return
        val settings = effects() to replayGainDb()
        if (settings != applied) {
            processor = AudioFrameProcessor(inputAudioFormat.sampleRate, inputAudioFormat.channelCount, settings.first, settings.second)
            applied = settings
        }
        val sound = mix()
        val filter = mixer ?: MixFilter(inputAudioFormat.sampleRate, inputAudioFormat.channelCount).also { it.reset(sound); mixer = it }
        val output = replaceOutputBuffer(inputBuffer.remaining()).order(ByteOrder.LITTLE_ENDIAN)
        inputBuffer.order(ByteOrder.LITTLE_ENDIAN)
        while (inputBuffer.hasRemaining()) {
            for (channel in frame.indices) frame[channel] = inputBuffer.short / 32768.0
            requireNotNull(processor).process(frame)
            filter.process(frame, sound)
            output.putFrame()
        }
        output.flip()
    }

    private fun ByteBuffer.putFrame() { for (sample in frame) putShort((sample * 32768).roundToInt().coerceIn(-32768, 32767).toShort()) }
}
