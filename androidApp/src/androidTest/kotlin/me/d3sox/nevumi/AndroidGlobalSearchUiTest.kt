package me.d3sox.nevumi

import android.view.WindowInsets
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import me.d3sox.nevumi.library.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class AndroidGlobalSearchUiTest {
    @get:Rule val compose = createEmptyComposeRule()
    @get:Rule val optionsButtons = ShowOptionsButtonsRule()

    @Test fun closingSearchWithKeyboardOpenKeepsNavigationBoundsStable() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MusicApplication
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitForLibrary(app.controller)
            compose.openLibraryPage("Home")
            val bounds = compose.onNodeWithTag("app-navigation").fetchSemanticsNode().boundsInRoot
            compose.onNodeWithContentDescription("Search").performClick()
            compose.waitUntil(KEYBOARD_TIMEOUT_MS) {
                var visible = false
                scenario.onActivity { visible = it.window.decorView.rootWindowInsets.isVisible(WindowInsets.Type.ime()) }
                visible
            }
            compose.waitForIdle()
            assertEquals("The keyboard must not resize the page transition viewport", bounds,
                compose.onNodeWithTag("app-navigation").fetchSemanticsNode().boundsInRoot)
            compose.onNodeWithContentDescription("Close search").performClick()
            compose.onNodeWithTag("home-page").assertIsDisplayed()
            compose.waitUntil(5_000) {
                assertEquals("Dismissing the keyboard must not move the page transition viewport", bounds,
                    compose.onNodeWithTag("app-navigation").fetchSemanticsNode().boundsInRoot)
                var visible = true
                scenario.onActivity { visible = it.window.decorView.rootWindowInsets.isVisible(WindowInsets.Type.ime()) }
                !visible
            }
            compose.onNodeWithTag("app-navigation").assertExists()
            assertEquals(bounds, compose.onNodeWithTag("app-navigation").fetchSemanticsNode().boundsInRoot)
        }
    }

    @Test fun backLeavesSearchWhenThePreviousTabWasRemoved() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MusicApplication
        val controller = app.controller
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitForLibrary(controller)
            val original = controller.state.value.preferences
            try {
                runBlocking { controller.updatePreferences { it.copy(libraryTabs = listOf(LibraryTab.HOME, LibraryTab.SEARCH, LibraryTab.SONGS)) }.join() }
                compose.openLibraryPage("Home")
                compose.onNodeWithContentDescription("Search").performClick()
                compose.onNodeWithTag("search-type:SONGS").performClick()
                runBlocking { controller.updatePreferences { it.copy(libraryTabs = listOf(LibraryTab.SEARCH, LibraryTab.SONGS)) }.join() }
                compose.onNodeWithContentDescription("Home").assertDoesNotExist()
                scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                compose.onNodeWithContentDescription("Songs").assertIsSelected()
            } finally { runBlocking { controller.updatePreferences { original }.join() } }
        }
    }

    @Test fun backClearsSearchSelectionAndRecreationKeepsTheSearchWithMultipleTabsAndWithSearchAlone() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MusicApplication
        val controller = app.controller
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitForLibrary(controller)
            val original = controller.state.value.preferences
            try {
                val song = runBlocking { controller.library.importTrack(TrackMetadata("Search selection fixture"),
                    TrackSource("search-selection", SourceKind.LOCAL, "/music/search-selection.flac")) }
                runBlocking { controller.reload().join() }
                for (tabs in listOf(listOf(LibraryTab.HOME, LibraryTab.SEARCH), listOf(LibraryTab.SEARCH))) {
                    runBlocking { controller.updatePreferences { it.copy(libraryTabs = tabs) }.join() }
                    compose.waitUntil(5_000) { controller.state.value.preferences.libraryTabs == tabs }
                    compose.onNodeWithContentDescription("Search").performClick()
                    compose.onNodeWithContentDescription("Search your library").performTextReplacement("Search selection fixture")
                    compose.onNodeWithTag("search-type:SONGS").performClick()
                    compose.onNodeWithTag("track-row:${song.id}").performTouchInput { longClick() }
                    compose.onNodeWithText("Select song").performClick()
                    compose.onNodeWithContentDescription("Clear selection").assertIsDisplayed()
                    scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                    compose.onNodeWithContentDescription("Clear selection").assertDoesNotExist()
                    compose.onNodeWithContentDescription("Search").assertIsSelected()
                    compose.onNodeWithContentDescription("Search your library").assertTextEquals("Search selection fixture")
                    scenario.recreate()
                    compose.waitUntil(5_000) {
                        compose.onAllNodes(hasContentDescription("Search your library") and hasText("Search selection fixture")).fetchSemanticsNodes().isNotEmpty()
                    }
                }
            } finally { runBlocking { controller.updatePreferences { original }.join() } }
        }
    }
}
