package me.d3sox.nevumi.downloads

import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.navidrome.*
import me.d3sox.nevumi.playlists.Playlists
import me.d3sox.nevumi.storage.MusicStore
import me.d3sox.nevumi.storage.openMusicStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.delay
import me.d3sox.nevumi.queue.PlaybackQueue
import kotlinx.coroutines.channels.Channel
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class OfflineMusicTest {
    @Test
    fun anUnavailableServerReportsFailedDownloadsWithoutEscapingTheWorker() = runBlocking {
        val directory = Files.createTempDirectory("download-server-outage")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val http = HttpClient(MockEngine { respond("Unavailable", HttpStatusCode.ServiceUnavailable) })
        val library = MusicLibrary(store)
        val client = NavidromeClient(http, "http://localhost", ServerCredentials("fixture", "fixture-password"))
        val track = library.importTrack(TrackMetadata("Unavailable song"), TrackSource("server:${client.serverId}:song", SourceKind.SERVER, "song"))
        val offline = OfflineMusic(store, library, { client }, directory.resolve("audio").toString(), Playlists(store), scheduleWork = { _, _ -> })
        try {
            offline.request(listOf(track.id))
            offline.runPending()
            withTimeout(3_000) { offline.state.first { it[track.id]?.status == DownloadStatus.FAILED } }
            assertEquals(DownloadStatus.FAILED, offline.state.value.getValue(track.id).status)
        } finally { offline.closeAndJoin(); http.close(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun anAutomaticallyDownloadedSmartPlaylistFollowsNewFavoritesAndReleasesOldProtection() = runBlocking {
        val directory = Files.createTempDirectory("smart-playlist-downloads")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val http = HttpClient(OkHttp)
        var worker: OfflineMusic? = null
        try {
            val client = NavidromeClient(http, System.getenv("MUSICPLAYER_TEST_NAVIDROME_URL") ?: "http://127.0.0.1:14533",
                ServerCredentials("fixture", "fixture-password"))
            val library = MusicLibrary(store)
            val tracks = client.songs().associate { song -> song.metadata.title to
                library.importTrack(song.metadata, TrackSource("server:${client.serverId}:${song.id}", SourceKind.SERVER, song.id)) }
            val playlists = Playlists(store)
            var current = tracks.getValue("Northern Light")
            library.setFavorite(current.id, true)
            val playlist = playlists.createSmart("Offline favorites", me.d3sox.nevumi.library.LibraryQuery(favoritesOnly = true))
            playlists.setAutoDownload(playlist.id, true)
            val downloads = OfflineMusic(store, library, { client }, directory.resolve("audio").toString(), playlists)
            worker = downloads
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
        } finally { worker?.closeAndJoin(); http.close(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun requestingAMissingCompletedDownloadRestoresItsAudioAfterRestart() = runBlocking {
        val directory = Files.createTempDirectory("missing-manual-download")
        val database = directory.resolve("library.db").toString()
        var store = openMusicStore(database)
        val http = HttpClient(OkHttp)
        var offline: OfflineMusic? = null
        try {
            val client = NavidromeClient(http, System.getenv("MUSICPLAYER_TEST_NAVIDROME_URL") ?: "http://127.0.0.1:14533",
                ServerCredentials("fixture", "fixture-password"))
            val library = MusicLibrary(store)
            val song = client.songs().single { it.metadata.title == "Northern Light" }
            val track = library.importTrack(song.metadata,
                TrackSource("server:${client.serverId}:${song.id}", SourceKind.SERVER, song.id))
            val before = OfflineMusic(store, library, { client }, directory.resolve("audio").toString(), Playlists(store), scheduleWork = { _, _ -> })
            offline = before
            before.request(listOf(track.id))
            before.runPending()
            val downloaded = before.state.value.getValue(track.id)
            assertEquals(DownloadStatus.COMPLETE, downloaded.status)
            before.closeAndJoin(); store.close()
            Files.delete(Path.of(downloaded.path!!))
            store = openMusicStore(database)
            val restoredLibrary = MusicLibrary(store)
            val restored = OfflineMusic(store, restoredLibrary, { client }, directory.resolve("audio").toString(), Playlists(store), scheduleWork = { _, _ -> })
            offline = restored
            restored.request(listOf(track.id))
            restored.runPending()
            val recovered = restored.state.value.getValue(track.id)
            assertEquals(DownloadStatus.COMPLETE, recovered.status)
            assertEquals(true, Files.isRegularFile(Path.of(recovered.path!!)))
            assertEquals(song.sizeBytes, Files.size(Path.of(recovered.path)))
            restored.emptyCache(store)
            assertEquals(recovered.path, SourceResolver.resolve(restoredLibrary.findTrack(track.id)!!.sources, online = false)?.location)
        } finally { offline?.closeAndJoin(); http.close(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun anExplicitDownloadUsesTheConnectedServerInsteadOfAnOldServersCollidingSongId() = runBlocking {
        val directory = Files.createTempDirectory("manual-download-server-ownership")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val http = HttpClient(OkHttp)
        var offline: OfflineMusic? = null
        try {
            val client = NavidromeClient(http, System.getenv("MUSICPLAYER_TEST_NAVIDROME_URL") ?: "http://127.0.0.1:14533",
                ServerCredentials("fixture", "fixture-password"))
            val songs = client.songs().associateBy { it.metadata.title }
            val current = songs.getValue("Northern Light")
            val colliding = songs.getValue("Long Way Home")
            val previous = NavidromeClient(http, "https://previous.example", ServerCredentials("test", "test"))
            val library = MusicLibrary(store)
            val track = library.importTrack(current.metadata,
                TrackSource("server:${previous.serverId}:${colliding.id}", SourceKind.SERVER, colliding.id))
            library.importTrack(current.metadata,
                TrackSource("server:${client.serverId}:${current.id}", SourceKind.SERVER, current.id), linkTo = track.id)
            val worker = OfflineMusic(store, library, { client }, directory.resolve("audio").toString(), Playlists(store), scheduleWork = { _, _ -> })
            offline = worker
            worker.request(listOf(track.id))
            worker.runPending()
            val complete = worker.state.value.getValue(track.id)
            assertEquals(DownloadStatus.COMPLETE, complete.status)
            assertEquals(-1L, Files.mismatch(Path.of(System.getProperty("nevumi.testRoot"), ".test-environment", "music",
                "Fixture Artist", "Fixture Album", "01 Northern Light.flac"), Path.of(complete.path!!)))
        } finally { offline?.closeAndJoin(); http.close(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun anOperatingSystemScheduledDownloadWaitsForAdmissionAndRestoresItsPlanAfterRestart() = runBlocking {
        val directory = Files.createTempDirectory("scheduled-download")
        val database = directory.resolve("library.db").toString()
        var store = openMusicStore(database)
        val http = HttpClient(OkHttp)
        val scheduled = Channel<Unit>(Channel.CONFLATED)
        var offline: OfflineMusic? = null
        try {
            val client = NavidromeClient(http, System.getenv("MUSICPLAYER_TEST_NAVIDROME_URL") ?: "http://127.0.0.1:14533",
                ServerCredentials("fixture", "fixture-password"))
            val library = MusicLibrary(store)
            val song = client.songs().single { it.metadata.title == "Northern Light" }
            val track = library.importTrack(song.metadata,
                TrackSource("server:${client.serverId}:${song.id}", SourceKind.SERVER, song.id))
            val before = OfflineMusic(store, library, { client }, directory.resolve("audio").toString(), Playlists(store),
                scheduleWork = { _, _ -> scheduled.trySend(Unit) })
            offline = before
            before.request(listOf(track.id))
            withTimeout(3_000) { scheduled.receive() }
            delay(200)
            assertEquals(DownloadStatus.PENDING, before.state.value[track.id]?.status)
            assertEquals(null, SourceResolver.resolve(library.findTrack(track.id)!!.sources, online = false))
            before.closeAndJoin(); store.close()
            store = openMusicStore(database)
            val restoredLibrary = MusicLibrary(store)
            val restored = OfflineMusic(store, restoredLibrary, { client }, directory.resolve("audio").toString(), Playlists(store),
                scheduleWork = { _, _ -> scheduled.trySend(Unit) })
            offline = restored
            restored.runPending()
            val complete = restored.state.value.getValue(track.id)
            assertEquals(DownloadStatus.COMPLETE, complete.status)
            assertEquals(song.sizeBytes, Files.size(Path.of(complete.path!!)))
            restored.emptyCache(store)
            assertEquals(SourceKind.DOWNLOAD, SourceResolver.resolve(restoredLibrary.findTrack(track.id)!!.sources, online = false)?.kind)
        } finally { offline?.closeAndJoin(); http.close(); store.close(); scheduled.close(); directory.toFile().deleteRecursively() }
    }

    // Android lets new work replace a download job that waits in backoff, so requesting an already downloaded song must not count as new work.
    @Test
    fun onlyARequestThatAddsADownloadAsksThePlatformForNewWork() = runBlocking {
        val directory = Files.createTempDirectory("new-download-work")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val audio = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val http = HttpClient(MockEngine { request ->
            if (request.url.encodedPath.endsWith("getSong.view"))
                respond("""{"subsonic-response":{"status":"ok","song":{"id":"song","title":"Song","suffix":"flac","size":8}}}""",
                    headers = headersOf(HttpHeaders.ContentType, "application/json"))
            else respond(audio, headers = headersOf(HttpHeaders.ContentType, "audio/flac"))
        })
        val client = NavidromeClient(http, "https://music.example", ServerCredentials("test", "test"))
        val library = MusicLibrary(store)
        val track = library.importTrack(TrackMetadata("Song"), TrackSource("server:${client.serverId}:song", SourceKind.SERVER, "song"))
        val scheduled = mutableListOf<Pair<Boolean, Boolean>>()
        val worker = OfflineMusic(store, library, { client }, directory.resolve("audio").toString(), Playlists(store),
            scheduleWork = { userInitiated, newWork -> synchronized(scheduled) { scheduled += userInitiated to newWork } })
        try {
            worker.request(listOf(track.id), owner = null)
            assertEquals(true, synchronized(scheduled) { (false to true) in scheduled })
            worker.runPending()
            assertEquals(DownloadStatus.COMPLETE, worker.state.value[track.id]?.status)
            synchronized(scheduled) { scheduled.clear() }
            worker.request(listOf(track.id), owner = null)
            assertEquals(emptyList(), synchronized(scheduled) { scheduled.filter { (_, newWork) -> newWork } })
        } finally { worker.closeAndJoin(); http.close(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun cancellingAnActiveDownloadDeletesItsPartialAudioAndAnExplicitRequestStartsAgain() = runBlocking {
        val directory = Files.createTempDirectory("cancel-download")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val audio = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val body = ByteChannel(autoFlush = true)
        body.writeFully(audio.copyOfRange(0, 4))
        val firstStream = AtomicBoolean(true)
        val http = HttpClient(MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("getSong.view") -> respond("""{"subsonic-response":{"status":"ok","song":{"id":"song","title":"Cancelled song","suffix":"flac","size":8}}}""",
                    headers = headersOf(HttpHeaders.ContentType, "application/json"))
                request.url.encodedPath.endsWith("search3.view") -> respond(
                    if (request.url.parameters["songOffset"] == "0")
                        """{"subsonic-response":{"status":"ok","searchResult3":{"song":[{"id":"song","title":"Cancelled song","suffix":"flac","size":8}]}}}"""
                    else """{"subsonic-response":{"status":"ok","searchResult3":{}}}""",
                    headers = headersOf(HttpHeaders.ContentType, "application/json"))
                firstStream.compareAndSet(true, false) -> respond(body, headers = headersOf(HttpHeaders.ContentType, "audio/flac"))
                else -> respond(audio, headers = headersOf(HttpHeaders.ContentType, "audio/flac"))
            }
        })
        val client = NavidromeClient(http, "https://music.example", ServerCredentials("test", "test"))
        val library = MusicLibrary(store)
        val track = library.importTrack(TrackMetadata("Cancelled song"), TrackSource("server:${client.serverId}:song", SourceKind.SERVER, "song"))
        val worker = OfflineMusic(store, library, { client }, directory.resolve("audio").toString(), Playlists(store))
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
            http.close(); store.close(); directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun theRestoredQueueSongStaysCachedWhenTheAppReopensOfflineWithCachingDisabled() = runBlocking {
        val directory = Files.createTempDirectory("restored-queue-cache")
        val database = directory.resolve("library.db").toString()
        var store = openMusicStore(database)
        val http = HttpClient(OkHttp)
        var offline: OfflineMusic? = null
        try {
            val client = NavidromeClient(http, System.getenv("MUSICPLAYER_TEST_NAVIDROME_URL") ?: "http://127.0.0.1:14533",
                ServerCredentials("fixture", "fixture-password"))
            val library = MusicLibrary(store)
            val song = client.songs().first()
            val track = library.importTrack(song.metadata, TrackSource("server:${client.serverId}:${song.id}", SourceKind.SERVER, song.id))
            PlaybackQueue(store).replace(listOf(track.id))
            val worker = OfflineMusic(store, library, { client }, directory.resolve("audio").toString(), Playlists(store))
            offline = worker
            worker.useTrack(track.id)
            worker.request(listOf(track.id), owner = null)
            val downloaded = withTimeout(3_000) { worker.state.first { it[track.id]?.status == DownloadStatus.COMPLETE } }.getValue(track.id)
            MusicPreferences(store).update { it.copy(cacheBytes = 0) }
            worker.closeAndJoin(); store.close()
            store = openMusicStore(database)
            val restoredLibrary = MusicLibrary(store)
            val restored = OfflineMusic(store, restoredLibrary, { null }, directory.resolve("audio").toString(), Playlists(store))
            offline = restored
            restored.emptyCache(store)
            assertEquals(downloaded.path, SourceResolver.resolve(restoredLibrary.findTrack(track.id)!!.sources, online = false)?.location)
            assertEquals(song.sizeBytes, Files.size(Path.of(downloaded.path!!)))
        } finally { offline?.closeAndJoin(); http.close(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun losingTheNetworkPausesATransferAndAllowingMeteredDownloadsResumesItsSavedBytes() = runBlocking {
        val directory = Files.createTempDirectory("network-resume-download")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val audio = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val body = ByteChannel(autoFlush = true)
        body.writeFully(audio.copyOfRange(0, 4))
        val http = HttpClient(MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("getSong.view") -> respond("""{"subsonic-response":{"status":"ok","song":{"id":"song","title":"Network song","suffix":"flac","size":8}}}""",
                    headers = headersOf(HttpHeaders.ContentType, "application/json"))
                request.url.encodedPath.endsWith("search3.view") -> respond(
                    if (request.url.parameters["songOffset"] == "0")
                        """{"subsonic-response":{"status":"ok","searchResult3":{"song":[{"id":"song","title":"Network song","suffix":"flac","size":8}]}}}"""
                    else """{"subsonic-response":{"status":"ok","searchResult3":{}}}""",
                    headers = headersOf(HttpHeaders.ContentType, "application/json"))
                request.headers[HttpHeaders.Range] == "bytes=4-" && request.headers[HttpHeaders.IfRange] == "\"audio-v1\"" -> respond(audio.copyOfRange(4, 8),
                    HttpStatusCode.PartialContent, headersOf(HttpHeaders.ContentType to listOf("audio/flac"),
                        HttpHeaders.ContentRange to listOf("bytes 4-7/8"), HttpHeaders.ETag to listOf("\"audio-v1\"")))
                else -> respond(body, headers = headersOf(HttpHeaders.ContentType to listOf("audio/flac"), HttpHeaders.ETag to listOf("\"audio-v1\"")))
            }
        })
        val client = NavidromeClient(http, "https://music.example", ServerCredentials("test", "test"))
        val network = MutableStateFlow(DownloadNetwork())
        val library = MusicLibrary(store)
        val track = library.importTrack(TrackMetadata("Network song"), TrackSource("server:${client.serverId}:song", SourceKind.SERVER, "song"))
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
            http.close(); store.close(); directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun downloadsWaitOnAMeteredConnectionThenStartWhenAnUnmeteredNetworkArrives() = runBlocking {
        val directory = Files.createTempDirectory("download-network-policy")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val http = HttpClient(OkHttp)
        var offline: OfflineMusic? = null
        try {
            val client = NavidromeClient(http, System.getenv("MUSICPLAYER_TEST_NAVIDROME_URL") ?: "http://127.0.0.1:14533",
                ServerCredentials("fixture", "fixture-password"))
            val library = MusicLibrary(store)
            val song = client.songs().first()
            val track = library.importTrack(song.metadata, TrackSource("server:${client.serverId}:${song.id}", SourceKind.SERVER, song.id))
            val network = MutableStateFlow(DownloadNetwork(connected = true, metered = true))
            val worker = OfflineMusic(store, library, { client }, directory.resolve("audio").toString(), Playlists(store), network)
            offline = worker
            worker.request(listOf(track.id))
            withTimeout(3_000) { worker.state.first { it.containsKey(track.id) } }
            delay(500)
            assertEquals(DownloadStatus.PENDING, worker.state.value[track.id]?.status)
            assertEquals(null, SourceResolver.resolve(library.findTrack(track.id)!!.sources, online = false))
            network.value = DownloadNetwork(connected = true, metered = false)
            val downloaded = withTimeout(3_000) { worker.state.first { it[track.id]?.status == DownloadStatus.COMPLETE } }.getValue(track.id)
            assertEquals(song.sizeBytes, Files.size(Path.of(downloaded.path!!)))
        } finally { offline?.closeAndJoin(); http.close(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun deletingAnAutomaticPlaylistReleasesItsCacheProtectionEvenWhileDownloadsArePaused() = runBlocking {
        val directory = Files.createTempDirectory("paused-deleted-playlist-cache")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val http = HttpClient(OkHttp)
        var offline: OfflineMusic? = null
        try {
            val client = NavidromeClient(http, System.getenv("MUSICPLAYER_TEST_NAVIDROME_URL") ?: "http://127.0.0.1:14533",
                ServerCredentials("fixture", "fixture-password"))
            val library = MusicLibrary(store)
            val song = client.songs().first()
            val track = library.importTrack(song.metadata, TrackSource("server:${client.serverId}:${song.id}", SourceKind.SERVER, song.id))
            val playlists = Playlists(store)
            val playlist = playlists.create("Automatic", listOf(track.id))
            playlists.setAutoDownload(playlist.id, true)
            val worker = OfflineMusic(store, library, { client }, directory.resolve("audio").toString(), playlists)
            offline = worker
            withTimeout(3_000) { worker.state.first { it[track.id]?.status == DownloadStatus.COMPLETE } }
            worker.pause()
            playlists.delete(playlist.id)
            MusicPreferences(store).update { it.copy(cacheBytes = 0) }
            withTimeout(3_000) { worker.state.first { it.isEmpty() } }
            assertEquals(null, SourceResolver.resolve(library.findTrack(track.id)!!.sources, online = false))
            assertEquals(true, MusicPreferences(store).load().downloadsPaused)
        } finally { offline?.closeAndJoin(); http.close(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun deletingAnAutomaticPlaylistWhileOfflineReleasesItsCacheProtection() = runBlocking {
        val directory = Files.createTempDirectory("deleted-playlist-cache")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val http = HttpClient(OkHttp)
        var offline: OfflineMusic? = null
        try {
            val client = NavidromeClient(http, System.getenv("MUSICPLAYER_TEST_NAVIDROME_URL") ?: "http://127.0.0.1:14533",
                ServerCredentials("fixture", "fixture-password"))
            val library = MusicLibrary(store)
            val song = client.songs().first()
            val track = library.importTrack(song.metadata, TrackSource("server:${client.serverId}:${song.id}", SourceKind.SERVER, song.id))
            val playlists = Playlists(store)
            val playlist = playlists.create("Automatic", listOf(track.id))
            playlists.setAutoDownload(playlist.id, true)
            val connected = AtomicBoolean(true)
            val worker = OfflineMusic(store, library, { client.takeIf { connected.get() } }, directory.resolve("audio").toString(), playlists)
            offline = worker
            withTimeout(3_000) { worker.state.first { it[track.id]?.status == DownloadStatus.COMPLETE } }
            connected.set(false)
            playlists.delete(playlist.id)
            MusicPreferences(store).update { it.copy(cacheBytes = 0) }
            withTimeout(3_000) { worker.state.first { it.isEmpty() } }
            assertEquals(null, SourceResolver.resolve(library.findTrack(track.id)!!.sources, online = false))
        } finally { offline?.closeAndJoin(); http.close(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun pausingATransferSurvivesRestartAndResumingContinuesFromItsSavedBytes() = runBlocking {
        val directory = Files.createTempDirectory("paused-download")
        val database = directory.resolve("library.db").toString()
        var store = openMusicStore(database)
        val audio = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val body = ByteChannel(autoFlush = true)
        body.writeFully(audio.copyOfRange(0, 4))
        val http = HttpClient(MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("getSong.view") -> respond("""{"subsonic-response":{"status":"ok","song":{"id":"song","title":"Paused song","suffix":"flac","size":8}}}""",
                    headers = headersOf(HttpHeaders.ContentType, "application/json"))
                request.url.encodedPath.endsWith("search3.view") -> respond(
                    if (request.url.parameters["songOffset"] == "0")
                        """{"subsonic-response":{"status":"ok","searchResult3":{"song":[{"id":"song","title":"Paused song","suffix":"flac","size":8}]}}}"""
                    else """{"subsonic-response":{"status":"ok","searchResult3":{}}}""",
                    headers = headersOf(HttpHeaders.ContentType, "application/json"))
                request.headers[HttpHeaders.Range] == "bytes=4-" && request.headers[HttpHeaders.IfRange] == "\"audio-v1\"" -> respond(audio.copyOfRange(4, 8),
                    HttpStatusCode.PartialContent, headersOf(HttpHeaders.ContentType to listOf("audio/flac"),
                        HttpHeaders.ContentRange to listOf("bytes 4-7/8"), HttpHeaders.ETag to listOf("\"audio-v1\"")))
                else -> respond(body, headers = headersOf(HttpHeaders.ContentType to listOf("audio/flac"), HttpHeaders.ETag to listOf("\"audio-v1\"")))
            }
        })
        val client = NavidromeClient(http, "https://music.example", ServerCredentials("test", "test"))
        var offline: OfflineMusic? = null
        try {
            val library = MusicLibrary(store)
            val track = library.importTrack(TrackMetadata("Paused song"), TrackSource("server:${client.serverId}:song", SourceKind.SERVER, "song"))
            val worker = OfflineMusic(store, library, { client }, directory.resolve("audio").toString(), Playlists(store))
            offline = worker
            worker.request(listOf(track.id))
            withTimeout(3_000) { worker.state.first { it[track.id]?.bytesDownloaded == 4L } }
            worker.pause()
            withTimeout(3_000) { worker.state.first { it[track.id]?.status == DownloadStatus.PAUSED } }
            worker.closeAndJoin(); store.close()
            store = openMusicStore(database)
            val restored = OfflineMusic(store, MusicLibrary(store), { client }, directory.resolve("audio").toString(), Playlists(store))
            offline = restored
            assertEquals(true, MusicPreferences(store).load().downloadsPaused)
            withTimeout(3_000) { restored.state.first { it[track.id]?.status == DownloadStatus.PAUSED } }
            restored.resume()
            val complete = withTimeout(3_000) { restored.state.first { it[track.id]?.status == DownloadStatus.COMPLETE } }.getValue(track.id)
            assertContentEquals(audio, Files.readAllBytes(Path.of(complete.path!!)))
        } finally {
            offline?.closeAndJoin(); body.cancel(CancellationException("Test complete"))
            http.close(); store.close(); directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun cachedAudioCanBeEvictedWhileTheServerConnectionIsUnavailable() = runBlocking {
        val directory = Files.createTempDirectory("disconnected-cache")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val http = HttpClient(OkHttp)
        var offline: OfflineMusic? = null
        try {
            val client = NavidromeClient(http, System.getenv("MUSICPLAYER_TEST_NAVIDROME_URL") ?: "http://127.0.0.1:14533",
                ServerCredentials("fixture", "fixture-password"))
            val library = MusicLibrary(store)
            val song = client.songs().first()
            val track = library.importTrack(song.metadata, TrackSource("server:${client.serverId}:${song.id}", SourceKind.SERVER, song.id))
            val connected = AtomicBoolean(true)
            val worker = OfflineMusic(store, library, { client.takeIf { connected.get() } },
                directory.resolve("audio").toString(), Playlists(store))
            offline = worker
            worker.request(listOf(track.id), owner = null)
            withTimeout(3_000) { worker.state.first { it[track.id]?.status == DownloadStatus.COMPLETE } }
            connected.set(false)
            MusicPreferences(store).update { it.copy(cacheBytes = 0) }
            withTimeout(3_000) { worker.state.first { it.isEmpty() } }
            assertEquals(null, SourceResolver.resolve(library.findTrack(track.id)!!.sources, online = false))
        } finally { offline?.closeAndJoin(); http.close(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun reducingTheCacheBudgetAutomaticallyEvictsIdleAudioAndKeepsThePlayingTrack() = runBlocking {
        val directory = Files.createTempDirectory("bounded-offline-cache")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val http = HttpClient(OkHttp)
        var offline: OfflineMusic? = null
        try {
            val client = NavidromeClient(http, System.getenv("MUSICPLAYER_TEST_NAVIDROME_URL") ?: "http://127.0.0.1:14533",
                ServerCredentials("fixture", "fixture-password"))
            val library = MusicLibrary(store)
            val tracks = client.songs().map { song ->
                library.importTrack(song.metadata, TrackSource("server:${client.serverId}:${song.id}", SourceKind.SERVER, song.id))
            }
            val playing = tracks.single { it.metadata.title == "Northern Light" }
            val worker = OfflineMusic(store, library, { client }, directory.resolve("audio").toString(), Playlists(store))
            offline = worker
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
        } finally { offline?.closeAndJoin(); http.close(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun automaticPlaylistDownloadsFollowEditsWithoutAManualSync() = runBlocking {
        val directory = Files.createTempDirectory("automatic-playlist")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val http = HttpClient(OkHttp)
        var offline: OfflineMusic? = null
        try {
            val client = NavidromeClient(http, System.getenv("MUSICPLAYER_TEST_NAVIDROME_URL") ?: "http://127.0.0.1:14533",
                ServerCredentials("fixture", "fixture-password"))
            val library = MusicLibrary(store)
            val tracks = client.songs().map { song ->
                library.importTrack(song.metadata, TrackSource("server:${client.serverId}:${song.id}", SourceKind.SERVER, song.id))
            }.associateBy { it.metadata.title }
            val playlists = Playlists(store)
            val playlist = playlists.create("Evening", listOf(tracks.getValue("Northern Light").id))
            playlists.setAutoDownload(playlist.id, true)
            val worker = OfflineMusic(store, library, { client }, directory.resolve("audio").toString(), playlists)
            offline = worker
            withTimeout(3_000) { worker.state.first { it[tracks.getValue("Northern Light").id]?.status == DownloadStatus.COMPLETE } }
            playlists.replaceTracks(playlist.id, listOf(tracks.getValue("Long Way Home").id))
            withTimeout(3_000) { worker.state.first { it[tracks.getValue("Long Way Home").id]?.status == DownloadStatus.COMPLETE } }
            worker.emptyCache(store)
            assertEquals(listOf("Long Way Home"), library.tracks().filter {
                SourceResolver.resolve(it.sources, online = false) != null
            }.map { it.metadata.title })
        } finally { offline?.closeAndJoin(); store.close(); http.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun aDownloadRequestedDuringAnOutageAutomaticallyRecoversAfterAppRestart() = runBlocking {
        val directory = Files.createTempDirectory("offline-recovery")
        val database = directory.resolve("library.db").toString()
        val http = HttpClient(OkHttp)
        val failedHttp = HttpClient(MockEngine { respond("Unavailable", HttpStatusCode.ServiceUnavailable) })
        val address = System.getenv("MUSICPLAYER_TEST_NAVIDROME_URL") ?: "http://127.0.0.1:14533"
        val credentials = ServerCredentials("fixture", "fixture-password")
        var store = openMusicStore(database)
        var offline: OfflineMusic? = null
        try {
            val client = NavidromeClient(http, address, credentials)
            val song = client.songs().first { it.metadata.title == "Northern Light" }
            val library = MusicLibrary(store)
            val track = library.importTrack(song.metadata, TrackSource("server:${client.serverId}:${song.id}", SourceKind.SERVER, song.id))
            val unavailable = NavidromeClient(failedHttp, address, credentials)
            val before = OfflineMusic(store, library, { unavailable }, directory.resolve("audio").toString(), Playlists(store))
            offline = before
            before.request(listOf(track.id))
            withTimeout(3_000) { before.state.first { it[track.id]?.status == DownloadStatus.FAILED } }
            before.closeAndJoin(); store.close()
            store = openMusicStore(database)
            val restoredLibrary = MusicLibrary(store)
            val restored = OfflineMusic(store, restoredLibrary, { client }, directory.resolve("audio").toString(), Playlists(store))
            offline = restored
            val complete = withTimeout(5_000) { restored.state.first { it[track.id]?.status == DownloadStatus.COMPLETE } }.getValue(track.id)
            restored.emptyCache(store)
            assertEquals(SourceKind.DOWNLOAD, SourceResolver.resolve(restoredLibrary.findTrack(track.id)!!.sources, online = false)?.kind)
            val original = Path.of(System.getProperty("nevumi.testRoot"), ".test-environment", "music",
                "Fixture Artist", "Fixture Album", "01 Northern Light.flac")
            assertContentEquals(Files.readAllBytes(original), Files.readAllBytes(Path.of(complete.path!!)))
        } finally { offline?.closeAndJoin(); store.close(); http.close(); failedHttp.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun anUnchangedLibraryIsNotCheckedAgainUntilSomethingChanges() = runBlocking {
        val directory = Files.createTempDirectory("settled-downloads")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val http = HttpClient(MockEngine { respond("", HttpStatusCode.ServiceUnavailable) })
        val library = MusicLibrary(store)
        val checks = AtomicInteger()
        val offline = OfflineMusic(store, library, { NavidromeClient(http, "https://music.example", ServerCredentials("test", "test")) },
            directory.resolve("audio").toString(), Playlists(store), sourceAccessible = { checks.incrementAndGet(); true }, scheduleWork = { _, _ -> })
        try {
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
        } finally { offline.closeAndJoin(); store.close(); http.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun anAutomaticSmartPlaylistIsCheckedAgainAfterAWhileBecauseItFollowsListeningAndTime() = runBlocking {
        val directory = Files.createTempDirectory("smart-downloads")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val http = HttpClient(MockEngine { respond("", HttpStatusCode.ServiceUnavailable) })
        val library = MusicLibrary(store)
        val checks = AtomicInteger()
        val time = TestTimeSource()
        val offline = OfflineMusic(store, library, { NavidromeClient(http, "https://music.example", ServerCredentials("test", "test")) },
            directory.resolve("audio").toString(), Playlists(store), sourceAccessible = { checks.incrementAndGet(); true },
            scheduleWork = { _, _ -> }, timeSource = time)
        try {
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
        } finally { offline.closeAndJoin(); store.close(); http.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun aSongTheServerLacksAndOneThatDoesNotFitSettleWithoutARetryUntilSpaceIsFreed() = runBlocking {
        val directory = Files.createTempDirectory("permanent-download-failures")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val reserved = 64L * 1024 * 1024
        val space = java.util.concurrent.atomic.AtomicLong(reserved + 4)
        val requests = AtomicInteger()
        val http = HttpClient(MockEngine { request ->
            requests.incrementAndGet()
            val id = request.url.parameters["id"]
            when {
                request.url.encodedPath.endsWith("getSong.view") && id == "gone" ->
                    respond("""{"subsonic-response":{"status":"failed","error":{"code":70,"message":"Song not found"}}}""",
                        headers = headersOf(HttpHeaders.ContentType, "application/json"))
                request.url.encodedPath.endsWith("getSong.view") ->
                    respond("""{"subsonic-response":{"status":"ok","song":{"id":"big","title":"Big","suffix":"flac","size":8}}}""",
                        headers = headersOf(HttpHeaders.ContentType, "application/json"))
                else -> respond(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), headers = headersOf(HttpHeaders.ContentType, "audio/flac"))
            }
        })
        val client = NavidromeClient(http, "https://music.example", ServerCredentials("test", "test"))
        val library = MusicLibrary(store)
        val gone = library.importTrack(TrackMetadata("Gone"), TrackSource("server:${client.serverId}:gone", SourceKind.SERVER, "gone"))
        val big = library.importTrack(TrackMetadata("Big"), TrackSource("server:${client.serverId}:big", SourceKind.SERVER, "big"))
        val worker = OfflineMusic(store, library, { client }, directory.resolve("audio").toString(), Playlists(store),
            availableSpace = { space.get() }, scheduleWork = { _, _ -> })
        try {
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
        } finally { worker.closeAndJoin(); http.close(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun aSongThatRanOutOfSpaceAndLeftTheServerSettlesOnceSpaceIsFree() = runBlocking {
        val directory = Files.createTempDirectory("missing-after-space")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val http = HttpClient(MockEngine {
            respond("""{"subsonic-response":{"status":"failed","error":{"code":70,"message":"Song not found"}}}""",
                headers = headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val client = NavidromeClient(http, "https://music.example", ServerCredentials("test", "test"))
        val library = MusicLibrary(store)
        val gone = library.importTrack(TrackMetadata("Gone"), TrackSource("server:${client.serverId}:gone", SourceKind.SERVER, "gone"))
        // An earlier attempt ran out of space; there is room now, but the server no longer has the song.
        store.put("download:${gone.id}", "downloads", DownloadRecord(gone.id, DownloadStatus.FAILED, sizeBytes = 8,
            problem = DownloadProblem.INSUFFICIENT_SPACE))
        val worker = OfflineMusic(store, library, { client }, directory.resolve("audio").toString(), Playlists(store),
            availableSpace = { Long.MAX_VALUE }, scheduleWork = { _, _ -> })
        try {
            worker.request(listOf(gone.id))
            repeat(2) { worker.runPending() }
            assertEquals(DownloadStatus.FAILED to null, worker.state.value.getValue(gone.id).let { it.status to it.problem })
            assertEquals(true, worker.settledNow())
        } finally { worker.closeAndJoin(); http.close(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun withoutAMusicServerThereIsNothingToRetry() = runBlocking {
        val directory = Files.createTempDirectory("no-server-downloads")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val worker = OfflineMusic(store, MusicLibrary(store), { null }, directory.resolve("audio").toString(), Playlists(store),
            scheduleWork = { _, _ -> })
        try {
            worker.runPending()
            assertEquals(false, worker.awaitingRetry)
        } finally { worker.closeAndJoin(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun aFailedTransferAsksForARetryAndEachFruitlessPassWaitsLongerBeforeTheNext() = runBlocking {
        val directory = Files.createTempDirectory("transient-download-failures")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val available = AtomicBoolean(false)
        val http = HttpClient(MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("getSong.view") ->
                    respond("""{"subsonic-response":{"status":"ok","song":{"id":"song","title":"Song","suffix":"flac","size":8}}}""",
                        headers = headersOf(HttpHeaders.ContentType, "application/json"))
                available.get() -> respond(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), headers = headersOf(HttpHeaders.ContentType, "audio/flac"))
                else -> respond("Unavailable", HttpStatusCode.ServiceUnavailable)
            }
        })
        val client = NavidromeClient(http, "https://music.example", ServerCredentials("test", "test"))
        val library = MusicLibrary(store)
        val track = library.importTrack(TrackMetadata("Song"), TrackSource("server:${client.serverId}:song", SourceKind.SERVER, "song"))
        val worker = OfflineMusic(store, library, { client }, directory.resolve("audio").toString(), Playlists(store), scheduleWork = { _, _ -> })
        try {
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
        } finally { worker.closeAndJoin(); http.close(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun resumingOrReconnectingRetriesSoonAlthoughEarlierPassesCouldNotDownload() = runBlocking {
        val directory = Files.createTempDirectory("resumed-downloads")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val network = MutableStateFlow(DownloadNetwork())
        val worker = OfflineMusic(store, MusicLibrary(store), { null }, directory.resolve("audio").toString(), Playlists(store), network,
            scheduleWork = { _, _ -> })
        suspend fun fruitless() {
            // The worker can see the change only during a pass and then cancels it.
            while (worker.nextPassDelay < 240.seconds) try { worker.runPending() } catch (_: CancellationException) { }
        }
        try {
            worker.pause()
            fruitless()
            worker.resume()
            withTimeout(3_000) { while (worker.nextPassDelay != 30.seconds) delay(10) }
            network.value = DownloadNetwork(connected = false)
            fruitless()
            network.value = DownloadNetwork()
            withTimeout(3_000) { while (worker.nextPassDelay != 30.seconds) delay(10) }
        } finally { worker.closeAndJoin(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun aDownloadOfAServerFileThatWasReplacedIsDownloadedAgain() = runBlocking {
        val directory = Files.createTempDirectory("replaced-server-file")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val audio = Files.createDirectories(directory.resolve("audio"))
        val available = AtomicBoolean(false)
        val http = HttpClient(MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("getSong.view") ->
                    respond("""{"subsonic-response":{"status":"ok","song":{"id":"song","title":"Song","suffix":"mp3","size":8}}}""",
                        headers = headersOf(HttpHeaders.ContentType, "application/json"))
                available.get() -> respond(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), headers = headersOf(HttpHeaders.ContentType, "audio/mpeg"))
                else -> respond("Unavailable", HttpStatusCode.ServiceUnavailable)
            }
        })
        val client = NavidromeClient(http, "https://music.example", ServerCredentials("test", "test"))
        val library = MusicLibrary(store)
        val sourceId = "server:${client.serverId}:song"
        // The server now indexes a larger file for the song than the copy on the device.
        val track = library.importTrack(TrackMetadata("Song"), TrackSource(sourceId, SourceKind.SERVER, "song", indexedSize = 8))
        val old = Files.write(audio.resolve("old.m4a"), byteArrayOf(1, 2, 3))
        store.put("download:${track.id}", "downloads", DownloadRecord(track.id, DownloadStatus.COMPLETE, old.toString(), 3, 3, sourceId = sourceId))
        library.importTrack(track.metadata, TrackSource("download:${track.id}", SourceKind.DOWNLOAD, old.toString()), linkTo = track.id)
        val worker = OfflineMusic(store, library, { client }, audio.toString(), Playlists(store), scheduleWork = { _, _ -> })
        try {
            // A failed attempt keeps the old copy playable and asks for another.
            worker.runPending()
            assertEquals(true, worker.awaitingRetry)
            assertEquals(DownloadStatus.COMPLETE to 3L, worker.state.value.getValue(track.id).let { it.status to it.sizeBytes })
            assertEquals(true, Files.exists(old))
            assertEquals(old.toString(), library.findTrack(track.id)!!.sources.single { it.kind == SourceKind.DOWNLOAD }.location)
            available.set(true)
            worker.runPending()
            val record = worker.state.value.getValue(track.id)
            assertEquals(DownloadStatus.COMPLETE to 8L, record.status to record.sizeBytes)
            assertContentEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), Files.readAllBytes(Path.of(record.path!!)))
            assertEquals(false, Files.exists(old))
            assertEquals(8, library.findTrack(track.id)!!.sources.single { it.kind == SourceKind.DOWNLOAD }.indexedSize, "What was learned from the old file no longer counts")
            val local = library.importTrack(track.metadata, TrackSource("local:song", SourceKind.LOCAL, "/song.mp3", available = false))
            assertEquals(8, library.linkTracks(local.id, track.id).sources.single { it.kind == SourceKind.DOWNLOAD }.indexedSize)
        } finally { worker.closeAndJoin(); http.close(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun songsLinkedToTheirServerFileOnTheDeviceDropTheirDownloadsUntilTheFileLeavesTheDevice() = runBlocking {
        val directory = Files.createTempDirectory("device-file-downloads")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val audio = Files.createDirectories(directory.resolve("audio"))
        val library = MusicLibrary(store)
        val offline = OfflineMusic(store, library, { error("Unlock your credential store") }, audio.toString(), Playlists(store),
            sourceAccessible = { Files.exists(Path.of(it)) }, scheduleWork = { _, _ -> })
        try {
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
        } finally { offline.closeAndJoin(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun undoingADownloadRestoresAnEarlierExclusionAlsoAfterAPlaylistPinnedTheSong() = runBlocking {
        val directory = Files.createTempDirectory("download-undo-exclusion")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val library = MusicLibrary(store)
        val track = library.importTrack(TrackMetadata("Removed song"), TrackSource("server:test:song", SourceKind.SERVER, "song"))
        val offline = OfflineMusic(store, library, { null }, directory.resolve("audio").toString(), Playlists(store), scheduleWork = { _, _ -> })
        try {
            store.put("excluded:${track.id}", "offline-exclusions", OfflineRequest(track.id))
            val undo = offline.requestUndoable(listOf(track.id))
            store.put("pins:${track.id}", "pins", TrackPins(track.id, setOf("playlist:evening")))
            undo()
            kotlin.test.assertNotNull(store.read<OfflineRequest>("excluded:${track.id}"), "Undo must keep the song the user removed out of downloads")
            Unit
        } finally { offline.closeAndJoin(); store.close(); directory.toFile().deleteRecursively() }
    }
}

/** Turns the rolling cache off as Settings does, so the next pass deletes everything that is neither pinned nor in use. */
internal suspend fun OfflineMusic.emptyCache(store: MusicStore) {
    MusicPreferences(store).update { it.copy(cacheBytes = 0) }
    runPending()
}
