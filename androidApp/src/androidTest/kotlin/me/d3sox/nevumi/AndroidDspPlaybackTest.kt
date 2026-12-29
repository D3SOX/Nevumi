package me.d3sox.nevumi

import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.d3sox.nevumi.playback.NevumiAudioRenderersFactory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

@UnstableApi
@RunWith(AndroidJUnit4::class)
class AndroidDspPlaybackTest {
    @Test
    fun pitchChangesRenderedPcmWhileSpeedIndependentlyControlsItsDuration() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val source = File(context.cacheDir, "pitch-tone-${UUID.randomUUID()}.wav")
        source.writeWav(48_000, 3) { frame, _ -> sin(2 * PI * 440 * frame / 48_000) * 15_000 }
        try {
            suspend fun render(pitch: Float, speed: Float) =
                renderPcm(listOf(source), parameters = PlaybackParameters(speed, pitch)) { NevumiAudioRenderersFactory(context, it) }
            val original = render(1f, 1f)
            val higher = render(2f, 1f)
            val faster = render(2f, 1.5f)
            assertTrue(abs(frequency(original) - 440) < 3)
            assertTrue(abs(frequency(higher) - 880) < 4)
            assertTrue(abs(frequency(faster) - 880) < 4)
            assertTrue(original.size / 48_000.0 in 2.9..3.1)
            assertTrue(higher.size / 48_000.0 in 2.85..3.15)
            assertTrue(faster.size / 48_000.0 in 1.85..2.15)
        } finally { source.delete() }
    }

    private fun frequency(samples: ShortArray): Double {
        val start = samples.size / 3
        val count = minOf(48_000, samples.size - start - 1)
        assertTrue("Not enough rendered audio", count > 24_000)
        return (start + 1..start + count).count { samples[it - 1] <= 0 && samples[it] > 0 } * 48_000.0 / count
    }
}
