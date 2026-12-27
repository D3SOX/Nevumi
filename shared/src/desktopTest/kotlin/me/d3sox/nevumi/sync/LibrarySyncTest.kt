package me.d3sox.nevumi.sync

import me.d3sox.nevumi.playlists.recapOf
import me.d3sox.nevumi.history.Listen
import me.d3sox.nevumi.history.ListeningHistory
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.storage.openMusicStore
import kotlinx.coroutines.runBlocking
import io.ktor.client.engine.mock.respond
import kotlinx.serialization.json.Json
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertNotEquals

class LibrarySyncTest {
    @Test fun fixedSnapshotsShareTheirContentsAndSectionsButRecoveryAndPlaybackCheckpointsRemainLocal() = runBlocking {
        val directory = Files.createTempDirectory("snapshot-sharing")
        val phoneStore = openMusicStore(directory.resolve("phone.db").toString())
        val desktopStore = openMusicStore(directory.resolve("desktop.db").toString())
        try {
            val phoneLibrary = MusicLibrary(phoneStore)
            val desktopLibrary = MusicLibrary(desktopStore)
            val phone = (1..3).map { phoneLibrary.importTrack(TrackMetadata("Song $it"), TrackSource("server:fixture:$it", SourceKind.SERVER, "$it")).id }
            val desktop = (1..3).map { desktopLibrary.importTrack(TrackMetadata("Song $it"), TrackSource("server:fixture:$it", SourceKind.SERVER, "$it")).id }
            val queue = PlaybackQueue(phoneStore)
            queue.replace(listOf(phone[0], phone[1], phone[1]), startIndex = 2, contextName = "Album")
            queue.append(phone[2]); queue.setPosition(1_250)
            val fixed = queue.save("Checkpoint", kind = me.d3sox.nevumi.queue.SavedQueueKind.SNAPSHOT)
            queue.captureRecovery()
            val sync = LibrarySync(phoneStore, phoneLibrary)
            val shared = sync.snapshot()
            assertEquals(listOf(fixed.id), shared.savedQueues.map { it.id })
            assertFalse(Json.encodeToString(shared.savedQueues).contains("positionMs"))
            LibrarySync(desktopStore, desktopLibrary).merge(shared)
            val desktopQueue = PlaybackQueue(desktopStore)
            val copy = desktopQueue.saved().single()
            assertEquals(fixed.kind, copy.kind)
            assertEquals(fixed.capturedAt, copy.capturedAt)
            assertEquals(listOf(desktop[0], desktop[1], desktop[1], desktop[2]), copy.snapshot.entries.map { it.trackId })
            assertEquals(fixed.snapshot.entries.map { it.section }, copy.snapshot.entries.map { it.section })
            assertEquals(0, copy.snapshot.currentIndex)
            assertEquals(0L, copy.snapshot.positionMs)
            desktopQueue.restoreSaved(copy.id)
            assertEquals(null, desktopQueue.snapshot().selectedSavedQueueId)
            desktopQueue.append(desktop[0])
            assertEquals(copy, desktopQueue.saved().single())
            queue.setPosition(1_900)
            assertEquals(shared.savedQueues, sync.snapshot().savedQueues)
            Unit
        } finally { phoneStore.close(); desktopStore.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun aSharedShuffledSavedQueueKeepsItsShuffleModeAndCanRestoreItsOriginalOrder() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-library-sync-shuffled-queues")
        val firstStore = openMusicStore(directory.resolve("phone.db").toString())
        val secondStore = openMusicStore(directory.resolve("desktop.db").toString())
        try {
            val first = MusicLibrary(firstStore)
            val second = MusicLibrary(secondStore)
            val phone = (1..4).map { first.importTrack(TrackMetadata("Song $it"), TrackSource("server:fixture:$it", SourceKind.SERVER, "$it")).id }
            val desktop = (1..4).map { second.importTrack(TrackMetadata("Song $it"), TrackSource("server:fixture:$it", SourceKind.SERVER, "$it")).id }
            val queue = PlaybackQueue(firstStore)
            queue.replace(listOf(phone[0], phone[1], phone[1], phone[2], phone[3]))
            queue.shuffleAlbums(listOf(phone.take(2), phone.drop(2)), kotlin.random.Random(4))
            val saved = queue.save("Album shuffle")
            val desktopQueue = PlaybackQueue(secondStore)
            LibrarySync(secondStore, second).merge(LibrarySync(firstStore, first).snapshot())
            val copied = desktopQueue.saved().single()
            assertEquals(true, copied.snapshot.albumShuffled)
            kotlin.test.assertNotNull(copied.snapshot.unshuffledEntryIds)
            desktopQueue.restoreSaved(saved.id)
            desktopQueue.shuffle(false)
            assertEquals(listOf(desktop[0], desktop[1], desktop[1], desktop[2], desktop[3]), desktopQueue.snapshot().entries.map { it.trackId })
            Unit
        } finally { firstStore.close(); secondStore.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun aConfirmedSongMatchFollowsTheChosenCanonicalSongWhenLocalCopiesAreLinked() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-library-sync-linked-songs")
        val firstStore = openMusicStore(directory.resolve("phone.db").toString())
        val secondStore = openMusicStore(directory.resolve("desktop.db").toString())
        try {
            val first = MusicLibrary(firstStore)
            val second = MusicLibrary(secondStore)
            val phone = first.importTrack(TrackMetadata("Shared song"), TrackSource("local:phone", SourceKind.LOCAL, "/phone/song.mp3"))
            val desktop = second.importTrack(TrackMetadata("My song"), TrackSource("local:desktop", SourceKind.LOCAL, "/desktop/song.mp3"))
            val canonical = second.importTrack(TrackMetadata("Chosen copy"), TrackSource("local:chosen", SourceKind.LOCAL, "/desktop/copy.mp3"))
            first.setFavorite(phone.id, true)
            val phoneSync = LibrarySync(firstStore, first)
            val desktopSync = LibrarySync(secondStore, second)
            val initial = phoneSync.snapshot()
            desktopSync.merge(initial)
            desktopSync.mapTrack(initial.deviceId, phone.id, desktop.id)
            second.linkTracks(canonical.id, desktop.id)
            first.setFavorite(phone.id, false)
            desktopSync.merge(phoneSync.snapshot())
            assertEquals(false, second.findTrack(canonical.id)!!.favorite)
            assertEquals(emptyList(), desktopSync.unmatched())
            second.setRating(canonical.id, 4)
            phoneSync.merge(desktopSync.snapshot(initial.deviceId))
            assertEquals(4, first.findTrack(phone.id)!!.rating)
            Unit
        } finally { firstStore.close(); secondStore.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun clearingThisDevicesHistorySurvivesRestartAndDoesNotEraseTheOtherDevicesHistory() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-library-sync-clear-history")
        val firstStore = openMusicStore(directory.resolve("phone.db").toString())
        var secondStore = openMusicStore(directory.resolve("desktop.db").toString())
        try {
            val first = MusicLibrary(firstStore)
            val second = MusicLibrary(secondStore)
            val metadata = TrackMetadata("Night walk", durationMs = 120_000)
            val phone = first.importTrack(metadata, TrackSource("server:fixture:night", SourceKind.SERVER, "night"))
            second.importTrack(metadata, TrackSource("server:fixture:night", SourceKind.SERVER, "night"))
            var elapsed = 0L
            val phoneHistory = me.d3sox.nevumi.history.ListeningHistory(firstStore, first,
                wallClock = { 1_000 }, elapsedClock = { elapsed })
            val desktopHistory = me.d3sox.nevumi.history.ListeningHistory(secondStore, second)
            val playing = me.d3sox.nevumi.playback.PlaybackStatus(phone.id, playing = true, durationMs = 120_000, playbackId = "phone-playback")
            phoneHistory.record(playing)
            elapsed = 60_000
            phoneHistory.record(playing.copy(playing = false, ended = true))
            val phoneSync = LibrarySync(firstStore, first)
            LibrarySync(secondStore, second).merge(phoneSync.snapshot())
            assertEquals(1, desktopHistory.all().size)
            desktopHistory.clear()
            secondStore.close()
            secondStore = openMusicStore(directory.resolve("desktop.db").toString())
            val restoredLibrary = MusicLibrary(secondStore)
            val restoredSync = LibrarySync(secondStore, restoredLibrary)
            restoredSync.merge(phoneSync.snapshot())
            assertEquals(emptyList(), me.d3sox.nevumi.history.ListeningHistory(secondStore, restoredLibrary).all())
            assertEquals(emptyList(), restoredSync.snapshot().listens)
            assertEquals(1, phoneHistory.all().size)
            Unit
        } finally { firstStore.close(); secondStore.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun playlistEditsMadeIndependentlyKeepBothVersionsAndConvergeAfterRepeatedSyncs() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-library-sync-concurrent-playlists")
        val firstStore = openMusicStore(directory.resolve("phone.db").toString())
        val secondStore = openMusicStore(directory.resolve("desktop.db").toString())
        try {
            val first = MusicLibrary(firstStore)
            val second = MusicLibrary(secondStore)
            val metadata = TrackMetadata("Night walk", durationMs = 120_000)
            val phone = first.importTrack(metadata, TrackSource("server:fixture:night", SourceKind.SERVER, "night"))
            val desktop = second.importTrack(metadata, TrackSource("server:fixture:night", SourceKind.SERVER, "night"))
            val phonePlaylists = me.d3sox.nevumi.playlists.Playlists(firstStore)
            val desktopPlaylists = me.d3sox.nevumi.playlists.Playlists(secondStore)
            val original = phonePlaylists.create("Shared", listOf(phone.id))
            val phoneSync = LibrarySync(firstStore, first)
            val desktopSync = LibrarySync(secondStore, second)
            desktopSync.merge(phoneSync.snapshot())
            phoneSync.merge(desktopSync.snapshot())
            phonePlaylists.rename(original.id, "Phone edit")
            desktopPlaylists.rename(original.id, "Desktop edit")
            desktopPlaylists.append(original.id, desktop.id)
            val phoneChanges = phoneSync.snapshot()
            val desktopChanges = desktopSync.snapshot()
            desktopSync.merge(phoneChanges)
            phoneSync.merge(desktopChanges)
            repeat(3) {
                desktopSync.merge(phoneSync.snapshot())
                phoneSync.merge(desktopSync.snapshot())
            }
            val phoneLists = phonePlaylists.all().sortedBy { it.id }
            val desktopLists = desktopPlaylists.all().sortedBy { it.id }
            assertEquals(2, phoneLists.size)
            assertEquals(phoneLists.map { it.id to it.name }, desktopLists.map { it.id to it.name })
            assertEquals(listOf(1, 2), phoneLists.map { it.trackIds.size }.sorted())
            assertEquals(listOf(1, 2), desktopLists.map { it.trackIds.size }.sorted())
            assertEquals(setOf("Phone edit", "Desktop edit"), phoneLists.map { it.name.removeSuffix(" (conflict copy)") }.toSet())
            phonePlaylists.rename(original.id, "After syncing")
            desktopSync.merge(phoneSync.snapshot())
            assertEquals(2, desktopPlaylists.all().size)
            assertEquals("After syncing", desktopPlaylists.get(original.id)!!.name)
            Unit
        } finally { firstStore.close(); secondStore.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun aPairedDeviceUpdatesTheRecapPlaylistItReceivedInsteadOfAddingAnother() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-library-sync-recap-playlists")
        val stores = listOf("phone", "desktop").map { openMusicStore(directory.resolve("$it.db").toString()) }
        try {
            val (phone, desktop) = stores.map { store ->
                val library = MusicLibrary(store)
                val songs = listOf("night", "day").map { library.importTrack(TrackMetadata(it, durationMs = 120_000), TrackSource("server:fixture:$it", SourceKind.SERVER, it)) }
                Triple(LibrarySync(store, library), me.d3sox.nevumi.playlists.Playlists(store), songs.map { it.id })
            }
            suspend fun sync() = repeat(3) {
                desktop.first.merge(phone.first.snapshot())
                phone.first.merge(desktop.first.snapshot())
            }
            val saved = phone.second.saveRecap(2026, "Your 2026 in review", "") { phone.third }.second
            sync()
            assertEquals(saved.id, desktop.second.saveRecap(2026, "Your 2026 in review", "") { desktop.third.reversed() }.second.id)
            sync()
            assertEquals(listOf(saved.id to phone.third.reversed()), phone.second.all().map { it.id to it.trackIds })
            // When both change it at once, the copy that keeps the other version does not become the recap.
            phone.second.rename(saved.id, "Phone name")
            desktop.second.rename(saved.id, "Desktop name")
            sync()
            for (playlists in listOf(phone.second.all(), desktop.second.all())) assertEquals(2 to saved.id, playlists.size to playlists.recapOf(2026)?.id)
        } finally { stores.forEach { it.close() }; directory.toFile().deleteRecursively() }
    }

    @Test
    fun deletingSharedCollectionsRemovesTheirCopiesAndOlderSnapshotsCannotResurrectThem() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-library-sync-collection-deletion")
        val firstStore = openMusicStore(directory.resolve("phone.db").toString())
        val secondStore = openMusicStore(directory.resolve("desktop.db").toString())
        try {
            val first = MusicLibrary(firstStore)
            val second = MusicLibrary(secondStore)
            val metadata = TrackMetadata("Night walk", durationMs = 120_000)
            val phone = first.importTrack(metadata, TrackSource("server:fixture:night", SourceKind.SERVER, "night"))
            val desktop = second.importTrack(metadata, TrackSource("server:fixture:night", SourceKind.SERVER, "night"))
            val phonePlaylists = me.d3sox.nevumi.playlists.Playlists(firstStore)
            val desktopPlaylists = me.d3sox.nevumi.playlists.Playlists(secondStore)
            val playlist = phonePlaylists.create("Shared playlist", listOf(phone.id))
            val phoneQueue = PlaybackQueue(firstStore)
            phoneQueue.replace(listOf(phone.id))
            val saved = phoneQueue.save("Shared queue")
            val phoneSync = LibrarySync(firstStore, first)
            val desktopSync = LibrarySync(secondStore, second)
            val earlier = phoneSync.snapshot()
            desktopSync.merge(earlier)
            assertEquals(1, desktopPlaylists.all().size)
            val desktopQueue = PlaybackQueue(secondStore)
            assertEquals(1, desktopQueue.saved().size)
            desktopQueue.replace(listOf(desktop.id)); desktopQueue.setPosition(12_000)
            val active = desktopQueue.snapshot()
            phonePlaylists.delete(playlist.id)
            phoneQueue.deleteSaved(saved.id)
            desktopSync.merge(phoneSync.snapshot())
            assertEquals(null, desktopPlaylists.get(playlist.id))
            assertEquals(emptyList(), desktopQueue.saved())
            desktopSync.merge(earlier)
            assertEquals(null, desktopPlaylists.get(playlist.id))
            assertEquals(emptyList(), desktopQueue.saved())
            assertEquals(active, desktopQueue.snapshot())
            Unit
        } finally { firstStore.close(); secondStore.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun syncingDoesNotExportAnUntouchedLocalMusicCatalogue() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-library-sync-minimal-export")
        val store = openMusicStore(directory.resolve("library.db").toString())
        try {
            val library = MusicLibrary(store)
            library.importTrack(TrackMetadata("Private unshared song", folder = "/private/music"),
                TrackSource("local:private", SourceKind.LOCAL, "/private/music/song.flac"))
            val snapshot = LibrarySync(store, library).snapshot()
            assertEquals(emptyList(), snapshot.tracks)
            assertEquals(emptyList(), snapshot.favorites)
            assertEquals(emptyList(), snapshot.ratings)
            assertFalse(Json.encodeToString(snapshot).contains("Private unshared song"))
            Unit
        } finally { store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun folderRulesWaitForALocalFolderMappingWithoutSharingOrDroppingTheOriginalPath() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-library-sync-folders")
        val firstStore = openMusicStore(directory.resolve("phone.db").toString())
        val secondStore = openMusicStore(directory.resolve("desktop.db").toString())
        try {
            val first = MusicLibrary(firstStore)
            val second = MusicLibrary(secondStore)
            val metadata = TrackMetadata("Northern Light", durationMs = 180_000, trackNumber = 1,
                folder = "/private/phone/ambient", recordingId = "b6e013dc-9d19-4f79-82f0-8027c6c0683d",
                releaseId = "43b582a8-f4c2-4631-8d7f-96667bad4271")
            first.importTrack(metadata, TrackSource("local:phone", SourceKind.LOCAL, "/private/phone/song.flac"))
            val desktop = second.importTrack(metadata.copy(folder = "/private/desktop/ambient"),
                TrackSource("local:desktop", SourceKind.LOCAL, "/private/desktop/song.flac"))
            second.importTrack(TrackMetadata("Other folder", folder = "/private/desktop/other"),
                TrackSource("local:other", SourceKind.LOCAL, "/private/desktop/other/other.mp3"))
            val phonePlaylists = me.d3sox.nevumi.playlists.Playlists(firstStore)
            val desktopPlaylists = me.d3sox.nevumi.playlists.Playlists(secondStore)
            val playlist = phonePlaylists.createSmart("My ambient folder", LibraryQuery(folder = metadata.folder))
            val phoneSync = LibrarySync(firstStore, first)
            val desktopSync = LibrarySync(secondStore, second)
            val snapshot = phoneSync.snapshot()
            desktopSync.merge(snapshot)
            assertEquals(null, desktopPlaylists.get(playlist.id))
            val request = desktopSync.pendingFolders().single()
            assertEquals(playlist.id, request.playlistId)
            assertEquals("My ambient folder", request.playlistName)
            assertFalse(Json.encodeToString(snapshot).contains("/private/"))
            desktopSync.mapFolder(request.folderToken, "/private/desktop/ambient")
            assertEquals("/private/desktop/ambient", desktopPlaylists.get(playlist.id)!!.rule!!.folder)
            assertEquals(listOf(desktop.id), desktopPlaylists.get(playlist.id)!!.trackIds)
            assertEquals(emptyList(), desktopSync.pendingFolders())
            phoneSync.merge(desktopSync.snapshot())
            assertEquals("/private/phone/ambient", phonePlaylists.get(playlist.id)!!.rule!!.folder)
            assertEquals(emptyList(), phoneSync.pendingFolders())
            Unit
        } finally { firstStore.close(); secondStore.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun savedQueuesShareTheirOrderAndRepeatOptionsWithoutChangingActivePlayback() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-library-sync-saved-queues")
        val firstStore = openMusicStore(directory.resolve("phone.db").toString())
        val secondStore = openMusicStore(directory.resolve("desktop.db").toString())
        try {
            val first = MusicLibrary(firstStore)
            val second = MusicLibrary(secondStore)
            val metadata = TrackMetadata("Northern Light", durationMs = 180_000, trackNumber = 1,
                recordingId = "b6e013dc-9d19-4f79-82f0-8027c6c0683d", releaseId = "43b582a8-f4c2-4631-8d7f-96667bad4271")
            val phone = first.importTrack(metadata, TrackSource("local:phone", SourceKind.LOCAL, "/phone/song.flac"))
            val desktop = second.importTrack(metadata, TrackSource("local:desktop", SourceKind.LOCAL, "/desktop/song.flac"))
            val phoneQueue = PlaybackQueue(firstStore)
            phoneQueue.replace(listOf(phone.id, phone.id)); phoneQueue.setPosition(91_000)
            phoneQueue.setRepeat(me.d3sox.nevumi.playback.RepeatMode.ONE, 3)
            val saved = phoneQueue.save("My commute")
            val desktopQueue = PlaybackQueue(secondStore)
            desktopQueue.replace(listOf(desktop.id)); desktopQueue.setPosition(41_000)
            val active = desktopQueue.snapshot()
            val phoneSync = LibrarySync(firstStore, first)
            val desktopSync = LibrarySync(secondStore, second)
            val snapshot = phoneSync.snapshot()
            desktopSync.merge(snapshot)
            val copied = desktopQueue.saved().single()
            assertEquals(saved.id, copied.id)
            assertEquals("My commute", copied.name)
            assertEquals(listOf(desktop.id, desktop.id), copied.snapshot.entries.map { it.trackId })
            assertEquals(me.d3sox.nevumi.playback.RepeatMode.ONE, copied.snapshot.repeatMode)
            assertEquals(3, copied.snapshot.repeatPlays)
            assertEquals(0, copied.snapshot.positionMs)
            assertEquals(active, desktopQueue.snapshot())
            val serialized = Json.encodeToString(snapshot)
            assertFalse(serialized.contains("positionMs"))
            assertFalse(serialized.contains("currentEntryId"))
            desktopQueue.restoreSaved(saved.id)
            assertEquals(listOf(desktop.id, desktop.id), desktopQueue.snapshot().entries.map { it.trackId })
            assertEquals(0, desktopQueue.snapshot().positionMs)
            Unit
        } finally { firstStore.close(); secondStore.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun savedQueueUpdatesPreserveEachDevicesLocalPlaybackPositionAndOccurrence() = runBlocking {
        val directory = Files.createTempDirectory("saved-queue-local-positions")
        val firstStore = openMusicStore(directory.resolve("phone.db").toString())
        val secondStore = openMusicStore(directory.resolve("desktop.db").toString())
        try {
            val first = MusicLibrary(firstStore)
            val second = MusicLibrary(secondStore)
            val metadata = TrackMetadata("Shared song", durationMs = 180_000, trackNumber = 1, discNumber = 1,
                recordingId = "b6e013dc-9d19-4f79-82f0-8027c6c0683d",
                releaseId = "43b582a8-f4c2-4631-8d7f-96667bad4271")
            val phone = first.importTrack(metadata, TrackSource("phone", SourceKind.LOCAL, "/phone/song.flac"))
            val desktop = second.importTrack(metadata, TrackSource("desktop", SourceKind.LOCAL, "/desktop/song.flac"))
            val phoneQueue = PlaybackQueue(firstStore)
            val desktopQueue = PlaybackQueue(secondStore)
            val phoneSync = LibrarySync(firstStore, first)
            val desktopSync = LibrarySync(secondStore, second)
            phoneQueue.replace(listOf(phone.id, phone.id), startIndex = 1)
            val saved = phoneQueue.save("Commute", select = true)
            phoneQueue.setPosition(91_000)
            desktopSync.merge(phoneSync.snapshot())
            desktopQueue.restoreSaved(saved.id)
            desktopQueue.select(desktopQueue.snapshot().entries.last().id)
            desktopQueue.setPosition(41_000)
            val occurrence = desktopQueue.snapshot().currentEntryId
            phoneQueue.append(phone.id)
            desktopSync.merge(phoneSync.snapshot())
            assertEquals(3, desktopQueue.saved().single().snapshot.entries.size)
            assertEquals(occurrence to 41_000L, desktopQueue.snapshot().currentEntryId to desktopQueue.snapshot().positionMs)
            assertEquals(41_000, desktopQueue.saved().single().snapshot.positionMs)
            assertEquals(91_000, phoneQueue.saved().single().snapshot.positionMs)
            val payload = Json.encodeToString(desktopSync.snapshot())
            assertFalse(payload.contains("positionMs"))
            assertFalse(payload.contains("selectedSavedQueueId"))
        } finally { firstStore.close(); secondStore.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun mixedAndSmartPlaylistsUseEachDevicesTrackIdsAndKeepDownloadPreferencesLocal() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-library-sync-playlists")
        val firstStore = openMusicStore(directory.resolve("phone.db").toString())
        val secondStore = openMusicStore(directory.resolve("desktop.db").toString())
        try {
            val first = MusicLibrary(firstStore)
            val second = MusicLibrary(secondStore)
            val metadata = TrackMetadata("Northern Light", "Fixture Artist", durationMs = 180_000, genres = listOf("Ambient"),
                trackNumber = 1, year = 2024, recordingId = "b6e013dc-9d19-4f79-82f0-8027c6c0683d",
                releaseId = "43b582a8-f4c2-4631-8d7f-96667bad4271")
            val phone = first.importTrack(metadata, TrackSource("local:phone", SourceKind.LOCAL, "/phone/song.flac"))
            val desktop = second.importTrack(metadata, TrackSource("local:desktop", SourceKind.LOCAL, "/desktop/song.flac"))
            val serverMetadata = TrackMetadata("Night walk", "Fixture Artist", durationMs = 120_000)
            val phoneServer = first.importTrack(serverMetadata, TrackSource("server:fixture:night", SourceKind.SERVER, "night"))
            val desktopServer = second.importTrack(serverMetadata, TrackSource("server:fixture:night", SourceKind.SERVER, "night"))
            first.setFavorite(phone.id, true)
            val phonePlaylists = me.d3sox.nevumi.playlists.Playlists(firstStore)
            val desktopPlaylists = me.d3sox.nevumi.playlists.Playlists(secondStore)
            val mixed = phonePlaylists.create("Mixed favorites", listOf(phoneServer.id, phone.id, phoneServer.id))
            phonePlaylists.setAutoDownload(mixed.id, true)
            phonePlaylists.edit(mixed.id, mixed.name, "Music for late evenings")
            phonePlaylists.setShuffle(mixed.id, true)
            phonePlaylists.setSort(mixed.id, me.d3sox.nevumi.playlists.PlaylistSort.ARTIST, true)
            val rule = LibraryQuery(favoritesOnly = true, genre = "Ambient", yearFrom = 2020)
            val smart = phonePlaylists.createSmart("Recent ambient favorites", rule)
            val phoneSync = LibrarySync(firstStore, first)
            val desktopSync = LibrarySync(secondStore, second)
            val snapshot = phoneSync.snapshot()
            desktopSync.merge(snapshot)
            assertEquals(listOf(desktopServer.id, desktop.id, desktopServer.id), desktopPlaylists.get(mixed.id)?.trackIds)
            assertEquals(false, desktopPlaylists.get(mixed.id)!!.autoDownload)
            assertEquals("Music for late evenings", desktopPlaylists.get(mixed.id)!!.description)
            assertTrue(desktopPlaylists.get(mixed.id)!!.shuffle)
            assertEquals(me.d3sox.nevumi.playlists.PlaylistSort.ARTIST, desktopPlaylists.get(mixed.id)!!.sort)
            assertTrue(desktopPlaylists.get(mixed.id)!!.descending)
            assertEquals(rule, desktopPlaylists.get(smart.id)!!.rule)
            assertEquals(listOf(desktop.id), desktopPlaylists.get(smart.id)!!.trackIds)
            assertFalse(Json.encodeToString(snapshot).contains("autoDownload"))
            desktopPlaylists.setAutoDownload(mixed.id, true)
            phonePlaylists.rename(mixed.id, "Changed on the phone")
            phonePlaylists.replaceTracks(mixed.id, listOf(phone.id, phoneServer.id))
            desktopSync.merge(phoneSync.snapshot())
            assertEquals("Changed on the phone", desktopPlaylists.get(mixed.id)!!.name)
            assertEquals(listOf(desktop.id, desktopServer.id), desktopPlaylists.get(mixed.id)!!.trackIds)
            assertEquals(true, desktopPlaylists.get(mixed.id)!!.autoDownload)
            Unit
        } finally { firstStore.close(); secondStore.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun anUnmatchedSongKeepsTheNewestChangeUntilItIsMappedEvenIfOlderSnapshotsArriveLater() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-library-sync-pending-revisions")
        val firstStore = openMusicStore(directory.resolve("phone.db").toString())
        val secondStore = openMusicStore(directory.resolve("desktop.db").toString())
        try {
            val first = MusicLibrary(firstStore)
            val second = MusicLibrary(secondStore)
            val metadata = TrackMetadata("Same title", durationMs = 180_000)
            val phone = first.importTrack(metadata, TrackSource("local:phone", SourceKind.LOCAL, "/phone/song.mp3"))
            val desktop = second.importTrack(metadata, TrackSource("local:desktop", SourceKind.LOCAL, "/desktop/song.mp3"))
            val phoneSync = LibrarySync(firstStore, first)
            val desktopSync = LibrarySync(secondStore, second)
            first.setFavorite(phone.id, true)
            val earlier = phoneSync.snapshot()
            first.setFavorite(phone.id, false)
            desktopSync.merge(phoneSync.snapshot())
            desktopSync.merge(earlier)
            assertEquals(1, desktopSync.unmatched().size)
            desktopSync.mapTrack(earlier.deviceId, phone.id, desktop.id)
            assertEquals(false, second.findTrack(desktop.id)!!.favorite)
            assertEquals(emptyList(), desktopSync.unmatched())
            Unit
        } finally { firstStore.close(); secondStore.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun forgettingAPeerDeletesItsUnmatchedSongsAndSharedLibrary() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-library-sync-forget")
        val firstStore = openMusicStore(directory.resolve("phone.db").toString())
        val secondStore = openMusicStore(directory.resolve("desktop.db").toString())
        try {
            val first = MusicLibrary(firstStore)
            val phone = first.importTrack(TrackMetadata("Only on the phone", durationMs = 180_000),
                TrackSource("local:phone", SourceKind.LOCAL, "/phone/song.mp3"))
            first.setFavorite(phone.id, true)
            val snapshot = LibrarySync(firstStore, first).snapshot()
            val desktopSync = LibrarySync(secondStore, MusicLibrary(secondStore))
            desktopSync.merge(snapshot)
            assertEquals(1, desktopSync.unmatched().size)
            desktopSync.forgetPeer(snapshot.deviceId)
            assertEquals(emptyList(), desktopSync.unmatched())
            assertEquals(null, secondStore.read<SyncSnapshot>("sync:received:${snapshot.deviceId}"))
            kotlin.test.assertFails { desktopSync.mapTrack(snapshot.deviceId, phone.id, phone.id) }
            Unit
        } finally { firstStore.close(); secondStore.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun sharedListeningHistoryCountsEachPlayOnceAndNeverRescrobblesImportedEvents() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-library-sync-history")
        val firstStore = openMusicStore(directory.resolve("phone.db").toString())
        val secondStore = openMusicStore(directory.resolve("desktop.db").toString())
        val http = io.ktor.client.HttpClient(io.ktor.client.engine.mock.MockEngine { request ->
            check(request.url.encodedPath.endsWith("validate-token"))
            respond("""{"valid":true,"user_name":"fixture"}""", headers = io.ktor.http.headersOf(io.ktor.http.HttpHeaders.ContentType, "application/json"))
        })
        val secrets = mutableMapOf<String, String>()
        val vault = object : me.d3sox.nevumi.security.CredentialVault {
            override suspend fun save(key: String, secret: String) { secrets[key] = secret }
            override suspend fun read(key: String) = secrets[key]
            override suspend fun delete(key: String) { secrets.remove(key) }
        }
        val first = MusicLibrary(firstStore)
        val second = MusicLibrary(secondStore)
        val scrobbling = me.d3sox.nevumi.history.Scrobbling(secondStore, second, http, vault, now = { 0 })
        try {
            val metadata = TrackMetadata("Northern Light", "Fixture Artist", durationMs = 180_000, trackNumber = 1,
                recordingId = "b6e013dc-9d19-4f79-82f0-8027c6c0683d", releaseId = "43b582a8-f4c2-4631-8d7f-96667bad4271")
            val phone = first.importTrack(metadata, TrackSource("local:phone", SourceKind.LOCAL, "/phone/song.flac"))
            val desktop = second.importTrack(metadata, TrackSource("local:desktop", SourceKind.LOCAL, "/desktop/song.flac"))
            val phoneSync = LibrarySync(firstStore, first)
            val desktopSync = LibrarySync(secondStore, second)
            var elapsed = 0L
            val phoneHistory = me.d3sox.nevumi.history.ListeningHistory(firstStore, first,
                wallClock = { 1_000 }, elapsedClock = { elapsed })
            val desktopHistory = me.d3sox.nevumi.history.ListeningHistory(secondStore, second)
            val playing = me.d3sox.nevumi.playback.PlaybackStatus(phone.id, playing = true,
                durationMs = 180_000, playbackId = "phone-playback")
            phoneHistory.record(playing)
            val earlier = phoneSync.snapshot()
            elapsed = 90_000
            phoneHistory.record(playing.copy(playing = false, ended = true, positionMs = elapsed))
            scrobbling.connectListenBrainz("fixture-token", "https://listenbrainz.example.test")
            val complete = phoneSync.snapshot()
            desktopSync.merge(complete)
            desktopSync.merge(complete)
            desktopSync.merge(earlier)
            assertEquals(1, desktopHistory.all().size)
            assertEquals(desktop.id, desktopHistory.all().single().trackId)
            assertEquals(1, desktopHistory.statistics().getValue(desktop.id).playCount)
            assertEquals(90_000, desktopHistory.statistics().getValue(desktop.id).listenedMs)
            scrobbling.enqueueEligible()
            assertEquals(emptyList(), scrobbling.submissions())
            phoneSync.merge(desktopSync.snapshot())
            assertEquals(1, phoneHistory.all().size)
            Unit
        } finally { scrobbling.closeAndJoin(); http.close(); firstStore.close(); secondStore.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun favoritesAndRatingsMergeIndependentlyAndClearingARatingPropagates() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-library-sync-independent-marks")
        val firstStore = openMusicStore(directory.resolve("phone.db").toString())
        val secondStore = openMusicStore(directory.resolve("desktop.db").toString())
        try {
            val first = MusicLibrary(firstStore)
            val second = MusicLibrary(secondStore)
            val metadata = TrackMetadata("Northern Light", durationMs = 180_000, trackNumber = 1,
                recordingId = "b6e013dc-9d19-4f79-82f0-8027c6c0683d", releaseId = "43b582a8-f4c2-4631-8d7f-96667bad4271")
            val phone = first.importTrack(metadata, TrackSource("local:phone", SourceKind.LOCAL, "/phone/song.flac"))
            val desktop = second.importTrack(metadata, TrackSource("local:desktop", SourceKind.LOCAL, "/desktop/song.flac"))
            val phoneSync = LibrarySync(firstStore, first)
            val desktopSync = LibrarySync(secondStore, second)
            first.setFavorite(phone.id, true)
            second.setRating(desktop.id, 5)
            val phoneSnapshot = phoneSync.snapshot()
            val desktopSnapshot = desktopSync.snapshot()
            desktopSync.merge(phoneSnapshot)
            phoneSync.merge(desktopSnapshot)
            assertEquals(5, first.findTrack(phone.id)!!.rating)
            assertEquals(true, first.findTrack(phone.id)!!.favorite)
            assertEquals(5, second.findTrack(desktop.id)!!.rating)
            assertEquals(true, second.findTrack(desktop.id)!!.favorite)
            second.setRating(desktop.id, 0)
            phoneSync.merge(desktopSync.snapshot())
            assertEquals(0, first.findTrack(phone.id)!!.rating)
            assertEquals(true, first.findTrack(phone.id)!!.favorite)
            Unit
        } finally { firstStore.close(); secondStore.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun aRetriedOlderSnapshotCannotRestoreAFavoriteThatWasRemovedOnTheOtherDevice() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-library-sync-favorite-removal")
        val firstStore = openMusicStore(directory.resolve("phone.db").toString())
        val database = directory.resolve("desktop.db").toString()
        var secondStore = openMusicStore(database)
        try {
            val first = MusicLibrary(firstStore)
            var second = MusicLibrary(secondStore)
            val metadata = TrackMetadata("Northern Light", durationMs = 180_000, trackNumber = 1,
                recordingId = "b6e013dc-9d19-4f79-82f0-8027c6c0683d", releaseId = "43b582a8-f4c2-4631-8d7f-96667bad4271")
            val phone = first.importTrack(metadata, TrackSource("local:phone", SourceKind.LOCAL, "/phone/song.flac"))
            val desktop = second.importTrack(metadata, TrackSource("local:desktop", SourceKind.LOCAL, "/desktop/song.flac"))
            val phoneSync = LibrarySync(firstStore, first)
            var desktopSync = LibrarySync(secondStore, second)
            first.setFavorite(phone.id, true)
            val older = phoneSync.snapshot()
            desktopSync.merge(older)
            second.setFavorite(desktop.id, false)
            val removal = desktopSync.snapshot()
            secondStore.close(); secondStore = openMusicStore(database)
            second = MusicLibrary(secondStore); desktopSync = LibrarySync(secondStore, second)
            desktopSync.merge(older)
            assertEquals(false, second.findTrack(desktop.id)!!.favorite)
            phoneSync.merge(removal)
            assertEquals(false, first.findTrack(phone.id)!!.favorite)
            desktopSync.merge(phoneSync.snapshot())
            desktopSync.merge(older)
            assertEquals(false, second.findTrack(desktop.id)!!.favorite)
            Unit
        } finally { firstStore.close(); secondStore.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun songsSharedOnlyForAPlaybackTransferStopWaitingForAMatchAfterTheNextSync() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-library-sync-transfer-songs")
        val firstStore = openMusicStore(directory.resolve("phone.db").toString())
        val secondStore = openMusicStore(directory.resolve("desktop.db").toString())
        try {
            val first = MusicLibrary(firstStore)
            val second = MusicLibrary(secondStore)
            val queued = first.importTrack(TrackMetadata("Queued", durationMs = 180_000), TrackSource("local:queued", SourceKind.LOCAL, "/phone/queued.mp3"))
            val favorite = first.importTrack(TrackMetadata("Favorite", durationMs = 180_000), TrackSource("local:favorite", SourceKind.LOCAL, "/phone/favorite.mp3"))
            first.setFavorite(favorite.id, true)
            val phoneSync = LibrarySync(firstStore, first)
            val desktopSync = LibrarySync(secondStore, second)
            desktopSync.merge(phoneSync.snapshot())
            desktopSync.merge(phoneSync.songs(desktopSync.deviceId(), setOf(queued.id)))
            assertEquals(setOf(queued.id, favorite.id), desktopSync.unmatched().map { it.track.key }.toSet())
            desktopSync.merge(phoneSync.snapshot())
            assertEquals(listOf(favorite.id), desktopSync.unmatched().map { it.track.key })
            Unit
        } finally { firstStore.close(); secondStore.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun unidentifiedSongsWaitForAnExplicitMappingWhichSurvivesRestart() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-library-sync-unmatched")
        val firstStore = openMusicStore(directory.resolve("phone.db").toString())
        val database = directory.resolve("desktop.db").toString()
        var secondStore = openMusicStore(database)
        try {
            val first = MusicLibrary(firstStore)
            var second = MusicLibrary(secondStore)
            val metadata = TrackMetadata("Same title", "Same artist", "Same album", 180_000)
            val phone = first.importTrack(metadata, TrackSource("local:phone", SourceKind.LOCAL, "/phone/song.mp3"))
            val desktop = second.importTrack(metadata, TrackSource("local:desktop", SourceKind.LOCAL, "/desktop/song.mp3"))
            first.setFavorite(phone.id, true)
            val phoneSync = LibrarySync(firstStore, first)
            var desktopSync = LibrarySync(secondStore, second)
            val snapshot = phoneSync.snapshot()
            desktopSync.merge(snapshot)
            assertEquals(false, second.findTrack(desktop.id)!!.favorite)
            assertEquals(phone.id, desktopSync.unmatched().single().track.key)
            secondStore.close(); secondStore = openMusicStore(database)
            second = MusicLibrary(secondStore); desktopSync = LibrarySync(secondStore, second)
            assertEquals(snapshot.deviceId, desktopSync.unmatched().single().peerDeviceId)
            desktopSync.mapTrack(snapshot.deviceId, phone.id, desktop.id)
            assertEquals(true, second.findTrack(desktop.id)!!.favorite)
            assertEquals(emptyList(), desktopSync.unmatched())
            second.setRating(desktop.id, 4)
            phoneSync.merge(desktopSync.snapshot(snapshot.deviceId))
            assertEquals(4, first.findTrack(phone.id)!!.rating)
            assertEquals(emptyList(), phoneSync.unmatched())
            first.setFavorite(phone.id, false)
            desktopSync.merge(phoneSync.snapshot())
            assertEquals(false, second.findTrack(desktop.id)!!.favorite)
            assertEquals(1, second.tracks().size)
            Unit
        } finally { firstStore.close(); secondStore.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun favoritesMatchIdentifiedSongsAcrossDevicesWithoutSharingPrivatePathsOrPlaybackState() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-library-sync-favorites")
        val firstStore = openMusicStore(directory.resolve("phone.db").toString())
        val secondStore = openMusicStore(directory.resolve("desktop.db").toString())
        try {
            val first = MusicLibrary(firstStore)
            val second = MusicLibrary(secondStore)
            val metadata = TrackMetadata("Northern Light", "Fixture Artist", "Fixture Album", 180_000,
                trackNumber = 1, folder = "/private/phone-music", recordingId = "b6e013dc-9d19-4f79-82f0-8027c6c0683d",
                releaseId = "43b582a8-f4c2-4631-8d7f-96667bad4271")
            val phone = first.importTrack(metadata, TrackSource("local:/private/phone-music/song.flac", SourceKind.LOCAL,
                "content://private-audio/17"))
            first.importTrack(metadata, TrackSource("server:fixture:song-17", SourceKind.SERVER,
                "https://music.example.test/song?password=fixture-secret", filePath = "/private/server-music/song.flac"))
            val desktop = second.importTrack(metadata.copy(folder = "/private/desktop-music"),
                TrackSource("local:/private/desktop-music/song.flac", SourceKind.LOCAL, "/private/desktop-music/song.flac"))
            assertNotEquals(phone.id, desktop.id)
            first.setFavorite(phone.id, true)
            val queue = PlaybackQueue(secondStore)
            queue.replace(listOf(desktop.id)); queue.setPosition(41_000)
            val originalQueue = queue.snapshot()
            val phoneSync = LibrarySync(firstStore, first)
            val desktopSync = LibrarySync(secondStore, second)
            val snapshot = phoneSync.snapshot()
            desktopSync.merge(snapshot)
            assertEquals(true, second.findTrack(desktop.id)!!.favorite)
            assertEquals(1, second.tracks().size)
            assertEquals(originalQueue, queue.snapshot())
            val serialized = Json.encodeToString(snapshot)
            for (privateValue in listOf("/private/", "content://", "fixture-secret", "music.example.test", "41_000"))
                assertFalse(serialized.contains(privateValue), "Sync exported $privateValue")
            assertEquals("", snapshot.tracks.single().metadata.folder)
            assertNotEquals(phoneSync.deviceId(), desktopSync.deviceId())
            Unit
        } finally { firstStore.close(); secondStore.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun laterSyncsShareOnlyRecentOrUnfinishedListens() = runBlocking {
        val directory = Files.createTempDirectory("incremental-listens")
        val store = openMusicStore(directory.resolve("library.db").toString())
        try {
            val library = MusicLibrary(store)
            val track = library.importTrack(TrackMetadata("Song"), TrackSource("server:fixture:1", SourceKind.SERVER, "1"))
            fun listen(id: String, startedAt: Long, ended: Boolean, importedAt: Long? = null) = me.d3sox.nevumi.history.Listen(id, track.id,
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
            val wire = Json { encodeDefaults = true }.encodeToString(sync.snapshot())
            assertFalse(wire.contains("importedAt"), "Shared snapshots keep the wire format previous versions accept")
        } finally { store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun aLibraryLargerThanOneMessageIsSharedInPartsThatMergeOnTheirOwn() = runBlocking {
        val directory = Files.createTempDirectory("sync-long-history")
        val stores = (0..1).map { openMusicStore(directory.resolve("$it.db").toString()) }
        try {
            val libraries = stores.map(::MusicLibrary)
            val tracks = libraries.map { library -> List(5) {
                library.importTrack(TrackMetadata("Song $it"), TrackSource("server:fixture:$it", SourceKind.SERVER, "$it")).id
            } }
            libraries[0].setFavorite(tracks[0][4], true)
            // The size counts bytes, and each of these characters takes three.
            val metadata = TrackMetadata("曲".repeat(1_000))
            ListeningHistory(stores[0], libraries[0]).import(List(100) {
                Listen("listen-$it", tracks[0][it % 4], "play-$it", 1_000L + it, metadata, ended = true)
            })
            val (phone, desktop) = stores.zip(libraries).map { (store, library) -> LibrarySync(store, library) }
            val pages = phone.pages(null, null, limit = 32 * 1024)
            var parts = 0
            do {
                val page = pages.next()
                parts++
                assertTrue(Json.encodeToString(page.snapshot).encodeToByteArray().size < 33 * 1024)
                desktop.merge(page.snapshot)
                if (parts == 1) {
                    // Played for the first time while the other parts are still on their way.
                    val source = TrackSource("server:fixture:late", SourceKind.SERVER, "late")
                    libraries.forEach { it.importTrack(TrackMetadata("Late"), source) }
                    val late = libraries[0].tracks().single { it.metadata.title == "Late" }.id
                    ListeningHistory(stores[0], libraries[0]).import(listOf(Listen("z-late", late, "play-late", 1, TrackMetadata("Late"), ended = true)))
                }
            } while (page.more)
            assertTrue(parts >= 10)
            val received = ListeningHistory(stores[1], libraries[1]).recorded()
            val late = libraries[1].tracks().single { it.metadata.title == "Late" }.id
            assertEquals(List(100) { "listen-$it" to tracks[1][it % 4] }.toSet() + ("z-late" to late), received.map { it.id to it.trackId }.toSet())
            assertEquals(true, libraries[1].findTrack(tracks[1][4])!!.favorite)
            assertEquals(emptyList(), desktop.unmatched())
        } finally { stores.forEach { it.close() }; directory.toFile().deleteRecursively() }
    }

    @Test
    fun listensOfUnmatchedSongsWaitOutsideThePeersRecordUntilTheirSongIsMatchedOrTheHistoryIsCleared() = runBlocking {
        val directory = Files.createTempDirectory("sync-waiting-listens")
        val stores = (0..1).map { openMusicStore(directory.resolve("$it.db").toString()) }
        try {
            val libraries = stores.map(::MusicLibrary)
            val songs = libraries.map { library -> List(2) {
                library.importTrack(TrackMetadata("Song $it"), TrackSource("local:$it", SourceKind.LOCAL, "/song-$it.mp3")).id
            } }
            val histories = stores.zip(libraries).map { (store, library) -> ListeningHistory(store, library) }
            histories[0].import(List(6) { Listen("listen-$it", songs[0][it % 2], "play-$it", 1_000L + it, TrackMetadata("Song"), ended = true) })
            val (phone, desktop) = stores.zip(libraries).map { (store, library) -> LibrarySync(store, library) }
            val snapshot = phone.snapshot()
            val (early, late) = snapshot.listens.partition { it.id < "listen-3" }
            desktop.merge(snapshot.copy(listens = early))
            val received = "sync:received:${snapshot.deviceId}"
            assertEquals(emptyList(), stores[1].read<SyncSnapshot>(received)!!.listens)
            // Versions up to 0.35 kept them there.
            stores[1].put(received, "sync-received", stores[1].read<SyncSnapshot>(received)!!.copy(listens = late))
            desktop.merge(snapshot.copy(listens = emptyList(), tracks = emptyList()))
            assertEquals(songs[0].toSet(), desktop.unmatched().map { it.track.key }.toSet())
            desktop.mapTrack(snapshot.deviceId, songs[0][0], songs[1][0])
            assertEquals(setOf("listen-0", "listen-2", "listen-4"), histories[1].recorded().map { it.id }.toSet())
            histories[1].clear()
            desktop.mapTrack(snapshot.deviceId, songs[0][1], songs[1][1])
            desktop.merge(phone.snapshot())
            assertEquals(emptyList(), histories[1].recorded())
        } finally { stores.forEach { it.close() }; directory.toFile().deleteRecursively() }
    }
}
