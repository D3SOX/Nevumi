package me.d3sox.nevumi.app

import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.launch
import me.d3sox.nevumi.history.SpotifyExportException
import me.d3sox.nevumi.history.SpotifyHistory
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.sources_spotify_added
import me.d3sox.nevumi.resources.sources_spotify_invalid
import me.d3sox.nevumi.resources.sources_spotify_nothing_new
import me.d3sox.nevumi.ui.SpotifyExportFiles
import org.jetbrains.compose.resources.getString

/** Adds the plays of Spotify's data exports to the listening history, through the file picker. */
class SpotifyController internal constructor(private val context: ControllerContext, private val history: SpotifyHistory?) {
    val available: Boolean get() = history != null

    init {
        history?.let { context.scope.launch { it.observe().collect { plays -> context.update { it.copy(spotifyPlays = plays) } } } }
    }

    fun import(files: SpotifyExportFiles) = context.action(serialized = false) {
        val history = requireNotNull(history) { "Listening history is unavailable" }
        // One step, so two quick taps cannot both start.
        if (context.mutableState.getAndUpdate { it.copy(importingSpotify = true) }.importingSpotify) return@action
        try {
            val added = files.open { export ->
                context.update { it.copy(readingSpotify = true) }
                history.import(export)
            } ?: return@action
            context.confirm(if (added > 0) Res.string.sources_spotify_added else Res.string.sources_spotify_nothing_new)
        } catch (_: SpotifyExportException) { throw IllegalArgumentException(getString(Res.string.sources_spotify_invalid)) }
        finally { context.update { it.copy(importingSpotify = false, readingSpotify = false) } }
    }

    fun remove() = context.action(serialized = false) { history?.remove() }
}
