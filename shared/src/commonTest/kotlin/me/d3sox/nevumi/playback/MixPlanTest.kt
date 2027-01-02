package me.d3sox.nevumi.playback

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MixPlanTest {
    private val aMinor = MusicalKey(9, minor = true)
    private val eFlatMinor = MusicalKey(3, minor = true)

    /** A song of [beats] beats that starts at 0. */
    private fun song(bpm: Double, beats: Int = 640, key: MusicalKey? = null, introBeats: Int = 0, outroBeats: Int = 0, bassIn: Int = 0, bassOut: Int = 0,
        introMs: Double = 0.0, phraseRest: Int = 0, bare: Int = 0, drumless: Int = 0) = (60_000 / bpm).let { beat ->
        SongRhythm(key, BeatGrid(beat, introMs, introMs + beats * beat, introBeats, outroBeats, bassIn, bassOut, phraseRest, bareBeats = bare, drumlessBeats = drumless))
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
        assertEquals(32.0, assertNotNull(planMix(song(128.0), song(128.0))).beats(128.0), 0.01)
        assertEquals(64.0, assertNotNull(planMix(song(128.0, outroBeats = 64), song(128.0, introBeats = 64))).beats(128.0), 0.01)
        // A long intro is worth waiting for the bass, but not next to a melody that clashes.
        val late = song(128.0, bassIn = 48, key = aMinor)
        assertEquals(48.0, assertNotNull(planMix(song(128.0, key = aMinor), late)).beats(128.0), 0.01)
        assertEquals(32.0, assertNotNull(planMix(song(128.0, key = eFlatMinor), late)).beats(128.0), 0.01)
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

    @Test fun handsOverTheMelodyApartFromTheBass() {
        fun melody(out: SongRhythm, next: SongRhythm) = assertNotNull(planMix(out, next)).let { (it.melodySwapMs - it.joinMs) / out.beats!!.beatMs }
        assertEquals(32.0, melody(song(128.0), song(128.0)), 0.01, "The melody of the outgoing song goes on over the other bass")
        assertEquals(8.0, melody(song(128.0, outroBeats = 32), song(128.0)), 0.01, "Drums without a melody leave room for the other one")
        val drop = song(128.0, key = aMinor, introBeats = 48, bassIn = 48)
        assertEquals(24.0, melody(song(128.0, key = aMinor), drop), 0.01, "The incoming song builds up to its bass")
        val clash = melody(song(128.0, key = eFlatMinor), song(128.0, key = aMinor, introBeats = 32, bassIn = 32))
        assertEquals(16.0, clash, 0.01)
        assertEquals(32.0, melody(song(128.0), song(128.0, introBeats = 32, bassIn = 32, bare = 32)), 0.01, "Next to nothing cannot replace a melody")
    }

    @Test fun oneSongHasEachPartAtATimeAndNothingJumps() {
        val even = assertNotNull(planMix(song(128.0), song(128.0)))
        val calm = assertNotNull(planMix(song(128.0, outroBeats = 32), song(128.0)))
        val drop = assertNotNull(planMix(song(128.0), song(128.0, introBeats = 32, bassIn = 32)))
        val within = assertNotNull(planMix(song(128.0, outroBeats = 64), song(128.0, introBeats = 64, bassIn = 16)))
        val early = assertNotNull(planMix(song(128.0, outroBeats = 32, bassOut = 32), song(128.0)))
        for (plan in listOf(even, calm, drop, within, early)) {
            assertEquals(MixLevels(MixSound.WHOLE, MixSound.SILENT), plan.levels(plan.joinMs))
            val after = plan.levels(plan.silentMs)
            assertEquals(listOf(0.0, 0.0, 0.0, 0.0), after.outgoing.run { listOf(bass, middle, treble, echo) })
            assertEquals(MixSound.WHOLE, after.incoming)
            // The incoming song may only be on the beat a little later.
            for (openedAt in listOf(plan.joinMs, plan.joinMs + 1_700)) {
                val levels = generateSequence(plan.joinMs) { it + 10 }.takeWhile { it <= plan.silentMs }.map { plan.levels(it, openedAt) }.toList()
                for ((out, next) in levels) {
                    if (plan != drop && plan != within) assertTrue(out.bass + next.bass <= 1 + 1e-6, "Two basses at once: $out $next")
                    assertTrue(out.middle + next.middle <= 1.25, "Two melodies at once: $out $next")
                    assertTrue(out.treble + next.treble <= 1.3, "Both songs together overload the output: $out $next")
                }
                assertEquals(plan.levels(openedAt, openedAtMs = null), plan.levels(openedAt, openedAt), "The outgoing song jumps when the other one opens")
                for (song in listOf(MixLevels::outgoing, MixLevels::incoming)) for (part in listOf(MixSound::bass, MixSound::middle, MixSound::treble))
                    assertTrue(levels.map { part(song(it)) }.zipWithNext().all { (a, b) -> abs(b - a) < 0.07 }, "${song.name} ${part.name} jumps in $plan")
            }
            // A song whose beat has not been matched yet stays silent and leaves everything to the other one.
            assertEquals(MixLevels(MixSound.WHOLE, MixSound.SILENT), plan.levels(plan.handOverMs, openedAtMs = null))
        }
        val melodyOverBass = even.levels(even.endMs - 10 * 60_000 / 128.0)
        assertTrue(melodyOverBass.outgoing.run { middle > 0.6 && bass == 0.0 } && melodyOverBass.incoming.run { middle < 0.35 && bass > 0.7 }, "$melodyOverBass")
        val drumsUnderMelody = drop.levels(drop.endMs - 10 * 60_000 / 128.0)
        assertTrue(drumsUnderMelody.outgoing.run { middle < 0.35 && bass > 0.7 } && drumsUnderMelody.incoming.middle > 0.7, "$drumsUnderMelody")
    }

    @Test fun cutsOnAPhraseWhenTheBeatsCannotBeMatched() {
        val beat = 60_000 / 128.0
        val plan = assertNotNull(planMix(song(128.0, outroBeats = 32), song(150.0, introMs = 200.0)))
        assertFalse(plan.matched)
        assertEquals(608.0, plan.endMs / beat, 1e-6, "The cut comes where the outro begins")
        assertEquals(200.0, plan.incomingAt(plan.endMs), 1e-6, "The first phrase of the next song starts right there")
        assertEquals(0.0, plan.incomingAt(plan.startMs), 1e-6)
        assertEquals(MixSound.WHOLE, plan.levels(plan.startMs, openedAtMs = null).incoming, "Nothing of its first sound may be missing")
        val (before, at, after) = listOf(-9.0, -0.5, 0.5).map { plan.levels(plan.endMs + it * beat, openedAtMs = null).outgoing }
        assertEquals(1.0, before.run { minOf(bass, middle, treble) })
        assertTrue(at.bass < 0.1 && at.middle == 1.0 && at.echo > 0.8, "The bass goes first, and an echo sets in: $at")
        assertEquals(0.0, maxOf(after.bass, after.middle, after.treble))
        // A last hit right after the final phrase falls together with the first beat of the next song.
        assertEquals(640.0, assertNotNull(planMix(song(128.0, beats = 644, phraseRest = 4), song(150.0))).endMs / beat, 1e-6)
        assertEquals(620.0, assertNotNull(planMix(song(128.0), song(150.0), soundEndMs = 620 * beat)).endMs / beat, 1e-6, "Silence is not waited for")
        assertEquals(700.0, assertNotNull(planMix(song(128.0), SongRhythm(), soundStartMs = 700.0)).let { it.incomingAt(it.endMs) }, 1e-6)
        assertEquals(32 * 400.0, assertNotNull(planMix(song(128.0), song(150.0, bare = 48))).let { it.incomingAt(it.endMs) }, 1e-6)
        assertEquals(16 * 750.0, assertNotNull(planMix(song(128.0), song(80.0, bare = 48))).let { it.incomingAt(it.endMs) }, 1e-6, "No more than 15 s are skipped")
    }

    @Test fun neverMixesOverTheSilenceAfterASong() {
        for (quietBeats in 0..60 step 4) for (outro in listOf(0, 40, 64)) for (introMs in listOf(-2_000.0, 0.0)) {
            val out = song(120.0, outroBeats = outro, bassOut = outro)
            val end = 320_000.0 - quietBeats * 500
            val plan = assertNotNull(planMix(out, song(120.0, introMs = introMs), soundEndMs = end))
            assertTrue(plan.endMs <= end + 125, "The sound ends at $end: $plan")
        }
    }

    @Test fun playsAnIntroWithoutDrumsOverTheDrumsOfAnotherTempo() {
        val beat = 60_000 / 128.0
        val plan = assertNotNull(planMix(song(128.0), song(150.0, drumless = 32, bassIn = 64)))
        assertEquals(640 * beat, plan.endMs, 1e-6)
        assertEquals(0.0 to 16 * 400.0, plan.incomingAt(plan.joinMs) to plan.incomingAt(plan.endMs), "Only the last phrase of a full song makes room")
        val (out, next) = plan.levels(plan.joinMs + 5 * beat + (plan.endMs - plan.joinMs) / 4)
        assertTrue(out.bass > 0.5 && out.middle < 0.4 && next.middle > 0.6, "$out $next")
        assertEquals(32 * 400.0, assertNotNull(planMix(song(128.0, outroBeats = 32), song(150.0, drumless = 32, bassIn = 64))).let { it.endMs - it.joinMs }, 1e-6)
        val faint = assertNotNull(planMix(song(128.0), song(150.0, drumless = 16, bare = 16, bassIn = 64)))
        assertEquals(faint.endMs, faint.melodySwapMs, "Next to nothing cannot replace a melody")
        for (introMs in -6_400..0 step 400) planMix(song(128.0), song(150.0, drumless = 16, introMs = introMs.toDouble()))!!.let {
            assertEquals(MixSound.WHOLE, it.levels(it.endMs + 8 * beat).incoming)
            assertTrue(it.levels(it.endMs).incoming.middle > 0.75, "The outgoing song is gone before the other one is there: $it")
            assertTrue(it.joinMs == it.endMs || it.levels(it.joinMs).outgoing == MixSound.WHOLE, "The outgoing song jumps: $it")
        }
        val cut = assertNotNull(planMix(song(128.0), song(150.0, drumless = 32, bare = 32, introMs = -5_600.0)))
        assertEquals(7_200.0, cut.incomingAt(cut.endMs), 1e-6, "The opening with next to nothing in it is left out")
    }

    @Test fun shortensTheMixWhenTheListenerSkipsAheadAndGivesUpWhenNoTimeIsLeft() {
        val out = song(128.0, key = aMinor)
        val whole = assertNotNull(planMix(out, song(128.0, key = aMinor)))
        val late = assertNotNull(planMix(out, song(128.0, key = aMinor), fromMs = whole.joinMs + 1_000))
        assertEquals(16.0, late.beats(128.0), 0.01)
        assertFalse(assertNotNull(planMix(out, song(128.0, key = aMinor), fromMs = whole.endMs - 5_000)).matched, "There is still time for a cut")
        assertNull(planMix(out, song(128.0, key = aMinor), fromMs = whole.endMs - 2_000))
    }

    @Test fun matchesOnlyBeatsThatGoTogether() {
        fun matched(out: SongRhythm, next: SongRhythm) = planMix(out, next)?.matched
        assertEquals(true, matched(song(128.0), song(138.0)))
        assertEquals(false, matched(song(128.0), song(139.0)))
        assertEquals(true, matched(song(140.0), song(70.0)), "Half time still falls on the beat")
        assertEquals(false, matched(song(128.0), SongRhythm(aMinor)))
        assertNull(matched(SongRhythm(aMinor), song(128.0)), "Nobody knows where to cut a song without a beat")
        assertEquals(false, matched(song(128.0, beats = 40), song(128.0)), "A short song would be mixed away")
    }
}
