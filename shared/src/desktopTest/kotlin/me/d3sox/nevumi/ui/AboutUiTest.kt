package me.d3sox.nevumi.ui

import me.d3sox.nevumi.testing.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class AboutUiTest {
    @Test fun aboutShowsTheVersionAndOpensTheSourceAndTheOfflineLicense() = withUiLibrary {
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null")).closing()
        var opened: String? = null
        runComposeUiTest {
            setContent {
                CompositionLocalProvider(LocalUriHandler provides object : UriHandler {
                    override fun openUri(uri: String) { opened = uri }
                }) { MusicPlayerApp(controller) }
            }
            waitForStartup(controller)
            onNodeWithContentDescription("Settings").performClick()
            onNodeWithText("About Nevumi").performScrollTo().performClick()
            onNodeWithContentDescription("Nevumi logo").assertIsDisplayed()
            onNodeWithText("AGPL-3.0-or-later").assertIsDisplayed()
            val version = java.util.Properties().apply {
                Files.newInputStream(java.nio.file.Path.of(System.getProperty("nevumi.testRoot"), "gradle.properties"))
                    .use { load(it) }
            }.getProperty("appVersion")
            onNodeWithText("Version $version").assertIsDisplayed()
            captureUiSnapshot("about-nevumi")
            onNodeWithText("Source code").performClick()
            assertEquals("https://github.com/D3SOX/Nevumi", opened)
            onNodeWithText("View license").performClick()
            waitUntil(timeoutMillis = 3_000) {
                onAllNodesWithText("GNU AFFERO GENERAL PUBLIC LICENSE", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithContentDescription("Back").performClick()
            onNodeWithContentDescription("Nevumi logo").assertIsDisplayed()
        }
    }
}
