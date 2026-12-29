package me.d3sox.nevumi.ui

import me.d3sox.nevumi.testing.*
import androidx.compose.foundation.layout.size
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.artwork.ArtworkLibrary
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlinx.coroutines.launch
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import me.d3sox.nevumi.settings.MusicPreferences
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import me.d3sox.nevumi.playback.AudioEffects
import me.d3sox.nevumi.playback.PlaybackEngine
import me.d3sox.nevumi.queue.QueueAction
import me.d3sox.nevumi.youtube.YouTubeTrack
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.images.ArtworkFactory

@OptIn(ExperimentalTestApi::class)
class ArtworkUiTest {
    @Test
    fun returningToACoverKeepsTheDecodedImageVisibleWithoutReadingTheFileAgain() {
        val directory = Files.createTempDirectory("warm-artwork")
        val file = directory.resolve("cover.png").toFile().apply { writeBytes(coverPng(0xE05040)) }
        val visible = mutableStateOf(true)
        try {
            runComposeUiTest {
                setContent {
                    if (visible.value) Box(Modifier.size(64.dp)) {
                        MusicArtwork(file.path, "Cover")
                    }
                }
                waitUntil(timeoutMillis = 3_000) {
                    onNodeWithContentDescription("Cover").captureToImage().toPixelMap().let { it[it.width / 2, it.height / 2] } == Color(0xFFE05040)
                }
                runOnIdle { visible.value = false }
                waitForIdle()
                // Simulate storage being unavailable while a recycled row returns to the viewport.
                file.delete()
                runOnIdle { visible.value = true }
                waitForIdle()
                assertEquals(Color(0xFFE05040), onNodeWithContentDescription("Cover").captureToImage().toPixelMap().let {
                    it[it.width / 2, it.height / 2]
                })
            }
        } finally { directory.toFile().deleteRecursively() }
    }

