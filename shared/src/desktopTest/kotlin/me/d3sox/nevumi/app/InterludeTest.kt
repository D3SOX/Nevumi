package me.d3sox.nevumi.app

import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.playback.CrossfadePlaybackEngine
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.playback.RepeatMode
import me.d3sox.nevumi.queue.*
import me.d3sox.nevumi.security.CredentialVault
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.storage.openMusicStore
import me.d3sox.nevumi.sync.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class InterludeTest {
    private lateinit var directory: Path
    /** What a paired device calls to move its playback here. */
    private lateinit var receiver: PlaybackReceiver
    /** The playback last moved to a paired device. */
    private var moved: PlaybackTransfer? = null
    private var activated = false

    private fun withPlayer(test: suspend (player: MusicController, stored: PlaybackQueue, songs: List<Track>) -> Unit) = runBlocking {
        directory = Files.createTempDirectory("interlude")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val library = MusicLibrary(store)
        val audio = Path.of(System.getProperty("nevumi.testRoot"), "androidApp/src/androidTest/assets/fixture.flac")
        val songs = (0..4).map { library.importTrack(TrackMetadata("Song $it"),
            TrackSource("local:$it", SourceKind.LOCAL, Files.copy(audio, directory.resolve("$it.flac")).toString())) }
        val vault = object : CredentialVault {
            override suspend fun save(key: String, secret: String) = Unit
            override suspend fun read(key: String): String? = null
            override suspend fun delete(key: String) = Unit
        }
        val devices = object : PairedDevices by JvmPairedDevices(store, LibrarySync(store, library), vault, "This device") {
            override suspend fun start() = Unit
            override fun setPlaybackReceiver(receiver: PlaybackReceiver) { this@InterludeTest.receiver = receiver }
            override suspend fun preparePlayback(deviceId: String, playback: PlaybackTransfer): Int { moved = playback; return 0 }
            override suspend fun activatePlaybackTransfer(deviceId: String, transferId: String, positionMs: Long, playWhenReady: Boolean) { activated = true }
        }
        val player = MusicController(library, PlaybackQueue(store), CrossfadePlaybackEngine { MpvPlaybackEngine("null") }, preferences = MusicPreferences(store),
            pairedDevices = devices)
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

    @Test fun musicGoesOnAfterAnInterludePlayedToItsEnd() = withPlayer { player, _, songs ->
        player.playTrack(songs[0].id).join()
        player.playInterlude(listOf(songs[3].id), "Review").join()
        withTimeout(3_000) { player.state.first { it.playback.playing && it.playback.durationMs > 0 } }
        player.seek(2_800).join()
        withTimeout(3_000) { player.state.first { it.playback.ended } }
        player.endInterlude().join()
        assertEquals(songs[0].id, player.state.value.playback.trackId)
        assertTrue(player.state.value.playback.playWhenReady)
    }

    @Test fun aFailedInterludeDoesNotStayInThePlayer() = withPlayer { player, _, songs ->
        Files.write(directory.resolve("3.flac"), ByteArray(64))
        player.playInterlude(listOf(songs[3].id), "Review").join()
        val error = withTimeout(5_000) { player.state.first { it.error != null }.error }
        player.endInterlude().join()
        withTimeout(3_000) { player.engine.status.first { it.trackId == null && it.error == null } }
        player.dismissError(assertNotNull(error)); player.dismissError(player.state.value.error.orEmpty())
    }

    @Test fun recoverySnapshotsTakenDuringAnInterludeHoldTheOwnQueue() = withPlayer { player, _, songs ->
        player.playTrack(songs[0].id, listOf(songs[0].id)).join(); player.pause().join()
        player.playInterlude(listOf(songs[3].id), "Review").join()
        player.queue.captureRecovery()
        assertEquals(listOf(listOf(songs[0].id)), player.queue.saved().map { saved -> saved.snapshot.entries.map { it.trackId } })
    }

    @Test fun addingToTheQueueWorksWhenItsCurrentSongBecameUnavailable() = withPlayer { player, stored, songs ->
        player.playTrack(songs[0].id, listOf(songs[0].id)).join(); player.pause().join()
        player.playInterlude(listOf(songs[3].id), "Review").join()
        Files.delete(directory.resolve("0.flac"))
        player.enqueue(songs[1].id, QueueAction.PLAY_NEXT).join()
        assertEquals(listOf(songs[0].id, songs[1].id), stored.snapshot().entries.map { it.trackId })
        assertFalse(player.engine.status.value.playWhenReady)
        player.dismissError(assertNotNull(player.state.value.error))
    }

    private fun transfer(song: Track) = QueueEntry("moved", song.id).let { PlaybackTransfer("transfer", QueueSnapshot(listOf(it), it.id), playWhenReady = true) }

    @Test fun aCanceledTransferDuringAnInterludeLeavesAPausedQueuePaused() = withPlayer { player, stored, songs ->
        player.playTrack(songs[0].id).join(); player.pause().join()
        val own = stored.snapshot()
        player.playInterlude(listOf(songs[3].id), "Review").join()
        receiver.receive("peer", transfer(songs[4]))
        receiver.cancel("peer", "transfer")
        assertEquals(own.entries, stored.snapshot().entries)
        assertEquals(own.entries, player.state.value.queue.entries)
        assertFalse(player.engine.status.value.playWhenReady)
    }

    @Test fun anInterludeDuringATransferStillBringsTheOwnQueueBack() = withPlayer { player, stored, songs ->
        player.playTrack(songs[0].id).join()
        val own = stored.snapshot()
        receiver.receive("peer", transfer(songs[4]))
        player.playInterlude(listOf(songs[3].id), "Review").join()
        assertFails { receiver.activate("peer", "transfer", 0, true) }
        receiver.cancel("peer", "transfer")
        assertEquals(songs[3].id, player.state.value.playback.trackId)
        player.endInterlude().join()
        assertEquals(own.entries, stored.snapshot().entries)
        assertEquals(songs[0].id, player.state.value.playback.trackId)
        assertTrue(player.state.value.playback.playWhenReady)
    }

    @Test fun anInterludeStartsWhenAPausedTransferReplacedASongThatBecameUnavailable() = withPlayer { player, stored, songs ->
        player.playTrack(songs[0].id).join(); player.pause().join()
        val own = stored.snapshot()
        receiver.receive("peer", transfer(songs[4]))
        // Such as by the sleep timer; only playing the received queue would accept it.
        player.pause().join()
        Files.delete(directory.resolve("0.flac"))
        player.playInterlude(listOf(songs[3].id), "Review").join()
        assertNull(player.state.value.error)
        assertEquals(songs[3].id, player.state.value.playback.trackId)
        assertEquals(own.entries, stored.snapshot().entries)
    }

    @Test fun movingPlaybackDuringAnInterludeMovesTheOwnQueue() = withPlayer { player, _, songs ->
        player.playTrack(songs[0].id, listOf(songs[0].id)).join(); player.pause().join()
        player.playInterlude(listOf(songs[3].id), "Review").join()
        player.transferPlayback("peer").join()
        assertEquals(listOf(songs[0].id), assertNotNull(moved).queue.entries.map { it.trackId })
        assertFalse(assertNotNull(moved).playWhenReady)
    }

    @Test fun movingPlaybackDuringAnInterludeWorksWhenTheOwnSongIsOnlyAvailableOnTheOtherDevice() = withPlayer { player, _, songs ->
        player.playTrack(songs[0].id, listOf(songs[0].id)).join(); player.pause().join()
        player.playInterlude(listOf(songs[3].id), "Review").join()
        Files.delete(directory.resolve("0.flac"))
        player.transferPlayback("peer").join()
        assertTrue(activated, "${player.state.value.error}")
        player.dismissError(player.state.value.error.orEmpty())
    }

    @Test fun aCanceledTransferToADeviceWithoutAQueueLeavesThePlayerEmpty() = withPlayer { player, _, songs ->
        player.playInterlude(listOf(songs[3].id), "Review").join()
        receiver.receive("peer", transfer(songs[4]).copy(speed = 1.5))
        receiver.cancel("peer", "transfer")
        withTimeout(3_000) { player.state.first { it.playback.trackId == null && it.queue.entries.isEmpty() && it.playback.speed == 1.0 } }
        assertEquals(1.0, player.state.value.preferences.speed)
    }

    @Test fun aQueueMovedBackKeepsItsOwnPositionAndPauseThroughAnInterlude() = withPlayer { player, stored, songs ->
        player.playTrack(songs[0].id).join()
        withTimeout(3_000) { player.state.first { it.playback.playing } }
        val current = assertNotNull(stored.snapshot().currentEntryId)
        // The other device holds the same entries after an earlier move, but plays elsewhere in the song.
        receiver.receive("peer", transfer(songs[0]).let { it.copy(queue = it.queue.copy(entries = listOf(QueueEntry(current, songs[0].id)),
            currentEntryId = current, positionMs = 2_500)) })
        player.pause().join()
        player.playInterlude(listOf(songs[3].id), "Review").join()
        assertNotEquals(2_500, stored.snapshot().positionMs)
        player.endInterlude().join()
        assertFalse(player.state.value.playback.playWhenReady)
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
