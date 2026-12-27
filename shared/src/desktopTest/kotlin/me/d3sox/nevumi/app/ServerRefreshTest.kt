package me.d3sox.nevumi.app

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.d3sox.nevumi.artwork.ArtworkLibrary
import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.navidrome.*
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.playlists.Playlists
import me.d3sox.nevumi.playlists.PlaylistServer
import me.d3sox.nevumi.security.CredentialVault
import me.d3sox.nevumi.storage.openMusicStore
import me.d3sox.nevumi.ui.BackupFiles
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO
import kotlin.test.*

class ServerRefreshTest {
    @Test
    fun cancellingAndRetryingARefreshDoesNotWaitForAPlaylistCoverEdit() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-refresh-cancel-lock")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val searchEntered = CompletableDeferred<Unit>()
        val retryEntered = CompletableDeferred<Unit>()
        val coverEntered = CompletableDeferred<Unit>()
        val releaseCover = CompletableDeferred<Unit>()
        val searches = AtomicInteger()
        val http = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/rest/ping.view" -> respond("""{"subsonic-response":{"status":"ok","type":"navidrome"}}""")
                "/rest/search3.view" -> {
                    if (searches.incrementAndGet() == 2) retryEntered.complete(Unit)
                    searchEntered.complete(Unit)
                    awaitCancellation()
                }
                "/auth/login" -> respond("""{"token":"fixture-token"}""")
                "/api/playlist/mix" -> { coverEntered.complete(Unit); releaseCover.await(); respond("""{"uploadedImage":""}""") }
                "/api/playlist/mix/image" -> respond("{}")
                "/rest/getPlaylist.view" -> respond("""{"subsonic-response":{"status":"ok","playlist":{"id":"mix","name":"Mix","owner":"fixture"}}}""")
                else -> error("Unexpected endpoint: ${request.url.encodedPath}")
            }
        })
        val vault = object : CredentialVault {
            override suspend fun save(key: String, secret: String) {}
            override suspend fun read(key: String) = "test"
            override suspend fun delete(key: String) {}
        }
        val connection = NavidromeConnection(store, http, vault)
        connection.connect("https://music.example.test", ServerCredentials("fixture", "test"))
        val playlists = Playlists(store)
        val playlist = playlists.create("Mix", emptyList())
        store.put("playlist:${playlist.id}", "playlists", playlist.copy(
            server = PlaylistServer(connection.client()!!.serverId, "mix", "Mix", emptyList(), "fixture")))
        val controller = MusicController(MusicLibrary(store), PlaybackQueue(store), MpvPlaybackEngine("null"), connection, playlists = playlists)
        try {
            withTimeout(3_000) { controller.state.first { it.libraryReady } }
            val refresh = controller.refreshServer()
            withTimeout(3_000) { searchEntered.await() }
            controller.editPlaylist(playlist.id, "Mix", "", removeCover = true)
            withTimeout(3_000) { coverEntered.await() }
            controller.cancelServerRefresh()
            withTimeout(1_000) { refresh.join() }
            assertEquals(ServerRefreshStage.CANCELLED, controller.state.value.serverRefresh?.stage)
            assertFalse(controller.state.value.loading)
            val retry = controller.refreshServer()
            withTimeout(3_000) { retryEntered.await() }
            assertEquals(ServerRefreshStage.SONGS, controller.state.value.serverRefresh?.stage)
            controller.cancelServerRefresh()
            withTimeout(1_000) { retry.join() }
            assertEquals(ServerRefreshStage.CANCELLED, controller.state.value.serverRefresh?.stage)
        } finally {
            releaseCover.complete(Unit); controller.closeAndJoin()
            http.close(); store.close(); directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun aRefreshSkipsAPlaylistAndACoverTheServerFailsToSendAndPicksThemUpNextTime() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-refresh-skips")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val failing = AtomicBoolean(true)
        val coverRequests = AtomicInteger()
        val coverVersion = AtomicInteger(1)
        val cover = ByteArrayOutputStream().also {
            ImageIO.write(BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB), "png", it)
        }.toByteArray()
        val http = HttpClient(MockEngine { request ->
            val id = request.url.parameters["id"]
            when (request.url.encodedPath) {
                "/rest/ping.view" -> respond("""{"subsonic-response":{"status":"ok","type":"navidrome"}}""")
                "/rest/search3.view" -> {
                    val songs = if (request.url.parameters["songOffset"] == "0") (1..30).joinToString(",") {
                        """{"id":"$it","title":"Song $it","coverArt":"cover-$it-v${coverVersion.get()}"}"""
                    } else ""
                    respond("""{"subsonic-response":{"status":"ok","searchResult3":{"song":[$songs]}}}""")
                }
                "/rest/getPlaylists.view" -> respond("""{"subsonic-response":{"status":"ok","playlists":{"playlist":[{"id":"favs"},{"id":"liked"}]}}}""")
                "/rest/getPlaylist.view" -> if (id == "favs" && failing.get()) respond("unavailable", HttpStatusCode.InternalServerError)
                    else respond("""{"subsonic-response":{"status":"ok","playlist":{"id":"$id","name":"$id","owner":"fixture","entry":[{"id":"1"}]}}}""")
                "/rest/getCoverArt.view" -> {
                    coverRequests.incrementAndGet()
                    if (failing.get() && (id == "cover-7-v1" || coverVersion.get() == 2)) respond("unavailable", HttpStatusCode.InternalServerError)
                    else respond(cover, headers = headersOf(HttpHeaders.ContentType, "image/png"))
                }
                else -> error("Unexpected endpoint: ${request.url.encodedPath}")
            }
        })
        val vault = object : CredentialVault {
            override suspend fun save(key: String, secret: String) {}
            override suspend fun read(key: String) = "test"
            override suspend fun delete(key: String) {}
        }
        val connection = NavidromeConnection(store, http, vault)
        connection.connect("https://music.example.test", ServerCredentials("fixture", "test"))
        val library = MusicLibrary(store)
        val artwork = ArtworkLibrary(directory.resolve("artwork").toString())
        val changes = NavidromeChanges(store, library, artwork, savedConnection = true, client = connection::client)
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"),
            connection, artwork = artwork, serverChanges = changes)
        try {
            withTimeout(3_000) { controller.state.first { it.libraryReady } }
            withTimeout(10_000) { controller.refreshServer().join() }
            val partial = controller.state.value.serverRefresh
            assertEquals(ServerRefreshStage.COMPLETE, partial?.stage, partial?.message)
            assertEquals(30, partial?.processed)
            assertEquals(1, partial?.skippedPlaylists)
            assertEquals(1, partial?.skippedCovers)
            assertEquals(listOf("liked"), Playlists(store).all().map { it.name }, "The other playlists still import")
            withTimeout(3_000) { controller.state.first { it.artwork.size == 29 } }
            failing.set(false)
            coverRequests.set(0)
            withTimeout(10_000) { controller.refreshServer().join() }
            val complete = controller.state.value.serverRefresh
            assertEquals(ServerRefreshStage.COMPLETE, complete?.stage, complete?.message)
            assertEquals(0, complete?.skippedPlaylists)
            assertEquals(0, complete?.skippedCovers)
            assertEquals(1, coverRequests.get(), "Covers downloaded before are not requested again")
            assertEquals(setOf("favs", "liked"), Playlists(store).all().map { it.name }.toSet())
            withTimeout(3_000) { controller.state.first { it.artwork.size == 30 } }
            // A server that fails every cover is down rather than busy, so the refresh stops instead of trying each one.
            failing.set(true)
            coverVersion.set(2)
            coverRequests.set(0)
            withTimeout(10_000) { controller.refreshServer().join() }
            val stopped = controller.state.value.serverRefresh
            assertEquals(ServerRefreshStage.FAILED, stopped?.stage)
            assertTrue(stopped?.message.orEmpty().startsWith("Songs are saved. Artwork could not finish."), stopped?.message)
            // The tenth failure in a row stops the refresh; the other downloads already in flight still finish.
            assertTrue(coverRequests.get() <= 10 + CONCURRENT_COVERS - 1, "Only about ten of 30 covers are tried, not ${coverRequests.get()}")
        } finally {
            controller.closeAndJoin()
            http.close(); store.close(); directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun songsTheServerScannedAppearWithoutARefreshAndOnlyAScanCausesAnotherImport() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-automatic-refresh")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val songs = AtomicInteger(1)
        val scans = AtomicInteger(1)
        val scanning = AtomicBoolean(false)
        val failing = AtomicBoolean(false)
        val imports = AtomicInteger()
        val http = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/rest/ping.view" -> respond("""{"subsonic-response":{"status":"ok","type":"navidrome"}}""")
                "/rest/getScanStatus.view" -> respond("""{"subsonic-response":{"status":"ok","scanStatus":{"scanning":${scanning.get()},"count":${songs.get()},"lastScan":"scan-${scans.get()}"}}}""")
                "/rest/startScan.view" -> respond("""{"subsonic-response":{"status":"failed","error":{"code":50}}}""")
                "/rest/search3.view" -> if (failing.get()) respond("unavailable", HttpStatusCode.NotImplemented) else {
                    val first = request.url.parameters["songOffset"] == "0"
                    if (first) imports.incrementAndGet()
                    val page = if (first) (1..songs.get()).joinToString(",") { """{"id":"$it","title":"Song $it"}""" } else ""
                    respond("""{"subsonic-response":{"status":"ok","searchResult3":{"song":[$page]}}}""")
                }
                "/rest/getPlaylists.view" -> respond("""{"subsonic-response":{"status":"ok","playlists":{}}}""")
                else -> respond("unavailable", HttpStatusCode.InternalServerError)
            }
        })
        val vault = object : CredentialVault {
            override suspend fun save(key: String, secret: String) {}
            override suspend fun read(key: String) = "test"
            override suspend fun delete(key: String) {}
        }
        val connection = NavidromeConnection(store, http, vault)
        connection.connect("https://music.example.test", ServerCredentials("fixture", "test"))
        // A new controller each time stands for opening the app again, without waiting out the interval between two checks.
        suspend fun openApp(use: suspend (MusicController) -> Unit) {
            val library = MusicLibrary(store)
            val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), connection,
                serverChanges = NavidromeChanges(store, library, savedConnection = true, client = connection::client))
            try {
                withTimeout(5_000) { controller.state.first { it.started } }
                use(controller)
            } finally { controller.closeAndJoin() }
        }
        try {
            openApp { controller ->
                withTimeout(5_000) { controller.checkServerLibrary().join(); controller.state.first { it.tracks.size == 1 } }
                assertNull(controller.state.value.serverRefresh, "An automatic refresh stays out of sight")
                assertFalse(controller.state.value.loading)
            }
            openApp { it.checkServerLibrary().join() }
            assertEquals(1, imports.get(), "An unchanged library is not downloaded again")
            songs.set(2); scanning.set(true)
            openApp { it.checkServerLibrary().join() }
            assertEquals(1, imports.get(), "A scan in progress is waited out")
            scanning.set(false); scans.set(2); failing.set(true)
            openApp { controller ->
                controller.checkServerLibrary().join()
                assertNull(controller.state.value.error)
                assertNull(controller.state.value.serverRefresh)
            }
            failing.set(false)
            openApp { controller ->
                withTimeout(5_000) { controller.checkServerLibrary().join(); controller.state.first { it.tracks.size == 2 } }
                assertEquals(2, imports.get(), "A failed import is made up for at the next check")
                // An account that may not start a scan still refreshes.
                withTimeout(5_000) { controller.refreshServer().join() }
                assertEquals(ServerRefreshStage.COMPLETE, controller.state.value.serverRefresh?.stage, controller.state.value.serverRefresh?.message)
            }
        } finally { http.close(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun aRefreshTakesOverFromAnAutomaticImportWhichLeavesExistingCoversAlone() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-refresh-takeover")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val automaticEntered = CompletableDeferred<Unit>()
        val coverEntered = CompletableDeferred<Unit>()
        val coverGate = AtomicReference<CompletableDeferred<Unit>?>()
        val searches = AtomicInteger()
        val serverCover = png(0x0000FF)
        val http = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/rest/ping.view" -> respond("""{"subsonic-response":{"status":"ok","type":"other"}}""")
                // Not every account may read the scan status; its library is still imported.
                "/rest/getScanStatus.view", "/rest/startScan.view" -> respond("""{"subsonic-response":{"status":"failed","error":{"code":50}}}""")
                "/rest/search3.view" -> {
                    if (searches.incrementAndGet() == 1) { automaticEntered.complete(Unit); awaitCancellation() }
                    val page = if (request.url.parameters["songOffset"] == "0") (1..2).joinToString(",") {
                        """{"id":"$it","title":"Song $it","coverArt":"shared"}""" } else ""
                    respond("""{"subsonic-response":{"status":"ok","searchResult3":{"song":[$page]}}}""")
                }
                "/rest/getCoverArt.view" -> {
                    coverGate.get()?.let { coverEntered.complete(Unit); it.await() }
                    respond(serverCover, headers = headersOf(HttpHeaders.ContentType, "image/png"))
                }
                "/rest/getPlaylists.view" -> respond("""{"subsonic-response":{"status":"ok","playlists":{}}}""")
                else -> respond("unavailable", HttpStatusCode.InternalServerError)
            }
        })
        val vault = object : CredentialVault {
            override suspend fun save(key: String, secret: String) {}
            override suspend fun read(key: String) = "test"
            override suspend fun delete(key: String) {}
        }
        val connection = NavidromeConnection(store, http, vault)
        connection.connect("https://music.example.test", ServerCredentials("fixture", "test"))
        val artwork = ArtworkLibrary(directory.resolve("artwork").toString())
        val noFiles = object : BackupFiles {
            override suspend fun <T : Any> open(read: suspend (okio.Source) -> T): T? = null
            override suspend fun save(name: String, write: suspend (okio.BufferedSink) -> Unit) = false
        }
        suspend fun openApp(use: suspend (MusicController) -> Unit) {
            val library = MusicLibrary(store)
            val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), connection,
                serverChanges = NavidromeChanges(store, library, savedConnection = true, client = connection::client), artwork = artwork,
                backup = me.d3sox.nevumi.backup.MusicBackup(store, library))
            try {
                withTimeout(5_000) { controller.state.first { it.started } }
                use(controller)
            } finally { controller.closeAndJoin() }
        }
        try {
            openApp { controller ->
                controller.checkServerLibrary()
                withTimeout(5_000) { automaticEntered.await(); controller.backupController.export(noFiles).join() }
                assertEquals("Wait until your library finishes updating, then try again", controller.state.value.error)
                // Unconfined sees every state, including one between the two imports.
                val unguarded = async(Dispatchers.Unconfined) { controller.state.first { !it.importingLibrary && it.serverRefresh?.running != true } }
                withTimeout(5_000) { controller.refreshServer().join() }
                assertEquals(ServerRefreshStage.COMPLETE, unguarded.await().serverRefresh?.stage, "Backups wait until the second import is done")
                assertFalse(controller.state.value.importingLibrary)
                assertEquals(ServerRefreshStage.COMPLETE, controller.state.value.serverRefresh?.stage, controller.state.value.serverRefresh?.message)
            }
            val (own, missing) = MusicLibrary(store).tracks().map { it.id }
            artwork.save(own, png(0xFF0000)); artwork.remove(missing)
            store.database.records().delete("server:imported-library:${requireNotNull(connection.client()).serverId}")
            val gate = CompletableDeferred<Unit>().also { coverGate.set(it) }
            openApp { controller ->
                val check = controller.checkServerLibrary()
                withTimeout(5_000) { coverEntered.await(); controller.backupController.export(noFiles).join() }
                assertEquals("Wait until your library finishes updating, then try again", controller.state.value.error,
                    "Copies of a song are matched after the covers, so a backup still waits")
                gate.complete(Unit)
                withTimeout(5_000) { check.join() }
                assertFalse(controller.state.value.importingLibrary)
            }
            assertContentEquals(png(0xFF0000), artwork.read(own), "An import the user did not ask for must not replace a cover")
            assertContentEquals(serverCover, artwork.read(missing))
        } finally { http.close(); store.close(); directory.toFile().deleteRecursively() }
    }

    private fun png(color: Int) = ByteArrayOutputStream().also {
        ImageIO.write(BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB).apply { for (x in 0..3) for (y in 0..3) setRGB(x, y, color) }, "png", it)
    }.toByteArray()

    @Test
    fun serverOverloadStopsTheArtworkBatchKeepsImportedSongsAndAllowsRetry() = verifyCoverOverload(false)

    @Test
    fun serverOverloadDuringPlaylistImportReportsSavedSongsAndAllowsRetry() = verifyCoverOverload(true)

    private fun verifyCoverOverload(playlistCover: Boolean) = runBlocking {
        val directory = Files.createTempDirectory("nevumi-refresh-overload")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val overloaded = AtomicBoolean(true)
        val requests = AtomicInteger()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val cover = ByteArrayOutputStream().also {
            ImageIO.write(BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB), "png", it)
        }.toByteArray()
        val http = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/rest/ping.view" -> respond("""{"subsonic-response":{"status":"ok","type":"navidrome"}}""")
                "/rest/search3.view" -> {
                    val songs = if (request.url.parameters["songOffset"] == "0") (1..30).joinToString(",") {
                        """{"id":"$it","title":"Song $it","coverArt":"cover-$it"}"""
                    } else ""
                    respond("""{"subsonic-response":{"status":"ok","searchResult3":{"song":[$songs]}}}""")
                }
                "/rest/getPlaylists.view" -> respond(if (playlistCover)
                    """{"subsonic-response":{"status":"ok","playlists":{"playlist":[{"id":"mix","name":"Mix"}]}}}"""
                    else """{"subsonic-response":{"status":"ok","playlists":{}}}""")
                "/rest/getPlaylist.view" -> respond("""{"subsonic-response":{"status":"ok","playlist":{"id":"mix","name":"Mix","owner":"fixture","coverArt":"mix-cover","entry":[{"id":"1"}]}}}""")
                "/rest/getCoverArt.view" -> {
                    requests.incrementAndGet()
                    if (overloaded.get()) {
                        entered.complete(Unit); release.await()
                        respond("busy", HttpStatusCode.TooManyRequests)
                    } else respond(cover, headers = headersOf(HttpHeaders.ContentType, "image/png"))
                }
                else -> error("Unexpected endpoint: ${request.url.encodedPath}")
            }
        })
        val vault = object : CredentialVault {
            override suspend fun save(key: String, secret: String) {}
            override suspend fun read(key: String) = "test"
            override suspend fun delete(key: String) {}
        }
        val connection = NavidromeConnection(store, http, vault)
        connection.connect("https://music.example.test", ServerCredentials("fixture", "test"))
        val library = MusicLibrary(store)
        val artwork = ArtworkLibrary(directory.resolve("artwork").toString())
        val changes = NavidromeChanges(store, library, artwork, savedConnection = true, client = connection::client)
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"),
            connection, artwork = artwork, serverChanges = changes)
        try {
            withTimeout(3_000) { controller.state.first { it.libraryReady } }
            val refresh = controller.refreshServer()
            withTimeout(5_000) { entered.await() }
            assertEquals(if (playlistCover) ServerRefreshStage.PLAYLISTS else ServerRefreshStage.ARTWORK,
                controller.state.value.serverRefresh?.stage)
            assertEquals(if (playlistCover) 1 else 30, controller.state.value.serverRefresh?.total)
            // An unrelated UI refresh must not clear the busy state of the server import.
            controller.refresh()
            assertTrue(controller.state.value.loading)
            withTimeout(1_000) { controller.refreshServer().join() }
            release.complete(Unit)
            withTimeout(5_000) { refresh.join() }
            // Only the downloads already in flight reach an overloaded server; further requests would wait out their timeout in its queue.
            assertTrue(requests.get() <= CONCURRENT_COVERS, "An overloaded server must not receive the remaining cover requests")
            withTimeout(3_000) { controller.state.first { it.tracks.size == 30 } }
            assertEquals(30, library.tracks().size)
            assertFalse(controller.state.value.loading)
            assertEquals(ServerRefreshStage.FAILED, controller.state.value.serverRefresh?.stage)
            assertTrue(controller.state.value.serverRefresh?.message.orEmpty().contains(
                if (playlistCover) "Songs are saved. Playlists could not finish." else "Songs are saved. Artwork could not finish."))
            assertTrue(controller.state.value.serverRefresh?.message.orEmpty().contains("429"))
            overloaded.set(false)
            withTimeout(5_000) { controller.refreshServer().join() }
            assertEquals(ServerRefreshStage.COMPLETE, controller.state.value.serverRefresh?.stage)
            assertEquals(30, controller.state.value.serverRefresh?.processed)
            assertEquals(30, controller.state.value.artwork.size)
            if (playlistCover) {
                val playlist = Playlists(store).all().single()
                assertNotNull(artwork.path("server-playlist-cover:${playlist.id}"))
            }
            assertFalse(controller.state.value.loading)
            controller.dismissServerRefresh()
            assertNull(controller.state.value.serverRefresh)
        } finally {
            release.complete(Unit); controller.closeAndJoin()
            http.close(); store.close(); directory.toFile().deleteRecursively()
        }
    }
}
