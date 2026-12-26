package me.d3sox.nevumi.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.runBlocking
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.artwork.ArtworkLibrary
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.settings.HomeSectionId
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.soundcloud.*
import me.d3sox.nevumi.storage.openMusicStore
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

/** An sc-gate-dl whose own account can sign in; its feed has two pages, and every track streams the fixture song. */
private class FeedServer : AutoCloseable {
    private val audio = Files.readAllBytes(Path.of(System.getProperty("nevumi.testRoot"), "androidApp/src/androidTest/assets/fixture.mp3"))
    private val workers = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply { executor = workers; createContext("/", ::handle); start() }
    val address = "http://127.0.0.1:${server.address.port}"
    @Volatile var signedIn = false
    @Volatile var rejected = false
    @Volatile private var signInPolls = 0
    val streamed: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val cursors: MutableList<String?> = Collections.synchronizedList(mutableListOf())

    private fun cover(seed: Int): ByteArray {
        val image = java.awt.image.BufferedImage(300, 300, java.awt.image.BufferedImage.TYPE_INT_RGB)
        image.createGraphics().apply {
            paint = java.awt.GradientPaint(0f, 0f, java.awt.Color.getHSBColor(seed * .17f, .7f, .9f), 300f, 300f, java.awt.Color.getHSBColor(seed * .17f + .2f, .8f, .4f))
            fillRect(0, 0, 300, 300); dispose()
        }
        return java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(image, "png", it) }.toByteArray()
    }

    private fun item(id: Int, title: String, playback: String = "full", repostedBy: String? = null) =
        """{"id":$id,"url":"https://soundcloud.com/artist/song-$id","title":"$title","artist":"Artist $id","uploader":"artist-$id","durationMs":201000,
            "artworkUrl":"https://i1.sndcdn.com/artworks-feed$id-t500x500.jpg","genre":"House","source":"gate","playback":"$playback",
            "postedAt":"${kotlin.time.Clock.System.now() - (id * 5).hours}","repostedBy":${repostedBy?.let { "\"$it\"" }}}"""

    private fun handle(exchange: HttpExchange) = with(exchange) {
        val query = requestURI.rawQuery.orEmpty().split('&').filter { '=' in it }.associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
        when (requestURI.path) {
            "/api/capabilities" -> json("""{"search":true,"libraryDestination":false,"stream":true,"feed":$signedIn,"browserViewUrl":"http://{host}:6080/vnc.html"}""")
            "/api/logins/feed" -> { signInPolls = 1; json("""{"started":true}""", 202) }
            "/api/logins" -> {
                val signingIn = signInPolls > 0 && signInPolls-- > 0
                if (signingIn && signInPolls == 0) signedIn = true
                json(if (signingIn) """{"feed":"missing","feedAccount":null,"signingIn":"feed","last":null}"""
                    else """{"feed":"${if (signedIn) "valid" else "missing"}","feedAccount":${if (signedIn) "\"listener\"" else null},"signingIn":null,"last":null}""")
            }
            "/api/feed" -> if (rejected) json("""{"error":"SoundCloud no longer accepts the sign-in."}""", 401) else {
                cursors += query["cursor"]
                json(if (query["cursor"] == null) """{"results":[${item(1, "Night Drive", repostedBy = "Friend")},${item(2, "Blocked Song", "none")},${item(3, "Sunrise")}],"nextCursor":"c2"}"""
                    // The first song was reposted again.
                    else """{"results":[${item(1, "Night Drive", repostedBy = "Other")},${item(4, "Harbor Lights", "preview")}],"nextCursor":null}""")
            }
            "/api/artwork" -> bytes(cover(query["url"].orEmpty().substringAfter("artworks-feed").substringBefore('-').toInt()), "image/png")
            "/api/stream" -> { streamed += query["url"].orEmpty(); bytes(audio, "audio/mpeg") }
            else -> json("""{"error":"Unexpected request"}""", 404)
        }
    }

    private fun HttpExchange.json(text: String, status: Int = 200) = bytes(text.encodeToByteArray(), "application/json", status)
    private fun HttpExchange.bytes(body: ByteArray, type: String, status: Int = 200) {
        responseHeaders.add("Content-Type", type)
        sendResponseHeaders(status, body.size.toLong())
        // A player that seeks or stops closes its connection early.
        runCatching { responseBody.write(body) }
        close()
    }

    override fun close() { server.stop(0); workers.shutdownNow() }
}

@OptIn(ExperimentalTestApi::class)
class SoundCloudFeedUiTest {
    private fun ComposeUiTest.snapshot(name: String) = System.getenv("NEVUMI_UI_SNAPSHOTS")?.let { directory ->
        val pixels = onNodeWithTag("app-window").captureToImage().toPixelMap()
        val image = java.awt.image.BufferedImage(pixels.width, pixels.height, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until pixels.height) for (x in 0 until pixels.width) image.setRGB(x, y, pixels[x, y].toArgb())
        javax.imageio.ImageIO.write(image, "png", Path.of(directory).also(Files::createDirectories).resolve("$name.png").toFile())
    }

