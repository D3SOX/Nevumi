package me.d3sox.nevumi.ui

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.navidrome.NavidromeConnection
import me.d3sox.nevumi.navidrome.ServerProfile
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.sftp.*
import me.d3sox.nevumi.testing.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@OptIn(ExperimentalTestApi::class)
class ServerUploadsUiTest {
    /** Server files whose uploads end when the test says so. */
    private class HeldServerFiles(private val files: ServerFiles, private val library: MusicLibrary,
        private val configuration: SftpConfiguration) : ServerFiles by files {
        val uploads = CopyOnWriteArrayList<String>()
        private val results = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        fun result(path: String) = results.computeIfAbsent(path) { CompletableDeferred() }
        fun forget(path: String) { results.remove(path) }
        override suspend fun configuration() = configuration
        override suspend fun upload(trackId: String, relativePath: String, configurationId: String?): Track {
            assertEquals(configuration.id, configurationId)
            uploads += relativePath
            result(relativePath).await()
            return requireNotNull(library.findTrack(trackId))
        }
    }

    private class Fixture(val controller: MusicController, val files: HeldServerFiles)

    private fun path(name: String) = "Uploads/Artist/Album/$name.mp3"

    /** Three songs that are only on this device and one that is only on the connected server. */
    private fun TestLibrary.fixture(): Fixture {
        val http = HttpClient(MockEngine { respondError(HttpStatusCode.ServiceUnavailable) }).closing()
        val vault = MemoryVault("navidrome" to "password")
        val navidrome = NavidromeConnection(store, http, vault)
        val profile = ServerProfile("https://music.example.test", "listener")
        runBlocking {
            store.put("server:navidrome", "servers", profile)
            for (name in listOf("Amber", "Birch", "Cedar")) library.importTrack(TrackMetadata(name, "Artist", "Album"),
                TrackSource("local:$name", SourceKind.LOCAL, Files.copy(testAssets.resolve("fixture.mp3"), directory.resolve("$name.mp3")).toString()))
            library.importTrack(TrackMetadata("Dogwood", "Artist", "Album"), TrackSource("server:${profile.serverId}:dogwood", SourceKind.SERVER, "dogwood"))
        }
        val files = HeldServerFiles(SftpConnection(store, library, navidrome::client, vault, directory.resolve("server-edits").toString()), library,
            SftpConfiguration(profile.serverId, 1, "Music Library", SftpProfile("music.example.test", 22, "listener", "/music", "SHA256:fixture")))
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), navidrome,
            fileEdits = LocalFileEdits(store, library, directory.resolve("local-edits").toString()), serverFiles = files,
            preferences = MusicPreferences(store).withOptionsButtons()).closing()
        return Fixture(controller, files)
    }

    @Test
    fun selectedSongsUploadInTheBackgroundAndCanBeCanceledOrRetried() = withUiLibrary {
        val fixture = fixture()
        val controller = fixture.controller
        val files = fixture.files
        fun uploads() = controller.state.value.uploads
        runSkikoComposeUiTest(Size(400f, 860f)) {
            setContent { MusicPlayerApp(controller) }
            waitForStartup(controller)
            onNodeWithContentDescription("Track options: Amber").performClick()
            onNodeWithText("Select song").performScrollTo().performClick()
            onNodeWithContentDescription("Select all").performClick()
            onNodeWithContentDescription("Selection actions").performClick()
            onNodeWithText("Upload to server").performClick()
            onNodeWithText("3 songs").assertIsDisplayed()
            onNodeWithText("1 selected song is left out", substring = true).assertIsDisplayed()
            captureUiSnapshot("uploads-dialog", onAllNodes(isRoot()).onLast())
            onNodeWithText("Upload", substring = false).performClick()
            // The library is free again while the first song uploads.
            waitUntil(timeoutMillis = 5_000) { files.uploads.toList() == listOf(path("Amber")) }
            onNodeWithText("Upload to server").assertDoesNotExist()
            onNodeWithContentDescription("Search").assertIsDisplayed()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Uploading 3 songs").fetchSemanticsNodes().isNotEmpty() }
            captureUiSnapshot("uploads-started", onNodeWithTag("app-window"))
            onNodeWithText("Open uploads").performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Waiting").fetchSemanticsNodes().size == 2 }
            captureUiSnapshot("uploads-running", onNodeWithTag("app-window"))
            onNodeWithContentDescription("Cancel upload: Cedar").performClick()
            files.result(path("Amber")).completeExceptionally(SftpFailure(SftpFailure.Kind.CONNECTION))
            waitUntil(timeoutMillis = 5_000) { path("Birch") in files.uploads }
            files.result(path("Birch")).complete(Unit)
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("1 of 2 songs could not be uploaded").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithText("Could not connect to the SFTP server").assertIsDisplayed()
            onNodeWithText("Pause downloads").assertDoesNotExist()
            // The list says what failed, so the notice does not stay on top of it.
            waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("1 of 2 songs could not be uploaded").fetchSemanticsNodes().isEmpty() }
            captureUiSnapshot("uploads-failed", onNodeWithTag("app-window"))
            files.forget(path("Amber"))
            onNodeWithContentDescription("Retry upload: Amber").performClick()
            waitUntil(timeoutMillis = 5_000) { files.uploads.size == 3 }
            files.result(path("Amber")).complete(Unit)
            waitUntil(timeoutMillis = 5_000) { uploads().isEmpty() }
            assertEquals(listOf(path("Amber"), path("Birch"), path("Amber")), files.uploads.toList())
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Uploaded “Amber”").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithContentDescription("Back").performClick()
            onNodeWithContentDescription("Settings").performClick()
            onNodeWithText("Transfers").performScrollTo().assertIsDisplayed()
            captureUiSnapshot("settings-transfers", onNodeWithTag("app-window"))
        }
    }

    @Test
    fun failureNoticesStayUntilDismissedUnlessTransfersIsInView() = withUiLibrary {
        val fixture = fixture()
        val controller = fixture.controller
        val notice = "“Amber” could not be uploaded"
        runSkikoComposeUiTest(Size(400f, 860f)) {
            setContent { MusicPlayerApp(controller) }
            waitForStartup(controller)
            fun failUpload() {
                val song = controller.state.value.tracks.single { it.metadata.title == "Amber" }
                fixture.files.forget(path("Amber"))
                fixture.files.result(path("Amber")).completeExceptionally(SftpFailure(SftpFailure.Kind.CONNECTION))
                controller.uploadController.upload(listOf(song))
                waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(notice).fetchSemanticsNodes().isNotEmpty() }
                mainClock.advanceTimeBy(20_000)
                onNodeWithText(notice).assertIsDisplayed()
            }
            failUpload()
            onNodeWithContentDescription("Settings").performClick()
            onNodeWithText("Transfers").performScrollTo().performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(notice).fetchSemanticsNodes().isEmpty() }
            onNodeWithText("Could not connect to the SFTP server").assertIsDisplayed()
            // The search covers the list, so it no longer says what failed.
            onNodeWithContentDescription("Search settings").performClick()
            // Otherwise the upload can fail before the search is on screen.
            waitForIdle()
            failUpload()
            onNodeWithContentDescription("Back").performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(notice).fetchSemanticsNodes().isEmpty() }
        }
    }

    @Test
    fun waitingUploadsFollowLinkedSongsAndAreQueuedOnlyOnce() = withLibrary {
        val fixture = fixture()
        val controller = fixture.controller
        val files = fixture.files
        controller.awaitStartup()
        fun song(name: String) = controller.state.value.tracks.single { it.metadata.title == name }
        val (amber, birch, cedar) = listOf("Amber", "Birch", "Cedar").map(::song)
        val uploads = controller.uploadController
        val done = uploads.upload(listOf(amber, birch))
        controller.state.first { it.uploads.any { upload -> upload.running } }
        // The dialog of a song can be opened again while it is on its way.
        uploads.upload(listOf(birch), path("Birch"))
        assertEquals(listOf("Amber", "Birch"), controller.state.value.uploads.map { it.title })
        files.result(path("Amber")).completeExceptionally(SftpFailure(SftpFailure.Kind.CONNECTION))
        val failed = controller.state.first { state -> state.uploads.any { it.failure != null } && state.uploads.any { it.running } }.uploads.first { it.failure != null }
        files.forget(path("Amber"))
        repeat(2) { uploads.retry(listOf(failed)) }
        val queued = controller.state.value
        assertEquals(queued.uploads.distinctBy { it.id }, queued.uploads)
        assertEquals(2, queued.finishedUploads + queued.uploads.size)
        // Songs stay as they were when the change that links them is undone.
        assertFailsWith<IllegalStateException> { store.transaction { library.linkTracks(birch.id, amber.id); error("Undo") } }
        library.linkTracks(cedar.id, amber.id)
        withTimeout(10_000) { controller.state.first { state -> state.uploads.any { it.waiting && it.trackId == cedar.id } } }
        for (name in listOf("Birch", "Amber")) files.result(path(name)).complete(Unit)
        withTimeout(10_000) { done.join(); controller.state.first { it.uploads.isEmpty() } }
        assertEquals(listOf(path("Amber"), path("Birch"), path("Amber")), files.uploads.toList())
    }
}
