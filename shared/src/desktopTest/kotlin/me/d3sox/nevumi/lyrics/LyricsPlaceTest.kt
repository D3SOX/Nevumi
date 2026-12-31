package me.d3sox.nevumi.lyrics

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.d3sox.nevumi.playback.PlaybackStatus
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class LyricsPlaceTest {
    @Test fun changesOnTimeBetweenReportedPositionsAndIgnoresTheirJitterButNotASeek() = runTest {
        val lyrics = Lyrics(LyricsSource.EMBEDDED, listOf(LyricLine(1_000, "One"),
            LyricLine(2_000, "Two words", listOf(LyricWord(2_000, "Two "), LyricWord(2_100, "words")))))
        val status = MutableStateFlow(PlaybackStatus(positionMs = 900, playing = true, speed = 2.0))
        val places = mutableListOf<Pair<Long, LyricsPlace>>()
        backgroundScope.launch { status.lyricsPlace(lyrics).collect { places += currentTime to it } }
        runCurrent()
        // Twice the speed reaches the line 100 ms ahead after 50 ms.
        advanceTimeBy(60)
        assertEquals(listOf(0L to LyricsPlace(-1, -1), 50L to LyricsPlace(0, -1)), places)
        // A report just short of the line doesn't take it back.
        status.value = status.value.copy(positionMs = 990)
        advanceTimeBy(600)
        assertEquals(listOf(LyricsPlace(1, 0), LyricsPlace(1, 1)), places.drop(2).map { it.second })
        status.value = status.value.copy(positionMs = 1_000)
        runCurrent()
        assertEquals(LyricsPlace(0, -1), places.last().second)
        // Reports only go forward while a song plays, so one behind the last is a seek, even a short one.
        status.value = status.value.copy(positionMs = 2_050)
        runCurrent()
        assertEquals(LyricsPlace(1, 0), places.last().second)
        status.value = status.value.copy(positionMs = 1_850)
        runCurrent()
        assertEquals(LyricsPlace(0, -1), places.last().second)
        // Seeking to a line can land a little before it, which doesn't take it back either.
        status.value = status.value.copy(positionMs = 2_000)
        runCurrent()
        status.value = status.value.copy(positionMs = 1_975)
        runCurrent()
        assertEquals(LyricsPlace(1, 0), places.last().second)
        // A paused song stays where it is.
        status.value = status.value.copy(positionMs = 1_500, playing = false)
        runCurrent()
        val before = places.size
        advanceTimeBy(5_000)
        assertEquals(before, places.size)
    }
}
