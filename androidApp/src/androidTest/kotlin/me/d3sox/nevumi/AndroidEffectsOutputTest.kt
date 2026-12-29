package me.d3sox.nevumi

import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.d3sox.nevumi.playback.NevumiAudioRenderersFactory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.pow
import me.d3sox.nevumi.playback.AudioEffects
import me.d3sox.nevumi.playback.EqualizerBand

@UnstableApi
@RunWith(AndroidJUnit4::class)
class AndroidEffectsOutputTest {
    @Test
    fun equalizerPreampMonoAndBypassChangeTheRenderedAudio() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val source = File(context.cacheDir, "pitch-tone-${UUID.randomUUID()}.wav")
        val tones = listOf(440, 2_000)
        source.writeWav(48_000, 2, channels = 2) { frame, channel -> sin(2 * PI * tones[channel] * frame / 48_000) * 8_000 }
        try {
            suspend fun render(effects: AudioEffects) =
                renderPcm(listOf(source), channels = 2) { NevumiAudioRenderersFactory(context, it, effects = { effects }) }
            val flat = render(AudioEffects())
            val cutSettings = AudioEffects(enabled = true, bands = listOf(EqualizerBand(440.0, -12.0, 3.0)))
            val cut = render(cutSettings)
            val preamp = render(AudioEffects(enabled = true, preampDb = -6.0))
            val mono = render(AudioEffects(mono = true))
            val bypass = render(cutSettings.copy(enabled = false))
            val left = amplitude(flat, 0, 440)
            val right = amplitude(flat, 1, 2_000)
            assertEquals(10.0.pow(-12.0 / 20), amplitude(cut, 0, 440) / left, 0.02)
            assertEquals(1.0, amplitude(cut, 1, 2_000) / right, 0.03)
            assertEquals(10.0.pow(-6.0 / 20), amplitude(preamp, 0, 440) / left, 0.02)
            assertEquals(10.0.pow(-6.0 / 20), amplitude(preamp, 1, 2_000) / right, 0.02)
            assertEquals(1.0, amplitude(bypass, 0, 440) / left, 0.01)
            assertEquals(0.5, amplitude(mono, 0, 440) / left, 0.02)
            assertEquals(0.5, amplitude(mono, 1, 2_000) / right, 0.02)
            assertTrue((24_000 until 72_000).all { abs(mono[it * 2].toInt() - mono[it * 2 + 1].toInt()) <= 1 })
        } finally { source.delete() }
    }

    private fun amplitude(samples: ShortArray, channel: Int, frequency: Int) = samples.toneAmplitude(frequency) { it * 2 + channel }
}
