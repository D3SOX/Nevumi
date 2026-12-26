package me.d3sox.nevumi.ui

import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.coroutines.runBlocking
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.history.Listen
import me.d3sox.nevumi.history.ListeningHistory
import me.d3sox.nevumi.history.deviceCalendar
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.playlists.Playlists
import me.d3sox.nevumi.playlists.recapOf
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.storage.openMusicStore
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class RecapUiTest {
    /** Lets the pages move for [milliseconds]; they never come to rest by themselves. */
    private fun ComposeUiTest.play(milliseconds: Long) { mainClock.advanceTimeBy(milliseconds); waitForIdle() }

    @Test
    fun aRestoredReviewKeepsItsPageAndPauseAndCopiedImagesReachTheClipboard() = runBlocking {
        val scope = androidx.compose.runtime.saveable.SaverScope { true }
        val playback = RecapPlayback(last = 9).apply { open(8); time = 3.5f; paused = true }
        fun restored(last: Int) = with(RecapPlayback.saver(last)) { requireNotNull(restore(requireNotNull(with(scope) { save(playback) }))) }
        assertEquals(Triple(8, true, 3.5f), restored(9).let { Triple(it.index, it.paused, it.time) })
        // The recap can have fewer pages by then, such as after listens were removed.
        assertEquals(4, restored(4).index)
        val clipboard = java.awt.datatransfer.Clipboard("test")
        val png = java.io.ByteArrayOutputStream().also {
            javax.imageio.ImageIO.write(java.awt.image.BufferedImage(108, 192, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", it)
        }.toByteArray()
        DesktopRecapImageSharer(clipboard = { clipboard }).share(listOf(RecapImage("page.png", png)))
        val image = clipboard.getData(java.awt.datatransfer.DataFlavor.imageFlavor) as java.awt.Image
        assertEquals(108 to 192, image.getWidth(null) to image.getHeight(null))
    }

    @Test
    fun theReviewPlaysFromStatisticsSavesOnePlaylistAndSharesOnlyChosenPages() {
        val directory = Files.createTempDirectory("recap-ui")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val library = MusicLibrary(store)
        val history = ListeningHistory(store, library)
        val now = System.currentTimeMillis()
        val year = deviceCalendar().dateOf(now).year
        val zone = java.time.ZoneId.systemDefault()
        val today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()
        val songs = runBlocking {
            // Names the display typeface has no letters for, one too long for its line, and songs without tags or covers.
            val names = listOf(Triple("夜に駆ける", "ずっと真夜中", "夜"), Triple("Не спи", "Кино", "Группа крови"),
                Triple("The Extraordinarily Long Title of a Song That Nobody Could Remember (Live at the Harbour, 2019)", "Godspeed You! Black Emperor", "Donaudampfschifffahrtsgesellschaft"),
                Triple("Untagged", "", ""), Triple("ÅÉÎ", "Mira Vale", "Violet Hour"))
            names.mapIndexed { index, (title, artist, album) ->
                library.importTrack(TrackMetadata(title, artist, album, 180_000, if (index < 3) listOf("Genre $index", "Drum and Bass") else emptyList()),
                    TrackSource("song-$index", SourceKind.LOCAL, "/music/$index.flac"))
            }.also { tracks ->
                history.import(tracks.flatMapIndexed { index, track -> (0..10 - index * 2).map { play ->
                    // All on one day, even when the test runs just after midnight.
                    Listen("listen-$index-$play", track.id, "playback", maxOf(now - play * 60_000L - 1_000, today), track.metadata, 180_000, 180_000, 180_000, ended = true)
                } })
            }
        }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), listeningHistory = history,
            playlists = Playlists(store), preferences = MusicPreferences(store))
        try {
            runComposeUiTest {
                setContent { MusicPlayerApp(controller) }
                waitUntil(timeoutMillis = 5_000) { controller.state.value.started && controller.state.value.listens.isNotEmpty() }
                openLibraryPage("Statistics")
                waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("recap-card").fetchSemanticsNodes().isNotEmpty() }
                mainClock.autoAdvance = false
                onNodeWithTag("recap-card").performClick()
                fun shows(page: String) = onNodeWithTag("recap-page").assertContentDescriptionContains(page, substring = true)
                waitUntil(timeoutMillis = 10_000) { play(100); onAllNodes(hasStateDescription("Page 1 of 10")).fetchSemanticsNodes().isNotEmpty() }
                shows("Your year so far. Recorded on")
                captureUiSnapshot("recap-cover")
                // Pages turn by themselves, by keyboard and by tapping; the first moments of a page lead back to the one before.
                play(7_000)
                shows("You listened for 105 minutes")
                onNodeWithTag("recap").performKeyInput { pressKey(androidx.compose.ui.input.key.Key.DirectionLeft) }
                play(100)
                shows("Your year so far")
                val order = listOf("You listened for", "Your biggest month was", "The genres you played most: Drum and Bass", "Your song of the year: 夜に駆ける",
                    "Your top songs. 1, 夜に駆ける", "Your artist of the year: ずっと真夜中", "Your top artists. 1, ずっと真夜中", "Your top albums", "$year. 105 minutes")
                for (page in order) {
                    onNodeWithTag("recap-page").performTouchInput { click(centerRight - androidx.compose.ui.geometry.Offset(20f, 0f)) }
                    // Every frame is painted here, so pages play to their end only for the captures.
                    play(if (System.getenv("NEVUMI_UI_SNAPSHOTS") == null) 400 else 4_000)
                    shows(page)
                    captureUiSnapshot("recap-${order.indexOf(page) + 1}")
                }
                onNodeWithText("Save playlist").performClick()
                waitUntil(timeoutMillis = 10_000) { play(100); controller.state.value.playlists.isNotEmpty() }
                play(100)
                assertEquals(controller.state.value.playlists.recapOf(year), controller.state.value.playlists.single())
                assertEquals(songs.map { it.id }.toSet(), controller.state.value.playlists.single().trackIds.toSet())
                onNodeWithText("Open playlist").assertExists()
                onNodeWithText("Share").performClick()
                play(500)
                onNode(isToggleable() and hasContentDescription("$year. 105 minutes", substring = true)).assertIsOn()
                // The page it was opened from is chosen and in view, though it is the last one.
                onNodeWithText("Copy image").assertIsEnabled()
                onNodeWithText("1 page chosen. It stays on this device until you share it.").assertExists()
                onNode(isToggleable() and hasContentDescription("Your top albums", substring = true)).assertIsOff().performClick()
                play(100)
                // The clipboard holds one image, while any number can be saved.
                onNodeWithText("Copy image").assertIsNotEnabled()
                onNodeWithText("Only one page can be copied at a time.").assertExists()
                onNodeWithText("Save images").assertIsEnabled()
                captureUiSnapshot("recap-share")
                // Escape leaves the share screen first, and Tab never reaches the app underneath.
                onNodeWithTag("recap").performKeyInput { pressKey(androidx.compose.ui.input.key.Key.Escape) }
                play(500)
                onNodeWithTag("recap-share").assertDoesNotExist()
                repeat(12) { onNodeWithTag("recap").performKeyInput { pressKey(androidx.compose.ui.input.key.Key.Tab) }; play(20) }
                onNode(isFocused() and hasAnyAncestor(hasTestTag("app-window"))).assertDoesNotExist()
                onNodeWithText("Open playlist").performClick()
                play(1_000)
                onNodeWithTag("recap").assertDoesNotExist()
                onAllNodesWithText("Your $year in review").onFirst().assertExists()
            }
        } finally { runBlocking { controller.closeAndJoin() }; store.close(); directory.toFile().deleteRecursively() }
    }
}
