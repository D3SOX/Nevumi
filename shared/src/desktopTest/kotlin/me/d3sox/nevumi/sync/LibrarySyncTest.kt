package me.d3sox.nevumi.sync

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.serialization.json.Json
import me.d3sox.nevumi.history.Listen
import me.d3sox.nevumi.history.ListeningHistory
import me.d3sox.nevumi.history.Scrobbling
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.playback.PlaybackStatus
import me.d3sox.nevumi.playback.RepeatMode
import me.d3sox.nevumi.playlists.PlaylistSort
import me.d3sox.nevumi.playlists.Playlists
import me.d3sox.nevumi.playlists.recapOf
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.queue.SavedQueueKind
import me.d3sox.nevumi.storage.MusicStore
import me.d3sox.nevumi.storage.openMusicStore
import me.d3sox.nevumi.testing.*
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A phone or a desktop with its own database. */
private class Device(private val database: String) {
    lateinit var store: MusicStore
    lateinit var library: MusicLibrary
    lateinit var sync: LibrarySync
    lateinit var queue: PlaybackQueue
    lateinit var playlists: Playlists

    init { open() }

    private fun open() {
        store = openMusicStore(database)
        library = MusicLibrary(store)
        sync = LibrarySync(store, library)
        queue = PlaybackQueue(store)
        playlists = Playlists(store)
    }

    fun reopen() { store.close(); open() }
}

private fun withTwoDevices(test: suspend TestLibrary.(first: Device, second: Device) -> Unit) = withLibrary {
    val (first, second) = listOf("phone", "desktop").map { name ->
        Device(directory.resolve("$name.db").toString()).also { AutoCloseable { it.store.close() }.closing() }
    }
    test(first, second)
}

class LibrarySyncTest {
    @Test fun fixedSnapshotsShareTheirContentsAndSectionsButRecoveryAndPlaybackCheckpointsRemainLocal() = withTwoDevices { first, second ->
        val phone = (1..3).map { first.library.importTrack(TrackMetadata("Song $it"), TrackSource("server:fixture:$it", SourceKind.SERVER, "$it")).id }
        val desktop = (1..3).map { second.library.importTrack(TrackMetadata("Song $it"), TrackSource("server:fixture:$it", SourceKind.SERVER, "$it")).id }
        first.queue.replace(listOf(phone[0], phone[1], phone[1]), startIndex = 2, contextName = "Album")
        first.queue.append(phone[2]); first.queue.setPosition(1_250)
        val fixed = first.queue.save("Checkpoint", kind = SavedQueueKind.SNAPSHOT)
        first.queue.captureRecovery()
        val shared = first.sync.snapshot()
        assertEquals(listOf(fixed.id), shared.savedQueues.map { it.id })
        assertFalse(Json.encodeToString(shared.savedQueues).contains("positionMs"))
        second.sync.merge(shared)
        val copy = second.queue.saved().single()
        assertEquals(fixed.kind, copy.kind)
        assertEquals(fixed.capturedAt, copy.capturedAt)
        assertEquals(listOf(desktop[0], desktop[1], desktop[1], desktop[2]), copy.snapshot.entries.map { it.trackId })
        assertEquals(fixed.snapshot.entries.map { it.section }, copy.snapshot.entries.map { it.section })
        assertEquals(0, copy.snapshot.currentIndex)
        assertEquals(0L, copy.snapshot.positionMs)
        second.queue.restoreSaved(copy.id)
        assertEquals(null, second.queue.snapshot().selectedSavedQueueId)
        second.queue.append(desktop[0])
        assertEquals(copy, second.queue.saved().single())
        first.queue.setPosition(1_900)
        assertEquals(shared.savedQueues, first.sync.snapshot().savedQueues)
    }

    @Test
    fun aSharedShuffledSavedQueueKeepsItsShuffleModeAndCanRestoreItsOriginalOrder() = withTwoDevices { first, second ->
        val phone = (1..4).map { first.library.importTrack(TrackMetadata("Song $it"), TrackSource("server:fixture:$it", SourceKind.SERVER, "$it")).id }
        val desktop = (1..4).map { second.library.importTrack(TrackMetadata("Song $it"), TrackSource("server:fixture:$it", SourceKind.SERVER, "$it")).id }
        first.queue.replace(listOf(phone[0], phone[1], phone[1], phone[2], phone[3]))
        first.queue.shuffle(true, Random(4))
        val saved = first.queue.save("Shuffled")
        second.sync.merge(first.sync.snapshot())
        val copied = second.queue.saved().single()
        assertNotNull(copied.snapshot.unshuffledEntryIds)
        second.queue.restoreSaved(saved.id)
        second.queue.shuffle(false)
        assertEquals(listOf(desktop[0], desktop[1], desktop[1], desktop[2], desktop[3]), second.queue.snapshot().entries.map { it.trackId })
    }

