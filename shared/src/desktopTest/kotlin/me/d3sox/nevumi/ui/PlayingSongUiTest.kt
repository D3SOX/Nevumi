package me.d3sox.nevumi.ui

import androidx.compose.ui.test.*
import kotlinx.coroutines.runBlocking
import me.d3sox.nevumi.testing.*
import kotlin.test.Test
import kotlin.test.assertFalse

@OptIn(ExperimentalTestApi::class)
class PlayingSongUiTest {
    @Test fun onlyTheSongInThePlayerIsMarkedAndTheMarkFollowsToTheNextSong() = withMusicApp { controller ->
        val (first, second) = controller.state.value.tracks.map { it.id }
        fun marked(id: String) = onAllNodes(hasStateDescription("Now playing") and hasAnyAncestor(hasTestTag("track-row:$id"))).fetchSemanticsNodes().isNotEmpty()
        openLibraryPage("Songs")
        assertFalse(marked(first) || marked(second))
        runBlocking { controller.playTrack(first, listOf(first, second)).join(); controller.pause().join() }
        waitUntil(timeoutMillis = 5_000) { marked(first) && !marked(second) }
        runBlocking { controller.skip(1).join(); controller.pause().join() }
        waitUntil(timeoutMillis = 5_000) { marked(second) && !marked(first) }
    }
}
