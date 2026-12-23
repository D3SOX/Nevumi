package me.d3sox.nevumi.app

import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.playback.CrossfadePlaybackEngine
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.playback.RepeatMode
import me.d3sox.nevumi.queue.*
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.storage.openMusicStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class InterludeTest {
    private fun withPlayer(test: suspend (player: MusicController, stored: PlaybackQueue, songs: List<Track>) -> Unit) = runBlocking {
        val directory = Files.createTempDirectory("interlude")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val library = MusicLibrary(store)
        val audio = Path.of(System.getProperty("nevumi.testRoot"), "androidApp/src/androidTest/assets/fixture.flac").toString()
        val songs = (0..4).map { library.importTrack(TrackMetadata("Song $it"), TrackSource("local:$it", SourceKind.LOCAL, audio)) }
        val player = MusicController(library, PlaybackQueue(store), CrossfadePlaybackEngine { MpvPlaybackEngine("null") }, preferences = MusicPreferences(store))
        try {
            withTimeout(3_000) { player.state.first { it.started } }
            player.updatePreferences { it.copy(confirmNextUpInterruption = true) }.join()
            // A second queue on the same store sees what an app killed at that moment would start with.
            test(player, PlaybackQueue(store), songs)
            assertNull(player.state.value.error)
        } finally { player.closeAndJoin(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun anInterludeLeavesTheQueueAloneAndBringsItBackWhereItWas() = withPlayer { player, stored, songs ->
        player.playTrack(songs[0].id, songs.take(2).map { it.id }, 0).join(); player.pause().join()
        player.enqueue(songs[2].id, QueueAction.PLAY_NEXT).join()
        player.saveQueue("Mine").join()
        player.setQueueRepeat(RepeatMode.ALL).join()
        player.seek(150).join()
        withTimeout(3_000) { player.state.first { it.playback.positionMs == 150L && it.queue.positionMs == 150L } }
        val own = stored.snapshot()
        val saved = player.queue.saved()
        assertEquals(150, own.positionMs)

        player.playInterlude(listOf(songs[3].id, songs[4].id), "Review").join()
        assertNull(player.state.value.playbackConfirmation)
        assertEquals(songs[3].id, player.state.value.playback.trackId)
        assertTrue(player.state.value.playback.playWhenReady)
        player.skip(1).join()
        assertEquals(songs[4].id, player.state.value.queue.currentTrackId)
        assertEquals(own, stored.snapshot())

        player.endInterlude().join()
        assertEquals(own, player.state.value.queue)
        assertEquals(own.currentEntryId, player.state.value.playback.entryId)
        assertFalse(player.state.value.playback.playWhenReady)
        withTimeout(3_000) { player.engine.status.first { it.entryId == own.currentEntryId && it.positionMs == 150L } }
        assertEquals(own, stored.snapshot())
        assertEquals(saved, player.queue.saved())
    }

    @Test fun musicGoesOnAfterAnInterludeOnlyIfBothPlayed() = withPlayer { player, _, songs ->
        for (mute in listOf(false, true)) {
            player.playTrack(songs[0].id).join()
            player.setQueueRepeat(RepeatMode.ONE).join()
            player.playInterlude(listOf(songs[3].id), "Review").join()
            player.setQueueRepeat(RepeatMode.ONE).join()
            if (mute) player.pause().join()
            player.endInterlude().join()
            assertEquals(songs[0].id, player.state.value.playback.trackId)
            assertEquals(!mute, player.state.value.playback.playWhenReady)
        }
    }

    @Test fun anInterludeWithoutAQueueEndsInSilence() = withPlayer { player, _, songs ->
        player.playInterlude(listOf(songs[3].id), "Review").join()
        player.endInterlude().join()
        assertEquals(QueueSnapshot(), player.state.value.queue)
        withTimeout(3_000) { player.state.first { it.playback.trackId == null && !it.playback.playWhenReady } }
    }

    @Test fun musicStartedElsewhereDuringAnInterludeStillAsksBeforeInterruptingUpNext() = withPlayer { player, stored, songs ->
        player.playTrack(songs[0].id).join(); player.pause().join()
        player.enqueue(songs[1].id, QueueAction.PLAY_NEXT).join()
        val own = stored.snapshot()
        player.playInterlude(listOf(songs[3].id), "Review").join()
        player.playTrack(songs[2].id).join()
        assertNotNull(player.state.value.playbackConfirmation)
        assertEquals(songs[3].id, player.state.value.queue.currentTrackId)
        assertEquals(own.entries, stored.snapshot().entries)
        player.acceptPlaybackConfirmation()
        withTimeout(3_000) { player.state.first { it.queue.currentTrackId == songs[2].id } }
        // The review closes later and has nothing to bring back.
        player.endInterlude().join()
        assertEquals(songs[2].id, player.state.value.queue.currentTrackId)
        assertEquals(songs[2].id, stored.snapshot().currentTrackId)
    }

    @Test fun addingToTheQueueDuringAnInterludeReachesTheOwnQueue() = withPlayer { player, stored, songs ->
        player.playTrack(songs[0].id, listOf(songs[0].id)).join(); player.pause().join()
        player.playInterlude(listOf(songs[3].id), "Review").join()
        player.enqueue(songs[1].id, QueueAction.PLAY_NEXT).join()
        assertEquals(listOf(songs[0].id, songs[1].id), stored.snapshot().entries.map { it.trackId })
        assertEquals(songs[0].id, player.state.value.queue.currentTrackId)
    }
}