    @Test
    fun aConfirmedSongMatchFollowsTheChosenCanonicalSongWhenLocalCopiesAreLinked() = withTwoDevices { first, second ->
        val phone = first.library.importTrack(TrackMetadata("Shared song"), TrackSource("local:phone", SourceKind.LOCAL, "/phone/song.mp3"))
        val desktop = second.library.importTrack(TrackMetadata("My song"), TrackSource("local:desktop", SourceKind.LOCAL, "/desktop/song.mp3"))
        val canonical = second.library.importTrack(TrackMetadata("Chosen copy"), TrackSource("local:chosen", SourceKind.LOCAL, "/desktop/copy.mp3"))
        first.library.setFavorite(phone.id, true)
        val initial = first.sync.snapshot()
        second.sync.merge(initial)
        second.sync.mapTrack(initial.deviceId, phone.id, desktop.id)
        second.library.linkTracks(canonical.id, desktop.id)
        first.library.setFavorite(phone.id, false)
        second.sync.merge(first.sync.snapshot())
        assertEquals(false, second.library.findTrack(canonical.id)!!.favorite)
        assertEquals(emptyList(), second.sync.unmatched())
        second.library.setRating(canonical.id, 4)
        first.sync.merge(second.sync.snapshot(initial.deviceId))
        assertEquals(4, first.library.findTrack(phone.id)!!.rating)
    }

    @Test
    fun clearingThisDevicesHistorySurvivesRestartAndDoesNotEraseTheOtherDevicesHistory() = withTwoDevices { first, second ->
        val metadata = TrackMetadata("Night walk", durationMs = 120_000)
        val phone = first.library.importTrack(metadata, TrackSource("server:fixture:night", SourceKind.SERVER, "night"))
        second.library.importTrack(metadata, TrackSource("server:fixture:night", SourceKind.SERVER, "night"))
        var elapsed = 0L
        val phoneHistory = ListeningHistory(first.store, first.library,
            wallClock = { 1_000 }, elapsedClock = { elapsed })
        val desktopHistory = ListeningHistory(second.store, second.library)
        val playing = PlaybackStatus(phone.id, playing = true, durationMs = 120_000, playbackId = "phone-playback")
        phoneHistory.record(playing)
        elapsed = 60_000
        phoneHistory.record(playing.copy(playing = false, ended = true))
        second.sync.merge(first.sync.snapshot())
        assertEquals(1, desktopHistory.all().size)
        desktopHistory.clear()
        second.reopen()
        second.sync.merge(first.sync.snapshot())
        assertEquals(emptyList(), ListeningHistory(second.store, second.library).all())
        assertEquals(emptyList(), second.sync.snapshot().listens)
        assertEquals(1, phoneHistory.all().size)
    }

    @Test
    fun playlistEditsMadeIndependentlyKeepBothVersionsAndConvergeAfterRepeatedSyncs() = withTwoDevices { first, second ->
        val metadata = TrackMetadata("Night walk", durationMs = 120_000)
        val phone = first.library.importTrack(metadata, TrackSource("server:fixture:night", SourceKind.SERVER, "night"))
        val desktop = second.library.importTrack(metadata, TrackSource("server:fixture:night", SourceKind.SERVER, "night"))
        val original = first.playlists.create("Shared", listOf(phone.id))
        second.sync.merge(first.sync.snapshot())
        first.sync.merge(second.sync.snapshot())
        first.playlists.edit(original.id, "Phone edit", "")
        second.playlists.edit(original.id, "Desktop edit", "")
        second.playlists.append(original.id, listOf(desktop.id))
        val phoneChanges = first.sync.snapshot()
        val desktopChanges = second.sync.snapshot()
        second.sync.merge(phoneChanges)
        first.sync.merge(desktopChanges)
        repeat(3) {
            second.sync.merge(first.sync.snapshot())
            first.sync.merge(second.sync.snapshot())
        }
        val phoneLists = first.playlists.all().sortedBy { it.id }
        val desktopLists = second.playlists.all().sortedBy { it.id }
        assertEquals(2, phoneLists.size)
        assertEquals(phoneLists.map { it.id to it.name }, desktopLists.map { it.id to it.name })
        assertEquals(listOf(1, 2), phoneLists.map { it.trackIds.size }.sorted())
        assertEquals(listOf(1, 2), desktopLists.map { it.trackIds.size }.sorted())
        assertEquals(setOf("Phone edit", "Desktop edit"), phoneLists.map { it.name.removeSuffix(" (conflict copy)") }.toSet())
        first.playlists.edit(original.id, "After syncing", "")
        second.sync.merge(first.sync.snapshot())
        assertEquals(2, second.playlists.all().size)
        assertEquals("After syncing", second.playlists.get(original.id)!!.name)
    }

