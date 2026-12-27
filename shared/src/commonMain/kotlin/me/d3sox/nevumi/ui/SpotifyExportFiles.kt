package me.d3sox.nevumi.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import okio.Source

/** Picks the data export Spotify sends its users, which is read as a stream because it holds years of plays. */
interface SpotifyExportFiles {
    /** What [read] makes of the chosen file's content, or null when nothing was chosen. */
    suspend fun <T : Any> open(read: suspend (Source) -> T): T?
}

internal val LocalSpotifyExportFiles = staticCompositionLocalOf<SpotifyExportFiles> { error("Spotify exports are unavailable") }
@Composable internal expect fun rememberSpotifyExportFiles(): SpotifyExportFiles
