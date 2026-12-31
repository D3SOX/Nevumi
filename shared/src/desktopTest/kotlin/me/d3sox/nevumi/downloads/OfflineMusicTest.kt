package me.d3sox.nevumi.downloads

import me.d3sox.nevumi.testing.*
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.navidrome.*
import me.d3sox.nevumi.playlists.Playlists
import me.d3sox.nevumi.storage.MusicStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import me.d3sox.nevumi.settings.MusicPreferences
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.delay
import me.d3sox.nevumi.queue.PlaybackQueue
import kotlinx.coroutines.channels.Channel
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import okio.ByteString.Companion.encodeUtf8

class OfflineMusicTest {
    private fun TestLibrary.offline(client: NavidromeClient, scheduleWork: ((Boolean, Boolean) -> Unit)? = null) =
        OfflineMusic(store, library, { client }, directory.resolve("audio").toString(), Playlists(store), scheduleWork = scheduleWork)

    private suspend fun TestLibrary.import(client: NavidromeClient, song: ServerSong) =
        library.importTrack(song.metadata, TrackSource("server:${client.serverId}:${song.id}", SourceKind.SERVER, song.id))

    private suspend fun TestLibrary.importServerSong(client: NavidromeClient, title: String, id: String = "song") =
        library.importTrack(TrackMetadata(title), TrackSource("server:${client.serverId}:$id", SourceKind.SERVER, id))

    private fun mockServer(http: HttpClient) = NavidromeClient(http, "https://music.example", ServerCredentials("test", "test"))

    private fun MockRequestHandleScope.respondSong(title: String, id: String = "song", suffix: String = "flac") =
        respond("""{"subsonic-response":{"status":"ok","song":{"id":"$id","title":"$title","suffix":"$suffix","size":8}}}""",
            headers = headersOf(HttpHeaders.ContentType, "application/json"))

    private fun MockRequestHandleScope.respondMissingSong() =
        respond("""{"subsonic-response":{"status":"failed","error":{"code":70,"message":"Song not found"}}}""",
            headers = headersOf(HttpHeaders.ContentType, "application/json"))

    @Test
    fun anAutomaticallyDownloadedSmartPlaylistFollowsNewFavoritesAndReleasesOldProtection() = withLibrary {
        val http = HttpClient(OkHttp).closing()
        val client = fixtureNavidrome(http)
        val tracks = client.songs().associate { song -> song.metadata.title to
            import(client, song) }
        val playlists = Playlists(store)
        var current = tracks.getValue("Northern Light")
        library.setFavorite(current.id, true)
        val playlist = playlists.createSmart("Offline favorites", me.d3sox.nevumi.library.LibraryQuery(favoritesOnly = true))
        playlists.setAutoDownload(playlist.id, true)
        val downloads = OfflineMusic(store, library, { client }, directory.resolve("audio").toString(), playlists).closing()
        withTimeout(5_000) { downloads.state.first { it[current.id]?.status == DownloadStatus.COMPLETE } }
        for (title in listOf("Long Way Home", "Night Walk")) {
            library.setFavorite(current.id, false)
            current = tracks.getValue(title)
            library.setFavorite(current.id, true)
            withTimeout(5_000) { downloads.state.first { it[current.id]?.status == DownloadStatus.COMPLETE } }
        }
        downloads.emptyCache(store)
        assertEquals(listOf("Night Walk"), library.tracks().filter {
            SourceResolver.resolve(it.sources, online = false) != null
        }.map { it.metadata.title })
    }

    @Test
    fun requestingAMissingCompletedDownloadRestoresItsAudioAfterRestart() = withLibrary {
        val http = HttpClient(OkHttp).closing()
        val client = fixtureNavidrome(http)
        val song = client.songs().single { it.metadata.title == "Northern Light" }
        val track = import(client, song)
        val before = offline(client, scheduleWork = { _, _ -> }).closing()
        before.request(listOf(track.id))
        before.runPending()
        val downloaded = before.state.value.getValue(track.id)
        assertEquals(DownloadStatus.COMPLETE, downloaded.status)
        before.closeAndJoin()
        Files.delete(Path.of(downloaded.path!!))
        reopen()
        val restored = offline(client, scheduleWork = { _, _ -> }).closing()
        restored.request(listOf(track.id))
        restored.runPending()
        val recovered = restored.state.value.getValue(track.id)
        assertEquals(DownloadStatus.COMPLETE, recovered.status)
        assertEquals(true, Files.isRegularFile(Path.of(recovered.path!!)))
        assertEquals(song.sizeBytes, Files.size(Path.of(recovered.path)))
        restored.emptyCache(store)
        assertEquals(recovered.path, SourceResolver.resolve(library.findTrack(track.id)!!.sources, online = false)?.location)
    }

    @Test
    fun anExplicitDownloadUsesTheConnectedServerInsteadOfAnOldServersCollidingSongId() = withLibrary {
        val http = HttpClient(OkHttp).closing()
        val client = fixtureNavidrome(http)
        val songs = client.songs().associateBy { it.metadata.title }
        val current = songs.getValue("Northern Light")
        val colliding = songs.getValue("Long Way Home")
        val previous = NavidromeClient(http, "https://previous.example", ServerCredentials("test", "test"))
        val track = library.importTrack(current.metadata,
            TrackSource("server:${previous.serverId}:${colliding.id}", SourceKind.SERVER, colliding.id))
        library.importTrack(current.metadata,
            TrackSource("server:${client.serverId}:${current.id}", SourceKind.SERVER, current.id), linkTo = track.id)
        val worker = offline(client, scheduleWork = { _, _ -> }).closing()
        worker.request(listOf(track.id))
        worker.runPending()
        val complete = worker.state.value.getValue(track.id)
        assertEquals(DownloadStatus.COMPLETE, complete.status)
        assertEquals(-1L, Files.mismatch(northernLight, Path.of(complete.path!!)))
    }

