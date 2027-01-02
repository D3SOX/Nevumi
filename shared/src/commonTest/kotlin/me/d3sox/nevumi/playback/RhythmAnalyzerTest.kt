package me.d3sox.nevumi.playback

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RhythmAnalyzerTest {
    /** A dance track: a kick on each beat, claps on the second and fourth, loud off-beat hi-hats, and a bass line and chords between intro and outro.
     * With a [calmShare], these keep the bass line and that share of everything else. */
    private fun danceTrack(bpm: (Double) -> Double, bars: Int = 40, rate: Int = 8_000, startMs: Int = 0, calmBars: Int = 8, calmShare: Double? = null,
        chord: List<Double> = listOf(220.0, 261.63, 329.63)): FloatArray {
        val beats = ArrayList<Double>()
        var time = startMs / 1_000.0
        repeat(bars * 4) { beats += time; time += 60 / bpm(time) }
        val samples = FloatArray((time * rate).toInt() + rate / 2)
        val noise = Random(7)
        fun add(at: Double, seconds: Double, sound: (Double) -> Double) {
            val first = (at * rate).toInt()
            for (index in 0 until (seconds * rate).toInt()) if (first + index in samples.indices) samples[first + index] += sound(index / rate.toDouble()).toFloat()
        }
        beats.forEachIndexed { beat, at ->
            val length = 60 / bpm(at)
            val main = beat / 4 in calmBars until bars - calmBars
            val share = if (main) 1.0 else calmShare ?: 1.0
            add(at, 0.2) { 0.5 * sin(2 * PI * (50 * it + 3.3 * (1 - exp(-30 * it)))) * exp(-12 * it) + 0.3 * (noise.nextDouble() - 0.5) * exp(-300 * it) }
            if (beat % 2 == 1) add(at, 0.1) { share * 0.4 * (noise.nextDouble() - 0.5) * exp(-35 * it) }
            add(at + length / 2, 0.05) { share * 0.35 * (noise.nextDouble() - 0.5) * exp(-80 * it) }
            if (main || calmShare != null) {
                add(at + length / 2, length * 0.45) { 0.25 * sin(2 * PI * chord[0] / 4 * it) }
                chord.forEach { note -> add(at, length * 0.95) { share * 0.08 * sin(2 * PI * note * it) } }
            }
        }
        return samples
    }

    private fun analyze(samples: FloatArray, rate: Int = 8_000) = RhythmAnalyzer(rate.toDouble()).apply {
        // Decoders deliver chunks of any size.
        samples.toList().chunked(5_003).forEach { add(it.toFloatArray()) }
    }.finish()

    @Test fun findsTheTempoTheKicksTheBarsAndTheCalmParts() {
        val beats = assertNotNull(analyze(danceTrack({ 126.0 }, startMs = 350)).beats)
        assertEquals(126.0, 60_000 / beats.beatMs, 0.02)
        assertEquals(350.0, beats.introMs, 12.0, "The first bar starts on the first kick, not on the hi-hat half a beat later")
        assertEquals(350 + 160 * 60_000 / 126.0, beats.outroMs, 12.0)
        assertEquals(32 to 32, beats.introBeats to beats.outroBeats)
        assertEquals(0, beats.outroPhraseBeats)
    }

    @Test fun findsPartsForDjsThatOnlyLackALittle() {
        val beats = assertNotNull(analyze(danceTrack({ 126.0 }, bars = 56, calmBars = 16, calmShare = 0.75)).beats)
        assertEquals(64 to 64, beats.introBeats to beats.outroBeats, "$beats")
        assertEquals(0 to 0, beats.bassInBeats to beats.bassOutBeats, "$beats")
        assertEquals(0, assertNotNull(analyze(danceTrack({ 126.0 }, bars = 56, calmBars = 0)).beats).outroBeats, "A song that stays full has no outro")
    }

    @Test fun findsAnIntroWithoutDrums() {
        val drums = danceTrack({ 120.0 }, calmBars = 0)
        val pad = FloatArray(8_000 * 16) { (0.06 * (sin(2 * PI * 220 * it / 8_000) + sin(2 * PI * 330 * it / 8_000)) * (1 + 0.3 * sin(2 * PI * it / 16_000))).toFloat() }
        val beats = assertNotNull(analyze(pad + drums).beats)
        assertEquals(32, beats.drumlessBeats, "$beats")
        assertEquals(0, assertNotNull(analyze(danceTrack({ 126.0 })).beats).drumlessBeats, "Kicks and hi-hats without a bass line are drums")
    }

    @Test fun endsAfterALongQuietEndingButNotAfterAnEcho() {
        val track = danceTrack({ 120.0 }, bars = 32)
        fun ending(seconds: Int) = track + FloatArray(8_000 * seconds) { 0.03f * sin(2 * PI * 440 * it / 8_000).toFloat() }
        assertEquals(64_000.0, assertNotNull(analyze(ending(5)).beats).outroMs, 20.0)
        val long = assertNotNull(analyze(ending(24)).beats)
        assertEquals(88_000.0, long.outroMs, 2_100.0)
        assertTrue(long.bassOutBeats >= 44, "The next song may bring its bass during the quiet ending: $long")
    }

    @Test fun findsTheSameBeatAtEverySampleRate() {
        val grids = listOf(8_000, 44_100, 48_000).map { rate -> assertNotNull(analyze(danceTrack({ 140.0 }, bars = 24, rate = rate, calmBars = 4), rate).beats) }
        grids.forEach { grid ->
            assertEquals(140.0, 60_000 / grid.beatMs, 0.05)
            assertEquals(grids[0].introMs, grid.introMs, 4.0, "Songs at different sample rates must line up when they are mixed: $grids")
        }
    }

    @Test fun findsFastTempos() {
        for (bpm in listOf(160.0, 174.0)) assertEquals(bpm, 60_000 / assertNotNull(analyze(danceTrack({ bpm })).beats).beatMs, 0.05)
    }

    @Test fun namesTheKey() {
        assertEquals(MusicalKey(9, minor = true), analyze(danceTrack({ 128.0 })).key)
        assertEquals("Am", MusicalKey(9, minor = true).toString())
        assertEquals(MusicalKey(7, minor = false), analyze(danceTrack({ 128.0 }, chord = listOf(196.0, 246.94, 293.66))).key)
    }

    @Test fun reportsNoBeatWhereItIsNotSteady() {
        assertNull(analyze(danceTrack({ 120 + it / 4 })).beats, "A song that speeds up cannot be mixed on one tempo")
        val noise = Random(3)
        assertNull(analyze(FloatArray(8_000 * 60) { (noise.nextFloat() - 0.5f) * 0.2f }).beats)
        assertNull(analyze(FloatArray(8_000 * 60)).beats)
        assertNull(analyze(danceTrack({ 128.0 }, bars = 12, calmBars = 2)).beats, "A jingle is too short to mix")
    }

    @Test fun measuresKeysAroundTheCircleOfFifths() {
        val aMinor = MusicalKey(9, minor = true)
        assertEquals(0, aMinor.distance(aMinor))
        assertEquals(1, aMinor.distance(MusicalKey(0, minor = false)), "C major shares every note with A minor")
        assertEquals(1, aMinor.distance(MusicalKey(4, minor = true)))
        assertEquals(6, aMinor.distance(MusicalKey(3, minor = true)))
    }

    @Test fun treatsHalfAndDoubleTimeAsTheSameTempo() {
        assertTrue(abs(140.0.tempoRatio(70.0) - 1) < 1e-9)
        assertEquals(1.03, 100.0.tempoRatio(206.0), 1e-9)
        assertEquals(0.97, 100.0.tempoRatio(97.0), 1e-9)
    }
}
