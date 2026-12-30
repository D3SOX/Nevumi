package me.d3sox.nevumi.app

import me.d3sox.nevumi.testing.*
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.queue.*
import me.d3sox.nevumi.settings.MusicPreferences
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlin.test.*

class PlaybackConfirmationTest {
    @Test fun upNextProtectionIsOptionalAndOnlyGuardsStartingMusicOutsideTheQueue() = withLibrary {
        val preferences = MusicPreferences(store)
        val audio = testAssets.resolve("fixture.flac").toString()
        val songs = (0..3).map { library.importTrack(TrackMetadata("Song $it"), TrackSource("local:$it", SourceKind.LOCAL, audio)) }
        val queue = PlaybackQueue(store)
        val player = MusicController(library, queue, MpvPlaybackEngine("null"), preferences = preferences).closing()
        player.awaitStartup()
        assertFalse(player.state.value.preferences.confirmNextUpInterruption)
        player.playTrack(songs[0].id).join(); player.pause().join()
        player.enqueue(songs[1].id, QueueAction.PLAY_NEXT).join()
        player.playTrack(songs[2].id).join(); player.pause().join()
        assertNull(player.state.value.playbackConfirmation)
        assertEquals(songs[2].id, queue.snapshot().currentTrackId)
        player.updatePreferences { it.copy(confirmNextUpInterruption = true) }.join()
        player.enqueue(songs[1].id, QueueAction.PLAY_NEXT).join()
        val original = queue.snapshot()
        player.playTrack(songs[3].id).join()
        assertNotNull(player.state.value.playbackConfirmation)
        assertEquals(original.entries, queue.snapshot().entries)
        player.cancelPlaybackConfirmation()
        assertEquals(original.currentEntryId, queue.snapshot().currentEntryId)
        assertFalse(player.state.value.playback.playWhenReady)
        player.skip(1).join()
        assertNull(player.state.value.playbackConfirmation)
        assertEquals(songs[1].id, queue.snapshot().currentTrackId)
        player.selectQueueEntry(original.currentEntryId!!).join()
        assertNull(player.state.value.playbackConfirmation)
        player.playTrack(songs[3].id).join()
        assertNotNull(player.state.value.playbackConfirmation)
        player.acceptPlaybackConfirmation()
        withTimeout(3_000) { player.state.first { it.queue.currentTrackId == songs[3].id } }
        assertNull(player.state.value.playbackConfirmation)
        assertNull(player.state.value.error)
    }
}
