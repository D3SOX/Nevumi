package me.d3sox.nevumi.ui

import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.http.parseQueryString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.history.ListeningHistory
import me.d3sox.nevumi.history.Scrobbling
import me.d3sox.nevumi.history.ScrobblingProfile
import me.d3sox.nevumi.history.ScrobblingService
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.security.CredentialVault
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.storage.openMusicStore
import okio.Buffer
import okio.Source
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class ServiceHistoryUiTest {
    @Test
    fun lastFmPlaysAreAddedOnRequestShowInTheReviewAndLeaveAgain() {
        val directory = Files.createTempDirectory("lastfm-history-ui")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val library = MusicLibrary(store)
        // In the middle of a year, whenever the test runs.
        val second = java.time.LocalDate.now().withDayOfYear(150).minusYears(1).atTime(12, 0).atZone(java.time.ZoneId.systemDefault()).toEpochSecond()
        val requests = mutableListOf<String?>()
        val secondPage = CompletableDeferred<Unit>()
        // Two plays of a song from the library and one of a song it does not have, a page each for the first and the rest.
        val http = HttpClient(MockEngine { request ->
            val form = parseQueryString((request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString())
            requests += form["method"]
            if (requests.size == 2) secondPage.await()
            fun play(at: Long, title: String) = """{"artist":{"#text":"Mira Vale"},"name":"$title","album":{"#text":""},"date":{"uts":"$at"}}"""
            respond(if (requests.size == 1) """{"recenttracks":{"track":[${play(second - 2, "Side Streets")}],"@attr":{"totalPages":"2","total":"3"}}}"""
                else """{"recenttracks":{"track":[${play(second - 1_000, "Side Streets")},${play(second - 2_000, "Elsewhere")}],"@attr":{"totalPages":"1","total":"2"}}}""",
                headers = headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val vault = object : CredentialVault {
            override suspend fun read(key: String) = if (key == "scrobbling:account") """{"apiKey":"key","sharedSecret":"secret","sessionKey":"session"}""" else null
            override suspend fun save(key: String, secret: String) = Unit
            override suspend fun delete(key: String) = Unit
        }
        runBlocking {
            library.importTrack(TrackMetadata("Side Streets", "Mira Vale", "Violet Hour", 180_000), TrackSource("song", SourceKind.LOCAL, "/music/song.flac"))
            store.put("scrobbling-profile:account", "scrobbling-profiles",
                ScrobblingProfile("account", ScrobblingService.LASTFM, "fixture", "https://fixture.invalid/", enabledSince = 0, enabled = false))
        }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), listeningHistory = ListeningHistory(store, library),
            preferences = MusicPreferences(store), scrobbling = Scrobbling(store, library, http, vault))
        try {
            runComposeUiTest {
                setContent { MusicPlayerApp(controller) }
                waitForStartup(controller)
                waitUntil(timeoutMillis = 3_000) { controller.state.value.scrobbling.profiles.isNotEmpty() }
                openLibraryPage("Statistics")
                onNodeWithText("Add your plays from Last.fm").assertIsDisplayed()
                captureUiSnapshot("lastfm-offer")
                // A connected account alone sends nothing and fetches nothing.
                assertEquals(emptyList(), requests)
                onNodeWithText("Add plays").performClick()
                waitUntil(timeoutMillis = 5_000) { requests.size == 2 }
                onNodeWithText("Add plays").assertDoesNotExist()
                captureUiSnapshot("lastfm-importing")
                secondPage.complete(Unit)
                waitUntil(timeoutMillis = 5_000) { controller.state.value.listens.size == 3 }
                waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("service-history-offer").fetchSemanticsNodes().isEmpty() }
                // Statistics lists the songs of the library, while the review also counts the one that is not in it.
                waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("2 plays").fetchSemanticsNodes().isNotEmpty() }
                waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("recap-card").fetchSemanticsNodes().isNotEmpty() }
                mainClock.autoAdvance = false
                onNodeWithTag("recap-card").performClick()
                waitUntil(timeoutMillis = 10_000) { mainClock.advanceTimeBy(100); onAllNodesWithTag("recap-page").fetchSemanticsNodes().isNotEmpty() }
                mainClock.advanceTimeBy(1_000)
                onNodeWithTag("recap-page").performTouchInput { click(centerRight - androidx.compose.ui.geometry.Offset(20f, 0f)) }
                mainClock.advanceTimeBy(4_000)
                onNodeWithTag("recap-page").assertContentDescriptionContains("3 plays, 2 songs, 1 artist. Includes 3 plays from your scrobbles with an estimated length.", substring = true)
                captureUiSnapshot("lastfm-recap")
                onNodeWithContentDescription("Close review").performClick()
                mainClock.advanceTimeBy(1_000)
                mainClock.autoAdvance = true
                onNodeWithContentDescription("Settings").performClick()
                onNodeWithText("Listening & scrobbling").performScrollTo().performClick()
                onNodeWithContentDescription("Include Last.fm history").performScrollTo().assertIsOn()
                onNodeWithText("3 plays, last checked", substring = true).assertExists()
                captureUiSnapshot("lastfm-setting")
                onNodeWithContentDescription("Include Last.fm history").performClick()
                waitUntil(timeoutMillis = 5_000) { controller.state.value.listens.isEmpty() }
                onNodeWithContentDescription("Include Last.fm history").assertIsOff()
                assertEquals(listOf<String?>("user.getRecentTracks", "user.getRecentTracks"), requests)
            }
        } finally { runBlocking { controller.closeAndJoin() }; http.close(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun aSpotifyExportIsAddedFromSettingsAndLeavesAgain() {
        val directory = Files.createTempDirectory("spotify-history-ui")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val library = MusicLibrary(store)
        val files = object : SpotifyExportFiles {
            var text = "no export"
            override suspend fun <T : Any> open(read: suspend (Source) -> T) = read(Buffer().writeUtf8(text))
        }
        runBlocking { library.importTrack(TrackMetadata("Side Streets", "Mira Vale", "Violet Hour", 180_000), TrackSource("song", SourceKind.LOCAL, "/music/song.flac")) }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), listeningHistory = ListeningHistory(store, library),
            preferences = MusicPreferences(store))
        try {
            runComposeUiTest {
                setContent { MusicPlayerApp(controller, spotifyExportFiles = files) }
                waitForStartup(controller)
                onNodeWithContentDescription("Settings").performClick()
                onNodeWithText("Listening & scrobbling").performScrollTo().performClick()
                captureUiSnapshot("spotify-setting")
                onNodeWithText("Import Spotify history").performClick()
                waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("This file has no Spotify listening history", substring = true).fetchSemanticsNodes().isNotEmpty() }
                files.text = (1..1_200).joinToString(",", "[", "]") { play ->
                    """{"endTime":"2025-0${play % 9 + 1}-1${play % 7} ${10 + play % 12}:${10 + play % 50}","artistName":"Mira Vale","trackName":"Side Streets","msPlayed":${100_000 + play}}"""
                }
                onNodeWithText("Import Spotify history").performClick()
                waitUntil(timeoutMillis = 5_000) { controller.state.value.listens.size == 1_200 }
                val (first, last) = listOf("2025-01-10T10:10:00Z", "2025-09-16T21:15:00Z").map { formatScrollDate(java.time.Instant.parse(it).toEpochMilli()) }
                waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("1,200 plays from $first to $last", substring = true).fetchSemanticsNodes().isNotEmpty() }
                captureUiSnapshot("spotify-imported")
                onNodeWithContentDescription("Remove Spotify plays").performClick()
                captureUiSnapshot("spotify-remove", onNode(isDialog()))
                onNodeWithText("Remove").performClick()
                waitUntil(timeoutMillis = 5_000) { controller.state.value.listens.isEmpty() }
                onNodeWithText("Adds the plays from your Spotify data export", substring = true).assertExists()
            }
        } finally { runBlocking { controller.closeAndJoin() }; store.close(); directory.toFile().deleteRecursively() }
    }
}
