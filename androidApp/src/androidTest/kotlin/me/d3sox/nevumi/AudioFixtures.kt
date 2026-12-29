package me.d3sox.nevumi

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Writes a 16-bit WAV file from the [sample] value of each frame and channel. */
internal fun File.writeWav(rate: Int, seconds: Int, channels: Int = 1, sample: (frame: Int, channel: Int) -> Double) {
    val bytes = rate * seconds * channels * 2
    val wav = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
    wav.put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVEfmt ".toByteArray())
        .putInt(16).putShort(1).putShort(channels.toShort()).putInt(rate).putInt(rate * channels * 2).putShort((channels * 2).toShort()).putShort(16)
        .put("data".toByteArray()).putInt(bytes)
    repeat(rate * seconds) { frame -> repeat(channels) { wav.putShort(sample(frame, it).toInt().toShort()) } }
    writeBytes(wav.array())
}

/** The level of a [frequency] in the second after the first half second of 48 kHz audio. [index] finds a frame's sample. */
internal fun ShortArray.toneAmplitude(frequency: Int, index: (frame: Int) -> Int = { it }): Double {
    assertTrue("Not enough rendered audio", size > index(71_999))
    var real = 0.0
    var imaginary = 0.0
    for (frame in 24_000 until 72_000) {
        val sample = this[index(frame)].toDouble()
        val phase = 2 * PI * frequency * frame / 48_000
        real += sample * cos(phase)
        imaginary += sample * sin(phase)
    }
    return 2 * hypot(real, imaginary) / 48_000
}

/** Plays 48 kHz [files] to their end and returns what the player puts out through the capturing audio processor. */
@UnstableApi
internal suspend fun renderPcm(files: List<File>, channels: Int = 1, parameters: PlaybackParameters = PlaybackParameters.DEFAULT,
    factory: (capture: TeeAudioProcessor) -> RenderersFactory): ShortArray {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val captured = ByteArrayOutputStream()
    val ended = CompletableDeferred<Unit>()
    val capture = TeeAudioProcessor(object : TeeAudioProcessor.AudioBufferSink {
        override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
            if (sampleRateHz > 0) assertEquals(Triple(48_000, channels, C.ENCODING_PCM_16BIT), Triple(sampleRateHz, channelCount, encoding))
        }
        override fun handleBuffer(buffer: ByteBuffer) = captured.write(ByteArray(buffer.remaining()).also { buffer.duplicate().get(it) })
    })
    lateinit var player: ExoPlayer
    instrumentation.runOnMainSync {
        player = ExoPlayer.Builder(instrumentation.targetContext, factory(capture)).build()
        player.volume = 0f
        player.playbackParameters = parameters
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) { if (playbackState == Player.STATE_ENDED) ended.complete(Unit) }
            override fun onPlayerError(error: PlaybackException) { ended.completeExceptionally(error) }
        })
        player.setMediaItems(files.map { MediaItem.fromUri(it.toURI().toString()) })
        player.prepare()
        player.play()
    }
    try { withTimeout(15_000) { ended.await() } }
    finally { instrumentation.runOnMainSync { player.release() } }
    val samples = ByteBuffer.wrap(captured.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    return ShortArray(samples.remaining()).also(samples::get)
}
