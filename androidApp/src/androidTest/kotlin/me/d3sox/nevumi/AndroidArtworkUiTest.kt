package me.d3sox.nevumi

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.d3sox.nevumi.settings.ColorMode
import me.d3sox.nevumi.settings.ThemeMode
import me.d3sox.nevumi.settings.MusicPreferences
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AndroidArtworkUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun aLocalEmbeddedCoverReachesThePublicAndroidMediaControls() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as MusicApplication
        instrumentation.grantAudioPermission()
        val uri = instrumentation.addDeviceSong("fixture-cover.flac", "Music/MusicPlayer-Cover-${UUID.randomUUID()}")
        var reader: androidx.media3.session.MediaController? = null
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                app.controller.importSource(uri.toString()).join()
                val track = app.controller.state.value.songAt(uri.toString())!!
                val controls = instrumentation.connectMediaController()
                reader = controls
                app.controller.playTrack(track.id, listOf(track.id, track.id, track.id), 1).join()
                app.controller.pause().join()
                var cover: ByteArray? = null
                kotlinx.coroutines.withTimeout(5_000) {
                    while (cover == null) {
                        instrumentation.runOnMainSync { cover = controls.currentMediaItem?.mediaMetadata?.artworkData }
                        kotlinx.coroutines.delay(25)
                    }
                }
                val notifications = app.getSystemService(android.app.NotificationManager::class.java)
                val notification = kotlinx.coroutines.withTimeout(5_000) {
                    var paused: android.app.Notification? = null
                    while (paused == null) {
                        kotlinx.coroutines.delay(25)
                        paused = notifications.activeNotifications.map { it.notification }.firstOrNull { notification ->
                            notification.extras.containsKey(android.app.Notification.EXTRA_MEDIA_SESSION) &&
                                notification.actions?.map { it.title.toString() } == listOf("Previous", "Play", "Next")
                        }
                    }
                    paused
                }
                assertEquals(R.drawable.ic_launcher_monochrome, notification.smallIcon.resId)
                val bytes = requireNotNull(cover)
                org.junit.Assert.assertTrue(bytes.size < 256 * 1024)
                val bitmap = requireNotNull(android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
                val pixel = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
                org.junit.Assert.assertTrue(kotlin.math.abs(android.graphics.Color.red(pixel) - 224) < 10)
                org.junit.Assert.assertTrue(kotlin.math.abs(android.graphics.Color.green(pixel) - 80) < 10)
                instrumentation.runOnMainSync { org.junit.Assert.assertNull(controls.currentMediaItem?.mediaMetadata?.artworkUri) }
            }
        } finally {
            app.controller.pause().join()
            instrumentation.runOnMainSync { reader?.release() }
            app.contentResolver.delete(uri, null, null)
        }
    }

    @Test
    fun aDeviceFlacCoverIsImportedAndDisplayedByTheNativePlayer() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.awaitMediaStoreIdle()
        val app = instrumentation.targetContext.applicationContext as MusicApplication
        val original = runBlocking { MusicPreferences(app.store).load() }
        instrumentation.grantAudioPermission()
        val resolver = app.contentResolver
        val uri = instrumentation.addDeviceSong("fixture-cover.flac", "Music/MusicPlayer-Cover-${UUID.randomUUID()}")
        try {
            runBlocking {
                app.controller.importSource("device").join()
                app.controller.updatePreferences { it.copy(themeMode = ThemeMode.LIGHT, colors = ColorMode.ARTWORK) }.join()
            }
            ActivityScenario.launch(MainActivity::class.java).use {
                runBlocking {
                    val track = requireNotNull(app.controller.state.value.songAt(uri.toString()))
                    app.controller.playTrack(track.id, listOf(track.id), 0).join()
                    // A three-second fixture can finish while Compose is settling on a busy emulator.
                    withTimeout(5_000) { app.controller.state.first { it.playback.playing } }
                    app.controller.pause().join()
                }
                compose.onNodeWithTag("mini-player").performClick()
                compose.waitUntil(5_000) {
                    compose.onAllNodesWithContentDescription("Album artwork: Northern Light").fetchSemanticsNodes().isNotEmpty()
                }
                val pixels = compose.onNodeWithContentDescription("Album artwork: Northern Light").captureToImage().toPixelMap()
                assertEquals(Color(0xFFE05040), pixels[pixels.width / 2, pixels.height / 2])
            }
        } finally {
            resolver.delete(uri, null, null)
            runBlocking { app.controller.updatePreferences { original }.join() }
        }
    }
}
