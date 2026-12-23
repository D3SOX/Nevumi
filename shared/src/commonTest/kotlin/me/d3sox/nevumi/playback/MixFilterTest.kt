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
    private fun play(frequency: Int, level: Double, bass: Double) = List(48_000) {
        val sample = 0.95 * sin(2 * PI * frequency * time++ / 48_000)
        val frame = doubleArrayOf(sample)
        filter.process(frame, level, bass)
        sample to frame[0]
    }

    @Test fun changesTheBassAndTheRestApartWithoutClippingOrSteps() {
        assertTrue(play(60, 1.0, 1.0).all { (before, after) -> before == after }, "A song outside a mix must stay as it is")
        val held = play(60, 0.3, 1.0)
        val gone = play(60, 0.3, 0.0)
        for (sound in listOf(held, gone).map { sound -> sound.map { it.second } }) {
            assertTrue(sound.all { abs(it) < 1 }, "The bass would be cut off at its peaks: ${sound.maxOf(::abs)}")
            assertTrue(sound.windowed(3).all { (a, b, c) -> abs(a - 2 * b + c) < 0.01 }, "The level changes in audible steps")
        }
        assertEquals(0.95, held.takeLast(4_800).maxOf { it.second }, 0.05, "The bass must keep its level while the rest is quieter")
        assertTrue(gone.takeLast(4_800).maxOf { it.second } < 0.02, "The bass must be gone")
        assertEquals(0.3 * 0.95, play(4_000, 0.3, 0.0).takeLast(4_800).maxOf { it.second }, 0.01, "Only the bass must be gone")
    }
}