    @Test
    fun aPairedDeviceUpdatesTheRecapPlaylistItReceivedInsteadOfAddingAnother() = withTwoDevices { first, second ->
        val (phone, desktop) = listOf(first, second).map { device ->
            listOf("night", "day").map { device.library.importTrack(TrackMetadata(it, durationMs = 120_000), TrackSource("server:fixture:$it", SourceKind.SERVER, it)).id }
        }
        suspend fun sync() = repeat(3) {
            second.sync.merge(first.sync.snapshot())
            first.sync.merge(second.sync.snapshot())
        }
        val saved = first.playlists.saveRecap(2026, "Your 2026 in review", "") { phone }.second
        sync()
        assertEquals(saved.id, second.playlists.saveRecap(2026, "Your 2026 in review", "") { desktop.reversed() }.second.id)
        sync()
        assertEquals(listOf(saved.id to phone.reversed()), first.playlists.all().map { it.id to it.trackIds })
        // When both change it at once, the copy that keeps the other version does not become the recap.
        first.playlists.edit(saved.id, "Phone name", "")
        second.playlists.edit(saved.id, "Desktop name", "")
        sync()
        for (playlists in listOf(first.playlists.all(), second.playlists.all())) assertEquals(2 to saved.id, playlists.size to playlists.recapOf(2026)?.id)
    }

    @Test
    fun deletingSharedCollectionsRemovesTheirCopiesAndOlderSnapshotsCannotResurrectThem() = withTwoDevices { first, second ->
        val metadata = TrackMetadata("Night walk", durationMs = 120_000)
        val phone = first.library.importTrack(metadata, TrackSource("server:fixture:night", SourceKind.SERVER, "night"))
        val desktop = second.library.importTrack(metadata, TrackSource("server:fixture:night", SourceKind.SERVER, "night"))
        val playlist = first.playlists.create("Shared playlist", listOf(phone.id))
        first.queue.replace(listOf(phone.id))
        val saved = first.queue.save("Shared queue")
        val earlier = first.sync.snapshot()
        second.sync.merge(earlier)
        assertEquals(1, second.playlists.all().size)
        assertEquals(1, second.queue.saved().size)
        second.queue.replace(listOf(desktop.id)); second.queue.setPosition(12_000)
        val active = second.queue.snapshot()
        first.playlists.delete(playlist.id)
        first.queue.deleteSaved(saved.id)
        second.sync.merge(first.sync.snapshot())
        assertEquals(null, second.playlists.get(playlist.id))
        assertEquals(emptyList(), second.queue.saved())
        second.sync.merge(earlier)
        assertEquals(null, second.playlists.get(playlist.id))
        assertEquals(emptyList(), second.queue.saved())
        assertEquals(active, second.queue.snapshot())
    }

    @Test
    fun syncingDoesNotExportAnUntouchedLocalMusicCatalogue() = withLibrary {
        library.importTrack(TrackMetadata("Private unshared song", folder = "/private/music"),
            TrackSource("local:private", SourceKind.LOCAL, "/private/music/song.flac"))
        val snapshot = LibrarySync(store, library).snapshot()
        assertEquals(emptyList(), snapshot.tracks)
        assertEquals(emptyList(), snapshot.favorites)
        assertEquals(emptyList(), snapshot.ratings)
        assertFalse(Json.encodeToString(snapshot).contains("Private unshared song"))
    }

    @Test
    fun folderRulesWaitForALocalFolderMappingWithoutSharingOrDroppingTheOriginalPath() = withTwoDevices { first, second ->
        val metadata = TrackMetadata("Northern Light", durationMs = 180_000, trackNumber = 1,
            folder = "/private/phone/ambient", recordingId = "b6e013dc-9d19-4f79-82f0-8027c6c0683d",
            releaseId = "43b582a8-f4c2-4631-8d7f-96667bad4271")
        first.library.importTrack(metadata, TrackSource("local:phone", SourceKind.LOCAL, "/private/phone/song.flac"))
        val desktop = second.library.importTrack(metadata.copy(folder = "/private/desktop/ambient"),
            TrackSource("local:desktop", SourceKind.LOCAL, "/private/desktop/song.flac"))
        second.library.importTrack(TrackMetadata("Other folder", folder = "/private/desktop/other"),
            TrackSource("local:other", SourceKind.LOCAL, "/private/desktop/other/other.mp3"))
        val playlist = first.playlists.createSmart("My ambient folder", LibraryQuery(folder = metadata.folder))
        val snapshot = first.sync.snapshot()
        second.sync.merge(snapshot)
        assertEquals(null, second.playlists.get(playlist.id))
        val request = second.sync.pendingFolders().single()
        assertEquals(playlist.id, request.playlistId)
        assertEquals("My ambient folder", request.playlistName)
        assertFalse(Json.encodeToString(snapshot).contains("/private/"))
        second.sync.mapFolder(request.folderToken, "/private/desktop/ambient")
        assertEquals("/private/desktop/ambient", second.playlists.get(playlist.id)!!.rule!!.folder)
        assertEquals(listOf(desktop.id), second.playlists.get(playlist.id)!!.trackIds)
        assertEquals(emptyList(), second.sync.pendingFolders())
        first.sync.merge(second.sync.snapshot())
        assertEquals("/private/phone/ambient", first.playlists.get(playlist.id)!!.rule!!.folder)
        assertEquals(emptyList(), first.sync.pendingFolders())
    }

