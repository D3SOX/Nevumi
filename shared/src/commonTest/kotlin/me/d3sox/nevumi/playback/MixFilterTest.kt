package me.d3sox.nevumi.playback

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MixFilterTest {
    private val filter = MixFilter(48_000, 1)
    private var time = 0

    /** What becomes of a second of an almost full-scale tone of [frequency]. */
    private fun play(frequency: Int, sound: MixSound) = List(48_000) {
        val sample = 0.95 * sin(2 * PI * frequency * time++ / 48_000)
        val frame = doubleArrayOf(sample)
        filter.process(frame, sound)
        sample to frame[0]
    }

    private fun List<Pair<Double, Double>>.level() = takeLast(4_800).maxOf { it.second } / 0.95

    @Test fun changesThePartsOfASongApartWithoutClippingOrSteps() {
        assertTrue(play(60, MixSound.WHOLE).all { (before, after) -> before == after }, "A song outside a mix must stay as it is")
        val held = play(60, MixSound(1.0, 0.3, 0.3))
        val gone = play(60, MixSound(0.0, 0.3, 0.3))
        for (sound in listOf(held, gone).map { sound -> sound.map { it.second } }) {
            assertTrue(sound.all { abs(it) < 1 }, "The bass would be cut off at its peaks: ${sound.maxOf(::abs)}")
            assertTrue(sound.windowed(3).all { (a, b, c) -> abs(a - 2 * b + c) < 0.01 }, "The level changes in audible steps")
        }
        assertEquals(1.0, held.level(), 0.05, "The bass must keep its level while the rest is quieter")
        assertTrue(gone.level() < 0.025, "The bass must be gone")
        val drums = MixSound(1.0, 0.25, 0.8)
        assertEquals(1.0, play(50, drums).level(), 0.05)
        assertEquals(0.25, play(700, drums).level(), 0.05, "A melody can leave while the bass and the hi-hats stay")
        assertEquals(0.8, play(10_000, drums).level(), 0.05)
        assertTrue(play(700, MixSound(0.0, 0.8, 0.8, bassHz = 2_000.0)).level() < 0.2, "The bass filter must reach up to its frequency")
        assertTrue(play(700, MixSound.SILENT).level() < 1e-6)
    }

    @Test fun anEchoRepeatsOnTheBeatAndDiesAwayAfterTheSong() {
        val echoing = MixSound(1.0, 1.0, 1.0, echo = 1.0, echoMs = 100.0)
        repeat(20_000) { filter.process(doubleArrayOf(0.0), echoing) }
        filter.process(doubleArrayOf(0.5), echoing)
        val silent = echoing.copy(echo = 0.0)
        val heard = List(30_000) { doubleArrayOf(0.0).also { filter.process(it, silent) }[0] }
        assertEquals((1..ECHO_LEVELS.size).map { it * 4_800 - 1 }, heard.indices.filter { abs(heard[it]) > 0.01 })
        assertEquals(0.5 * ECHO_LEVELS[0], heard[4_799], 0.001)
        // A file that ends with the song still plays what is left of the echo.
        repeat(20_000) { filter.process(doubleArrayOf(0.5), echoing) }
        assertEquals(4_800 * ECHO_LEVELS.size, filter.echoFrames)
        val rest = List(filter.echoFrames) { DoubleArray(1).also(filter::ringOut)[0] }
        assertEquals(0, filter.echoFrames)
        assertTrue(rest.first() > rest.last() && rest.last() > 0.01, "The echo was cut off")
    }
}
