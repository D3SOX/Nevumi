package me.d3sox.nevumi

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import me.d3sox.nevumi.library.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import android.os.ParcelFileDescriptor
import me.d3sox.nevumi.artwork.ArtworkLibrary
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

class AndroidAudioLevelUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun thePlayingCoverBouncesWithTheBeatOfEverySongAndRestsWhenPaused() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MusicApplication
        val file = File(app.cacheDir, "real-beats.wav")
        val frames = 8_000 * 12
        val pcm = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        pcm.put("RIFF".toByteArray()).putInt(36 + frames * 2).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(8_000).putInt(16_000).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(frames * 2)
        repeat(frames) { sample ->
            val sinceKick = sample % 4_000 / 8_000.0
            val sound = .3 * sin(2 * PI * 440 * sample / 8_000) + .6 * sin(2 * PI * 60 * sinceKick) * exp(-sinceKick / .06)
            pcm.putShort((sound * 32_767).toInt().toShort())
        }
        file.writeBytes(pcm.array())
        val next = file.copyTo(File(app.cacheDir, "real-beats-next.wav"), overwrite = true)
        try {
            val tracks = runBlocking {
                listOf(file, next).map { song ->
                    app.controller.library.importTrack(TrackMetadata("Actual beats ${song.name}", artist = "Audio fixture", durationMs = 12_000),
                        TrackSource(song.name, SourceKind.LOCAL, song.toURI().toString()))
                }
            }
            runBlocking {
                ArtworkLibrary(File(app.filesDir, "artwork").path).save(tracks.first().id,
                    InstrumentationRegistry.getInstrumentation().context.assets.open("cover.png").use { it.readBytes() })
                app.controller.reload().join()
            }
            ActivityScenario.launch(MainActivity::class.java).use {
                runBlocking { app.controller.playTrack(tracks.first().id, tracks.map { it.id }).join() }
                compose.onNodeWithTag("mini-player").performClick()
                val level = app.controller.engine.audioLevel
                fun width() = compose.onNodeWithTag("player-artwork").fetchSemanticsNode().boundsInRoot.width
                val beats = ConcurrentHashMap<String, Int>()
                // A beat passes too quickly for the waits below to see each one on a slow emulator.
                val counting = CoroutineScope(Dispatchers.Default).launch {
                    var hit = false
                    level.collect {
                        if (!hit && it > .5f) app.controller.state.value.playback.trackId?.let { song -> beats.merge(song, 1, Int::plus) }
                        hit = it > .5f || hit && it > .2f
                    }
                }
                shell("dumpsys gfxinfo ${app.packageName} reset")
                var largest = 0f
                // The second song follows without a gap, so its beats are measured while the first one still plays.
                try {
                    compose.waitUntil(30_000) {
                        largest = maxOf(largest, width())
                        app.controller.state.value.playback.run { trackId == tracks.last().id && positionMs > 6_000 }
                    }
                } finally { counting.cancel() }
                File(app.filesDir, "native-test-output/pulse-framestats.txt").apply {
                    parentFile?.mkdirs(); writeText(shell("dumpsys gfxinfo ${app.packageName} framestats"))
                }
                // Both have a beat each half second, of which a slow emulator misses some.
                for (track in tracks) assertTrue("The cover must keep bouncing in every song: $beats", (beats[track.id] ?: 0) >= 3)
                runBlocking { app.controller.pause().join() }
                compose.waitUntil(5_000) { level.value == 0f && width() < largest - 8f }
            }
        } finally { runBlocking { app.controller.pause().join() }; file.delete(); next.delete() }
    }

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText() }
}
