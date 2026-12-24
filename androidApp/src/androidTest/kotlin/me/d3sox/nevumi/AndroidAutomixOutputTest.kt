package me.d3sox.nevumi

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.d3sox.nevumi.playback.AndroidExoPlaybackEngine
import me.d3sox.nevumi.playback.AudioEffects
import me.d3sox.nevumi.playback.EqualizerBand
import me.d3sox.nevumi.playback.EqualizerKind
import me.d3sox.nevumi.playback.PlayableTrack
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.round
import kotlin.math.sin

/** Automix matches beats by position and by small changes of tempo, so both have to come out of Media3 as they should. */
@UnstableApi
@RunWith(AndroidJUnit4::class)
class AndroidAutomixOutputTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test
    fun anMp3FileOfVaryingBitratePlaysExactlyFromTheRequestedPosition() = runBlocking {
        // One click each second, half a second after the full one, between quiet and noisy parts.
        val file = File(context.cacheDir, "clicks.mp3").apply { writeBytes(instrumentation.context.assets.open("clicks.mp3").use { it.readBytes() }) }
        try {
            for (startMs in listOf(0L, 7_300L, 22_100L, 36_200L)) {
                val clickMs = firstClickMs(file, startMs, seek = false)
                // After a seek the decoder needs one or two frames of 26 ms before its first sound. From the start, nothing may be missing.
                val lateMs = ceil(startMs / 1_000.0 - 0.5) * 1_000 + 500 - (startMs + clickMs)
                assertTrue("From $startMs ms on, the song started $lateMs ms too late", lateMs in -1.0..if (startMs == 0L) 1.0 else 53.0)
                if (startMs == 0L) continue
                // A seek may begin a frame earlier or later than a start there. A decoder that is only flushed plays half a frame more:
                // the silence that the encoder put before the song.
                val frames = (firstClickMs(file, startMs, seek = true) - clickMs) / FRAME_MS
                assertEquals("A seek to $startMs ms plays something else than a start there", round(frames).coerceIn(-1.0, 1.0), frames, 0.05)
            }
        } finally { file.delete() }
    }

    @Test
    fun aTempoThatGlidesLeavesNoClicks() = runBlocking {
        val file = File(context.cacheDir, "bass.wav").apply { writeBass(this, seconds = 8) }
        try {
            val sound = play(file) { engine, parts ->
                // Filters that start over with each change would click as well.
                engine.setAudioEffects(AudioEffects(enabled = true, bands = listOf(EqualizerBand(100.0, -6.0, kind = EqualizerKind.LOW_SHELF))))
                parts.await(0.3)
                for (step in 1..10) {
                    val before = parts.size
                    engine.setTempo(1 + step / 1_000.0)
                    withTimeout(5_000) { while (parts.size == before) delay(5) }
                    delay(80)
                }
            }.flatMap { it.toList() }
            // The tone itself bends by 2 from sample to sample. A sample calculated from silence is off by thousands.
            val kinks = sound.windowed(3).count { (a, b, c) -> abs(a - 2 * b + c) > 600 }
            assertEquals("The changes of tempo click", 0, kinks)
        } finally { file.delete() }
    }

    /** How long a player plays before the first click when it starts at [startMs], or when it goes there while it already plays with [seek]. */
    private suspend fun firstClickMs(file: File, startMs: Long, seek: Boolean): Double {
        val sound = play(file, if (seek) 0 else startMs) { engine, parts ->
            if (seek) {
                parts.await(0.3)
                val before = parts.size
                engine.seek(startMs)
                withTimeout(10_000) { while (parts.size == before) delay(5) }
            }
            parts.await(1.5)
        }.last()
        return sound.indexOfFirst { abs(it.toInt()) > 12_000 } / 44.1
    }

    private suspend fun List<ByteArrayOutputStream>.await(seconds: Double) =
        withTimeout(10_000) { while ((lastOrNull()?.size() ?: 0) < 2 * 44_100 * seconds) delay(20) }

    /** What a player puts out during [test], with a new part after each seek and change of tempo. */
    private suspend fun play(file: File, startMs: Long = 0, test: suspend (AndroidExoPlaybackEngine, List<ByteArrayOutputStream>) -> Unit): List<ShortArray> {
        val parts = CopyOnWriteArrayList<ByteArrayOutputStream>()
        val engine = AndroidExoPlaybackEngine(context, outputMonitor = TeeAudioProcessor(object : TeeAudioProcessor.AudioBufferSink {
            override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) { parts += ByteArrayOutputStream() }
            override fun handleBuffer(buffer: ByteBuffer) { parts.last().write(ByteArray(buffer.remaining()).also { buffer.duplicate().get(it) }) }
        }))
        try {
            engine.setAutomix(true)
            engine.load(PlayableTrack(file.name, file.toURI().toString()), startMs)
            test(engine, parts)
        } finally { instrumentation.runOnMainSync { engine.close() } }
        // Closing begins one more part, which stays empty.
        return parts.filter { it.size() > 0 }.map { part ->
            val pcm = ByteBuffer.wrap(part.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            ShortArray(pcm.remaining()).also(pcm::get)
        }
    }

    /**
     * A low tone at nine tenths of full scale, in which every wrong sample stands out. Media3 reads the file in tenths of a second,
     * which are no whole periods of 57 Hz, so the changes of tempo do not all fall where the tone is silent.
     */
    private fun writeBass(file: File, seconds: Int) {
        val frames = 44_100 * seconds
        val wave = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        wave.put("RIFF".toByteArray()).putInt(36 + frames * 2).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(44_100).putInt(88_200).putShort(2).putShort(16).put("data".toByteArray()).putInt(frames * 2)
        repeat(frames) { wave.putShort((29_490 * sin(2 * PI * 57 * it / 44_100)).toInt().toShort()) }
        file.writeBytes(wave.array())
    }

    private companion object { const val FRAME_MS = 1_152 / 44.1 }
}
