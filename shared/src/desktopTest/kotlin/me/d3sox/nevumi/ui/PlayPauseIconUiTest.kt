package me.d3sox.nevumi.ui

import androidx.compose.foundation.layout.size
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class PlayPauseIconUiTest {
    @Test fun glyphStaysCenteredWhileTheBufferingIndicatorFadesOut() = runComposeUiTest {
        var buffering by mutableStateOf(true)
        setContent {
            MaterialTheme(darkColorScheme()) {
                FilledIconButton({}, Modifier.size(72.dp).testTag("play")) { PlayPauseIcon(true, buffering, 36.dp) }
            }
        }
        waitForIdle()
        val glyph = hasContentDescription("Pause") and SemanticsMatcher.keyNotDefined(SemanticsProperties.ProgressBarRangeInfo)
        mainClock.autoAdvance = false
        buffering = false
        mainClock.advanceTimeBy(100)
        captureUiSnapshot("play-button-mid-fade", onNodeWithTag("play"))
        val button = onNodeWithTag("play").fetchSemanticsNode().boundsInRoot
        val fading = onNode(glyph, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        // The indicator's 45.47 dp footprint rounds, so the glyph may sit up to a pixel off the exact center.
        assertTrue(abs(fading.center.x - button.center.x) < 1.5f && abs(fading.center.y - button.center.y) < 1.5f,
            "The glyph must stay centered while the indicator fades out, but sat at $fading in $button")
        mainClock.autoAdvance = true
        waitForIdle()
        captureUiSnapshot("play-button-settled", onNodeWithTag("play"))
        val settled = onNode(glyph, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue(abs(settled.top - fading.top) < .5f && abs(settled.left - fading.left) < .5f,
            "The glyph must not move when the fade ends, but went from $fading to $settled")
    }
}
