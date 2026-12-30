package me.d3sox.nevumi.ui

import me.d3sox.nevumi.testing.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.LocalFiles
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.soundcloud.*
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class SoundCloudTagsUiTest {
    private fun ComposeUiTest.snapshot(name: String) = captureUiSnapshot(name, onNodeWithTag("app-window"))

    @Test fun aDownloadInTheChosenBrowserWaitsForItsTagsWhichAreCheckedLikeInTheWebInterface() = withUiLibrary {
        val audio = testAssets.resolve("fixture.mp3")
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        val tagged = java.util.concurrent.atomic.AtomicReference<String?>()
        val created = java.util.concurrent.atomic.AtomicReference<String?>()
        val artworkSent = kotlinx.coroutines.CompletableDeferred<Unit>()
        val http = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/capabilities" -> respond("""{"search":true,"libraryDestination":false,"browserModes":["headless","headed"],"browserViewUrl":null,
                    "signInWarning":"Install Firefox so sc-gate-dl can sign in to SoundCloud."}""", headers = json)
                "/api/version" -> respond("""{"version":"2.0.0","latestVersion":"2.1.0","outdated":true}""", headers = json)
                "/api/job" -> {
                    created.set(request.body.toByteArray().decodeToString())
                    respond("""{"jobId":"j1","started":true,"needsGateUrl":false}""", headers = json)
                }
                "/api/job/j1" -> respond(if (tagged.get() == null) """{"progress":{"stage":"waiting_metadata","message":"Check the tags","percent":100},
                    "defaultMetadata":{"title":"Other - Night Swim [FREE DL]","artist":"Other","album":"","genre":"House"},
                    "existingMetadata":{"title":"Night Swim","artist":"Other","album":"Swim EP"},"hasArtwork":true,"hasExistingArtwork":true,"fileSize":8598323}"""
                    else """{"progress":{"stage":"ready","message":"File ready","percent":100},"outputFilename":"Other - Night Swim.mp3"}""", headers = json)
                "/api/job/j1/metadata/preview" -> {
                    val sent = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                    val title = sent.getValue("title").jsonPrimitive.content
                    respond("""{"cleanedMetadata":{"title":"${title.removePrefix("Other - ").removeSuffix(" [FREE DL]")}","artist":"Other",
                        "album":"${sent["album"]?.jsonPrimitive?.content.orEmpty()}","genre":"House"},"filename":"Other - $title.mp3"}""", headers = json)
                }
                "/api/job/j1/artwork" -> {
                    artworkSent.await()
                    respond(coverPng(0xFF7043), headers = headersOf(HttpHeaders.ContentType, "image/png"))
                }
                "/api/job/j1/existing-artwork" -> respond(coverPng(0x1E88E5), headers = headersOf(HttpHeaders.ContentType, "image/png"))
                "/api/job/j1/metadata" -> {
                    tagged.set(request.body.toByteArray().decodeToString())
                    respond("""{"success":true}""", headers = json)
                }
                "/api/job/j1/file" -> respond(Files.readAllBytes(audio), headers = headersOf(HttpHeaders.ContentType, "audio/mpeg"))
                else -> respond("""{"error":"Unexpected request"}""", HttpStatusCode.NotFound, json)
            }
        }).closing()
        val downloads = SoundCloudDownloads(store, http, files = DirectoryMusicFiles(directory.resolve("SoundCloud").toString()),
            localSources = LocalFiles(library), pollMillis = 10)
        runBlocking { downloads.connect("http://sc-gate.test", ScGateFormat.MP3_320, SoundCloudDestination.DEVICE, reviewTags = true) }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), localSources = LocalFiles(library),
            preferences = MusicPreferences(store), soundCloud = downloads).closing()
        val track = SoundCloudTrack(2, "https://soundcloud.com/other/night-swim", "Night Swim", "Other", source = SoundCloudSource.GATE)
        val picked = coverPng(0x43A047)
        runSkikoComposeUiTest(size = Size(420f, 1400f)) {
            setContent { MusicPlayerApp(controller, artworkPicker = ArtworkPicker { picked }) }
            waitUntil(timeoutMillis = 15_000) { controller.state.value.libraryReady && controller.state.value.soundCloud != null }
            onNodeWithContentDescription("Settings").performClick()
            onNodeWithText("SoundCloud").performScrollTo().performClick()
            onNodeWithText("Gate browser").performScrollTo().performClick()
            onNodeWithText("Visible window").performClick()
            waitUntil(timeoutMillis = 3_000) { controller.state.value.soundCloud?.browser == ScGateBrowser.HEADED }
            // This server has no browser viewer.
            onNodeWithText("Set BROWSER_VIEW_URL on sc-gate-dl to watch its browser from Nevumi.").performScrollTo().assertIsDisplayed()
            // sc-gate-dl's own notices: it cannot sign in, and it is outdated.
            waitUntil(timeoutMillis = 3_000) { onAllNodesWithText("sc-gate-dl 2.0.0 is outdated, the latest version is 2.1.0. Update it and restart the server.")
                .fetchSemanticsNodes().isNotEmpty() }
            waitUntil(timeoutMillis = 3_000) { onAllNodesWithText("Install Firefox so sc-gate-dl can sign in to SoundCloud.").fetchSemanticsNodes().isNotEmpty() }
            snapshot("soundcloud-settings")
            controller.downloadFromSoundCloud(track, ScGateDestination.CLIENT)
            waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Open downloads").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithText("Open downloads").performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithContentDescription("Check tags: Night Swim").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithContentDescription("Check tags: Night Swim").performClick()
            // The file's own album differs from SoundCloud's, so it shows under its field.
            onNodeWithText("In the file: Swim EP").assertIsDisplayed()
            // The song's cover shows as loading until sc-gate-dl sends it.
            val loading = SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "Loading cover")
            assertTrue(onAllNodes(loading).fetchSemanticsNodes().isNotEmpty())
            mainClock.advanceTimeBy(500)
            snapshot("soundcloud-tags-loading")
            artworkSent.complete(Unit)
            waitUntil(timeoutMillis = 3_000) { onAllNodes(loading).fetchSemanticsNodes().isEmpty() }
            onNodeWithContentDescription("Song cover").assertExists()
            // The form starts without the promo text, which one click brings back.
            waitUntil(timeoutMillis = 3_000) { onAllNodesWithText("Undo cleanup").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithText("Other - Night Swim [FREE DL]").assertDoesNotExist()
            onNodeWithText("Undo cleanup").performScrollTo().performClick()
            onNodeWithText("Other - Night Swim [FREE DL]").assertExists()
            waitUntil(timeoutMillis = 3_000) { onAllNodesWithText("Clean up tags").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithText("Clean up tags").performScrollTo().performClick()
            onNodeWithText("Other - Night Swim [FREE DL]").assertDoesNotExist()
            onNodeWithText("Undo cleanup").assertExists()
            onNodeWithText("In the file: Swim EP").performClick()
            // The file's title matches the cleaned one, and stays to copy back after an edit.
            onNode(hasSetTextAction() and hasText("Night Swim")).performTextReplacement("Draft")
            onNodeWithText("In the file: Night Swim").performClick()
            onNode(hasSetTextAction() and hasText("Night Swim")).assertExists()
            onNodeWithText("Change cover").performScrollTo().performClick()
            onNodeWithText("Use the file’s cover").assertIsDisplayed()
            snapshot("soundcloud-tags-cover-menu")
            onNodeWithText("Choose an image").performClick()
            waitUntil(timeoutMillis = 3_000) { onAllNodesWithText("Chosen cover").fetchSemanticsNodes().isNotEmpty() }
            waitUntil(timeoutMillis = 3_000) { onAllNodesWithText("Other - Night Swim.mp3 · 8.2 MiB").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithText("Other - Night Swim.mp3 · 8.2 MiB").performScrollTo().assertIsDisplayed()
            snapshot("soundcloud-tags")
            onNodeWithText("Write tags").performClick()
            waitUntil(timeoutMillis = 10_000) { controller.state.value.soundCloudJobs.singleOrNull()?.state == SoundCloudJobState.COMPLETE }
        }
        val job = Json.parseToJsonElement(requireNotNull(created.get())).jsonObject
        assertEquals("headed", job.getValue("browserMode").jsonPrimitive.content)
        assertTrue(job.getValue("reviewTags").jsonPrimitive.boolean)
        val form = requireNotNull(tagged.get())
        // The cleaned title, the file's album and the picked cover go to sc-gate-dl.
        assertTrue("\r\n\r\nNight Swim\r\n" in form && "[FREE DL]" !in form, form)
        assertTrue("\r\n\r\nSwim EP\r\n" in form && "filename=\"cover.png\"" in form, form)
        assertTrue(Files.exists(directory.resolve("SoundCloud/Other - Night Swim.mp3")))
    }

    private val updateHint = "Update sc-gate-dl to clean up tags and preview the file name"
    private val raw = ScGateTags("Other - Night Swim [FREE DL]", "Other", genre = "Free Download")
    private fun cleaned(tags: ScGateTags) = tags.copy(title = tags.title.removePrefix("Other - ").removeSuffix(" [FREE DL]"),
        genre = tags.genre.removePrefix("Free Download"))
    private fun answer(choice: ScGateTagChoice) = ScGateTagPreview(cleaned(choice.tags), "${choice.tags.title}.mp3")

    /** The form for [raw], with [preview] in place of sc-gate-dl. [written] receives what "Write tags" sends. */
    private fun form(written: (ScGateTagChoice) -> Unit = {}, preview: suspend (ScGateTagChoice) -> ScGateTagPreview?,
        test: suspend SkikoComposeUiTest.() -> Unit) = runSkikoComposeUiTest(size = Size(420f, 900f)) {
        setContent {
            CompositionLocalProvider(LocalArtworkPicker provides ArtworkPicker { null }) {
                MaterialTheme { DownloadTagEditor(DownloadTagReview("j1", "", raw, preview = preview, loadCover = { null }, finish = { written(it) })) {} }
            }
        }
        test()
    }

    @Test fun aLateAnswerNeverReplacesAnEditAndOnlyTheLastTagsAreAsked() {
        val asked = mutableListOf<String>()
        val first = CompletableDeferred<Unit>()
        form(preview = { choice ->
            asked += choice.tags.title
            // Even an answer that ignores the cancellation must not count.
            if (asked.size == 1) withContext(NonCancellable) { first.await() }
            answer(choice)
        }) {
            // The form is usable before the first answer.
            onNodeWithText("Write tags").assertIsEnabled()
            val title = onNode(hasSetTextAction() and hasText(raw.title))
            title.performTextReplacement("Draft")
            first.complete(Unit)
            val field = onNode(hasSetTextAction() and hasText("Draft"))
            field.performTextReplacement("Draft [FREE DL]")
            mainClock.advanceTimeBy(1_000)
            onNode(hasSetTextAction() and hasText("Draft [FREE DL]")).assertExists()
            onNodeWithText("Undo cleanup").assertDoesNotExist()
            onNodeWithText("Draft [FREE DL].mp3").assertExists()
            assertEquals(listOf(raw.title, "Draft [FREE DL]"), asked)
            onNodeWithText("Clean up tags").performClick()
            onNode(hasSetTextAction() and hasText("Draft")).assertExists()
            // The name of the old tags is gone at once.
            onNodeWithText("Draft [FREE DL].mp3").assertDoesNotExist()
            mainClock.advanceTimeBy(1_000)
            onNodeWithText("Draft.mp3").assertExists()
        }
    }

    @Test fun aTagTheFirstCleanupLeftEmptyStaysInTheFileUntilTheListenerEmptiesIt() {
        val sent = mutableListOf<ScGateTagChoice>()
        form({ sent += it }, { answer(it) }) {
            onNode(hasSetTextAction() and hasText("Night Swim")).assertExists()
            onNodeWithText("Write tags").performClick()
            waitForIdle()
            onNodeWithText("Undo cleanup").performClick()
            onNode(hasSetTextAction() and hasText("Free Download")).performTextClearance()
            onNodeWithText("Write tags").performClick()
            waitForIdle()
            // SoundCloud has no album, but clearing one still removes the file's.
            onNode(hasSetTextAction() and hasText("Album")).performTextReplacement("Swim EP")
            onNode(hasSetTextAction() and hasText("Swim EP")).performTextClearance()
            onNodeWithText("Write tags").performClick()
            waitForIdle()
        }
        assertEquals(mapOf("title" to "Night Swim", "artist" to "Other"), sent[0].sent)
        assertEquals(mapOf("title" to raw.title, "artist" to "Other", "genre" to ""), sent[1].sent)
        assertEquals(mapOf("title" to raw.title, "artist" to "Other", "album" to "", "genre" to ""), sent[2].sent)
    }

    @Test fun withoutAnAnswerTheTagsStayAsTheyAre() = form(preview = { throw ScGateException("Job not found", 404) }) {
        val row = onNodeWithText("Name the file “Artist - Title”")
        val top = row.getUnclippedBoundsInRoot().top
        onNode(hasSetTextAction() and hasText(raw.title)).performTextReplacement("Draft [FREE DL]")
        mainClock.advanceTimeBy(1_000)
        onNodeWithText("Undo cleanup").assertDoesNotExist()
        onNodeWithText("Clean up tags").assertDoesNotExist()
        onAllNodes(hasText(".mp3", substring = true)).assertCountEquals(0)
        onNodeWithText(updateHint).assertDoesNotExist()
        assertEquals(top, row.getUnclippedBoundsInRoot().top)
        onNodeWithText("Write tags").assertIsEnabled()
    }

    @Test fun anOldServerAsksForAnUpdateAndTheTagsCanStillBeWritten() {
        val sent = mutableListOf<ScGateTagChoice>()
        form({ sent += it }, { null }) {
            onNodeWithText(updateHint).assertExists()
            onNodeWithText("Clean up tags").assertDoesNotExist()
            onNodeWithText("Write tags").performClick()
            waitForIdle()
        }
        assertEquals(raw, sent.single().tags)
    }

    @Test fun onlyATagThatWasEmptiedIsRemovedFromTheFile() = withUiLibrary {
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        val tagged = java.util.concurrent.atomic.AtomicReference<String?>()
        val http = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/capabilities" -> respond("""{"search":true,"libraryDestination":false}""", headers = json)
                "/api/job" -> respond("""{"jobId":"j1","started":true,"needsGateUrl":false}""", headers = json)
                // SoundCloud has no album for the song, but the file does.
                "/api/job/j1" -> respond("""{"progress":{"stage":"waiting_metadata","message":"Check the tags","percent":100},
                    "defaultMetadata":{"title":"Night Swim","artist":"Other","genre":"House"},
                    "existingMetadata":{"title":"Night Swim","artist":"Other","album":"Swim EP"}}""", headers = json)
                "/api/job/j1/metadata" -> {
                    tagged.set(request.body.toByteArray().decodeToString())
                    respond("""{"success":true}""", headers = json)
                }
                else -> respond("""{"error":"Not found"}""", HttpStatusCode.NotFound, json)
            }
        }).closing()
        val downloads = SoundCloudDownloads(store, http, files = DirectoryMusicFiles(directory.resolve("SoundCloud").toString()),
            localSources = LocalFiles(library), pollMillis = 10)
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), soundCloud = downloads).closing()
        val job = runBlocking {
            downloads.connect("http://sc-gate.test", ScGateFormat.MP3_320, SoundCloudDestination.DEVICE, reviewTags = true)
            downloads.download(SoundCloudTrack(2, "https://soundcloud.com/other/night-swim", "Night Swim", "Other"), ScGateDestination.CLIENT)
            withTimeout(10_000) { downloads.jobs.first { it?.singleOrNull()?.state == SoundCloudJobState.NEEDS_TAGS } }!!.single()
        }
        runSkikoComposeUiTest(size = Size(420f, 900f)) {
            setContent {
                CompositionLocalProvider(LocalArtworkPicker provides ArtworkPicker { null }) { MaterialTheme { SoundCloudTagEditor(job, controller) {} } }
            }
            onNode(hasSetTextAction() and hasText("House")).performTextClearance()
            onNodeWithText("Write tags").performClick()
            waitUntil(timeoutMillis = 5_000) { tagged.get() != null }
        }
        val sent = Json.parseToJsonElement(requireNotNull(tagged.get())).jsonObject
        assertEquals(setOf("title", "artist", "genre", "preserveMetadata", "nameAsArtistTitle"), sent.keys)
        assertEquals("", sent.getValue("genre").jsonPrimitive.content)
    }
}
