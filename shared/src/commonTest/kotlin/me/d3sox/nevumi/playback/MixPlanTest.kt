package me.d3sox.nevumi.playback

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MixPlanTest {
    private val aMinor = MusicalKey(9, minor = true)

    /** A song of [beats] beats that starts at 0. */
    private fun song(bpm: Double, beats: Int = 640, key: MusicalKey? = null, introBeats: Int = 0, outroBeats: Int = 0, bassIn: Int = 0, bassOut: Int = 0,
        introMs: Double = 0.0, phraseRest: Int = 0, bare: Int = 0) = (60_000 / bpm).let { beat ->
        SongRhythm(key, BeatGrid(beat, introMs, introMs + beats * beat, introBeats, outroBeats, bassIn, bassOut, phraseRest, bareBeats = bare))
    }

    private fun MixPlan.beats(bpm: Double) = (endMs - joinMs) / (60_000 / bpm)

    @Test fun putsTheBeatsOfBothSongsTogetherForTheWholeMix() {
        val out = song(128.0)
        val next = song(132.0, introMs = 400.0)
        val plan = assertNotNull(planMix(out, next))
        val outBeat = out.beats!!.beatMs
        val nextBeat = next.beats!!.beatMs
        for (beat in 0..16) assertEquals(400 + beat * nextBeat, plan.incomingAt(plan.joinMs + beat * outBeat), 1e-6)
        // Both songs give way by the same share, so they play at one tempo between their own.
        assertEquals(128 * plan.outgoingTempo, 132 * plan.outgoingTempo * plan.stretch, 1e-9)
        assertEquals(0.0, plan.incomingAt(plan.startMs), 1e-6, "The incoming song plays from its very beginning")
    }

    @Test fun startsWithAPhraseOfTheOutgoingSong() {
        val plan = assertNotNull(planMix(song(120.0, beats = 648, phraseRest = 8), song(120.0)))
        assertEquals(0.0, plan.joinMs / 500 % 16, 1e-6)
        assertEquals(648 * 500.0, plan.endMs, 1e-6)
    }

    @Test fun waitsWithASongThatStartsInTheMiddleOfAPhrase() {
        // Its first phrase would have started four beats before the file.
        val plan = assertNotNull(planMix(song(120.0), song(120.0, introMs = -2_000.0)))
        assertEquals(4.0, plan.joinMs / 500 % 16, 1e-6)
        assertEquals(0.0, plan.incomingAt(plan.joinMs), 1e-6)
    }

    @Test fun givesCalmPartsAndFittingKeysMoreTime() {
        assertEquals(16.0, assertNotNull(planMix(song(128.0), song(128.0))).beats(128.0), 0.01)
        assertEquals(32.0, assertNotNull(planMix(song(128.0, key = aMinor), song(128.0, key = aMinor))).beats(128.0), 0.01)
        assertEquals(16.0, assertNotNull(planMix(song(128.0, key = aMinor), song(128.0, key = MusicalKey(3, minor = true)))).beats(128.0), 0.01)
        assertEquals(64.0, assertNotNull(planMix(song(128.0, outroBeats = 64), song(128.0, introBeats = 64))).beats(128.0), 0.01)
        // A long intro is worth waiting for the bass, but not next to a melody that clashes.
        val late = song(128.0, bassIn = 48, key = aMinor)
        assertEquals(48.0, assertNotNull(planMix(song(128.0, key = aMinor), late)).beats(128.0), 0.01)
        assertEquals(16.0, assertNotNull(planMix(song(128.0, key = MusicalKey(3, minor = true)), late)).beats(128.0), 0.01)
        // Slow songs would overlap for most of a minute.
        assertTrue(assertNotNull(planMix(song(90.0, outroBeats = 64), song(90.0, introBeats = 64))).let { it.endMs - it.joinMs } <= 32_000)
    }

    @Test fun leavesOutWhatIsLeftOfALongOutro() {
        val next = song(128.0)
        fun join(out: SongRhythm, fromBeats: Int = 0) = assertNotNull(planMix(out, next, fromMs = fromBeats * out.beats!!.beatMs)).let { plan ->
            assertEquals(32.0, plan.beats(128.0), 0.01)
            640 - plan.joinMs / out.beats.beatMs
        }
        val long = song(128.0, outroBeats = 64)
        assertEquals(64.0, join(long), 1e-6, "The mix begins with the outro")
        assertEquals(48.0, join(long, fromBeats = 580), 1e-6, "A listener who skips into the outro hears the next phrase that is left")
        assertEquals(80.0, join(song(128.0, outroBeats = 128)), 1e-6, "Only so much of a song is left out")
        val slow = song(90.0, beats = 320, outroBeats = 128)
        assertEquals(48.0, 320 - assertNotNull(planMix(slow, song(90.0))).joinMs / slow.beats!!.beatMs, 1e-6, "A short song loses less")
        assertEquals(32.0, join(song(128.0, outroBeats = 64, bassOut = 64)), 1e-6, "A quiet ending is no part for DJs and plays to its end")
        assertEquals(64.0, join(song(128.0, outroBeats = 64, bassOut = 32)), 1e-6, "The mix takes the part that still has a bass")
    }

    @Test fun skipsAnEmptyOpeningOnlyWhenTheBassWouldComeLongAfterTheMix() {
        val out = song(128.0, outroBeats = 64)
        fun opening(next: SongRhythm) = assertNotNull(planMix(out, next)).let { it.incomingAt(it.joinMs) / next.beats!!.beatMs }
        assertEquals(16.0, opening(song(128.0, introBeats = 96, bassIn = 96, bare = 16)), 1e-6)
        assertEquals(0.0, opening(song(128.0, introBeats = 96, bassIn = 96)), 1e-6)
        assertEquals(0.0, opening(song(64.0, introBeats = 40, bassIn = 40, bare = 16)), 1e-6, "Half a phrase would be left over")
        assertEquals(16.0, opening(song(64.0, introBeats = 48, bassIn = 48, bare = 16)), 1e-6)
        assertEquals(0.0, opening(song(128.0, introBeats = 64, bassIn = 64, bare = 16)), 1e-6)
    }

    @Test fun endsTheMixWhereTheBassOfTheIncomingSongEnters() {
        val plan = assertNotNull(planMix(song(128.0), song(128.0, introBeats = 32, bassIn = 32)))
        assertEquals(32.0, plan.beats(128.0), 0.01)
        assertEquals(plan.endMs, plan.bassSwapMs, 1.0, "The outgoing song keeps its bass until the other one has its own")
        // A song whose bass left early hands over right there instead.
        val early = assertNotNull(planMix(song(128.0, outroBeats = 32, bassOut = 32), song(128.0)))
        assertEquals(early.joinMs, early.bassSwapMs, 1.0)
    }

    @Test fun keepsTheBassUntilTheIncomingSongIsHeardWell() {
        val plan = assertNotNull(planMix(song(128.0, outroBeats = 32), song(128.0, introBeats = 32, bassIn = 4)))
        assertEquals(16.0, (plan.bassSwapMs - plan.joinMs) / (60_000 / 128.0), 0.01)
    }

    @Test fun oneSongHasTheBassAtATimeAndNothingJumpsOrTurnsDull() {
        val drop = assertNotNull(planMix(song(128.0), song(128.0, introBeats = 32, bassIn = 32)))
        val within = assertNotNull(planMix(song(128.0, outroBeats = 64), song(128.0, introBeats = 64, bassIn = 16)))
        val early = assertNotNull(planMix(song(128.0, outroBeats = 32, bassOut = 32), song(128.0)))
        for (plan in listOf(assertNotNull(planMix(song(128.0), song(128.0))), drop, within, early)) {
            assertEquals(MixLevels(1.0, 0.0, 1.0, 0.0), plan.levels(plan.joinMs))
            val after = plan.levels(plan.endMs)
            for ((expected, level) in listOf(0.0 to after.outgoing, 0.0 to after.outgoingBass, 1.0 to after.incoming, 1.0 to after.incomingBass))
                assertEquals(expected, level, 1e-6)
            // The incoming song may only be on the beat a little later.
            for (openedAt in listOf(plan.joinMs, plan.joinMs + 1_700)) {
                val levels = generateSequence(plan.joinMs) { it + 10 }.takeWhile { it <= plan.endMs }.map { plan.levels(it, openedAt) }.toList()
                for (level in levels) {
                    assertTrue(level.outgoing + level.incoming <= 1.3, "Both songs together overload the output: $level")
                    assertTrue(level.outgoingBass <= 1.25 * level.outgoing + 1e-6, "The kick drum turns dull: $level")
                }
                if (plan != drop && plan != within) {
                    assertTrue(levels.all { it.outgoingBass + it.incomingBass <= 1 + 1e-6 }, "Two basses at once in $plan")
                    // The change takes two beats.
                    val change = maxOf(plan.bassSwapMs - 2 * 60_000 / 128.0, openedAt)
                    assertEquals(0.0, plan.levels(change, openedAt).incomingBass, 1e-6, "The incoming bass is heard before its turn in $plan")
                }
                assertEquals(plan.levels(openedAt, openedAtMs = null), plan.levels(openedAt, openedAt), "The outgoing song jumps when the other one opens")
                for (part in listOf(MixLevels::outgoing, MixLevels::incoming, MixLevels::outgoingBass, MixLevels::incomingBass))
                    assertTrue(levels.map(part).zipWithNext().all { (a, b) -> abs(b - a) < 0.05 }, "${part.name} jumps in $plan")
            }
            // A song that is heard this late already has its bass.
            if (plan != drop) for (position in generateSequence(plan.latestOpeningMs) { it + 10 }.takeWhile { it <= plan.endMs })
                assertTrue(plan.levels(position, plan.latestOpeningMs).let { it.outgoingBass + it.incomingBass } <= 1 + 1e-6, "Two basses at once in $plan")
            // A song whose beat has not been matched yet stays silent and leaves the bass to the other one.
            assertEquals(0.0 to 0.0, plan.levels(plan.handOverMs, openedAtMs = null).let { it.incoming to it.incomingBass })
        }
    }

    @Test fun shortensTheMixWhenTheListenerSkipsAheadAndGivesUpWhenNoTimeIsLeft() {
        val out = song(128.0, key = aMinor)
        val whole = assertNotNull(planMix(out, song(128.0, key = aMinor)))
        val late = assertNotNull(planMix(out, song(128.0, key = aMinor), fromMs = whole.joinMs + 1_000))
        assertEquals(16.0, late.beats(128.0), 0.01)
        assertNull(planMix(out, song(128.0, key = aMinor), fromMs = whole.endMs - 2_000))
    }

    @Test fun leavesSongsAloneThatDoNotGoTogether() {
        assertNotNull(planMix(song(128.0), song(138.0)))
        assertNull(planMix(song(128.0), song(139.0)))
        assertNotNull(planMix(song(140.0), song(70.0)), "Half time still falls on the beat")
        assertNull(planMix(song(128.0), SongRhythm(aMinor)))
        assertNull(planMix(song(128.0, beats = 40), song(128.0)), "A short song would be mixed away")
    }
}
