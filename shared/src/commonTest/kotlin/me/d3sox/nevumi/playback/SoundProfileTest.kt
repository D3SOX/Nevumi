package me.d3sox.nevumi.playback

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SoundProfileTest {
    /** Drum hits at [beats], in parts of a bar, under a held [note]. */
    private fun listen(bpm: Double, beats: List<Double>, note: Double, rate: Int = 16_000, seconds: Int = 40): SoundProfile? {
        val samples = FloatArray(seconds * rate) { (0.1 * sin(2 * PI * note * it / rate)).toFloat() }
        val noise = Random(3)
        val bar = 4 * 60 / bpm
        for (number in 0 until (seconds / bar).toInt()) for (beat in beats) {
            val start = ((number + beat) * bar * rate).toInt()
            for (index in 0 until rate / 8) if (start + index < samples.size) samples[start + index] += ((noise.nextFloat() - 0.5f) * exp(-30.0 * index / rate)).toFloat()
        }
        return SoundListener(rate).apply { add(samples) }.finish()
    }
    private val straight = listOf(0.0, 0.25, 0.5, 0.75)
    private val broken = listOf(0.0, 0.1875, 0.375, 0.625, 0.8125)

    @Test fun songsWithTheSameGrooveAreCloser() {
        val profiles = mapOf("seed" to listen(130.0, straight, 220.0)!!, "same" to listen(132.0, straight, 330.0)!!, "broken" to listen(130.0, broken, 220.0)!!,
            "slow" to listen(84.0, broken, 220.0)!!)
        val space = SoundSpace(profiles)
        assertEquals("same", space.closest("seed", 3) { true }.first())
        assertEquals(listOf("slow"), space.closest("seed", 3) { it == "slow" })
        assertEquals(emptyList(), space.closest("unknown", 3) { true })
    }

    @Test fun survivesStoring() {
        val profile = assertNotNull(listen(120.0, straight, 220.0))
        val stored = assertNotNull(SoundProfile.decode(profile.encode()))
        for (index in profile.tone.indices) assertEquals(profile.tone[index], stored.tone[index], 0.005f)
        for (index in profile.rhythm.indices) assertEquals(profile.rhythm[index], stored.rhythm[index], 0.005f)
        assertContentEquals(stored.rhythm, SoundProfile.decode(stored.encode())!!.rhythm)
        assertNull(SoundProfile.decode("no profile"))
    }

    @Test fun needsEnoughSound() {
        assertNull(listen(120.0, straight, 220.0, seconds = 5))
        assertNotNull(SoundListener(16_000).apply { add(FloatArray(16_000 * 30)) }.finish(), "Silence is a sound like any other")
    }
}
