package me.d3sox.nevumi.ui

import me.d3sox.nevumi.testing.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.playback.*
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.settings.MusicPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class ArtworkMotionUiTest {
    @Test fun audioChangesMoveTheCoverSmoothlyAndSettleWithinOneTenthOfASecond() = withUiLibrary {
        val source = testAssets.resolve("waveform-long.flac").toString()
        val track = runBlocking { library.importTrack(TrackMetadata("Beats", durationMs = 600_000), TrackSource("beats", SourceKind.LOCAL, source)) }
        val decoder = MpvPlaybackEngine("null")
        val levels = MutableStateFlow(0f)
        val engine = object : PlaybackEngine by decoder {
            override val audioLevel = levels
            override fun setAudioLevelEnabled(enabled: Boolean) = Unit
        }
        val controller = MusicController(library, PlaybackQueue(store), engine, preferences = MusicPreferences(store)).closing()
        runComposeUiTest {
            setContent { MusicPlayerApp(controller) }
            waitForStartup(controller)
            runBlocking { controller.playTrack(track.id).join() }
            waitUntil(timeoutMillis = 3_000) { controller.state.value.playback.playing }
            onNodeWithTag("mini-player").performClick()
            mainClock.autoAdvance = false
            mainClock.advanceTimeBy(1_200)
            fun width() = onNodeWithTag("player-artwork", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.width
            val original = width()
            runOnIdle { levels.value = 1f }
            mainClock.advanceTimeByFrame()
            mainClock.advanceTimeByFrame()
            mainClock.advanceTimeBy(48)
            val middle = width()
            mainClock.advanceTimeBy(64)
            val settled = width()
            mainClock.advanceTimeBy(400)
            val final = width()
            assertTrue(middle > original && middle < final, "A beat should animate through intermediate sizes")
            assertTrue(final > original * 1.08f, "A strong beat must be easy to see: $original / $final")
            assertTrue(kotlin.math.abs(settled - final) < .1f * (final - original), "A cover must keep up with beats instead of trailing them: $settled / $final")
            runOnIdle { levels.value = 0f }
            mainClock.advanceTimeBy(160)
            assertTrue(kotlin.math.abs(width() - original) < .5f, "Silence returns to the normal cover size")
            runBlocking { controller.updatePreferences { it.copy(bounceCover = false) }.join() }
            mainClock.advanceTimeByFrame()
            runOnIdle { levels.value = 1f }
            mainClock.advanceTimeBy(400)
            assertEquals(original, width(), .5f, "The cover rests when its bounce is turned off")
        }
    }
}