    @Test
    fun replacingAndUndoingEmbeddedArtworkUpdatesTheVisibleCoverWithoutRestarting() = withUiLibrary {
        val artwork = ArtworkLibrary(directory.resolve("artwork").toString())
        val audio = directory.resolve("song.flac")
        Files.copy(northernLight, audio)
        val red = directory.resolve("red.png").toFile().apply { writeBytes(coverPng(0xE05040)) }
        AudioFileIO.read(audio.toFile()).also {
            it.tag.setField(ArtworkFactory.createArtworkFromFile(red)); it.commit()
        }
        val sources = LocalFiles(library, artwork)
        val track = runBlocking { sources.scan(audio.toString()).single() }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), artwork = artwork,
            fileEdits = LocalFileEdits(store, library, directory.resolve("edits").toString(), localSources = sources)).closing()
        runComposeUiTest {
            setContent { MusicPlayerApp(controller) }
            waitForStartup(controller)
            runBlocking { controller.playTrack(track.id, listOf(track.id)).join() }
            waitUntil(timeoutMillis = 3_000) { controller.state.value.playback.playing }
            runBlocking { controller.pause().join() }
            onNodeWithTag("mini-player").performClick()
            fun coverColor(): Color = onNodeWithContentDescription("Album artwork: Northern Light")
                .captureToImage().toPixelMap().let { it[it.width / 2, it.height / 2] }
            waitUntil(timeoutMillis = 3_000) { coverColor() == Color(0xFFE05040) }
            runBlocking { controller.replaceArtwork(track.id, coverPng(0x3050E0)).join() }
            waitUntil(timeoutMillis = 3_000) { coverColor() == Color(0xFF3050E0) }
            runBlocking { controller.undoFileEdit(controller.state.value.fileEdits.single().id).join() }
            waitUntil(timeoutMillis = 3_000) { coverColor() == Color(0xFFE05040) }
        }
    }

    @Test
    fun artworkColorsFollowTheSelectedTrack() = withUiLibrary {
        val artwork = ArtworkLibrary(directory.resolve("artwork").toString())
        val tracks = runBlocking {
            listOf("Red Cover" to 0x00E05040, "Blue Cover" to 0x003050E0).map { (title, color) ->
                val track = library.importTrack(TrackMetadata(title), TrackSource(title, SourceKind.LOCAL,
                    northernLight.toString()))
                artwork.save(track.id, coverPng(color))
                track
            }
        }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"),
            preferences = MusicPreferences(store), artwork = artwork).closing()
        runComposeUiTest {
            setContent { MusicPlayerApp(controller) }
            waitForStartup(controller)
            onNodeWithContentDescription("Settings").performClick()
            onNodeWithText("Appearance").performScrollTo().performClick()
            onNodeWithContentDescription("Theme").performClick()
            onNodeWithText("Light").performClick()
            onNodeWithContentDescription("Colors").performClick()
            onNodeWithText("Artwork colors").performClick()
            onNodeWithContentDescription("Back").performClick()
            onNodeWithContentDescription("Back").performClick()
            runBlocking { controller.playTrack(tracks[0].id, listOf(tracks[0].id), 0).join() }
            waitUntil(timeoutMillis = 3_000) { controller.state.value.playback.playing }
            runBlocking { controller.togglePlayback().join() }
            onNodeWithTag("mini-player").performClick()
            waitUntil(timeoutMillis = 3_000) {
                onAllNodesWithContentDescription("Album artwork: Red Cover").fetchSemanticsNodes().isNotEmpty()
            }
            fun queueColor(): Color = onNodeWithContentDescription("Queue").captureToImage().toPixelMap().let { it[it.width / 2, 5] }
            var red = Color.Unspecified
            waitUntil(timeoutMillis = 3_000) { val color = queueColor(); (color == red).also { red = color } }
            runBlocking { controller.playTrack(tracks[1].id, listOf(tracks[1].id), 0).join() }
            waitUntil(timeoutMillis = 3_000) { controller.state.value.playback.playing }
            runBlocking { controller.togglePlayback().join() }
            waitUntil(timeoutMillis = 3_000) { queueColor() != red }
            assertNotEquals(red, queueColor())
        }
    }

    /** Hands out each cover only once the test releases it. */
    private open class SlowCovers : EmptyYouTube() {
        val covers = ConcurrentHashMap<String, CompletableDeferred<ByteArray>>()
        val requests = AtomicInteger()
        fun cover(url: String) = covers.getOrPut(url) { CompletableDeferred() }
        override suspend fun artwork(url: String) = cover(url).also { requests.incrementAndGet() }.await()
        override suspend fun audio(videoId: String, fresh: Boolean) = throw UnsupportedOperationException()
    }

    @Test
    fun coversShowAsLoadingUntilStartupKnowsWhichCoversExist() = withUiLibrary {
        val artwork = ArtworkLibrary(directory.resolve("artwork").toString())
        runBlocking {
            val track = library.importTrack(TrackMetadata("Night Drive"), TrackSource("startup-cover", SourceKind.LOCAL, directory.resolve("song.flac").toString()))
            artwork.save(track.id, coverPng(0xE05040))
        }
        // Startup applies the audio effects after it shows the songs and before it looks up their covers, so it waits here.
        val startup = CompletableDeferred<Unit>()
        val real = MpvPlaybackEngine("null")
        val engine = object : PlaybackEngine by real {
            override suspend fun setAudioEffects(effects: AudioEffects) { startup.await(); real.setAudioEffects(effects) }
        }
        val controller = MusicController(library, PlaybackQueue(store), engine, preferences = MusicPreferences(store), artwork = artwork)
        val loading = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Loading cover")
        try {
            runComposeUiTest {
                setContent { MusicPlayerApp(controller) }
                waitUntil(timeoutMillis = 3_000) { onAllNodesWithContentDescription("Song artwork: Night Drive", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
                onNodeWithContentDescription("Song artwork: Night Drive", useUnmergedTree = true).assert(loading)
                startup.complete(Unit)
                waitUntil(timeoutMillis = 3_000) {
                    onNodeWithContentDescription("Song artwork: Night Drive", useUnmergedTree = true).captureToImage().toPixelMap()
                        .let { it[it.width / 2, it.height / 2] } == Color(0xFFE05040)
                }
            }
        } finally { startup.complete(Unit); runBlocking { controller.closeAndJoin() } }
    }

    @Test
    fun aCoverThatIsStillLoadingShowsALoadingIndicatorInsteadOfTheMissingCoverIcon() = withUiLibrary {
        val covers = SlowCovers()
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), youTube = covers).closing()
        val loading = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Loading cover")
        val indicator = SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)
        runComposeUiTest {
            setContent {
                Row {
                    for (url in listOf("https://covers.test/found", "https://covers.test/broken"))
                        YouTubeImage(url, controller, Modifier.size(48.dp))
                    YouTubeImage("https://covers.test/large", controller, Modifier.size(200.dp))
                }
            }
            waitUntil(timeoutMillis = 3_000) { onAllNodes(indicator, useUnmergedTree = true).fetchSemanticsNodes().size == 3 }
            onAllNodes(loading, useUnmergedTree = true).assertCountEquals(3)
            // A large cover keeps the indicator at its standard size instead of filling the slot.
            onAllNodes(indicator, useUnmergedTree = true).fetchSemanticsNodes().forEach { node ->
                assertTrue(with(density) { node.size.width.toDp() } <= 48.dp, "Indicator is ${node.size}")
            }
            covers.cover("https://covers.test/large").complete(ByteArray(0))

            covers.cover("https://covers.test/found").complete(coverPng(0xE05040))
            covers.cover("https://covers.test/broken").complete(ByteArray(0))
            waitUntil(timeoutMillis = 3_000) { onAllNodes(loading, useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
            onAllNodes(indicator, useUnmergedTree = true).assertCountEquals(0)
            onAllNodesWithTag("youtube-artwork").assertCountEquals(1)
        }
    }

    @Test
    fun aQueuedYouTubeSongShowsItsCoverAsLoadingUntilTheDownloadFinishes() = withUiLibrary {
        val preferences = MusicPreferences(store)
        runBlocking { preferences.update { it.copy(youTube = true) } }
        val covers = SlowCovers()
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), preferences = preferences,
            artwork = ArtworkLibrary(directory.resolve("artwork").toString()), youTube = covers).closing()
        val loading = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Loading cover")
        runComposeUiTest {
            setContent {
                val state by controller.state.collectAsState()
                // A song row, which updates only for the parts of the app state it shows.
                CompositionLocalProvider(LocalArtworkPicker provides ArtworkPicker { null }) {
                    state.tracks.firstOrNull()?.let { track -> TrackRow(track, controller) }
                }
            }
            waitUntil(timeoutMillis = 3_000) { controller.state.value.preferences.youTube }
            // No state ever has the song queued with neither its cover nor a download of it.
            val shownAsMissing = AtomicBoolean()
            val watcher = CoroutineScope(Dispatchers.Unconfined).launch {
                controller.state.collect { state ->
                    if (state.queue.entries.any { it.trackId !in state.artwork && it.trackId !in state.downloadingArtwork }) shownAsMissing.set(true)
                }
            }
            val song = YouTubeTrack("aaaaaaaaaaa", "Night Drive", "Artist",
                artworkUrl = "https://i.ytimg.com/vi/aaaaaaaaaaa/hqdefault.jpg", song = true)
            controller.enqueueYouTube(listOf(song), QueueAction.APPEND)
            // The song is queued while its cover is still on the way.
            waitUntil(timeoutMillis = 3_000) { covers.covers.isNotEmpty() && onAllNodes(loading, useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
            // Queuing it again leaves the cover to the download already running, which alone ends the loading state.
            runBlocking { withTimeout(3_000) { controller.enqueueYouTube(listOf(song), QueueAction.APPEND).join() } }
            assertEquals(2, controller.state.value.queue.entries.size)
            assertEquals(1, covers.requests.get())

            // Frame by frame, the slot goes from loading straight to the cover, never showing the missing-cover icon in between.
            mainClock.autoAdvance = false
            covers.covers.values.forEach { it.complete(coverPng(0xE05040)) }
            val deadline = System.currentTimeMillis() + 3_000
            while (true) {
                mainClock.advanceTimeByFrame()
                val shown = onNodeWithContentDescription("Song artwork: Night Drive", useUnmergedTree = true).captureToImage().toPixelMap().let { it[it.width / 2, it.height / 2] } == Color(0xFFE05040)
                if (shown) break
                onNodeWithContentDescription("Song artwork: Night Drive", useUnmergedTree = true).assert(loading)
                check(System.currentTimeMillis() < deadline) { "The cover did not appear" }
                Thread.sleep(5)
            }
            onAllNodes(loading, useUnmergedTree = true).assertCountEquals(0)
            assertEquals(emptySet(), controller.state.value.downloadingArtwork)
            watcher.cancel()
            assertEquals(false, shownAsMissing.get())
        }
    }

    @Test
    fun aCoverRetriedByAnotherActionStaysLoadingWhenTheFirstActionFinishes() = withUiLibrary {
        val preferences = MusicPreferences(store)
        runBlocking { preferences.update { it.copy(youTube = true) } }
        // Each request waits on its own answer, so a retry of a failed cover can stay pending.
        val requests = LinkedBlockingQueue<Pair<String, CompletableDeferred<ByteArray>>>()
        val covers = object : SlowCovers() {
            override suspend fun artwork(url: String) = CompletableDeferred<ByteArray>().also { requests.put(url to it) }.await()
        }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), preferences = preferences,
            artwork = ArtworkLibrary(directory.resolve("artwork").toString()), youTube = covers).closing()
        fun song(id: String) = YouTubeTrack(id.repeat(11), id, "Artist", artworkUrl = "https://i.ytimg.com/vi/${id.repeat(11)}/hq.jpg", song = true)
        fun next(id: String) = requests.poll(3, TimeUnit.SECONDS).also { assertEquals(true, it?.first?.contains(id.repeat(11))) }!!.second
        runBlocking {
            withTimeout(3_000) { while (!controller.state.value.preferences.youTube) delay(10) }
            val first = controller.enqueueYouTube(listOf(song("a"), song("b")), QueueAction.APPEND)
            next("a").completeExceptionally(IllegalStateException("Offline"))
            val pendingB = next("b")
            // Another action retries the failed cover while the first action still waits for the other one.
            controller.enqueueYouTube(listOf(song("a")), QueueAction.APPEND)
            val retry = next("a")
            pendingB.complete(ByteArray(0))
            first.join()
            val a = controller.state.value.tracks.single { it.metadata.title == "a" }.id
            assertEquals(setOf(a), controller.state.value.downloadingArtwork)
            retry.complete(ByteArray(0))
        }
    }

    @Test
    fun aSongRowShowsTheMissingCoverIconOnceItsCoverDownloadFails() = withUiLibrary {
        val preferences = MusicPreferences(store)
        runBlocking { preferences.update { it.copy(youTube = true) } }
        val covers = SlowCovers()
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), preferences = preferences,
            artwork = ArtworkLibrary(directory.resolve("artwork").toString()), youTube = covers).closing()
        val loading = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Loading cover")
        runComposeUiTest {
            setContent {
                val state by controller.state.collectAsState()
                CompositionLocalProvider(LocalArtworkPicker provides ArtworkPicker { null }) {
                    state.tracks.firstOrNull()?.let { track -> TrackRow(track, controller) }
                }
            }
            waitUntil(timeoutMillis = 3_000) { controller.state.value.preferences.youTube }
            controller.enqueueYouTube(listOf(YouTubeTrack("aaaaaaaaaaa", "Night Drive", "Artist",
                artworkUrl = "https://i.ytimg.com/vi/aaaaaaaaaaa/hqdefault.jpg", song = true)), QueueAction.APPEND)
            waitUntil(timeoutMillis = 3_000) { onAllNodes(loading, useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
            // Only the download state changes, which the row must still follow.
            covers.covers.values.forEach { it.complete(ByteArray(0)) }
            waitUntil(timeoutMillis = 3_000) { onAllNodes(loading, useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
        }
    }
}
