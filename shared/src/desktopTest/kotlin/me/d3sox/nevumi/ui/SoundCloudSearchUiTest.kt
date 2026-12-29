package me.d3sox.nevumi.ui

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.soundcloud.*
import me.d3sox.nevumi.storage.openMusicStore
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class SoundCloudSearchUiTest {
    private fun cover(from: Int, to: Int): ByteArray {
        val image = java.awt.image.BufferedImage(300, 300, java.awt.image.BufferedImage.TYPE_INT_RGB)
        image.createGraphics().apply {
            paint = java.awt.GradientPaint(0f, 0f, java.awt.Color(from), 300f, 300f, java.awt.Color(to)); fillRect(0, 0, 300, 300); dispose()
        }
        return java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(image, "png", it) }.toByteArray()
    }

    private fun ComposeUiTest.snapshot(name: String) = System.getenv("NEVUMI_UI_SNAPSHOTS")?.let { directory ->
        val pixels = onNodeWithTag("app-window").captureToImage().toPixelMap()
        val image = java.awt.image.BufferedImage(pixels.width, pixels.height, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until pixels.height) for (x in 0 until pixels.width) image.setRGB(x, y, pixels[x, y].toArgb())
        javax.imageio.ImageIO.write(image, "png", Path.of(directory).also(Files::createDirectories).resolve("$name.png").toFile())
    }

    @Test fun searchingSoundCloudMarksOwnedSongsAndSavesAPickedSongToThisDevice() {
        val directory = Files.createTempDirectory("soundcloud-search-ui")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val library = MusicLibrary(store)
        val audio = Path.of(System.getProperty("nevumi.testRoot"), "androidApp/src/androidTest/assets/fixture.mp3")
        runBlocking { library.importTrack(TrackMetadata("Night Drive", "Artist"), TrackSource("owned", SourceKind.LOCAL, audio.toString())) }
        val searches = mutableListOf<String>()
        val covers = mutableListOf<String>()
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        val http = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/capabilities" -> respond("""{"search":true,"libraryDestination":false}""", headers = json)
                "/api/search" -> {
                    searches += request.url.parameters["q"].orEmpty()
                    respond("""{"results":[
                        {"id":1,"url":"https://soundcloud.com/artist/night-drive","title":"Night Drive","artist":"Artist","uploader":"artist","durationMs":201000,
                         "artworkUrl":"https://i1.sndcdn.com/artworks-1-t500x500.jpg","source":"download"},
                        {"id":2,"url":"https://soundcloud.com/other/night-swim","title":"Night Swim","artist":"Other","uploader":"other","durationMs":180000,
                         "artworkUrl":"https://i1.sndcdn.com/artworks-2-t500x500.jpg","source":"gate"}
                    ],"nextOffset":null}""", headers = json)
                }
                "/api/artwork" -> {
                    val url = request.url.parameters["url"].orEmpty()
                    covers += url
                    respond(if ("artworks-1" in url) cover(0x3A2A80, 0x1E88E5) else cover(0xFF7043, 0xAD1457), headers = headersOf(HttpHeaders.ContentType, "image/png"))
                }
                "/api/job" -> respond("""{"jobId":"j1","started":true,"needsGateUrl":false}""", headers = json)
                "/api/job/j1" -> respond("""{"progress":{"stage":"ready","message":"Ready","percent":100},"outputFilename":"Other - Night Swim.mp3"}""", headers = json)
                "/api/job/j1/file" -> respond(Files.readAllBytes(audio), headers = headersOf(HttpHeaders.ContentType, "audio/mpeg"))
                else -> respond("""{"error":"Unexpected request"}""", HttpStatusCode.NotFound, json)
            }
        })
        val downloads = SoundCloudDownloads(store, http, files = DirectoryMusicFiles(directory.resolve("SoundCloud").toString()),
            localSources = LocalFiles(library), pollMillis = 10)
        runBlocking { downloads.connect("http://sc-gate.test", ScGateFormat.MP3_320, SoundCloudDestination.ASK) }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), localSources = LocalFiles(library),
            preferences = MusicPreferences(store), soundCloud = downloads)
        try {
            runSkikoComposeUiTest(size = Size(420f, 900f)) {
                setContent { MusicPlayerApp(controller) }
                waitUntil(timeoutMillis = 5_000) { controller.state.value.libraryReady && controller.state.value.soundCloud != null }
                onNodeWithContentDescription("Search").performClick()
                // Library categories that do not fit wait behind More; a picked one takes the row's last place.
                onNodeWithTag("search-type:FOLDERS").assertDoesNotExist()
                onNodeWithTag("search-filters-more").performClick()
                onNodeWithTag("search-type:FOLDERS").performClick()
                onNodeWithTag("search-type:FOLDERS").assertIsDisplayed().assertIsSelected()
                snapshot("search-filters")
                onNodeWithTag("search-source:SOUNDCLOUD").performClick()
                onNodeWithTag("search-type:FOLDERS").assertDoesNotExist()
                onNodeWithText("Search SoundCloud for songs to download, or paste a track link").assertIsDisplayed()
                snapshot("soundcloud-search-empty")
                // Back in the library, the category picked before is still chosen.
                onNodeWithTag("search-source:LIBRARY").performClick()
                onNodeWithTag("search-type:FOLDERS").assertIsSelected()
                onNodeWithTag("search-type:ALL").performClick()
                // A pasted SoundCloud link switches to SoundCloud and finds it without the words around it, and the library stays a tap away.
                onNodeWithContentDescription("Search your library").performTextInput("Listen to Night Swim on #SoundCloud\nhttps://on.soundcloud.com/AbC123")
                onNodeWithTag("search-source:SOUNDCLOUD").assertIsSelected()
                waitUntil(timeoutMillis = 5_000) { onAllNodesWithContentDescription("SoundCloud song: Night Swim by Other").fetchSemanticsNodes().isNotEmpty() }
                assertEquals(listOf("https://on.soundcloud.com/AbC123"), searches)
                snapshot("soundcloud-pasted-link")
                // Text that replaces the link goes back to the library instead of a source the user never picked.
                onNodeWithContentDescription("Search your library").performTextReplacement("Night")
                onNodeWithTag("search-source:LIBRARY").assertIsSelected()
                onNodeWithContentDescription("Search your library").performTextReplacement("https://on.soundcloud.com/AbC123")
                onNodeWithTag("search-source:SOUNDCLOUD").assertIsSelected()
                onNodeWithContentDescription("Clear search").performClick()
                onNodeWithTag("search-source:LIBRARY").assertIsSelected()
                // So does a link to a source that is turned off.
                onNodeWithContentDescription("Search your library").performTextInput("https://on.soundcloud.com/AbC123")
                onNodeWithTag("search-source:SOUNDCLOUD").assertIsSelected()
                onNodeWithContentDescription("Search your library").performTextReplacement("https://youtu.be/aaaaaaaaaaa")
                onNodeWithTag("search-source:LIBRARY").assertIsSelected()
                onNodeWithContentDescription("Clear search").performClick()
                // A source the user picks stays when the link is gone.
                onNodeWithContentDescription("Search your library").performTextInput("https://on.soundcloud.com/AbC123")
                onNodeWithTag("search-source:SOUNDCLOUD").performClick()
                onNodeWithContentDescription("Clear search").performClick()
                onNodeWithTag("search-source:SOUNDCLOUD").assertIsSelected()
                assertEquals(listOf("https://on.soundcloud.com/AbC123"), searches)
                onNodeWithTag("search-source:LIBRARY").performClick()
                onNodeWithTag("search-source:LIBRARY").assertIsSelected()
                // A link to a source that is turned off stays in the library.
                onNodeWithContentDescription("Search your library").performTextReplacement("https://youtu.be/aaaaaaaaaaa")
                onNodeWithTag("search-source:LIBRARY").assertIsSelected()
                onNodeWithContentDescription("Clear search").performClick()
                searches.clear()
                onNodeWithContentDescription("Search your library").performTextInput("Night")
                onNodeWithTag("search-soundcloud").performScrollTo().performClick()
                waitUntil(timeoutMillis = 5_000) { onAllNodesWithContentDescription("SoundCloud song: Night Swim by Other").fetchSemanticsNodes().isNotEmpty() }
                assertEquals(listOf("Night"), searches)
                // Going back from the library shows the results found before without searching again.
                onNodeWithTag("search-source:LIBRARY").performClick()
                onNodeWithTag("search-source:SOUNDCLOUD").performClick()
                onNodeWithContentDescription("SoundCloud song: Night Swim by Other").assertIsDisplayed()
                mainClock.advanceTimeBy(1_000)
                waitForIdle()
                assertEquals(listOf("Night"), searches)
                // Covers come through sc-gate-dl at the size a row needs.
                waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("soundcloud-cover", useUnmergedTree = true).fetchSemanticsNodes().size == 2 }
                assertEquals(setOf("https://i1.sndcdn.com/artworks-1-t300x300.jpg", "https://i1.sndcdn.com/artworks-2-t300x300.jpg"), covers.toSet())
                snapshot("soundcloud-search")
                onNode(hasText("In library") and hasAnyAncestor(hasContentDescription("SoundCloud song: Night Drive by Artist")), useUnmergedTree = true)
                    .assertExists()
                onAllNodesWithText("In library", useUnmergedTree = true).assertCountEquals(1)
                onNodeWithContentDescription("SoundCloud song: Night Swim by Other").performClick()
                onNodeWithText("Save to music server").assertDoesNotExist()
                snapshot("soundcloud-download-sheet")
                onNodeWithText("Save to this device").performClick()
                // The library publishes imported songs shortly after the job records its track.
                waitUntil(timeoutMillis = 10_000) {
                    val job = controller.state.value.soundCloudJobs.singleOrNull()
                    job?.state == SoundCloudJobState.COMPLETE && controller.state.value.tracks.any { it.id == job.trackId }
                }
                assertTrue(Files.exists(directory.resolve("SoundCloud/Other - Night Swim.mp3")))
                waitUntil(timeoutMillis = 3_000) { onAllNodesWithText("Added “Night Swim”").fetchSemanticsNodes().isNotEmpty() }
                onNodeWithText("Play").assertExists()
            }
        } finally { runBlocking { controller.closeAndJoin() }; http.close(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun aFailedSearchRetriesThePageThatFailed() {
        val directory = Files.createTempDirectory("soundcloud-retry-ui")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val offsets = mutableListOf<Int>()
        var failing = true
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        fun page(id: Int, next: Int?) = """{"results":[{"id":$id,"url":"https://soundcloud.com/artist/$id","title":"Song $id","artist":"Artist","uploader":"artist","durationMs":1000,"source":"download"}],"nextOffset":$next}"""
        val http = HttpClient(MockEngine { request ->
            if (request.url.encodedPath != "/api/search") return@MockEngine respond("""{"search":true,"libraryDestination":false}""", headers = json)
            val offset = request.url.parameters["offset"]?.toInt() ?: 0
            offsets += offset
            if (failing) respond("""{"error":"sc-gate-dl is stopped"}""", HttpStatusCode.ServiceUnavailable, json)
            else respond(if (offset == 0) page(1, 20) else page(2, null), headers = json)
        })
        val downloads = SoundCloudDownloads(store, http)
        runBlocking { downloads.connect("http://sc-gate.test", ScGateFormat.MP3_320, SoundCloudDestination.ASK) }
        val controller = MusicController(MusicLibrary(store), PlaybackQueue(store), MpvPlaybackEngine("null"), soundCloud = downloads)
        try {
            runSkikoComposeUiTest(size = Size(420f, 900f)) {
                setContent { val state by controller.state.collectAsState(); SoundCloudSearchResults("Night", state, controller) }
                fun shows(text: String) = waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
                shows("Retry")
                failing = false
                onNodeWithText("Retry").performClick()
                shows("Song 1")
                failing = true
                onNodeWithText("Show more").performClick()
                shows("Retry")
                onNodeWithText("Show more").assertDoesNotExist()
                failing = false
                onNodeWithText("Retry").performClick()
                shows("Song 2")
                onNodeWithText("Song 1").assertExists()
                assertEquals(listOf(0, 0, 20, 20), offsets)
            }
        } finally { runBlocking { controller.closeAndJoin() }; http.close(); store.close(); directory.toFile().deleteRecursively() }
    }
}