    private fun ComposeUiTest.waitFor(matcher: SemanticsMatcher) = waitUntil(timeoutMillis = 8_000) { onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }

    @Test fun signingInFromHomeShowsTheFeedWhichStreamsThroughScGateDl() {
        val directory = Files.createTempDirectory("soundcloud-feed-ui")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val library = MusicLibrary(store)
        val server = FeedServer()
        val http = HttpClient(OkHttp)
        val soundCloud = SoundCloudDownloads(store, http, files = DirectoryMusicFiles(directory.resolve("SoundCloud").toString()),
            localSources = LocalFiles(library), pollMillis = 10)
        val preferences = MusicPreferences(store)
        runBlocking {
            soundCloud.connect(server.address, ScGateFormat.MP3_320, SoundCloudDestination.ASK)
            preferences.update { it.copy(lastLibraryTab = LibraryTab.HOME, homeSections = listOf(HomeSectionId.SOUNDCLOUD_FEED) + (HomeSectionId.entries - HomeSectionId.SOUNDCLOUD_FEED)) }
        }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), localSources = LocalFiles(library),
            preferences = preferences, soundCloud = soundCloud, artwork = ArtworkLibrary(directory.resolve("artwork").toString()))
        val opened = mutableListOf<String>()
        try {
            runSkikoComposeUiTest(size = Size(420f, 900f)) {
                setContent {
                    CompositionLocalProvider(LocalUriHandler provides object : UriHandler { override fun openUri(uri: String) { opened += uri } }) {
                        MusicPlayerApp(controller)
                    }
                }
                waitUntil(timeoutMillis = 5_000) { controller.state.value.libraryReady && controller.state.value.soundCloud != null }
                waitFor(hasTestTag("soundcloud-feed-hint"))
                onNodeWithTag("soundcloud-feed-hint").performClick()
                waitFor(hasText("Sign in with SoundCloud") and isEnabled())
                snapshot("soundcloud-feed-sign-in")
                onNodeWithText("Sign in with SoundCloud").performClick()

                // The sign-in runs in sc-gate-dl's browser, and the feed follows it without another tap.
                waitFor(hasContentDescription("SoundCloud song: Night Drive by Artist 1"))
                assertEquals(listOf("http://127.0.0.1:6080/vnc.html"), opened)
                onNodeWithText("5 h ago · Reposted by Friend").assertIsDisplayed()
                // The second page loads on its own, without repeating a song.
                waitFor(hasContentDescription("SoundCloud song: Harbor Lights by Artist 4"))
                assertEquals(listOf(null, "c2"), server.cursors.toList())
                onAllNodesWithContentDescription("SoundCloud song: Night Drive by Artist 1").assertCountEquals(1)
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodes(hasTestTag("soundcloud-cover") and hasAnyAncestor(hasTestTag("soundcloud-feed")), useUnmergedTree = true).fetchSemanticsNodes().size == 4
                }
                snapshot("soundcloud-feed")

                // A song SoundCloud does not stream can still be downloaded.
                onNodeWithContentDescription("SoundCloud song: Blocked Song by Artist 2").performClick()
                onNodeWithText("Save to this device").assertIsDisplayed()
                onNodeWithText("Play next").assertDoesNotExist()
                onNodeWithContentDescription("Close download options").performClick()
                onNodeWithContentDescription("More options: Harbor Lights").performClick()
                onNodeWithText("30-second preview").assertIsDisplayed()
                snapshot("soundcloud-feed-options")
                onNodeWithContentDescription("Close download options").performClick()

                onNodeWithContentDescription("SoundCloud song: Sunrise by Artist 3").performClick()
                waitUntil(timeoutMillis = 10_000) { controller.state.value.playback.positionMs > 0 }
                val state = controller.state.value
                val songs = state.queue.entries.map { entry -> state.tracks.first { it.id == entry.trackId } }
                assertEquals(listOf("Night Drive", "Sunrise", "Harbor Lights"), songs.map { it.metadata.title })
                assertEquals(1, state.queue.currentIndex)
                assertEquals("soundcloud:3", state.playback.sourceId)
                assertEquals("https://soundcloud.com/artist/song-3", server.streamed.first())
                assertTrue(songs.none { it.inLibrary })
                waitUntil(timeoutMillis = 5_000) { songs.all { it.id in controller.state.value.artwork } }

                // Once SoundCloud rejects the sign-in, the feed page asks for a new one.
                server.rejected = true
                runBlocking { controller.soundCloudController.refreshFeed(force = true) }
                waitUntil(timeoutMillis = 5_000) { controller.state.value.soundCloud?.feed == false }
                waitFor(hasText("Sign in with SoundCloud") or hasText("Sign in again"))
            }
            // Without the server, its songs no longer resolve.
            runBlocking { controller.disconnectSoundCloud() }
            assertEquals(null, runBlocking { soundCloud.streamUrl("https://soundcloud.com/artist/song-3") })
        } finally { runBlocking { controller.closeAndJoin() }; http.close(); server.close(); store.close(); directory.toFile().deleteRecursively() }
    }
}
