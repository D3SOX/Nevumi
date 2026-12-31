package me.d3sox.nevumi.playback

import me.d3sox.nevumi.testing.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.test.*

class AudioLevelPlaybackTest {
    @Test fun theCoverFollowsTheBeatInsteadOfTheLoudness() = runBlocking {
        val file = song(7) { second ->
            val sinceKick = second % .5
            if (second < 4) .3 * sin(2 * PI * 440 * second) + .6 * sin(2 * PI * 60 * sinceKick) * exp(-sinceKick / .06)
            else .8 * sin(2 * PI * 90 * second)
        }
        val engine = MpvPlaybackEngine("null")
        try {
            engine.setAudioLevelEnabled(true)
            // The beat fades in the time of the song, so a machine that stalls for a moment misses half as much of it at half the speed.
            engine.setSpeed(.5)
            engine.load(PlayableTrack("beats", file.toString()))
            val levels = mutableListOf<Pair<Double, Float>>()
            withTimeout(20_000) {
                while ((levels.lastOrNull()?.first ?: 0.0) < 5_800) {
                    engine.position()?.let { levels += it.now() to engine.audioLevel.value }
                    delay(5)
                }
            }
            // A hit fades so quickly that a slow machine sees some only past their peak or not at all, so the median counts.
            fun aroundKicks(range: ClosedRange<Double>) = (1_000..3_500 step 500).map { kick ->
                levels.filter { it.first - kick in range }.maxOfOrNull { it.second } ?: 0f
            }.sorted()[3]
            val before = aroundKicks(-200.0..-100.0)
            val hit = aroundKicks(-60.0..60.0)
            assertTrue(hit > .5f && before < .3f, "The cover must bounce with the kicks: $before before, $hit then")
            val steady = levels.filter { it.first > 5_300 }.maxOf { it.second }
            assertTrue(steady < .1f, "A loud sound without a beat must leave the cover alone, got $steady")
        } finally { engine.close(); Files.deleteIfExists(file) }
    }

    @Test fun theBeatStopsWhenPausedOrDisabled() = runBlocking {
        val file = song(10) { second -> .8 * sin(2 * PI * 60 * (second % .5)) * exp(-(second % .5) / .06) }
        val engine = CrossfadePlaybackEngine { MpvPlaybackEngine("null") }
        try {
            engine.setAudioLevelEnabled(true)
            engine.load(PlayableTrack("beats", file.toString()))
            withTimeout(5_000) { engine.audioLevel.first { it > .5f } }
            engine.pause()
            withTimeout(1_000) { engine.audioLevel.first { it == 0f } }
            engine.setAudioLevelEnabled(false)
            engine.play()
            withTimeout(1_000) { engine.status.first { it.playing } }
            delay(700)
            assertEquals(0f, engine.audioLevel.value)
        } finally { engine.close(); Files.deleteIfExists(file) }
    }

    @Test fun beatsAreKeptUntilTheyAreHeardAcrossSongs() {
        val meter = BeatMeter()
        fun play(positions: IntRange, kick: Int) {
            for (position in positions step BEAT_WINDOW_MS) meter.add(position.toDouble(), if (position == kick) .8 else .1)
        }
        play(0..2_000, kick = 1_900)
        // The next song is decoded while the end of the first one is still heard.
        play(0..1_000, kick = 500)
        assertTrue(meter.at(1_700.0) < .1f)
        assertTrue(meter.at(1_850.0) > .7f)
        // From here on, mpv tells how long it takes until the next song is heard.
        assertTrue(meter.at(-170.0) > .7f)
        assertTrue(meter.at(300.0) < .1f)
        assertTrue(meter.at(450.0) > .7f)
        assertEquals(0f, meter.at(5_000.0))
    }

    private fun song(seconds: Int, sound: (Double) -> Double): Path =
        writeWav(Files.createTempFile("nevumi-beats", ".wav"), 8_000 * seconds) { sound(it / 8_000.0) }
}
