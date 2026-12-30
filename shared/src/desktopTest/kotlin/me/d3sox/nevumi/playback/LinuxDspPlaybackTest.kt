package me.d3sox.nevumi.playback

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.d3sox.nevumi.testing.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.math.*
import kotlin.test.*

/** Plays songs into a file, so the tests measure what listeners hear. */
class LinuxDspPlaybackTest {
    @Test
    fun pitchChangesTheCapturedAudioFrequencyWhileSpeedIndependentlyControlsItsDuration() = withRenderer { directory, render ->
        val source = writeWav(directory.resolve("tone.wav"), 48_000 * 3, 48_000) { sin(2 * PI * 440 * it / 48_000) * 0.45 }
        suspend fun play(pitch: Double, speed: Double) = render(source) { setPitch(pitch); setSpeed(speed) }
        val original = play(1.0, 1.0)
        val higher = play(2.0, 1.0)
        val faster = play(2.0, 1.5)
        assertTrue(abs(frequency(original) - 440) < 3)
        assertTrue(abs(frequency(higher) - 880) < 4)
        assertTrue(abs(frequency(faster) - 880) < 4)
        assertTrue(original.size / 96_000.0 in 2.9..3.1)
        assertTrue(higher.size / 96_000.0 in 2.85..3.15, "Pitch changed the duration")
        assertTrue(faster.size / 96_000.0 in 1.85..2.15, "Speed did not shorten playback independently")
    }

    @Test
    fun equalizerPreampMonoAndBypassChangeTheActualRenderedAudio() = withRenderer { directory, render ->
        val source = writeWav(directory.resolve("stereo.wav"), 48_000 * 2, 48_000, channels = 2) {
            sin(2 * PI * (if (it % 2 == 0) 440 else 2_000) * (it / 2) / 48_000) * 0.25
        }
        suspend fun play(effects: AudioEffects) = render(source) { setAudioEffects(effects) }
        val flat = play(AudioEffects())
        val cutSettings = AudioEffects(enabled = true, bands = listOf(EqualizerBand(440.0, -12.0, 3.0)))
        val cut = play(cutSettings)
        val preamp = play(AudioEffects(enabled = true, preampDb = -6.0))
        val mono = play(AudioEffects(mono = true))
        val bypass = play(cutSettings.copy(enabled = false))
        val left = amplitude(flat, 0, 440)
        val right = amplitude(flat, 1, 2_000)
        assertEquals(10.0.pow(-12.0 / 20), amplitude(cut, 0, 440) / left, 0.02)
        assertEquals(1.0, amplitude(cut, 1, 2_000) / right, 0.03)
        assertEquals(10.0.pow(-6.0 / 20), amplitude(preamp, 0, 440) / left, 0.02)
        assertEquals(10.0.pow(-6.0 / 20), amplitude(preamp, 1, 2_000) / right, 0.02)
        assertEquals(1.0, amplitude(bypass, 0, 440) / left, 0.01)
        assertEquals(0.5, amplitude(mono, 0, 440) / left, 0.02)
        assertEquals(0.5, amplitude(mono, 1, 2_000) / right, 0.02)
        assertTrue((24_000 until 72_000).all { abs(mono[it * 2] - mono[it * 2 + 1]) < 0.0001 })
    }