    @Test
    fun anOperatingSystemScheduledDownloadWaitsForAdmissionAndRestoresItsPlanAfterRestart() = withLibrary {
        val http = HttpClient(OkHttp).closing()
        val scheduled = Channel<Unit>(Channel.CONFLATED)
        val client = fixtureNavidrome(http)
        val song = client.songs().single { it.metadata.title == "Northern Light" }
        val track = import(client, song)
        val before = OfflineMusic(store, library, { client }, directory.resolve("audio").toString(), Playlists(store),
            scheduleWork = { _, _ -> scheduled.trySend(Unit) }).closing()
        before.request(listOf(track.id))
        withTimeout(3_000) { scheduled.receive() }
        delay(200)
        assertEquals(DownloadStatus.PENDING, before.state.value[track.id]?.status)
        assertEquals(null, SourceResolver.resolve(library.findTrack(track.id)!!.sources, online = false))
        before.closeAndJoin()
        reopen()
        val restored = OfflineMusic(store, library, { client }, directory.resolve("audio").toString(), Playlists(store),
            scheduleWork = { _, _ -> scheduled.trySend(Unit) }).closing()
        restored.runPending()
        val complete = restored.state.value.getValue(track.id)
        assertEquals(DownloadStatus.COMPLETE, complete.status)
        assertEquals(song.sizeBytes, Files.size(Path.of(complete.path!!)))
        restored.emptyCache(store)
        assertEquals(SourceKind.DOWNLOAD, SourceResolver.resolve(library.findTrack(track.id)!!.sources, online = false)?.kind)
    }

    // Android lets new work replace a download job that waits in backoff, so requesting an already downloaded song must not count as new work.
    @Test
    fun onlyARequestThatAddsADownloadAsksThePlatformForNewWork() = withLibrary {
        val audio = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val http = HttpClient(MockEngine { request ->
            if (request.url.encodedPath.endsWith("getSong.view"))
                respondSong("Song")
            else respond(audio, headers = headersOf(HttpHeaders.ContentType, "audio/flac"))
        }).closing()
        val client = mockServer(http)
        val track = importServerSong(client, "Song")
        val scheduled = mutableListOf<Pair<Boolean, Boolean>>()
        val worker = OfflineMusic(store, library, { client }, directory.resolve("audio").toString(), Playlists(store),
            scheduleWork = { userInitiated, newWork -> synchronized(scheduled) { scheduled += userInitiated to newWork } }).closing()
        worker.request(listOf(track.id), owner = null)
        assertEquals(true, synchronized(scheduled) { (false to true) in scheduled })
        worker.runPending()
        assertEquals(DownloadStatus.COMPLETE, worker.state.value[track.id]?.status)
        synchronized(scheduled) { scheduled.clear() }
        worker.request(listOf(track.id), owner = null)
        assertEquals(emptyList(), synchronized(scheduled) { scheduled.filter { (_, newWork) -> newWork } })
    }

