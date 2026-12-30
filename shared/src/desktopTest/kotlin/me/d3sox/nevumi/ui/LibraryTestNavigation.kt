package me.d3sox.nevumi.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.coroutines.runBlocking
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.LocalFiles
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.testing.*
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.assertLibraryBackInHeader() {
    val back = onNodeWithContentDescription("Back").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
    val heading = onNodeWithTag("library-header").fetchSemanticsNode().boundsInRoot
    assertTrue(back.right <= heading.left && back.top <= heading.center.y && back.bottom >= heading.center.y,
        "Back should sit to the left of the library title in the same header row")
    onNodeWithContentDescription("Nevumi logo").assertDoesNotExist()
}

/** The title the library header shows. The merged tree only has the header's description, and the page below may repeat the title. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.assertLibraryTitle(title: String) =
    onNode(hasText(title) and hasAnyAncestor(hasTestTag("library-header")), useUnmergedTree = true).assertIsDisplayed()

/**
 * Startup shows the saved library, recovers files, loads the queue and reads the library again, which can take several seconds on a
 * busy CI runner. The app renders a copy of the controller state, so if the test shows the app, this also waits until its library is on
 * the screen.
 */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.waitForStartup(controller: MusicController) = waitUntil(timeoutMillis = 15_000) {
    fun shows(tag: String) = onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
    controller.state.value.run { started && !loading } && (!shows("app-window") || shows("library-pager"))
}

/** Runs [test] on the whole app once it shows a library with the fixture songs. [modifier] can make the window smaller. */
@OptIn(ExperimentalTestApi::class)
internal fun withMusicApp(modifier: Modifier = Modifier.fillMaxSize(), optionsButtons: Boolean = false,
    test: ComposeUiTest.(controller: MusicController) -> Unit) = withUiLibrary {
    runBlocking { LocalFiles(library).scan(fixtureMusic.toString()) }
    val preferences = MusicPreferences(store).apply { if (optionsButtons) withOptionsButtons() }
    val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), preferences = preferences).closing()
    runComposeUiTest {
        setContent { Box(modifier) { MusicPlayerApp(controller) } }
        waitForStartup(controller)
        test(controller)
    }
}

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.openLibraryPage(label: String) {
    val destination = (hasText(label) or hasContentDescription(label)) and hasClickAction()
    if (onAllNodes(destination).fetchSemanticsNodes().isEmpty()) {
        onNodeWithText("More").performClick()
        onNodeWithTag("library-more-pages").performScrollToNode(hasText(label))
        onNode(destination).performClick()
    } else onNode(destination).performClick()
}

/** Picks the filter chip tagged [tag], from the row's More menu when it does not fit in the row. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.pickFilter(tag: String) {
    if (onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty()) onNodeWithTag("search-filters-more").performClick()
    onNodeWithTag(tag).performClick()
}

/** Finds a row by what it says a tap does, such as "Open album: Name". */
internal fun hasClickLabel(label: String) = SemanticsMatcher("Click label = '$label'") { it.config.getOrNull(SemanticsActions.OnClick)?.label == label }

/** Finds the row or card of a song that is not in the library by its own text. */
internal fun songRow(title: String, artist: String) = hasText(title) and hasText(artist, substring = true) and hasClickAction()