    @Test
    fun savedQueuesShareTheirOrderAndRepeatOptionsWithoutChangingActivePlayback() = withTwoDevices { first, second ->
        val metadata = TrackMetadata("Northern Light", durationMs = 180_000, trackNumber = 1,
            recordingId = "b6e013dc-9d19-4f79-82f0-8027c6c0683d", releaseId = "43b582a8-f4c2-4631-8d7f-96667bad4271")
        val phone = first.library.importTrack(metadata, TrackSource("local:phone", SourceKind.LOCAL, "/phone/song.flac"))
        val desktop = second.library.importTrack(metadata, TrackSource("local:desktop", SourceKind.LOCAL, "/desktop/song.flac"))
        first.queue.replace(listOf(phone.id, phone.id)); first.queue.setPosition(91_000)
        first.queue.setRepeat(RepeatMode.ONE, 3)
        val saved = first.queue.save("My commute")
        second.queue.replace(listOf(desktop.id)); second.queue.setPosition(41_000)
        val active = second.queue.snapshot()
        val snapshot = first.sync.snapshot()
        second.sync.merge(snapshot)
        val copied = second.queue.saved().single()
        assertEquals(saved.id, copied.id)
        assertEquals("My commute", copied.name)
        assertEquals(listOf(desktop.id, desktop.id), copied.snapshot.entries.map { it.trackId })
        assertEquals(RepeatMode.ONE, copied.snapshot.repeatMode)
        assertEquals(3, copied.snapshot.repeatPlays)
        assertEquals(0, copied.snapshot.positionMs)
        assertEquals(active, second.queue.snapshot())
        val serialized = Json.encodeToString(snapshot)
        assertFalse(serialized.contains("positionMs"))
        assertFalse(serialized.contains("currentEntryId"))
        second.queue.restoreSaved(saved.id)
        assertEquals(listOf(desktop.id, desktop.id), second.queue.snapshot().entries.map { it.trackId })
        assertEquals(0, second.queue.snapshot().positionMs)
    }

    @Test fun savedQueueUpdatesPreserveEachDevicesLocalPlaybackPositionAndOccurrence() = withTwoDevices { first, second ->
        val metadata = TrackMetadata("Shared song", durationMs = 180_000, trackNumber = 1, discNumber = 1,
            recordingId = "b6e013dc-9d19-4f79-82f0-8027c6c0683d",
            releaseId = "43b582a8-f4c2-4631-8d7f-96667bad4271")
        val phone = first.library.importTrack(metadata, TrackSource("phone", SourceKind.LOCAL, "/phone/song.flac"))
        val desktop = second.library.importTrack(metadata, TrackSource("desktop", SourceKind.LOCAL, "/desktop/song.flac"))
        first.queue.replace(listOf(phone.id, phone.id), startIndex = 1)
        val saved = first.queue.save("Commute", select = true)
        first.queue.setPosition(91_000)
        second.sync.merge(first.sync.snapshot())
        second.queue.restoreSaved(saved.id)
        second.queue.select(second.queue.snapshot().entries.last().id)
        second.queue.setPosition(41_000)
        val occurrence = second.queue.snapshot().currentEntryId
        first.queue.append(phone.id)
        second.sync.merge(first.sync.snapshot())
        assertEquals(3, second.queue.saved().single().snapshot.entries.size)
        assertEquals(occurrence to 41_000L, second.queue.snapshot().currentEntryId to second.queue.snapshot().positionMs)
        assertEquals(41_000, second.queue.saved().single().snapshot.positionMs)
        assertEquals(91_000, first.queue.saved().single().snapshot.positionMs)
        val payload = Json.encodeToString(second.sync.snapshot())
        assertFalse(payload.contains("positionMs"))
        assertFalse(payload.contains("selectedSavedQueueId"))
    }