    @Test
    fun cancellingAnActiveDownloadDeletesItsPartialAudioAndAnExplicitRequestStartsAgain() = withLibrary {
        val audio = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val body = ByteChannel(autoFlush = true)
        body.writeFully(audio.copyOfRange(0, 4))
        val firstStream = AtomicBoolean(true)
        val http = HttpClient(MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("getSong.view") -> respondSong("Cancelled song")
                firstStream.compareAndSet(true, false) -> respond(body, headers = headersOf(HttpHeaders.ContentType, "audio/flac"))
                else -> respond(audio, headers = headersOf(HttpHeaders.ContentType, "audio/flac"))
            }
        }).closing()
        val client = mockServer(http)
        val track = importServerSong(client, "Cancelled song")
        val worker = offline(client)
        try {
            worker.request(listOf(track.id))
            withTimeout(3_000) { worker.state.first { it[track.id]?.bytesDownloaded == 4L } }
            worker.remove(track.id)
            assertEquals(false, worker.state.value.containsKey(track.id))
            assertEquals(emptyList<Path>(), Files.list(directory.resolve("audio")).use { it.toList() })
            worker.request(listOf(track.id))
            val downloaded = withTimeout(3_000) { worker.state.first { it[track.id]?.status == DownloadStatus.COMPLETE } }.getValue(track.id)
            assertContentEquals(audio, Files.readAllBytes(Path.of(downloaded.path!!)))
        } finally {
            worker.closeAndJoin(); body.cancel(CancellationException("Test complete"))
        }
    }

    @Test
    fun theRestoredQueueSongStaysCachedWhenTheAppReopensOfflineWithCachingDisabled() = withLibrary {
        val http = HttpClient(OkHttp).closing()
        val client = fixtureNavidrome(http)
        val song = client.songs().first()
        val track = import(client, song)
        PlaybackQueue(store).replace(listOf(track.id))
        val worker = offline(client).closing()
        worker.useTrack(track.id)
        worker.request(listOf(track.id), owner = null)
        val downloaded = withTimeout(3_000) { worker.state.first { it[track.id]?.status == DownloadStatus.COMPLETE } }.getValue(track.id)
        MusicPreferences(store).update { it.copy(cacheBytes = 0) }
        worker.closeAndJoin()
        reopen()
        val restored = OfflineMusic(store, library, { null }, directory.resolve("audio").toString(), Playlists(store)).closing()
        restored.emptyCache(store)
        assertEquals(downloaded.path, SourceResolver.resolve(library.findTrack(track.id)!!.sources, online = false)?.location)
        assertEquals(song.sizeBytes, Files.size(Path.of(downloaded.path!!)))
    }

    @Test
    fun losingTheNetworkPausesATransferAndAllowingMeteredDownloadsResumesItsSavedBytes() = withLibrary {
        val audio = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val body = ByteChannel(autoFlush = true)
        body.writeFully(audio.copyOfRange(0, 4))
        val http = HttpClient(MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("getSong.view") -> respondSong("Network song")
                request.headers[HttpHeaders.Range] == "bytes=4-" && request.headers[HttpHeaders.IfRange] == "\"audio-v1\"" -> respond(audio.copyOfRange(4, 8),
                    HttpStatusCode.PartialContent, headersOf(HttpHeaders.ContentType to listOf("audio/flac"),
                        HttpHeaders.ContentRange to listOf("bytes 4-7/8"), HttpHeaders.ETag to listOf("\"audio-v1\"")))
                else -> respond(body, headers = headersOf(HttpHeaders.ContentType to listOf("audio/flac"), HttpHeaders.ETag to listOf("\"audio-v1\"")))
            }
        }).closing()
        val client = mockServer(http)
        val network = MutableStateFlow(DownloadNetwork())
        val track = importServerSong(client, "Network song")
        val worker = OfflineMusic(store, library, { client }, directory.resolve("audio").toString(), Playlists(store), network)
        try {
            worker.request(listOf(track.id))
            withTimeout(3_000) { worker.state.first { it[track.id]?.bytesDownloaded == 4L } }
            network.value = DownloadNetwork(connected = false)
            withTimeout(3_000) { worker.state.first { it[track.id]?.status == DownloadStatus.PAUSED } }
            network.value = DownloadNetwork(connected = true, metered = true)
            delay(500)
            assertEquals(DownloadStatus.PAUSED, worker.state.value[track.id]?.status)
            MusicPreferences(store).update { it.copy(downloadOnMetered = true) }
            val downloaded = withTimeout(3_000) { worker.state.first { it[track.id]?.status == DownloadStatus.COMPLETE } }.getValue(track.id)
            assertContentEquals(audio, Files.readAllBytes(Path.of(downloaded.path!!)))
        } finally {
            worker.closeAndJoin(); body.cancel(CancellationException("Test complete"))
        }
    }

    @Test
    fun downloadsWaitOnAMeteredConnectionThenStartWhenAnUnmeteredNetworkArrives() = withLibrary {
        val http = HttpClient(OkHttp).closing()
        val client = fixtureNavidrome(http)
        val song = client.songs().first()
        val track = import(client, song)
        val network = MutableStateFlow(DownloadNetwork(connected = true, metered = true))
        val worker = OfflineMusic(store, library, { client }, directory.resolve("audio").toString(), Playlists(store), network).closing()
        worker.request(listOf(track.id))
        withTimeout(3_000) { worker.state.first { it.containsKey(track.id) } }
        delay(500)
        assertEquals(DownloadStatus.PENDING, worker.state.value[track.id]?.status)
        assertEquals(null, SourceResolver.resolve(library.findTrack(track.id)!!.sources, online = false))
        network.value = DownloadNetwork(connected = true, metered = false)
        val downloaded = withTimeout(3_000) { worker.state.first { it[track.id]?.status == DownloadStatus.COMPLETE } }.getValue(track.id)
        assertEquals(song.sizeBytes, Files.size(Path.of(downloaded.path!!)))
    }

    @Test
    fun deletingAnAutomaticPlaylistReleasesItsCacheProtectionEvenWhileDownloadsArePaused() = withLibrary {
        val http = HttpClient(OkHttp).closing()
        val client = fixtureNavidrome(http)
        val song = client.songs().first()
        val track = import(client, song)
        val playlists = Playlists(store)
        val playlist = playlists.create("Automatic", listOf(track.id))
        playlists.setAutoDownload(playlist.id, true)
        val worker = OfflineMusic(store, library, { client }, directory.resolve("audio").toString(), playlists).closing()
        withTimeout(3_000) { worker.state.first { it[track.id]?.status == DownloadStatus.COMPLETE } }
        worker.pause()
        playlists.delete(playlist.id)
        MusicPreferences(store).update { it.copy(cacheBytes = 0) }
        withTimeout(3_000) { worker.state.first { it.isEmpty() } }
        assertEquals(null, SourceResolver.resolve(library.findTrack(track.id)!!.sources, online = false))
        assertEquals(true, MusicPreferences(store).load().downloadsPaused)
    }

    @Test
    fun pausingATransferSurvivesRestartAndResumingContinuesFromItsSavedBytes() = withLibrary {
        val audio = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val body = ByteChannel(autoFlush = true)
        body.writeFully(audio.copyOfRange(0, 4))
        val http = HttpClient(MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("getSong.view") -> respondSong("Paused song")
                request.headers[HttpHeaders.Range] == "bytes=4-" && request.headers[HttpHeaders.IfRange] == "\"audio-v1\"" -> respond(audio.copyOfRange(4, 8),
                    HttpStatusCode.PartialContent, headersOf(HttpHeaders.ContentType to listOf("audio/flac"),
                        HttpHeaders.ContentRange to listOf("bytes 4-7/8"), HttpHeaders.ETag to listOf("\"audio-v1\"")))
                else -> respond(body, headers = headersOf(HttpHeaders.ContentType to listOf("audio/flac"), HttpHeaders.ETag to listOf("\"audio-v1\"")))
            }
        }).closing()
        val client = mockServer(http)
        try {
            val track = importServerSong(client, "Paused song")
            val worker = offline(client).closing()
            worker.request(listOf(track.id))
            withTimeout(3_000) { worker.state.first { it[track.id]?.bytesDownloaded == 4L } }
            worker.pause()
            withTimeout(3_000) { worker.state.first { it[track.id]?.status == DownloadStatus.PAUSED } }
            worker.closeAndJoin(); reopen()
            val restored = offline(client).closing()
            assertEquals(true, MusicPreferences(store).load().downloadsPaused)
            val paused = withTimeout(3_000) { restored.state.first { it[track.id]?.status == DownloadStatus.PAUSED } }.getValue(track.id)
            assertEquals(4L, paused.bytesDownloaded)
            restored.resume()
            val complete = withTimeout(3_000) { restored.state.first { it[track.id]?.status == DownloadStatus.COMPLETE } }.getValue(track.id)
            assertContentEquals(audio, Files.readAllBytes(Path.of(complete.path!!)))
        } finally {
            body.cancel(CancellationException("Test complete"))
        }
    }

    @Test
    fun cachedAudioCanBeEvictedWhileTheServerConnectionIsUnavailable() = withLibrary {
        val http = HttpClient(OkHttp).closing()
        val client = fixtureNavidrome(http)
        val song = client.songs().first()
        val track = import(client, song)
        val connected = AtomicBoolean(true)
        val worker = OfflineMusic(store, library, { client.takeIf { connected.get() } },
            directory.resolve("audio").toString(), Playlists(store)).closing()
        worker.request(listOf(track.id), owner = null)
        withTimeout(3_000) { worker.state.first { it[track.id]?.status == DownloadStatus.COMPLETE } }
        connected.set(false)
        MusicPreferences(store).update { it.copy(cacheBytes = 0) }
        withTimeout(3_000) { worker.state.first { it.isEmpty() } }
        assertEquals(null, SourceResolver.resolve(library.findTrack(track.id)!!.sources, online = false))
    }

    @Test
    fun reducingTheCacheBudgetAutomaticallyEvictsIdleAudioAndKeepsThePlayingTrack() = withLibrary {
        val http = HttpClient(OkHttp).closing()
        val client = fixtureNavidrome(http)
        val tracks = client.songs().map { song ->
            import(client, song)
        }
        val playing = tracks.single { it.metadata.title == "Northern Light" }
        val worker = offline(client).closing()
        worker.useTrack(playing.id)
        worker.request(tracks.map { it.id }, owner = null)
        val downloaded = withTimeout(5_000) { worker.state.first { state ->
            tracks.all { state[it.id]?.status == DownloadStatus.COMPLETE }
        } }
        MusicPreferences(store).update { it.copy(cacheBytes = 0) }
        withTimeout(3_000) { worker.state.first { it.keys == setOf(playing.id) } }
        assertEquals(listOf("Northern Light"), library.tracks().filter {
            SourceResolver.resolve(it.sources, online = false) != null
        }.map { it.metadata.title })
        assertEquals(false, Files.exists(Path.of(downloaded.getValue(tracks.first { it.id != playing.id }.id).path!!)))
    }

    @Test
    fun aDownloadRequestedDuringAnOutageAutomaticallyRecoversAfterAppRestart() = withLibrary {
        val http = HttpClient(OkHttp).closing()
        val failedHttp = HttpClient(MockEngine { respond("Unavailable", HttpStatusCode.ServiceUnavailable) }).closing()
        val address = FIXTURE_NAVIDROME_URL
        val credentials = ServerCredentials("fixture", "fixture-password")
        val client = NavidromeClient(http, address, credentials)
        val song = client.songs().first { it.metadata.title == "Northern Light" }
        val track = import(client, song)
        val unavailable = NavidromeClient(failedHttp, address, credentials)
        val before = offline(unavailable).closing()
        before.request(listOf(track.id))
        withTimeout(3_000) { before.state.first { it[track.id]?.status == DownloadStatus.FAILED } }
        before.closeAndJoin()
        reopen()
        val restored = offline(client).closing()
        val complete = withTimeout(5_000) { restored.state.first { it[track.id]?.status == DownloadStatus.COMPLETE } }.getValue(track.id)
        restored.emptyCache(store)
        assertEquals(SourceKind.DOWNLOAD, SourceResolver.resolve(library.findTrack(track.id)!!.sources, online = false)?.kind)
        val original = northernLight
        assertContentEquals(Files.readAllBytes(original), Files.readAllBytes(Path.of(complete.path!!)))
    }

    @Test
    fun anUnchangedLibraryIsNotCheckedAgainUntilSomethingChanges() = withLibrary {
        val http = HttpClient(MockEngine { respond("", HttpStatusCode.ServiceUnavailable) }).closing()
        val checks = AtomicInteger()
        val offline = OfflineMusic(store, library, { mockServer(http) },
            directory.resolve("audio").toString(), Playlists(store), sourceAccessible = { checks.incrementAndGet(); true }, scheduleWork = { _, _ -> }).closing()
        val file = Files.write(directory.resolve("song.flac"), byteArrayOf(1)).toString()
        val track = library.importTrack(TrackMetadata("Song"), TrackSource("local:$file", SourceKind.LOCAL, file))
        val playlists = Playlists(store)
        playlists.setAutoDownload(playlists.create("Offline", listOf(track.id)).id, true)
        // A failure left behind by a playlist that no longer downloads automatically needs no further passes.
        store.put("download:obsolete", "downloads", DownloadRecord("obsolete", DownloadStatus.FAILED))
        // The first pass records the playlist's protection, so the second one confirms nothing else changed.
        offline.runPending()
        offline.runPending()
        val checked = checks.get()
        assertEquals(true, checked > 0)
        offline.runPending()
        assertEquals(checked, checks.get())
        // Playing a song changes what cache eviction must keep.
        offline.useTrack(track.id)
        offline.runPending()
        val afterPlayback = checks.get()
        assertEquals(true, afterPlayback > checked)
        offline.runPending()
        assertEquals(afterPlayback, checks.get())
        library.setFavorite(track.id, true)
        offline.runPending()
        assertEquals(true, checks.get() > afterPlayback)
    }

    @Test
    fun anAutomaticSmartPlaylistIsCheckedAgainAfterAWhileBecauseItFollowsListeningAndTime() = withLibrary {
        val http = HttpClient(MockEngine { respond("", HttpStatusCode.ServiceUnavailable) }).closing()
        val checks = AtomicInteger()
        val time = TestTimeSource()
        val offline = OfflineMusic(store, library, { mockServer(http) },
            directory.resolve("audio").toString(), Playlists(store), sourceAccessible = { checks.incrementAndGet(); true },
            scheduleWork = { _, _ -> }, timeSource = time).closing()
        val file = Files.write(directory.resolve("song.flac"), byteArrayOf(1)).toString()
        library.importTrack(TrackMetadata("Song"), TrackSource("local:$file", SourceKind.LOCAL, file))
        val playlists = Playlists(store)
        playlists.setAutoDownload(playlists.createSmart("Everything", LibraryQuery()).id, true)
        repeat(2) { offline.runPending() }
        val checked = checks.get()
        // Android schedules a job whenever the worker has not settled, so a smart playlist must not keep it unsettled.
        assertEquals(true, offline.settledNow())
        offline.runPending()
        assertEquals(checked, checks.get())
        time += 15.minutes
        assertEquals(false, offline.settledNow())
        offline.runPending()
        assertEquals(true, checks.get() > checked)
    }

    @Test
    fun aSongTheServerLacksAndOneThatDoesNotFitSettleWithoutARetryUntilSpaceIsFreed() = withLibrary {
        val reserved = 64L * 1024 * 1024
        val space = java.util.concurrent.atomic.AtomicLong(reserved + 4)
        val requests = AtomicInteger()
        val http = HttpClient(MockEngine { request ->
            requests.incrementAndGet()
            val id = request.url.parameters["id"]
            when {
                request.url.encodedPath.endsWith("getSong.view") && id == "gone" -> respondMissingSong()
                request.url.encodedPath.endsWith("getSong.view") -> respondSong("Big", id = "big")
                else -> respond(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), headers = headersOf(HttpHeaders.ContentType, "audio/flac"))
            }
        }).closing()
        val client = mockServer(http)
        val gone = importServerSong(client, "Gone", "gone")
        val big = importServerSong(client, "Big", "big")
        val worker = OfflineMusic(store, library, { client }, directory.resolve("audio").toString(), Playlists(store),
            availableSpace = { space.get() }, scheduleWork = { _, _ -> }).closing()
        worker.request(listOf(gone.id, big.id))
        // The first pass records both failures, so the second one confirms nothing else changed.
        repeat(2) { worker.runPending() }
        assertEquals(DownloadStatus.FAILED to DownloadProblem.INSUFFICIENT_SPACE,
            worker.state.value.getValue(big.id).let { it.status to it.problem })
        assertEquals(DownloadStatus.FAILED, worker.state.value.getValue(gone.id).status)
        assertEquals(false, worker.awaitingRetry)
        val requested = requests.get()
        assertEquals(true, worker.settledNow())
        worker.runPending()
        assertEquals(requested, requests.get())
        // Asking to retry checks the server again even though nothing changed.
        worker.retry()
        assertEquals(false, worker.settledNow())
        worker.runPending()
        assertEquals(true, requests.get() > requested)

        space.set(reserved + 64)
        assertEquals(false, worker.settledNow())
        worker.runPending()
        assertEquals(DownloadStatus.COMPLETE, worker.state.value.getValue(big.id).status)
    }

    @Test
    fun aSongThatRanOutOfSpaceAndLeftTheServerSettlesOnceSpaceIsFree() = withLibrary {
        val http = HttpClient(MockEngine { respondMissingSong() }).closing()
        val client = mockServer(http)
        val gone = importServerSong(client, "Gone", "gone")
        // An earlier attempt ran out of space; there is room now, but the server no longer has the song.
        store.put("download:${gone.id}", "downloads", DownloadRecord(gone.id, DownloadStatus.FAILED, sizeBytes = 8,
            problem = DownloadProblem.INSUFFICIENT_SPACE))
        val worker = OfflineMusic(store, library, { client }, directory.resolve("audio").toString(), Playlists(store),
            availableSpace = { Long.MAX_VALUE }, scheduleWork = { _, _ -> }).closing()
        worker.request(listOf(gone.id))
        repeat(2) { worker.runPending() }
        assertEquals(DownloadStatus.FAILED to DownloadProblem.NOT_ON_SERVER, worker.state.value.getValue(gone.id).let { it.status to it.problem })
        assertEquals(true, worker.settledNow())
    }

    @Test
    fun withoutAMusicServerThereIsNothingToRetry() = withLibrary {
        val worker = OfflineMusic(store, library, { null }, directory.resolve("audio").toString(), Playlists(store),
            scheduleWork = { _, _ -> }).closing()
        worker.runPending()
        assertEquals(false, worker.awaitingRetry)
    }

    @Test
    fun aFailedTransferAsksForARetryAndEachFruitlessPassWaitsLongerBeforeTheNext() = withLibrary {
        val available = AtomicBoolean(false)
        val http = HttpClient(MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("getSong.view") -> respondSong("Song")
                available.get() -> respond(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), headers = headersOf(HttpHeaders.ContentType, "audio/flac"))
                else -> respond("Unavailable", HttpStatusCode.ServiceUnavailable)
            }
        }).closing()
        val client = mockServer(http)
        val track = importServerSong(client, "Song")
        val worker = offline(client, scheduleWork = { _, _ -> }).closing()
        worker.request(listOf(track.id))
        assertEquals(30.seconds, worker.nextPassDelay)
        worker.runPending()
        assertEquals(true to 60.seconds, worker.awaitingRetry to worker.nextPassDelay)
        worker.runPending()
        assertEquals(120.seconds, worker.nextPassDelay)
        available.set(true)
        worker.runPending()
        assertEquals(DownloadStatus.COMPLETE, worker.state.value.getValue(track.id).status)
        assertEquals(false to 30.seconds, worker.awaitingRetry to worker.nextPassDelay)
    }

    @Test
    fun anOutageLeavesTheOtherSongsQueuedAndRetryingQueuesTheFailedOnesAgainRightAway() = withLibrary {
        val available = AtomicBoolean(false)
        val transfers = AtomicInteger()
        val parallel = AtomicInteger()
        val three = CompletableDeferred<Unit>()
        val http = HttpClient(MockEngine { request ->
            val id = request.url.parameters["id"].orEmpty()
            when {
                !available.get() || id == "broken" -> respond("Unavailable", HttpStatusCode.ServiceUnavailable)
                request.url.encodedPath.endsWith("getSong.view") -> respondSong(id, id)
                else -> {
                    if (parallel.accumulateAndGet(transfers.incrementAndGet(), ::maxOf) == 3) three.complete(Unit)
                    withTimeoutOrNull(5_000) { three.await() }
                    transfers.decrementAndGet()
                    respond(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), headers = headersOf(HttpHeaders.ContentType, "audio/flac"))
                }
            }
        }).closing()
        val client = mockServer(http)
        val broken = importServerSong(client, "broken", "broken")
        val songs = List(12) { importServerSong(client, "Song $it", "song$it") }
        val scheduled = mutableListOf<Pair<Boolean, Boolean>>()
        val worker = offline(client, scheduleWork = { userInitiated, newWork -> if (userInitiated) scheduled += true to newWork }).closing()
        fun count(status: DownloadStatus) = worker.state.value.values.count { it.status == status }
        worker.request(listOf(broken.id) + songs.map { it.id })
        worker.runPending()
        // The pass gave up after six failures in a row, which says nothing about the songs it never tried. Two more may have been under way.
        assertEquals(true, count(DownloadStatus.FAILED) in 6..8)
        assertEquals(13, count(DownloadStatus.FAILED) + count(DownloadStatus.PENDING))
        assertEquals(true, worker.awaitingRetry)

        scheduled.clear()
        worker.retryFailed()
        assertEquals(13, count(DownloadStatus.PENDING))
        assertEquals(listOf(true to true), scheduled)
        available.set(true)
        worker.runPending()
        assertEquals(12, count(DownloadStatus.COMPLETE))
        assertEquals(DownloadStatus.FAILED, worker.state.value.getValue(broken.id).status)
        assertEquals(3, parallel.get())
    }

    @Test
    fun songsAreLookedUpOneByOneWhenTheServersSongListFails() = withLibrary {
        val lists = AtomicInteger()
        val client = mockServer(HttpClient(MockEngine { request ->
            val id = request.url.parameters["id"].orEmpty()
            when {
                request.url.encodedPath.endsWith("getSong.view") -> respondSong(id, id)
                request.url.encodedPath.endsWith("stream.view") || request.url.encodedPath.endsWith("download.view") ->
                    respond(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), headers = headersOf(HttpHeaders.ContentType, "audio/flac"))
                else -> { lists.incrementAndGet(); respond("Unavailable", HttpStatusCode.ServiceUnavailable) }
            }
        }).closing())
        // Enough songs that the pass asks for the whole list.
        val songs = List(31) { importServerSong(client, "Song $it", "song$it") }
        val worker = offline(client, scheduleWork = { _, _ -> }).closing()
        worker.request(songs.map { it.id })
        worker.runPending()
        assertEquals(true, lists.get() > 0)
        assertEquals(List(31) { DownloadStatus.COMPLETE }, worker.state.value.values.map { it.status })
    }

    @Test
    fun retryingSongsThatCannotOrNeedNotDownloadDoesNotLeaveThemQueued() = withLibrary {
        val client = mockServer(HttpClient(MockEngine { respond("Unavailable", HttpStatusCode.ServiceUnavailable) }).closing())
        val elsewhere = library.importTrack(TrackMetadata("Elsewhere"), TrackSource("server:previous:song", SourceKind.SERVER, "song"))
        val local = importServerSong(client, "Local", "local")
        val file = Files.write(directory.resolve("local.flac"), byteArrayOf(1, 2, 3))
        library.importTrack(TrackMetadata("Local"), TrackSource("local:local", SourceKind.LOCAL, file.toString()), linkTo = local.id)
        val playlists = Playlists(store)
        playlists.setAutoDownload(playlists.create("Playlist", listOf(local.id)).id, true)
        val worker = offline(client, scheduleWork = { _, _ -> }).closing()
        worker.request(listOf(elsewhere.id))
        for (id in listOf(elsewhere.id, local.id)) store.put("download:$id", "downloads", DownloadRecord(id, DownloadStatus.FAILED))
        worker.retryFailed()
        assertEquals(setOf(DownloadStatus.PENDING), worker.state.value.values.map { it.status }.toSet())
        worker.runPending()
        assertEquals(mapOf(elsewhere.id to DownloadRecord(elsewhere.id, DownloadStatus.FAILED, problem = DownloadProblem.NOT_ON_SERVER)), worker.state.value)
    }

    @Test
    fun resumingOrReconnectingRetriesSoonAlthoughEarlierPassesCouldNotDownload() = withLibrary {
        val network = MutableStateFlow(DownloadNetwork())
        val worker = OfflineMusic(store, library, { null }, directory.resolve("audio").toString(), Playlists(store), network,
            scheduleWork = { _, _ -> }).closing()
        suspend fun fruitless() {
            // The worker can see the change only during a pass and then cancels it.
            while (worker.nextPassDelay < 240.seconds) try { worker.runPending() } catch (_: CancellationException) { }
        }
        worker.pause()
        fruitless()
        worker.resume()
        withTimeout(3_000) { while (worker.nextPassDelay != 30.seconds) delay(10) }
        network.value = DownloadNetwork(connected = false)
        fruitless()
        network.value = DownloadNetwork()
        withTimeout(3_000) { while (worker.nextPassDelay != 30.seconds) delay(10) }
    }

    @Test
    fun aDownloadOfAServerFileThatWasReplacedIsDownloadedAgain() = withLibrary {
        val audio = Files.createDirectories(directory.resolve("audio"))
        val available = AtomicBoolean(false)
        val http = HttpClient(MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("getSong.view") -> respondSong("Song", suffix = "mp3")
                available.get() -> respond(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), headers = headersOf(HttpHeaders.ContentType, "audio/mpeg"))
                else -> respond("Unavailable", HttpStatusCode.ServiceUnavailable)
            }
        }).closing()
        val client = mockServer(http)
        val sourceId = "server:${client.serverId}:song"
        // The server now indexes a larger file for the song than the copy on the device.
        val track = library.importTrack(TrackMetadata("Song"), TrackSource(sourceId, SourceKind.SERVER, "song", indexedSize = 8))
        val old = Files.write(audio.resolve("${track.id.encodeUtf8().sha256().hex()}.m4a"), byteArrayOf(1, 2, 3))
        store.put("download:${track.id}", "downloads", DownloadRecord(track.id, DownloadStatus.COMPLETE, old.toString(), 3, 3, sourceId = sourceId))
        library.importTrack(track.metadata, TrackSource("download:${track.id}", SourceKind.DOWNLOAD, old.toString()), linkTo = track.id)
        val playlists = Playlists(store)
        val playlist = playlists.create("Playlist", listOf(track.id))
        playlists.setAutoDownload(playlist.id, true)
        val worker = OfflineMusic(store, library, { client }, audio.toString(), playlists, scheduleWork = { _, _ -> }).closing()
        // A failed attempt keeps the old copy playable and asks for another.
        worker.runPending()
        assertEquals(true, worker.awaitingRetry)
        assertEquals(DownloadStatus.COMPLETE to 3L, worker.state.value.getValue(track.id).let { it.status to it.sizeBytes })
        assertEquals(true, Files.exists(old))
        assertEquals(old.toString(), library.findTrack(track.id)!!.sources.single { it.kind == SourceKind.DOWNLOAD }.location)
        // So does an attempt that ended with the app.
        store.put("download:${track.id}", "downloads", DownloadRecord(track.id, DownloadStatus.DOWNLOADING, bytesDownloaded = 2, sizeBytes = 8, sourceId = sourceId))
        worker.runPending()
        assertEquals(DownloadStatus.COMPLETE to 3L, worker.state.value[track.id]?.let { it.status to it.sizeBytes })
        assertEquals(true, Files.exists(old))
        // Nor is it lost when the user retries that attempt, or requests a song no playlist downloads and takes that back.
        suspend fun keepsOldCopyAfterFailure(action: suspend () -> Unit) {
            store.put("download:${track.id}", "downloads", DownloadRecord(track.id, DownloadStatus.FAILED, sizeBytes = 8, sourceId = sourceId))
            action()
            worker.runPending()
            assertEquals(DownloadStatus.COMPLETE to 3L, worker.state.value[track.id]?.let { it.status to it.sizeBytes })
            assertEquals(old.toString(), library.findTrack(track.id)!!.sources.single { it.kind == SourceKind.DOWNLOAD }.location)
            assertEquals(true, Files.exists(old))
        }
        keepsOldCopyAfterFailure { worker.retryFailed() }
        playlists.setAutoDownload(playlist.id, false)
        worker.runPending()
        keepsOldCopyAfterFailure { worker.requestUndoable(listOf(track.id))() }
        available.set(true)
        worker.runPending()
        val record = worker.state.value.getValue(track.id)
        assertEquals(DownloadStatus.COMPLETE to 8L, record.status to record.sizeBytes)
        assertContentEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), Files.readAllBytes(Path.of(record.path!!)))
        assertEquals(false, Files.exists(old))
        assertEquals(8, library.findTrack(track.id)!!.sources.single { it.kind == SourceKind.DOWNLOAD }.indexedSize, "What was learned from the old file no longer counts")
        val local = library.importTrack(track.metadata, TrackSource("local:song", SourceKind.LOCAL, "/song.mp3", available = false))
        assertEquals(8, library.linkTracks(local.id, track.id).sources.single { it.kind == SourceKind.DOWNLOAD }.indexedSize)
    }

    @Test
    fun songsLinkedToTheirServerFileOnTheDeviceDropTheirDownloadsUntilTheFileLeavesTheDevice() = withLibrary {
        val audio = Files.createDirectories(directory.resolve("audio"))
        val offline = OfflineMusic(store, library, { error("Unlock your credential store") }, audio.toString(), Playlists(store),
            sourceAccessible = { Files.exists(Path.of(it)) }, scheduleWork = { _, _ -> }).closing()
        suspend fun server(title: String) = library.importTrack(TrackMetadata(title),
            TrackSource("server:fixture:$title", SourceKind.SERVER, title, indexedSize = 3))
        suspend fun downloadedCopy(track: Track) = Files.write(audio.resolve("${track.metadata.title}.mp3"), byteArrayOf(1, 2, 3)).also { copy ->
            store.put("download:${track.id}", "downloads", DownloadRecord(track.id, DownloadStatus.COMPLETE, copy.toString(), 3, 3))
            library.importTrack(track.metadata, TrackSource("download:${track.id}", SourceKind.DOWNLOAD, copy.toString()), linkTo = track.id)
        }
        val downloaded = server("Downloaded")
        val copy = downloadedCopy(downloaded)
        store.put("pins:${downloaded.id}", "pins", TrackPins(downloaded.id, setOf("manual")))
        // A local file that differs from the server file, such as a damaged copy, keeps its downloaded fallback.
        val different = server("Different")
        val fallback = downloadedCopy(different)
        val requested = server("Requested")
        offline.request(listOf(requested.id))
        for ((track, bytes) in listOf(downloaded to 3, requested to 3, different to 5)) {
            val file = Files.write(directory.resolve("${track.metadata.title}.mp3"), ByteArray(bytes)).toString()
            val local = library.importTrack(track.metadata, TrackSource("local:$file", SourceKind.LOCAL, file, indexedSize = bytes.toLong()))
            library.linkTracks(track.id, local.id)
        }
        offline.runPending()
        assertEquals(false, Files.exists(copy))
        assertEquals(true, Files.exists(fallback))
        assertEquals(setOf(different.id), offline.state.value.keys)
        assertEquals(true, store.database.records().read("pins:${downloaded.id}") != null)
        assertEquals(setOf(SourceKind.LOCAL, SourceKind.SERVER), library.findTrack(downloaded.id)!!.sources.map { it.kind }.toSet())
        // Manual downloads stay requested, so they return once the device file is gone.
        assertEquals(true, listOf(downloaded, requested).all { store.database.records().read("request:${it.id}") != null })
        library.setSourceAvailability(library.findTrack(downloaded.id)!!.sources.filter { it.kind == SourceKind.LOCAL }.map { it.id }.toSet(), false)
        offline.runPending()
        val restored = withTimeout(3_000) { offline.state.first { downloaded.id in it } }
        assertEquals(DownloadStatus.FAILED, restored.getValue(downloaded.id).status)
    }

    @Test
    fun undoingADownloadRestoresAnEarlierExclusionAlsoAfterAPlaylistPinnedTheSong() = withLibrary {
        val track = library.importTrack(TrackMetadata("Removed song"), TrackSource("server:test:song", SourceKind.SERVER, "song"))
        val offline = OfflineMusic(store, library, { null }, directory.resolve("audio").toString(), Playlists(store), scheduleWork = { _, _ -> }).closing()
        store.put("excluded:${track.id}", "offline-exclusions", OfflineRequest(track.id))
        val undo = offline.requestUndoable(listOf(track.id))
        store.put("pins:${track.id}", "pins", TrackPins(track.id, setOf("playlist:evening")))
        undo()
        kotlin.test.assertNotNull(store.read<OfflineRequest>("excluded:${track.id}"), "Undo must keep the song the user removed out of downloads")
    }
}

/** Turns the rolling cache off as Settings does, so the next pass deletes everything that is neither pinned nor in use. */
internal suspend fun OfflineMusic.emptyCache(store: MusicStore) {
    MusicPreferences(store).update { it.copy(cacheBytes = 0) }
    runPending()
}
