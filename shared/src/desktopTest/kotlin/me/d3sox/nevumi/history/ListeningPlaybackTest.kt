package me.d3sox.nevumi.history

import me.d3sox.nevumi.testing.*
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.playback.RepeatMode
import me.d3sox.nevumi.queue.PlaybackQueue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.test.*

class ListeningPlaybackTest {
    @Test
    fun repeatingTheSameQueueOccurrenceCreatesTwoListensAndTwoPlays() = withLibrary {
        val track = library.importTrack(TrackMetadata("Northern Light", durationMs = 3_000),
            TrackSource("local", SourceKind.LOCAL, northernLight.toString()))
        val history = ListeningHistory(store, library)
        val player = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), listeningHistory = history).closing()
        player.awaitStartup()
        player.playTrack(track.id).join()
        player.setQueueRepeat(RepeatMode.ONE, playCount = 2).join()
        withTimeout(9_000) { player.state.first { it.playback.ended && it.listens.size == 2 && it.listens.all { event -> event.ended } } }
        player.closeAndJoin()
        val events = history.all()
        assertEquals(2, events.size)
        assertEquals(2, events.map { it.playbackId }.toSet().size)
        assertEquals(setOf(track.id), events.map { it.trackId }.toSet())
        // The null output decodes the repeat before the first pass is over, so only the total is exact enough.
        assertTrue(events.sumOf { it.listenedMs } in 4_000..7_000, "Recorded listens: $events")
        assertEquals(2, history.statistics().getValue(track.id).playCount)
    }
}