    @Test
    fun mixedAndSmartPlaylistsUseEachDevicesTrackIdsAndKeepDownloadPreferencesLocal() = withTwoDevices { first, second ->
        val metadata = TrackMetadata("Northern Light", "Fixture Artist", durationMs = 180_000, genres = listOf("Ambient"),
            trackNumber = 1, year = 2024, recordingId = "b6e013dc-9d19-4f79-82f0-8027c6c0683d",
            releaseId = "43b582a8-f4c2-4631-8d7f-96667bad4271")
        val phone = first.library.importTrack(metadata, TrackSource("local:phone", SourceKind.LOCAL, "/phone/song.flac"))
        val desktop = second.library.importTrack(metadata, TrackSource("local:desktop", SourceKind.LOCAL, "/desktop/song.flac"))
        val serverMetadata = TrackMetadata("Night walk", "Fixture Artist", durationMs = 120_000)
        val phoneServer = first.library.importTrack(serverMetadata, TrackSource("server:fixture:night", SourceKind.SERVER, "night"))
        val desktopServer = second.library.importTrack(serverMetadata, TrackSource("server:fixture:night", SourceKind.SERVER, "night"))
        first.library.setFavorite(phone.id, true)
        val mixed = first.playlists.create("Mixed favorites", listOf(phoneServer.id, phone.id, phoneServer.id))
        first.playlists.setAutoDownload(mixed.id, true)
        first.playlists.edit(mixed.id, mixed.name, "Music for late evenings")
        first.playlists.setShuffle(mixed.id, true)
        first.playlists.setSort(mixed.id, PlaylistSort.ARTIST, true)
        val rule = LibraryQuery(favoritesOnly = true, genre = "Ambient", yearFrom = 2020)
        val smart = first.playlists.createSmart("Recent ambient favorites", rule)
        val snapshot = first.sync.snapshot()
        second.sync.merge(snapshot)
        assertEquals(listOf(desktopServer.id, desktop.id, desktopServer.id), second.playlists.get(mixed.id)?.trackIds)
        assertEquals(false, second.playlists.get(mixed.id)!!.autoDownload)
        assertEquals("Music for late evenings", second.playlists.get(mixed.id)!!.description)
        assertTrue(second.playlists.get(mixed.id)!!.shuffle)
        assertEquals(PlaylistSort.ARTIST, second.playlists.get(mixed.id)!!.sort)
        assertTrue(second.playlists.get(mixed.id)!!.descending)
        assertEquals(rule, second.playlists.get(smart.id)!!.rule)
        assertEquals(listOf(desktop.id), second.playlists.get(smart.id)!!.trackIds)
        assertFalse(Json.encodeToString(snapshot).contains("autoDownload"))
        second.playlists.setAutoDownload(mixed.id, true)
        first.playlists.edit(mixed.id, "Changed on the phone", "")
        first.playlists.replaceTracks(mixed.id, listOf(phone.id, phoneServer.id))
        second.sync.merge(first.sync.snapshot())
        assertEquals("Changed on the phone", second.playlists.get(mixed.id)!!.name)
        assertEquals(listOf(desktop.id, desktopServer.id), second.playlists.get(mixed.id)!!.trackIds)
        assertEquals(true, second.playlists.get(mixed.id)!!.autoDownload)
    }

    @Test
    fun anUnmatchedSongKeepsTheNewestChangeUntilItIsMappedEvenIfOlderSnapshotsArriveLater() = withTwoDevices { first, second ->
        val metadata = TrackMetadata("Same title", durationMs = 180_000)
        val phone = first.library.importTrack(metadata, TrackSource("local:phone", SourceKind.LOCAL, "/phone/song.mp3"))
        val desktop = second.library.importTrack(metadata, TrackSource("local:desktop", SourceKind.LOCAL, "/desktop/song.mp3"))
        first.library.setFavorite(phone.id, true)
        val earlier = first.sync.snapshot()
        first.library.setFavorite(phone.id, false)
        second.sync.merge(first.sync.snapshot())
        second.sync.merge(earlier)
        assertEquals(1, second.sync.unmatched().size)
        second.sync.mapTrack(earlier.deviceId, phone.id, desktop.id)
        assertEquals(false, second.library.findTrack(desktop.id)!!.favorite)
        assertEquals(emptyList(), second.sync.unmatched())
    }

    @Test
    fun forgettingAPeerDeletesItsUnmatchedSongsAndSharedLibrary() = withTwoDevices { first, second ->
        val phone = first.library.importTrack(TrackMetadata("Only on the phone", durationMs = 180_000),
            TrackSource("local:phone", SourceKind.LOCAL, "/phone/song.mp3"))
        first.library.setFavorite(phone.id, true)
        val snapshot = first.sync.snapshot()
        second.sync.merge(snapshot)
        assertEquals(1, second.sync.unmatched().size)
        second.sync.forgetPeer(snapshot.deviceId)
        assertEquals(emptyList(), second.sync.unmatched())
        assertEquals(null, second.store.read<SyncSnapshot>("sync:received:${snapshot.deviceId}"))
        assertFails { second.sync.mapTrack(snapshot.deviceId, phone.id, phone.id) }
    }

