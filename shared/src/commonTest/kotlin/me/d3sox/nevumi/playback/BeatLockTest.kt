package me.d3sox.nevumi.playback

import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue

class BeatLockTest {
    /** Plays a song that starts [startMs] ahead, in a decoder where a new tempo is heard after [latencyMs]; returns its error every 25 ms. */
    private fun play(startMs: Double, latencyMs: Double, seconds: Int = 8, noiseMs: Double = 0.0, audibleAfterMs: Double = Double.MAX_VALUE,
        disturb: (Int) -> Double = { 0.0 }): Pair<List<Double>, List<Double>> {
        val lock = BeatLock(latencyMs, startedAtMs = 0.0)
        val random = Random(5)
        val asked = ArrayDeque<Pair<Double, Double>>()
        var heard = 1.0
        var error = startMs
        val errors = ArrayList<Double>()
        val tempos = ArrayList<Double>()
        for (tick in 0 until seconds * 40) {
            val now = tick * 25.0
            while (asked.isNotEmpty() && asked.first().first <= now) heard = asked.removeFirst().second
            error += (heard - 1) * 25 + disturb(tick)
            val tempo = lock.correct(error + (random.nextDouble() - 0.5) * 2 * noiseMs, now, audible = now >= audibleAfterMs)
            asked.addLast(now + latencyMs to tempo)
            errors += error
            tempos += tempo
        }
        return errors to tempos
    }

    @Test fun bringsALateOrEarlySongOntoTheBeatBeforeItIsHeard() {
        for (latency in listOf(50.0, 250.0, 700.0)) for (start in listOf(-200.0, -40.0, 15.0, 120.0)) {
            val (errors, _) = play(start, latency)
            val settled = errors.drop(4 * 40)
            assertTrue(settled.all { abs(it) <= 5 }, "Started $start ms off with $latency ms latency, it is still ${settled.maxBy(::abs)} ms off after four seconds")
        }
    }

    @Test fun leavesASongAloneThatIsOnTheBeatHoweverRoughlyItsPositionIsKnown() {
        val (errors, tempos) = play(1.0, 250.0, noiseMs = 3.5)
        assertTrue(tempos.all { it == 1.0 }, "Uncertain readings changed the tempo: ${tempos.filter { it != 1.0 }}")
        assertTrue(errors.all { it == 1.0 })
    }

    @Test fun correctsAStutterInAudibleMusicGently() {
        val (errors, tempos) = play(0.0, 250.0, seconds = 12, audibleAfterMs = 1_000.0) { tick -> if (tick == 160) -60.0 else 0.0 }
        assertTrue(tempos.drop(160).all { abs(it - 1) <= 0.0401 }, "The correction would be heard: ${tempos.maxBy { abs(it - 1) }}")
        assertTrue(errors.drop(9 * 40).all { abs(it) <= 5 }, "The songs stayed apart: ${errors.last()} ms")
    }

    @Test fun slowsAFastCorrectionDownOnceTheSongIsHeard() {
        val (errors, tempos) = play(-200.0, 250.0, seconds = 12, audibleAfterMs = 700.0)
        assertTrue(tempos.take(28).any { it > 1.2 } && tempos.drop(28).all { abs(it - 1) <= 0.0401 }, "The correction would be heard: ${tempos.drop(28).max()}")
        assertTrue(errors.drop(10 * 40).all { abs(it) <= 5 }, "The songs stayed apart: ${errors.last()} ms")
    }
}
