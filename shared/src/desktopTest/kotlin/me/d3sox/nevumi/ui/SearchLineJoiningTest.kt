package me.d3sox.nevumi.ui

import androidx.compose.runtime.*
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class SearchLineJoiningTest {
    @Test fun aCursorAfterPastedLinesStaysAfterThem() {
        assertEquals(TextFieldValue("a b tail", TextRange(3)), TextFieldValue("a\n  b tail", TextRange(5)).joinLines())
        assertEquals(TextFieldValue("abc x ", TextRange(6)), TextFieldValue("abc x\n", TextRange(6)).joinLines())
    }

    @Test fun aCursorInsideAJoinedLineBreakMovesAfterItsSpace() {
        assertEquals(TextFieldValue("ab cd", TextRange(3)), TextFieldValue("ab   \ncd", TextRange(5)).joinLines())
        assertEquals(TextFieldValue("ab cd", TextRange(2)), TextFieldValue("ab   \ncd", TextRange(2)).joinLines())
    }

    @Test fun editsBeforeTheNextCompositionAllReachTheCaller() = runComposeUiTest {
        var query by mutableStateOf("a")
        lateinit var change: (TextFieldValue) -> Unit
        setContent { change = rememberJoinedLines(query) { query = it }.second }
        runOnIdle {
            change(TextFieldValue("ab", TextRange(2)))
            change(TextFieldValue("a", TextRange(1)))
        }
        runOnIdle { assertEquals("a", query) }
    }
}
