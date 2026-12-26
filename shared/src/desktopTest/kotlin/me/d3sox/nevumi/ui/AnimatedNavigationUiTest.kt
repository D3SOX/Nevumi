package me.d3sox.nevumi.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.TextField
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class AnimatedNavigationUiTest {
    /** Composing the parent again on the way back freezes the start of the transition, which was most visible when leaving Settings. */
    @Test
    fun aCoveredParentStaysComposedWithoutBeingShownTouchedOrFocused() = runComposeUiTest {
        var open by mutableStateOf(false)
        var composed = 0
        var touched = 0
        setContent {
            AnimatedNavigation(open, false, canGoBack = open, onBack = { open = false }, depth = { if (it) 1 else 0 }) { page ->
                if (page) Box(Modifier.fillMaxSize().testTag("page"))
                else Box(Modifier.fillMaxSize().clickable { touched++ }) {
                    remember { composed++ }
                    TextField("", {}, Modifier.testTag("field"))
                }
            }
        }
        onNodeWithTag("field").performClick().assertIsFocused()
        open = true
        onNodeWithTag("page").assertIsDisplayed().performClick()
        onNodeWithTag("field").assertDoesNotExist()
        assertEquals(0, touched)
        open = false
        onNodeWithTag("page").assertDoesNotExist()
        onNodeWithTag("field").assertIsDisplayed().assertIsNotFocused()
        assertEquals(1, composed)
    }
}