    @Test
    fun replayGainTagsChangeTheRenderedLevelWithoutClippingTheStoredPeak() = withRenderer { directory, render ->
        fun tone(name: String, vararg tags: Pair<String, String>): Path = directory.resolve(name).also { file ->
            val arguments = listOf("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=2",
                "-af", "volume=0.25", "-ac", "2") + tags.flatMap { (key, value) -> listOf("-metadata", "$key=$value") } + file.toString()
            val encoder = ProcessBuilder(arguments).redirectError(ProcessBuilder.Redirect.INHERIT).start()
            assertTrue(encoder.waitFor(10, TimeUnit.SECONDS))
            assertEquals(0, encoder.exitValue())
        }
        val untagged = tone("untagged.flac")
        val tagged = tone("tagged.flac", "REPLAYGAIN_TRACK_GAIN" to "-6.00 dB", "REPLAYGAIN_TRACK_PEAK" to "0.25",
            "REPLAYGAIN_ALBUM_GAIN" to "-12.00 dB", "REPLAYGAIN_ALBUM_PEAK" to "0.25")
        val loud = tone("loud.flac", "REPLAYGAIN_TRACK_GAIN" to "+20.00 dB", "REPLAYGAIN_TRACK_PEAK" to "0.25")
        suspend fun play(source: Path, replayGain: ReplayGain) = amplitude(render(source) { setReplayGain(replayGain) }, 0, 440)
        val off = play(tagged, ReplayGain())
        assertEquals(10.0.pow(-6.0 / 20), play(tagged, ReplayGain(ReplayGainMode.TRACK)) / off, 0.02)
        assertEquals(10.0.pow(-12.0 / 20), play(tagged, ReplayGain(ReplayGainMode.ALBUM)) / off, 0.02)
        assertEquals(10.0.pow(-3.0 / 20), play(tagged, ReplayGain(ReplayGainMode.TRACK, preampDb = 3.0)) / off, 0.02)
        assertEquals(1.0, play(untagged, ReplayGain(ReplayGainMode.TRACK, preampDb = 6.0)) / off, 0.02)
        assertEquals(4.0, play(loud, ReplayGain(ReplayGainMode.TRACK)) / off, 0.08)
    }

    /** Gives [test] a folder and a function that returns the 48 kHz stereo samples a song plays as with some settings. */
    private fun withRenderer(test: suspend (Path, suspend (Path, suspend MpvPlaybackEngine.() -> Unit) -> FloatArray) -> Unit) = runBlocking {
        val directory = Files.createTempDirectory("nevumi-rendered-audio")
        try {
            test(directory) { source, settings ->
                val output = Files.createTempFile(directory, "output", ".wav")
                MpvPlaybackEngine("pcm", pcmOutputFile = output.toString()).use { engine ->
                    engine.settings()
                    engine.load(PlayableTrack("song", source.toString()))
                    withTimeout(5_000) { engine.status.first { it.ended } }
                }
                decode(output)
            }
        } finally { directory.toFile().deleteRecursively() }
    }

    private fun decode(path: Path): FloatArray {
        val decoder = ProcessBuilder("ffmpeg", "-v", "error", "-i", path.toString(), "-ac", "2", "-ar", "48000",
            "-f", "f32le", "pipe:1").redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            val bytes = decoder.inputStream.readAllBytes()
            assertTrue(decoder.waitFor(5, TimeUnit.SECONDS), "Audio decoder timed out")
            assertEquals(0, decoder.exitValue())
            val samples = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            return FloatArray(bytes.size / 4) { samples.float }
        } finally { decoder.destroyForcibly() }
    }

    private fun frequency(stereo: FloatArray): Double {
        val samples = FloatArray(stereo.size / 2) { stereo[it * 2] }
        val start = samples.size / 3
        val count = minOf(48_000, samples.size - start - 1)
        assertTrue(count > 24_000, "Not enough captured audio")
        val crossings = (start + 1..start + count).count { samples[it - 1] <= 0 && samples[it] > 0 }
        return crossings * 48_000.0 / count
    }

    private fun amplitude(samples: FloatArray, channel: Int, frequency: Int): Double {
        assertTrue(samples.size >= 144_000, "Not enough captured audio")
        var real = 0.0
        var imaginary = 0.0
        for (frame in 24_000 until 72_000) {
            val sample = samples[frame * 2 + channel]
            val phase = 2 * PI * frequency * frame / 48_000
            real += sample * cos(phase)
            imaginary += sample * sin(phase)
        }
        return 2 * hypot(real, imaginary) / 48_000
    }
}
