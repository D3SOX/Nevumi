package me.d3sox.nevumi.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.sources_spotify_file_type
import me.d3sox.nevumi.resources.sources_spotify_history
import okio.Source
import okio.source
import org.jetbrains.compose.resources.getString

@Composable
internal actual fun rememberSpotifyExportFiles(): SpotifyExportFiles = remember { DesktopSpotifyExportFiles() }

private class DesktopSpotifyExportFiles : SpotifyExportFiles {
    private val chooser = desktopFileChooser()

    override suspend fun <T : Any> open(read: suspend (Source) -> T): T? =
        chooser.choose(getString(Res.string.sources_spotify_history), types = FileTypes(getString(Res.string.sources_spotify_file_type), "zip", "json"))?.let { file ->
            withContext(Dispatchers.IO) { file.source().use { read(it) } }
        }
}
