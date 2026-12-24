package me.d3sox.nevumi.queue

import me.d3sox.nevumi.playback.BeatGrid
import me.d3sox.nevumi.playback.MusicalKey
import me.d3sox.nevumi.playback.SongRhythm
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MixOrderTest {
    private fun rhythm(bpm: Double, tonic: Int? = null) = SongRhythm(tonic?.let { MusicalKey(it, minor = false) }, BeatGrid(60_000 / bpm, 0.0, 300_000.0))

    @Test fun movesThroughTheTemposInsteadOfJumpingBackAndForth() {
        val songs = listOf(140.0, 126.0, 134.0, 128.0, 137.0, 131.0)
        assertEquals(songs.sorted(), mixOrder(rhythm(125.0), songs) { rhythm(it) })
        assertEquals(songs.sortedDescending(), mixOrder(rhythm(141.0), songs) { rhythm(it) })
    }

    @Test fun prefersFittingKeysAtTheSameTempo() {
        // C, F sharp and G: C and G share all but one note.
        assertEquals(listOf(0, 7, 6), mixOrder(rhythm(128.0, 0), listOf(6, 0, 7)) { rhythm(128.0, it) })
    }

    @Test fun hearsAKeyAsTheMatchedTempoShiftsIt() {
        // Played as fast as the first song, 135.6 BPM sounds a semitone lower: the B becomes a B flat and the D flat a C.
        assertEquals(listOf(1, 11), mixOrder(rhythm(128.0, 0), listOf(11, 1)) { rhythm(135.6, it) })
    }

    @Test fun keepsEverySongAndLeavesUnknownOnesAtTheEnd() {
        val songs = listOf("quiet", "130", "speech", "128", "129")
        val order = mixOrder(rhythm(127.0), songs) { it.toDoubleOrNull()?.let(::rhythm) ?: if (it == "quiet") SongRhythm() else null }
        assertEquals(listOf("128", "129", "130", "quiet", "speech"), order)
        assertEquals(songs, mixOrder(null, songs) { null }, "Without any known beat the order stays")
    }

    @Test fun leavesNoMisfitForTheEnd() {
        // Always taking the nearest song would play 131 first and jump from 136 to 126.
        assertEquals(listOf(133.0, 136.0, 131.0, 126.0, 122.0), mixOrder(rhythm(130.0), listOf(131.0, 122.0, 133.0, 136.0, 126.0)) { rhythm(it) })
    }

    @Test fun sortsALongQueueQuickly() {
        val random = kotlin.random.Random(1)
        for (count in listOf(300, 5_000)) {
            val songs = List(count) { rhythm(110 + random.nextDouble() * 60, random.nextInt(12)) }
            val time = kotlin.time.measureTime { assertEquals(songs.toSet(), mixOrder(songs[0], songs) { it }.toSet()) }
            assertTrue(time.inWholeSeconds < 5, "Sorting $count songs took $time")
        }
    }
}
