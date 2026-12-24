package me.d3sox.nevumi.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer

/**
 * Repairs the sound at each change of tempo. Media3 ends its resampling there and calculates the last frame from the silence it
 * expects to follow, which clicks. This holds that frame back and continues the two before it in its place.
 */
@UnstableApi
internal class TempoStepProcessor : BaseAudioProcessor() {
    /** Whether Media3 resamples the audio that follows the next flush. */
    var resampling = false
    private var oldest = ShortArray(0)
    private var older = ShortArray(0)
    /** Not put out yet. */
    private var newest = ShortArray(0)
    private var frames = 0

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        return inputAudioFormat
    }

    override fun isActive() = super.isActive() && resampling

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        frames = 0
        val channels = inputAudioFormat.channelCount.coerceAtLeast(0)
        if (newest.size != channels) { oldest = ShortArray(channels); older = ShortArray(channels); newest = ShortArray(channels) }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        val output = replaceOutputBuffer(inputBuffer.remaining())
        while (inputBuffer.hasRemaining()) {
            if (frames++ > 0) for (sample in newest) output.putShort(sample)
            val next = oldest
            oldest = older
            older = newest
            newest = next
            for (channel in newest.indices) newest[channel] = inputBuffer.short
        }
        output.flip()
    }

    override fun getOutput(): ByteBuffer {
        if (super.isEnded() && frames > 0) {
            val output = replaceOutputBuffer(newest.size * 2)
            for (channel in newest.indices) output.putShort(if (frames < 3) newest[channel]
                else (2 * older[channel] - oldest[channel]).coerceIn(-32768, 32767).toShort())
            output.flip()
            frames = 0
        }
        return super.getOutput()
    }

    override fun isEnded() = super.isEnded() && frames == 0
}
