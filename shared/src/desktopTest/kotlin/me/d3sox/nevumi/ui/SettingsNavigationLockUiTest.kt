package me.d3sox.nevumi.ui

import androidx.compose.ui.test.*
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import androidx.compose.ui.test.v2.runComposeUiTest
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.LocalFiles
import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.soundcloud.DirectoryMusicFiles
import me.d3sox.nevumi.soundcloud.SoundCloudDownloads
import me.d3sox.nevumi.storage.openMusicStore
import java.nio.file.Files
import kotlin.test.Test
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

@OptIn(ExperimentalTestApi::class)
class SettingsNavigationLockUiTest {
    @Test
    fun aPageConnectingToAServerKeepsSearchAndTheOverviewFromLeavingIt() {
        val directory = Files.createTempDirectory("settings-navigation-lock")
        val store = openMusicStore(directory.resolve("music.db").toString())
        val library = MusicLibrary(store)
        // sc-gate-dl answers only once the test lets it, so Connect stays busy meanwhile.
        val answer = CompletableDeferred<Unit>()
        val http = HttpClient(MockEngine { request ->
            answer.await()
            respond(if (request.url.encodedPath == "/api/capabilities") """{"search":true,"libraryDestination":false}""" else "{}",
                headers = headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val downloads = SoundCloudDownloads(store, http, files = DirectoryMusicFiles(directory.resolve("SoundCloud").toString()),
            localSources = LocalFiles(library), pollMillis = 10)
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), localSources = LocalFiles(library),
            preferences = MusicPreferences(store), soundCloud = downloads)
        try {
            // Wide enough for the overview beside the page.
            runSkikoComposeUiTest(size = Size(1300f, 900f)) {
                setContent { MusicPlayerApp(controller) }
                waitUntil(timeoutMillis = 5_000) { controller.state.value.libraryReady }
                onNodeWithContentDescription("Settings").performClick()
                onNodeWithText("SoundCloud").performScrollTo().performClick()
                onNode(hasSetTextAction() and hasText("sc-gate-dl address")).performTextInput("http://slow.test")
                onNodeWithText("Connect").performClick()
                waitUntil(timeoutMillis = 3_000) { onAllNodesWithContentDescription("Download format").fetchSemanticsNodes().none {
                    it.config.contains(androidx.compose.ui.semantics.SemanticsProperties.Disabled).not()
                } }
                // Connecting belongs to this page, so neither search nor another overview entry may close it.
                onAllNodesWithContentDescription("Search settings").assertCountEquals(2).assertAll(isNotEnabled())
                onNodeWithText("Appearance").performClick()
                // The overview's Back button, which would close Settings, waits as well.
                onAllNodesWithContentDescription("Back")[0].performClick()
                // The field is disabled while connecting, so it has no text action to match on.
                onNode(hasText("http://slow.test")).assertExists()
                onNodeWithContentDescription("Download format").assertIsNotEnabled()
                answer.complete(Unit)
                waitUntil(timeoutMillis = 5_000) { controller.state.value.soundCloud != null }
                onNodeWithText("Appearance").performClick()
                onNodeWithText("Theme").assertExists()
            }
        } finally { answer.complete(Unit); runBlocking { controller.closeAndJoin() }; http.close(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun aScreenComposedForABackPreviewDoesNotReleaseTheBusyPage() = runComposeUiTest {
        val lock = SettingsNavigationLock()
        var preview by androidx.compose.runtime.mutableStateOf(false)
        setContent {
            androidx.compose.runtime.CompositionLocalProvider(LocalSettingsNavigationLock provides lock) {
                SettingsScreen({}, title = { androidx.compose.material3.Text("SoundCloud") }, text = {}, busy = true)
                // A back gesture composes the parent page, which is not busy, while the busy page is still open.
                if (preview) SettingsScreen({}, title = { androidx.compose.material3.Text("Settings") }, text = {})
            }
        }
        waitForIdle()
        kotlin.test.assertTrue(lock.busy)
        preview = true
        waitForIdle()
        kotlin.test.assertTrue(lock.busy, "The preview must not clear the busy page's lock")
        preview = false
        waitForIdle()
        kotlin.test.assertTrue(lock.busy, "Disposing the preview must not clear it either")
    }
}
