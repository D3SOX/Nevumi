package me.d3sox.nevumi.artwork

import me.d3sox.nevumi.testing.*
import me.d3sox.nevumi.navidrome.NavidromeClient
import me.d3sox.nevumi.navidrome.ServerCredentials
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import me.d3sox.nevumi.library.LocalFiles
import me.d3sox.nevumi.library.TrackMetadata
import me.d3sox.nevumi.library.TrackSource
import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.library.LocalFileEdit
import me.d3sox.nevumi.library.LocalFileEdits
import me.d3sox.nevumi.library.MusicFileEdits
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.images.ArtworkFactory
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.navidrome.NavidromeConnection
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.security.CredentialVault
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

class ArtworkLibraryTest {
    private class MemoryVault : CredentialVault {
        private val secrets = mutableMapOf<String, String>()
        override suspend fun save(key: String, secret: String) { secrets[key] = secret }
        override suspend fun read(key: String) = secrets[key]
        override suspend fun delete(key: String) { secrets.remove(key) }
    }

    @Test
    fun artworkChangesDuringARefreshAreNotReplacedByItsOlderSnapshot() = withLibrary {
        val covers = ArtworkLibrary(directory.resolve("artwork").toString())
        val track = library.importTrack(TrackMetadata("Changing cover"), TrackSource("cover", SourceKind.LOCAL, "/music/song.flac"))
        val marker = LocalFileEdit("ready", track.id, "", "", "", "", "", 0)
        var changeDuringRefresh: (suspend () -> Unit)? = null
        val edits = object : MusicFileEdits by LocalFileEdits(store, library, directory.resolve("edits").toString()) {
            override suspend fun history(): List<LocalFileEdit> {
                val change = changeDuringRefresh
                changeDuringRefresh = null
                change?.invoke()
                return listOf(marker)
            }
        }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), artwork = covers, fileEdits = edits).closing()
        withTimeout(3_000) { controller.state.first { it.fileEdits == listOf(marker) } }
        val bytes = coverPng()
        changeDuringRefresh = {
            covers.save(track.id, bytes)
            withTimeout(3_000) { controller.state.first { it.artwork[track.id] != null } }
        }
        controller.refresh()
        assertEquals(covers.path(track.id), controller.state.value.artwork[track.id])
        changeDuringRefresh = {
            covers.remove(track.id)
            withTimeout(3_000) { controller.state.first { track.id !in it.artwork } }
        }
        controller.refresh()
        assertEquals(null, controller.state.value.artwork[track.id])
    }

    @Test
    fun aLargeEmbeddedCoverDoesNotAbortScanningAndRemainsAvailableForDisplay() = withLibrary {
        val image = BufferedImage(1_800, 1_800, BufferedImage.TYPE_INT_RGB)
        val random = java.util.Random(42)
        for (x in 0 until image.width) for (y in 0 until image.height) image.setRGB(x, y, random.nextInt(0x1000000))
        val cover = directory.resolve("large.png").toFile()
        ImageIO.write(image, "png", cover)
        kotlin.test.assertTrue(cover.length() > 8 * 1024 * 1024)
        val fixture = northernLight
        val audio = directory.resolve("01-with-cover.flac").toFile()
        Files.copy(fixture, audio.toPath())
        AudioFileIO.read(audio).also { it.tag.setField(ArtworkFactory.createArtworkFromFile(cover)); it.commit() }
        Files.copy(fixture, directory.resolve("02-without-cover.flac"))
        val artwork = ArtworkLibrary(directory.resolve("artwork").toString())
        val tracks = LocalFiles(library, artwork).scan(directory.toString())
        assertEquals(2, tracks.size)
        val saved = requireNotNull(artwork.read(tracks.single { it.sources.single().location == audio.canonicalPath }.id))
        kotlin.test.assertNotNull(ImageIO.read(ByteArrayInputStream(saved)))
    }

    @Test
    fun connectingAServerRetainsItsCatalogueArtworkForOfflineBrowsing() = withLibrary {
        val png = coverPng()
        var coverRequests = 0
        val http = HttpClient(MockEngine { request ->
            if (request.url.encodedPath == "/rest/getCoverArt.view") {
                coverRequests++
                respond(png, headers = headersOf(HttpHeaders.ContentType, "image/png"))
            } else if (request.url.encodedPath == "/rest/ping.view")
                respond("""{"subsonic-response":{"status":"ok","type":"navidrome"}}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
            else {
                val songs = if (request.url.parameters["songOffset"] == "0")
                    """[{"id":"song-a","title":"Server Cover","coverArt":"album-cover"}]""" else "[]"
                respond("""{"subsonic-response":{"status":"ok","searchResult3":{"song":$songs}}}""",
                    headers = headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }).closing()
        val vault = MemoryVault()
        val artwork = ArtworkLibrary(directory.resolve("artwork").toString())
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"),
            NavidromeConnection(store, http, vault), artwork = artwork).closing()
        controller.awaitStartup()
        controller.connectServer("https://music.example.test", "fixture", "fixture-password").join()
        controller.refreshServer().join()
        assertEquals(1, coverRequests, "A refresh must not download a Navidrome cover the library already holds")
        val track = library.tracks().single()
        http.close()
        assertContentEquals(png, ArtworkLibrary(directory.resolve("artwork").toString()).read(track.id))
    }

    @Test
    fun aRefreshDownloadsMissingCoversBeforeRefreshingExistingOnes() = withLibrary {
        val png = coverPng(size = 8)
        val requests = java.util.Collections.synchronizedList(mutableListOf<String>())
        // More covers than parallel downloads, so the last song's cover would wait for a free download if it kept its catalogue place.
        val songs = (1..8).joinToString(",") { """{"id":"song-$it","title":"Song $it","coverArt":"cover-$it"}""" }
        val http = HttpClient(MockEngine { request ->
            if (request.url.encodedPath == "/rest/getCoverArt.view") {
                requests += requireNotNull(request.url.parameters["id"])
                kotlinx.coroutines.delay(50)
                respond(png, headers = headersOf(HttpHeaders.ContentType, "image/png"))
            } else respond("""{"subsonic-response":{"status":"ok","searchResult3":{"song":${if (request.url.parameters["songOffset"] == "0") "[$songs]" else "[]"}}}}""",
                headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }).closing()
        val vault = MemoryVault()
        val artwork = ArtworkLibrary(directory.resolve("artwork").toString())
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"),
            NavidromeConnection(store, http, vault), artwork = artwork).closing()
        controller.awaitStartup()
        controller.connectServer("https://music.example.test", "fixture", "fixture-password").join()
        artwork.remove(library.tracks().single { it.metadata.title == "Song 8" }.id)
        requests.clear()
        controller.refreshServer().join()
        kotlin.test.assertTrue("cover-8" in requests.take(6), "The missing cover must not wait behind covers the library already holds: $requests")
        assertEquals(8, requests.size)
    }

    @Test
    fun aNavidromePlaylistShowsItsServerCoverAndUploadsCustomCoversToTheServer() = withLibrary {
        val generated = coverPng(0x00FF00)
        val uploads = mutableListOf<String>()
        var deletions = 0
        var rejectUpload = true
        val http = HttpClient(MockEngine { request ->
            val path = request.url.encodedPath
            when {
                path == "/rest/getCoverArt.view" -> respond(if (request.url.parameters["id"] == "pl-mix") generated else coverPng(0x0000FF),
                    headers = headersOf(HttpHeaders.ContentType, "image/png"))
                path == "/rest/getPlaylists.view" -> respond("""{"subsonic-response":{"status":"ok","playlists":{"playlist":[{"id":"mix"}]}}}""")
                path == "/rest/getPlaylist.view" -> respond("""{"subsonic-response":{"status":"ok","playlist":{"id":"mix","name":"Mix","owner":"fixture","coverArt":"pl-mix","entry":[{"id":"song-a"}]}}}""")
                path == "/rest/ping.view" -> respond("""{"subsonic-response":{"status":"ok","type":"navidrome"}}""")
                path == "/auth/login" -> respond("""{"token":"native-token"}""")
                path == "/api/playlist/mix" -> respond("""{"id":"mix","uploadedImage":""}""")
                path == "/api/playlist/mix/image" -> {
                    assertEquals("Bearer native-token", request.headers["x-nd-authorization"])
                    if (request.method != io.ktor.http.HttpMethod.Delete && rejectUpload) {
                        rejectUpload = false
                        return@MockEngine respond("broken", io.ktor.http.HttpStatusCode.InternalServerError)
                    }
                    if (request.method == io.ktor.http.HttpMethod.Delete) deletions++
                    else uploads += String(request.body.toByteArray(), Charsets.ISO_8859_1)
                    respond("""{"status":"ok"}""")
                }
                else -> {
                    val songs = if (request.url.parameters["songOffset"] == "0") """[{"id":"song-a","title":"Server song","coverArt":"album-cover"}]""" else "[]"
                    respond("""{"subsonic-response":{"status":"ok","searchResult3":{"song":$songs}}}""")
                }
            }
        }).closing()
        val vault = MemoryVault()
        val artwork = ArtworkLibrary(directory.resolve("artwork").toString())
        val connection = NavidromeConnection(store, http, vault)
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), connection, artwork = artwork,
            playlists = me.d3sox.nevumi.playlists.Playlists(store),
            serverChanges = me.d3sox.nevumi.navidrome.NavidromeChanges(store, library, artwork, savedConnection = true, client = connection::client)).closing()
        controller.awaitStartup()
        controller.connectServer("https://music.example.test", "fixture", "fixture-password").join()
        val playlist = controller.state.value.playlists.single()
        val key = "server-playlist-cover:${playlist.id}"
        assertContentEquals(artworkPreview(generated), artwork.read(key))
        assertEquals(artwork.path(key), controller.state.value.artwork[key])
        val custom = coverPng(0xFF0000)
        val appOnly = coverPng(0xFFFF00)
        artwork.save("playlist:${playlist.id}", appOnly)
        controller.editPlaylist(playlist.id, "Mix", "", cover = custom).join()
        assertContentEquals(artworkPreview(appOnly), artwork.read("playlist:${playlist.id}"), "A failed upload must keep the app-only cover")
        assertContentEquals(artworkPreview(generated), artwork.read(key))
        controller.editPlaylist(playlist.id, "Mix", "", cover = custom).join()
        assertEquals(1, uploads.size)
        kotlin.test.assertTrue("name=\"image\"; filename=" in uploads.single())
        kotlin.test.assertTrue(String(custom, Charsets.ISO_8859_1) in uploads.single())
        assertEquals(null, artwork.read("playlist:${playlist.id}"), "A server playlist cover must not be kept only in the app")
        assertContentEquals(artworkPreview(custom), artwork.read(key))
        controller.editPlaylist(playlist.id, "Mix", "", removeCover = true).join()
        assertEquals(1, deletions)
        assertContentEquals(artworkPreview(generated), artwork.read(key))
    }

    @Test
    fun aGenericSubsonicPlaylistKeepsItsCustomCoverInTheApp() = withLibrary {
        val native = mutableListOf<String>()
        val cover = coverPng()
        val http = HttpClient(MockEngine { request ->
            val path = request.url.encodedPath
            when {
                !path.startsWith("/rest/") -> { native += path; respond("", io.ktor.http.HttpStatusCode.NotFound) }
                path == "/rest/ping.view" -> respond("""{"subsonic-response":{"status":"ok","type":"gonic"}}""")
                path == "/rest/getPlaylists.view" -> respond("""{"subsonic-response":{"status":"ok","playlists":{"playlist":[{"id":"mix"}]}}}""")
                path == "/rest/getPlaylist.view" -> respond("""{"subsonic-response":{"status":"ok","playlist":{"id":"mix","name":"Mix","owner":"fixture","entry":[{"id":"song-a"}]}}}""")
                else -> {
                    val songs = if (request.url.parameters["songOffset"] == "0") """[{"id":"song-a","title":"Server song"}]""" else "[]"
                    respond("""{"subsonic-response":{"status":"ok","searchResult3":{"song":$songs}}}""")
                }
            }
        }).closing()
        val vault = MemoryVault()
        val artwork = ArtworkLibrary(directory.resolve("artwork").toString())
        val connection = NavidromeConnection(store, http, vault)
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), connection, artwork = artwork,
            playlists = me.d3sox.nevumi.playlists.Playlists(store),
            serverChanges = me.d3sox.nevumi.navidrome.NavidromeChanges(store, library, artwork, savedConnection = true, client = connection::client)).closing()
        controller.awaitStartup()
        controller.connectServer("https://music.example.test", "fixture", "fixture-password").join()
        val playlist = controller.state.value.playlists.single()
        controller.editPlaylist(playlist.id, "Mix", "", cover = cover).join()
        assertEquals(null, controller.state.value.error)
        assertContentEquals(artworkPreview(cover), artwork.read("playlist:${playlist.id}"))
        assertEquals(emptyList(), native)
    }

    @Test
    fun aLibraryRefreshDownloadsOnlyNewOrChangedServerCovers() = runBlocking {
        val directory = Files.createTempDirectory("changed-artwork")
        val requests = mutableListOf<String>()
        val http = HttpClient(MockEngine { request ->
            val id = requireNotNull(request.url.parameters["id"])
            requests += id
            respond(coverPng(if (id == "al-1_b") 0xFF0000 else 0x0000FF), headers = headersOf(HttpHeaders.ContentType, "image/png"))
        })
        try {
            val client = NavidromeClient(http, "https://music.example.test", ServerCredentials("fixture", "fixture-password"))
            val artwork = ArtworkLibrary(directory.toString())
            assertTrue(artwork.fetchChanged(listOf("one", "two"), client, "al-1_a"), "A new cover must count as downloaded")
            assertFalse(ArtworkLibrary(directory.toString()).fetchChanged(listOf("one", "two"), client, "al-1_a"),
                "A cover the library already holds must count as checked only")
            assertEquals(listOf("al-1_a"), requests, "A refresh must not download covers the library already holds")
            assertTrue(artwork.fetchChanged(listOf("one", "two", "three"), client, "al-1_a"))
            assertEquals(listOf("al-1_a", "al-1_a"), requests, "A new song must receive its cover")
            assertContentEquals(coverPng(0x0000FF), artwork.read("three"))
            artwork.fetchChanged(listOf("one"), client, "al-1_b")
            assertContentEquals(coverPng(0xFF0000), artwork.read("one"), "A changed cover must replace the stored one")
            // A local scan saves the file's own cover, which must not make the next refresh download the server's again.
            artwork.save("two", coverPng(0x00FF00))
            val stored = artwork.path("two")
            artwork.save("two", coverPng(0x0000FF), replace = false)
            assertEquals(stored, artwork.path("two"), "A cover that only fills a gap leaves the one that is there")
            assertFalse(artwork.fetchChanged(listOf("two"), client, "al-1_a"))
            assertContentEquals(coverPng(0x00FF00), artwork.read("two"))
            artwork.save("local", coverPng(0x00FF00))
            assertFalse(artwork.fetchChanged(listOf("local"), client, "al-1_a"), "A song with a cover from its file needs none from the server")
            assertEquals(listOf("al-1_a", "al-1_a", "al-1_b"), requests)
            for (song in listOf("two", "local")) {
                assertTrue(ArtworkLibrary(directory.toString()).fetchChanged(listOf(song), client, "al-1_b"))
                assertContentEquals(coverPng(0xFF0000), artwork.read(song), "A cover changed on the server must replace the local one")
            }
        } finally { http.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun aCoverIdNavidromeVersionsAfterTheFirstDownloadIsNotDownloadedAgain() = runBlocking {
        val directory = Files.createTempDirectory("versioned-artwork")
        val png = coverPng(size = 16)
        val requests = mutableListOf<String>()
        val http = HttpClient(MockEngine { request ->
            requests += requireNotNull(request.url.parameters["id"])
            respond(png, headers = headersOf(HttpHeaders.ContentType to listOf("image/png"),
                HttpHeaders.ETag to listOf("\"3b72ac478f39111c.1024.false.q75\"")))
        })
        try {
            val client = NavidromeClient(http, "https://music.example.test", ServerCredentials("fixture", "fixture-password"))
            val artwork = ArtworkLibrary(directory.toString())
            artwork.fetchChanged(listOf("one"), client, "mf-1")
            artwork.fetchChanged(listOf("one"), client, "mf-1_3b72ac478f39111c")
            assertEquals(listOf("mf-1"), requests, "The hash the server adds after the first download names the same image")
            artwork.fetchChanged(listOf("one"), client, "mf-1")
            assertEquals(listOf("mf-1"), requests, "A cover the server keeps listing without a hash must not download again")
            artwork.fetchChanged(listOf("one"), client, "mf-1_0d4f00aa12345678")
            assertEquals(listOf("mf-1", "mf-1_0d4f00aa12345678"), requests, "A different hash must download the changed image")
        } finally { http.close(); directory.toFile().deleteRecursively() }
    }
}
