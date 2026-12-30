package me.d3sox.nevumi.ui

import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.d3sox.nevumi.resources.*
import okio.Source
import okio.source
import org.jetbrains.compose.resources.getString

@Composable
internal actual fun rememberSpotifyExportFiles(): SpotifyExportFiles {
    val resolver = LocalContext.current.contentResolver
    val pick = rememberUriPicker(ActivityResultContracts.OpenDocument())
    return remember(resolver, pick) {
        object : SpotifyExportFiles {
            override suspend fun <T : Any> open(read: suspend (Source) -> T): T? {
                // File managers and cloud storage do not agree on the type of a ZIP file.
                val uri = pick(arrayOf("application/zip", "application/x-zip-compressed", "application/json", "text/plain", "application/octet-stream"))
                    ?: return null
                val unreadable = getString(Res.string.sources_spotify_unreadable)
                return withContext(Dispatchers.IO) { requireNotNull(resolver.openInputStream(uri)) { unreadable }.source().use { read(it) } }
            }
        }
    }
}