    @Test
    fun sharedListeningHistoryCountsEachPlayOnceAndNeverRescrobblesImportedEvents() = withTwoDevices { first, second ->
        val http = HttpClient(MockEngine { request ->
            check(request.url.encodedPath.endsWith("validate-token"))
            respond("""{"valid":true,"user_name":"fixture"}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }).closing()
        val scrobbling = Scrobbling(second.store, second.library, http, MemoryVault(), now = { 0 }).closing()
        val metadata = TrackMetadata("Northern Light", "Fixture Artist", durationMs = 180_000, trackNumber = 1,
            recordingId = "b6e013dc-9d19-4f79-82f0-8027c6c0683d", releaseId = "43b582a8-f4c2-4631-8d7f-96667bad4271")
        val phone = first.library.importTrack(metadata, TrackSource("local:phone", SourceKind.LOCAL, "/phone/song.flac"))
        val desktop = second.library.importTrack(metadata, TrackSource("local:desktop", SourceKind.LOCAL, "/desktop/song.flac"))
        var elapsed = 0L
        val phoneHistory = ListeningHistory(first.store, first.library,
            wallClock = { 1_000 }, elapsedClock = { elapsed })
        val desktopHistory = ListeningHistory(second.store, second.library)
        val playing = PlaybackStatus(phone.id, playing = true,
            durationMs = 180_000, playbackId = "phone-playback")
        phoneHistory.record(playing)
        val earlier = first.sync.snapshot()
        elapsed = 90_000
        phoneHistory.record(playing.copy(playing = false, ended = true, positionMs = elapsed))
        scrobbling.connectListenBrainz("fixture-token", "https://listenbrainz.example.test")
        val complete = first.sync.snapshot()
        second.sync.merge(complete)
        second.sync.merge(complete)
        second.sync.merge(earlier)
        assertEquals(1, desktopHistory.all().size)
        assertEquals(desktop.id, desktopHistory.all().single().trackId)
        assertEquals(1, desktopHistory.statistics().getValue(desktop.id).playCount)
        assertEquals(90_000, desktopHistory.statistics().getValue(desktop.id).listenedMs)
        scrobbling.enqueueEligible()
        assertEquals(emptyList(), scrobbling.submissions())
        first.sync.merge(second.sync.snapshot())
        assertEquals(1, phoneHistory.all().size)
    }

    @Test
    fun favoritesAndRatingsMergeIndependentlyAndClearingARatingPropagates() = withTwoDevices { first, second ->
        val metadata = TrackMetadata("Northern Light", durationMs = 180_000, trackNumber = 1,
            recordingId = "b6e013dc-9d19-4f79-82f0-8027c6c0683d", releaseId = "43b582a8-f4c2-4631-8d7f-96667bad4271")
        val phone = first.library.importTrack(metadata, TrackSource("local:phone", SourceKind.LOCAL, "/phone/song.flac"))
        val desktop = second.library.importTrack(metadata, TrackSource("local:desktop", SourceKind.LOCAL, "/desktop/song.flac"))
        first.library.setFavorite(phone.id, true)
        second.library.setRating(desktop.id, 5)
        val phoneSnapshot = first.sync.snapshot()
        val desktopSnapshot = second.sync.snapshot()
        second.sync.merge(phoneSnapshot)
        first.sync.merge(desktopSnapshot)
        assertEquals(5, first.library.findTrack(phone.id)!!.rating)
        assertEquals(true, first.library.findTrack(phone.id)!!.favorite)
        assertEquals(5, second.library.findTrack(desktop.id)!!.rating)
        assertEquals(true, second.library.findTrack(desktop.id)!!.favorite)
        second.library.setRating(desktop.id, 0)
        first.sync.merge(second.sync.snapshot())
        assertEquals(0, first.library.findTrack(phone.id)!!.rating)
        assertEquals(true, first.library.findTrack(phone.id)!!.favorite)
    }

    @Test
    fun aRetriedOlderSnapshotCannotRestoreAFavoriteThatWasRemovedOnTheOtherDevice() = withTwoDevices { first, second ->
        val metadata = TrackMetadata("Northern Light", durationMs = 180_000, trackNumber = 1,
            recordingId = "b6e013dc-9d19-4f79-82f0-8027c6c0683d", releaseId = "43b582a8-f4c2-4631-8d7f-96667bad4271")
        val phone = first.library.importTrack(metadata, TrackSource("local:phone", SourceKind.LOCAL, "/phone/song.flac"))
        val desktop = second.library.importTrack(metadata, TrackSource("local:desktop", SourceKind.LOCAL, "/desktop/song.flac"))
        first.library.setFavorite(phone.id, true)
        val older = first.sync.snapshot()
        second.sync.merge(older)
        second.library.setFavorite(desktop.id, false)
        val removal = second.sync.snapshot()
        second.reopen()
        second.sync.merge(older)
        assertEquals(false, second.library.findTrack(desktop.id)!!.favorite)
        first.sync.merge(removal)
        assertEquals(false, first.library.findTrack(phone.id)!!.favorite)
        second.sync.merge(first.sync.snapshot())
        second.sync.merge(older)
        assertEquals(false, second.library.findTrack(desktop.id)!!.favorite)
    }

    @Test
    fun songsSharedOnlyForAPlaybackTransferStopWaitingForAMatchAfterTheNextSync() = withTwoDevices { first, second ->
        val queued = first.library.importTrack(TrackMetadata("Queued", durationMs = 180_000), TrackSource("local:queued", SourceKind.LOCAL, "/phone/queued.mp3"))
        val favorite = first.library.importTrack(TrackMetadata("Favorite", durationMs = 180_000), TrackSource("local:favorite", SourceKind.LOCAL, "/phone/favorite.mp3"))
        first.library.setFavorite(favorite.id, true)
        second.sync.merge(first.sync.snapshot())
        second.sync.merge(first.sync.songs(second.sync.deviceId(), setOf(queued.id)))
        assertEquals(setOf(queued.id, favorite.id), second.sync.unmatched().map { it.track.key }.toSet())
        second.sync.merge(first.sync.snapshot())
        assertEquals(listOf(favorite.id), second.sync.unmatched().map { it.track.key })
    }

    @Test
    fun unidentifiedSongsWaitForAnExplicitMappingWhichSurvivesRestart() = withTwoDevices { first, second ->
        val metadata = TrackMetadata("Same title", "Same artist", "Same album", 180_000)
        val phone = first.library.importTrack(metadata, TrackSource("local:phone", SourceKind.LOCAL, "/phone/song.mp3"))
        val desktop = second.library.importTrack(metadata, TrackSource("local:desktop", SourceKind.LOCAL, "/desktop/song.mp3"))
        first.library.setFavorite(phone.id, true)
        val snapshot = first.sync.snapshot()
        second.sync.merge(snapshot)
        assertEquals(false, second.library.findTrack(desktop.id)!!.favorite)
        assertEquals(phone.id, second.sync.unmatched().single().track.key)
        second.reopen()
        assertEquals(snapshot.deviceId, second.sync.unmatched().single().peerDeviceId)
        second.sync.mapTrack(snapshot.deviceId, phone.id, desktop.id)
        assertEquals(true, second.library.findTrack(desktop.id)!!.favorite)
        assertEquals(emptyList(), second.sync.unmatched())
        second.library.setRating(desktop.id, 4)
        first.sync.merge(second.sync.snapshot(snapshot.deviceId))
        assertEquals(4, first.library.findTrack(phone.id)!!.rating)
        assertEquals(emptyList(), first.sync.unmatched())
        first.library.setFavorite(phone.id, false)
        second.sync.merge(first.sync.snapshot())
        assertEquals(false, second.library.findTrack(desktop.id)!!.favorite)
        assertEquals(1, second.library.tracks().size)
    }

    @Test
    fun favoritesMatchIdentifiedSongsAcrossDevicesWithoutSharingPrivatePathsOrPlaybackState() = withTwoDevices { first, second ->
        val metadata = TrackMetadata("Northern Light", "Fixture Artist", "Fixture Album", 180_000,
            trackNumber = 1, folder = "/private/phone-music", recordingId = "b6e013dc-9d19-4f79-82f0-8027c6c0683d",
            releaseId = "43b582a8-f4c2-4631-8d7f-96667bad4271")
        val phone = first.library.importTrack(metadata, TrackSource("local:/private/phone-music/song.flac", SourceKind.LOCAL,
            "content://private-audio/17"))
        first.library.importTrack(metadata, TrackSource("server:fixture:song-17", SourceKind.SERVER,
            "https://music.example.test/song?password=fixture-secret", filePath = "/private/server-music/song.flac"))
        val desktop = second.library.importTrack(metadata.copy(folder = "/private/desktop-music"),
            TrackSource("local:/private/desktop-music/song.flac", SourceKind.LOCAL, "/private/desktop-music/song.flac"))
        assertNotEquals(phone.id, desktop.id)
        first.library.setFavorite(phone.id, true)
        second.queue.replace(listOf(desktop.id)); second.queue.setPosition(41_000)
        val originalQueue = second.queue.snapshot()
        val snapshot = first.sync.snapshot()
        second.sync.merge(snapshot)
        assertEquals(true, second.library.findTrack(desktop.id)!!.favorite)
        assertEquals(1, second.library.tracks().size)
        assertEquals(originalQueue, second.queue.snapshot())
        val serialized = Json.encodeToString(snapshot)
        for (privateValue in listOf("/private/", "content://", "fixture-secret", "music.example.test"))
            assertFalse(serialized.contains(privateValue), "Sync exported $privateValue")
        assertEquals("", snapshot.tracks.single().metadata.folder)
        assertNotEquals(first.sync.deviceId(), second.sync.deviceId())
    }

    @Test fun laterSyncsShareOnlyRecentOrUnfinishedListens() = withLibrary {
        val track = library.importTrack(TrackMetadata("Song"), TrackSource("server:fixture:1", SourceKind.SERVER, "1"))
        fun listen(id: String, startedAt: Long, ended: Boolean, importedAt: Long? = null) = Listen(id, track.id,
            "play-$id", startedAt, track.metadata, listenedMs = 1_000, playedMs = 1_000, durationMs = 200_000, ended = ended, importedAt = importedAt)
        val day = 24L * 60 * 60 * 1_000
        for (event in listOf(listen("old", 1_000, true), listen("running", 2_000, false), listen("new", 80 * day, true),
                listen("from-third-device", 3_000, true, importedAt = 100 * day), listen("long-known", 4_000, true, importedAt = 90 * day),
                listen("long-known-recent", 95 * day, true, importedAt = 96 * day)))
            store.put("listen:${event.id}", "listens", event)
        val sync = LibrarySync(store, library)
        assertEquals(setOf("old", "running", "new", "from-third-device", "long-known", "long-known-recent"), sync.snapshot().listens.map { it.id }.toSet())
        // A listen received from another device after the last sync is new to this peer even though it started long ago.
        assertEquals(setOf("running", "new", "from-third-device"), sync.snapshot(syncedAt = 100 * day).listens.map { it.id }.toSet())
        assertTrue(sync.snapshot().listens.all { it.importedAt == null }, "Import times stay on this device")
    }

    @Test
    fun aLibraryLargerThanOneMessageIsSharedInPartsThatMergeOnTheirOwn() = withTwoDevices { first, second ->
        val tracks = listOf(first, second).map { device -> List(5) {
            device.library.importTrack(TrackMetadata("Song $it"), TrackSource("server:fixture:$it", SourceKind.SERVER, "$it")).id
        } }
        first.library.setFavorite(tracks[0][4], true)
        // The size counts bytes, and each of these characters takes three.
        val metadata = TrackMetadata("曲".repeat(1_000))
        ListeningHistory(first.store, first.library).import(List(100) {
            Listen("listen-$it", tracks[0][it % 4], "play-$it", 1_000L + it, metadata, ended = true)
        })
        val pages = first.sync.pages(null, null, limit = 32 * 1024)
        var parts = 0
        do {
            val page = pages.next()
            parts++
            assertTrue(Json.encodeToString(page.snapshot).encodeToByteArray().size < 33 * 1024)
            second.sync.merge(page.snapshot)
            if (parts == 1) {
                // Played for the first time while the other parts are still on their way.
                val source = TrackSource("server:fixture:late", SourceKind.SERVER, "late")
                listOf(first, second).forEach { it.library.importTrack(TrackMetadata("Late"), source) }
                val late = first.library.tracks().single { it.metadata.title == "Late" }.id
                ListeningHistory(first.store, first.library).import(listOf(Listen("z-late", late, "play-late", 1, TrackMetadata("Late"), ended = true)))
            }
        } while (page.more)
        assertTrue(parts >= 10)
        val received = ListeningHistory(second.store, second.library).recorded()
        val late = second.library.tracks().single { it.metadata.title == "Late" }.id
        assertEquals(List(100) { "listen-$it" to tracks[1][it % 4] }.toSet() + ("z-late" to late), received.map { it.id to it.trackId }.toSet())
        assertEquals(true, second.library.findTrack(tracks[1][4])!!.favorite)
        assertEquals(emptyList(), second.sync.unmatched())
    }

    @Test
    fun listensOfUnmatchedSongsWaitOutsideThePeersRecordUntilTheirSongIsMatchedOrTheHistoryIsCleared() = withTwoDevices { first, second ->
        val songs = listOf(first, second).map { device -> List(2) {
            device.library.importTrack(TrackMetadata("Song $it"), TrackSource("local:$it", SourceKind.LOCAL, "/song-$it.mp3")).id
        } }
        val received = ListeningHistory(second.store, second.library)
        ListeningHistory(first.store, first.library).import(List(6) { Listen("listen-$it", songs[0][it % 2], "play-$it", 1_000L + it, TrackMetadata("Song"), ended = true) })
        val snapshot = first.sync.snapshot()
        val (early, late) = snapshot.listens.partition { it.id < "listen-3" }
        second.sync.merge(snapshot.copy(listens = early))
        val key = "sync:received:${snapshot.deviceId}"
        assertEquals(emptyList(), second.store.read<SyncSnapshot>(key)!!.listens)
        // Versions up to 0.35 kept them there.
        second.store.put(key, "sync-received", second.store.read<SyncSnapshot>(key)!!.copy(listens = late))
        second.sync.merge(snapshot.copy(listens = emptyList(), tracks = emptyList()))
        assertEquals(songs[0].toSet(), second.sync.unmatched().map { it.track.key }.toSet())
        second.sync.mapTrack(snapshot.deviceId, songs[0][0], songs[1][0])
        assertEquals(setOf("listen-0", "listen-2", "listen-4"), received.recorded().map { it.id }.toSet())
        received.clear()
        second.sync.mapTrack(snapshot.deviceId, songs[0][1], songs[1][1])
        second.sync.merge(first.sync.snapshot())
        assertEquals(emptyList(), received.recorded())
    }
}
