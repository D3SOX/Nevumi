package me.d3sox.nevumi.ui

import me.d3sox.nevumi.testing.*
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.runBlocking
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.lyrics.LyricLine
import me.d3sox.nevumi.lyrics.LyricWord
import me.d3sox.nevumi.lyrics.Lyrics
import me.d3sox.nevumi.lyrics.LyricsLibrary
import me.d3sox.nevumi.lyrics.LyricsQuery
import me.d3sox.nevumi.lyrics.LyricsSource
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.settings.MusicPreferences
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class LyricsUiTest {
    private val lines = listOf(LyricLine(0, "First line"), LyricLine(2_000, "Second line", listOf(LyricWord(2_000, "Second "), LyricWord(3_000, "line"))),
        LyricLine(4_000, "Third line"))

    private fun withSyncedLyrics(lines: List<LyricLine> = this.lines, density: Density = Density(1f), test: ComposeUiTest.(controller: MusicController, resize: (DpSize) -> Unit) -> Unit) = withUiLibrary {
        val audio = testAssets.resolve("fixture.flac").toString()
        val track = runBlocking { library.importTrack(TrackMetadata("Lyrics fixture", durationMs = 10_000), TrackSource("lyrics", SourceKind.LOCAL, audio)) }
        val lyrics = object : LyricsLibrary {
            override suspend fun lyrics(track: Track, online: Set<LyricsSource>, query: LyricsQuery?) = Lyrics(LyricsSource.EMBEDDED, lines)
        }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), preferences = MusicPreferences(store), lyrics = lyrics).closing()
        runComposeUiTest {
            var window by mutableStateOf(DpSize(820.dp, 420.dp))
            setContent { CompositionLocalProvider(LocalDensity provides density) { Box(Modifier.size(window)) { MusicPlayerApp(controller) } } }
            waitForStartup(controller)
            runBlocking { controller.playTrack(track.id).join(); controller.pause().join(); controller.seek(2_500).join() }
            onNodeWithTag("mini-player").performTouchInput { click(Offset(width * .15f, centerY)) }
            waitUntil(timeoutMillis = 3_000) { onAllNodesWithContentDescription("Lyrics").fetchSemanticsNodes().isNotEmpty() }
            test(controller) { window = it; waitForIdle() }
        }
    }

    private fun ComposeUiTest.shows(line: String) =
        onAllNodes(hasText(line, substring = true) and hasTestTag("current-lyrics")).fetchSemanticsNodes().any { it.size.height > 0 }

    @Test fun theLyricsSheetHighlightsTheCurrentLineAndSeeksOnTap() = withSyncedLyrics { controller, _ ->
        onNodeWithContentDescription("Lyrics").performClick()
        waitUntil(timeoutMillis = 3_000) {
            onAllNodesWithTag("lyrics-line-1").fetchSemanticsNodes().any { it.config.getOrElse(SemanticsProperties.Selected) { false } }
        }
        onNodeWithText("Lyrics from the song’s tags").assertIsDisplayed()
        onNodeWithTag("lyrics-line-0").assertIsNotSelected()
        // The current line sets its words still to come apart until they are sung.
        fun upcoming() = onNodeWithTag("lyrics-line-1").fetchSemanticsNode().config[SemanticsProperties.Text].single().spanStyles
            .map { it.start until it.end }
        assertEquals(listOf(7 until 11), upcoming())
        runBlocking { controller.seek(3_200).join() }
        waitUntil(timeoutMillis = 3_000) { upcoming().isEmpty() }
        onNodeWithTag("lyrics-line-2").performClick()
        waitUntil(timeoutMillis = 3_000) { controller.state.value.playback.positionMs == 4_000L }
        // The cover stays in Now Playing behind the sheet.
        onNodeWithContentDescription("Album artwork: Lyrics fixture").assertExists()
        onNodeWithContentDescription("Close lyrics").performClick()
        waitUntil(timeoutMillis = 3_000) { onAllNodesWithTag("lyrics-panel").fetchSemanticsNodes().isEmpty() }
    }

    @Test fun theCurrentLineShowsUnderTheCoverWithTheNextOneWhereBothFitUntilTurnedOff() = withSyncedLyrics { controller, resize ->
        waitUntil(timeoutMillis = 3_000) { shows("Second line") }
        assertTrue(shows("Third line"))
        val cover = onNodeWithContentDescription("Album artwork: Lyrics fixture").fetchSemanticsNode().boundsInRoot
        assertTrue(onNodeWithTag("current-lyrics").fetchSemanticsNode().boundsInRoot.top >= cover.bottom)
        runBlocking { controller.seek(4_500).join() }
        waitUntil(timeoutMillis = 3_000) { shows("Third line") && !shows("Second line") }
        runBlocking { controller.seek(2_500).join() }
        waitUntil(timeoutMillis = 3_000) { shows("Second line") }
        // A narrow window has the controls below the cover too, which only leaves room for the current line.
        resize(DpSize(400.dp, 740.dp))
        assertTrue(shows("Second line") && !shows("Third line"))
        resize(DpSize(820.dp, 420.dp))
        onNodeWithTag("current-lyrics").performClick()
        onNodeWithTag("lyrics-panel").assertIsDisplayed()
        onNodeWithContentDescription("Close lyrics").performClick()
        runBlocking { controller.updatePreferences { it.copy(autoLoadLyrics = false) }.join() }
        waitUntil(timeoutMillis = 3_000) { onAllNodesWithTag("current-lyrics").fetchSemanticsNodes().isEmpty() }
    }

    @Test fun aLongLineUnderTheCoverIsNotCutOff() {
        val long = "A line that is too long for one row below the cover wraps or shrinks"
        val wide = DpSize(820.dp, 420.dp)
        // Fractional densities round the line height up, and the narrow window only has room for one line.
        for ((density, windows) in listOf(Density(1f) to listOf(wide, DpSize(400.dp, 740.dp)), Density(1.1f) to listOf(wide), Density(1f, 1.3f) to listOf(wide)))
            withSyncedLyrics(listOf(LyricLine(0, long), LyricLine(9_000, "Next line")), density) { _, resize ->
            for (window in windows) {
                resize(window)
                waitUntil(timeoutMillis = 3_000) { shows(long) }
                val layout = mutableListOf<TextLayoutResult>()
                onNode(hasText(long) and hasAnyAncestor(hasTestTag("current-lyrics")), useUnmergedTree = true)
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
                assertFalse(layout.single().hasVisualOverflow || layout.single().isLineEllipsized(layout.single().lineCount - 1), "$window at $density")
            }
        }
    }

    @Test fun aButtonReturnsToTheCurrentLineAfterScrolling() = withSyncedLyrics(List(40) { LyricLine(it * 1_000L, "Line $it") }) { _, _ ->
        onNodeWithContentDescription("Lyrics").performClick()
        onNodeWithTag("lyrics-line-2").assertIsDisplayed()
        onNodeWithText("Back to current line").assertDoesNotExist()
        // Following the song again on its own takes three seconds, which the stopped clock never reaches.
        mainClock.autoAdvance = false
        onNodeWithTag("lyrics-panel").performTouchInput { swipeUp(startY = centerY) }
        mainClock.advanceTimeBy(500)
        onNodeWithTag("lyrics-line-2").assertDoesNotExist()
        onNodeWithText("Back to current line").performClick()
        mainClock.advanceTimeBy(1_500)
        onNodeWithTag("lyrics-line-2").assertIsDisplayed()
        onNodeWithText("Back to current line").assertDoesNotExist()
    }

    @Test fun lyricsLoadWhileAPageCoversThePlayer() = withUiLibrary {
        val audio = testAssets.resolve("fixture.flac").toString()
        val track = runBlocking { library.importTrack(TrackMetadata("Lyrics fixture"), TrackSource("lyrics", SourceKind.LOCAL, audio)) }
        val asked = java.util.concurrent.atomic.AtomicInteger()
        val lyrics = object : LyricsLibrary {
            override suspend fun lyrics(track: Track, online: Set<LyricsSource>, query: LyricsQuery?): Lyrics? { asked.incrementAndGet(); return null }
        }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), preferences = MusicPreferences(store), lyrics = lyrics).closing()
        runComposeUiTest {
            setContent { Box(Modifier.size(400.dp, 740.dp)) { MusicPlayerApp(controller) } }
            waitForStartup(controller)
            onNodeWithContentDescription("Settings").performClick()
            waitForIdle()
            runBlocking { controller.playTrack(track.id).join(); controller.pause().join() }
            waitUntil(timeoutMillis = 3_000) { asked.get() == 1 }
        }
    }

    @Test fun onlineLyricsAreOffUntilTheListenerTurnsThemOn() = withUiLibrary {
        val lyrics = object : LyricsLibrary { override suspend fun lyrics(track: Track, online: Set<LyricsSource>, query: LyricsQuery?): Lyrics? = null }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), preferences = MusicPreferences(store), lyrics = lyrics).closing()
        runComposeUiTest {
            setContent { MaterialTheme { androidx.compose.foundation.layout.Column { LyricsSettings(controller.state.collectAsState().value.preferences, controller) } } }
            waitForStartup(controller)
            onNodeWithContentDescription("Load lyrics automatically").assertIsOn()
            assertFalse(controller.state.value.preferences.fetchLyricsOnline)
            onNodeWithContentDescription("Also search NetEase Cloud Music").assertIsNotEnabled()
            onNodeWithText("Sends the artist, title, album and length of songs without lyrics to LRCLIB.").assertExists()
            onNodeWithContentDescription("Find lyrics online").assertIsOff().performClick()
            waitUntil(timeoutMillis = 3_000) { controller.state.value.preferences.fetchLyricsOnline }
            onNodeWithContentDescription("Find lyrics online").assertIsOn()
            // NetEase stays off, and can only be turned on once online lyrics are on.
            onNodeWithText("Sends the song’s artist and title to NetEase Cloud Music, a Chinese streaming service, and uses its lyrics when they’re timed more precisely. Not an official API.").assertExists()
            onNodeWithContentDescription("Also search NetEase Cloud Music").assertIsOff().performClick()
            waitUntil(timeoutMillis = 3_000) { controller.state.value.preferences.fetchLyricsFromNetEase }
        }
    }

    @Test fun theListenerCanCorrectTheSongTheOnlineServicesAreAskedFor() = withUiLibrary {
        val audio = testAssets.resolve("fixture.flac").toString()
        val track = runBlocking { library.importTrack(TrackMetadata("track01", "Someone", "Album"), TrackSource("lyrics", SourceKind.LOCAL, audio)) }
        val next = runBlocking { library.importTrack(TrackMetadata("track02"), TrackSource("next", SourceKind.LOCAL, audio)) }
        val asked = java.util.Collections.synchronizedList(mutableListOf<LyricsQuery?>())
        val lyrics = object : LyricsLibrary {
            override suspend fun lyrics(track: Track, online: Set<LyricsSource>, query: LyricsQuery?): Lyrics? {
                asked += query
                return query?.let { Lyrics(LyricsSource.LRCLIB, plain = "Words of ${it.title}") }
            }
        }
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), preferences = MusicPreferences(store), lyrics = lyrics).closing()
        val search = "Edit lyrics search"
        runComposeUiTest {
            setContent { MaterialTheme { LyricsPanel(controller.state.collectAsState().value, controller) } }
            waitForStartup(controller)
            runBlocking { controller.playTrack(track.id).join(); controller.pause().join() }
            waitUntil(timeoutMillis = 3_000) { onAllNodesWithText("No lyrics for this song").fetchSemanticsNodes().isNotEmpty() }
            // Searching is only offered while the online services may be asked.
            onNodeWithText(search).assertDoesNotExist()
            runBlocking { controller.updatePreferences { it.copy(fetchLyricsOnline = true) }.join() }
            onNodeWithText(search).performClick()
            onNodeWithText("track01").performTextReplacement("Real title")
            onNodeWithText("Album").performTextClearance()
            onNodeWithText("Someone").performTextClearance()
            onNodeWithText("Search").assertIsNotEnabled()
            onNode(hasSetTextAction() and hasText("Artist")).performTextInput("Real artist")
            onNodeWithText("Search").performClick()
            waitUntil(timeoutMillis = 3_000) { onAllNodesWithText("Words of Real title").fetchSemanticsNodes().isNotEmpty() }
            assertEquals(LyricsQuery("Real title", "Real artist", ""), asked.last())
            // An online match can be searched again, starting from the last search.
            onNodeWithContentDescription(search).performClick()
            onNodeWithText("Real title").assertExists()
            onNodeWithText("Cancel").performClick()
            onNodeWithText("Real artist").assertDoesNotExist()
            // A search written for one song is never kept for the next one.
            onNodeWithContentDescription(search).performClick()
            onNode(isDialog()).assertExists()
            runBlocking { controller.playTrack(next.id).join(); controller.pause().join() }
            waitUntil(timeoutMillis = 3_000) { onAllNodesWithText("No lyrics for this song").fetchSemanticsNodes().isNotEmpty() }
            onNode(isDialog()).assertDoesNotExist()
        }
    }
}
