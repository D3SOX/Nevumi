package me.d3sox.nevumi

import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import me.d3sox.nevumi.playback.NevumiAudioRenderersFactory
import me.d3sox.nevumi.playback.ReplayGain
import me.d3sox.nevumi.playback.ReplayGainMode
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.pow

@UnstableApi
@RunWith(AndroidJUnit4::class)
class AndroidReplayGainOutputTest {
    @Test
    fun eachSongInAGaplessQueuePlaysAtItsOwnTaggedGain() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        // Vorbis comments say -6 dB track and -9 dB album; the MP3's ID3 TXXX frame says -12 dB track only.
        val files = listOf("replaygain.flac", "replaygain.mp3").map(instrumentation::fixtureFile)
        try {
            suspend fun render(replayGain: ReplayGain) =
                renderPcm(files) { NevumiAudioRenderersFactory(context, it, replayGain = { replayGain }) }
            val off = render(ReplayGain())
            val track = render(ReplayGain(ReplayGainMode.TRACK))
            val album = render(ReplayGain(ReplayGainMode.ALBUM, preampDb = 2.0))
            assertEquals(10.0.pow(-6.0 / 20), amplitude(track, 0) / amplitude(off, 0), 0.02)
            assertEquals(10.0.pow(-12.0 / 20), amplitude(track, 1) / amplitude(off, 1), 0.02)
            assertEquals(10.0.pow(-7.0 / 20), amplitude(album, 0) / amplitude(off, 0), 0.02)
            assertEquals(10.0.pow(-10.0 / 20), amplitude(album, 1) / amplitude(off, 1), 0.02)
        } finally { files.forEach(File::delete) }
    }

    /** The 440 Hz level in the middle second of the [song]th two-second mono song. */
    private fun amplitude(samples: ShortArray, song: Int) = samples.toneAmplitude(440) { song * 96_000 + it }
}
