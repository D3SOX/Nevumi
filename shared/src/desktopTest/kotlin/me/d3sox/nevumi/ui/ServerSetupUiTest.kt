package me.d3sox.nevumi.ui

import me.d3sox.nevumi.testing.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.navidrome.NavidromeConnection
import me.d3sox.nevumi.navidrome.NavidromeChanges
import me.d3sox.nevumi.navidrome.NavidromeClient
import me.d3sox.nevumi.navidrome.ServerCredentials
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class ServerSetupUiTest {
    @Test
    fun refreshingTheServerLibraryUsesSavedCredentialsAndImportsChangesMadeElsewhere() = withUiLibrary {
        val http = HttpClient(OkHttp).closing()
        val vault = MemoryVault()
        val connection = NavidromeConnection(store, http, vault)
        val changes = NavidromeChanges(store, library, client = connection::client)
        val address = FIXTURE_NAVIDROME_URL
        val client = NavidromeClient(http, address, ServerCredentials("fixture", "fixture-password"))
        val original = runBlocking { client.songs().first { it.metadata.title == "Northern Light" } }
        runBlocking { client.setFavorite(original.id, false) }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"),
            connection, serverChanges = changes)
        try {
            runBlocking { controller.connectServer(address, "fixture", "fixture-password").join() }
            assertEquals(false, controller.state.value.tracks.first { it.metadata.title == "Northern Light" }.favorite)
            runBlocking { client.setFavorite(original.id, true) }
            runComposeUiTest {
                setContent { MusicPlayerApp(controller) }
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithContentDescription("Settings").fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithContentDescription("Settings").performClick()
                onNodeWithText("Music server").performScrollTo().performClick()
                onNodeWithText("Connected").assertExists()
                onNodeWithText("Password").assertDoesNotExist()
                onNodeWithText("Refresh library").performClick()
                // The refresh first has the server scan its files, which sometimes takes the fixture over five seconds.
                waitUntil(timeoutMillis = 30_000) {
                    controller.state.value.tracks.first { it.metadata.title == "Northern Light" }.favorite
                }
            }
        } finally {
            runBlocking { controller.closeAndJoin(); client.setFavorite(original.id, original.favorite); vault.delete("navidrome") }
        }
    }

    @Test
    fun disconnectingTheServerKeepsItsSongsButMarksThemUnavailable() = withUiLibrary {
        val http = HttpClient(OkHttp).closing()
        val vault = MemoryVault()
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"),
            NavidromeConnection(store, http, vault)).closing()
        runBlocking { controller.connectServer(FIXTURE_NAVIDROME_URL,
            "fixture", "fixture-password").join() }
        runComposeUiTest {
            setContent { MusicPlayerApp(controller) }
            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithContentDescription("Settings").fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithContentDescription("Settings").performClick()
            onNodeWithText("Music server").performScrollTo().performClick()
            onNodeWithText("Disconnect").performClick()
            onNodeWithText("Disconnect music server?").assertExists()
            onAllNodesWithText("Disconnect").onLast().performClick()
            waitUntil(timeoutMillis = 5_000) { controller.state.value.server == null && !controller.state.value.loading }
            onNodeWithText("Password").assertExists()
            assertEquals(3, controller.state.value.tracks.size)
            assertEquals(true, controller.state.value.tracks.all { track -> track.sources.none { it.available } })
        }
    }

    @Test
    fun favoritingAServerTrackFromItsMenuUpdatesNavidrome() = withUiLibrary {
        val http = HttpClient(OkHttp).closing()
        val vault = MemoryVault()
        val connection = NavidromeConnection(store, http, vault)
        val changes = NavidromeChanges(store, library, client = connection::client)
        val client = fixtureNavidrome(http)
        val original = runBlocking { client.songs().first { it.metadata.title == "Northern Light" } }
        runBlocking { client.setFavorite(original.id, false) }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"),
            connection, serverChanges = changes, preferences = MusicPreferences(store).withOptionsButtons())
        try {
            controller.connectServer(FIXTURE_NAVIDROME_URL,
                "fixture", "fixture-password")
            runComposeUiTest {
                setContent { MusicPlayerApp(controller) }
                waitUntil(timeoutMillis = 5_000) { controller.state.value.tracks.size == 3 }
                onNodeWithContentDescription("Track options: Northern Light").performClick()
                onNode(hasText("Favorite") and hasClickAction()).performClick()
                waitUntil(timeoutMillis = 5_000) {
                    controller.state.value.tracks.first { it.metadata.title == "Northern Light" }.favorite &&
                        runBlocking { client.songs().first { it.id == original.id }.favorite }
                }
                assertEquals(0, runBlocking { changes.pendingCount() })
            }
        } finally {
            runBlocking { controller.closeAndJoin(); client.setFavorite(original.id, original.favorite); vault.delete("navidrome") }
        }
    }

    @Test
    fun aServerSongPlaysDirectlyFromTheUnifiedLibrary() = withUiLibrary {
        val http = HttpClient(OkHttp).closing()
        val vault = MemoryVault()
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"),
            NavidromeConnection(store, http, vault)).closing()
        runComposeUiTest {
            setContent { MusicPlayerApp(controller) }
            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithContentDescription("Settings").fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithContentDescription("Settings").performClick()
            onNodeWithText("Music server").performScrollTo().performClick()
            onNodeWithText("Server address").performTextInput(
                FIXTURE_NAVIDROME_URL)
            onNodeWithText("Username").performTextInput("fixture")
            onNodeWithText("Password").performTextInput("fixture-password")
            onNodeWithText("Connect").performClick()
            waitUntil(timeoutMillis = 5_000) { controller.state.value.server != null && !controller.state.value.loading }
            onNodeWithContentDescription("Back").performClick()
            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText("Northern Light").fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithContentDescription("Songs, 3 songs").assertExists()
            onNodeWithText("Northern Light").performClick()
            waitUntil(timeoutMillis = 5_000) { controller.engine.status.value.playing }
            onNodeWithContentDescription("Pause").assertExists()
        }
    }
}
