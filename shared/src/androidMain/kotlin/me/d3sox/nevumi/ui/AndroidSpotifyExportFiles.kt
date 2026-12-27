package me.d3sox.nevumi.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.sources_spotify_unreadable
import okio.Source
import okio.source
import org.jetbrains.compose.resources.getString

@Composable
internal actual fun rememberSpotifyExportFiles(): SpotifyExportFiles {
    val resolver = LocalContext.current.contentResolver
    var opening by remember { mutableStateOf<CompletableDeferred<Uri?>?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { opening?.complete(it) }
    DisposableEffect(Unit) { onDispose { opening?.cancel() } }
    return remember(resolver, picker) {
        object : SpotifyExportFiles {
            override suspend fun <T : Any> open(read: suspend (Source) -> T): T? {
                val answer = CompletableDeferred<Uri?>()
                try {
                    withContext(Dispatchers.Main) {
                        check(opening == null) { "A file picker is already open" }
                        opening = answer
                        // File managers and cloud storage do not agree on the type of a ZIP file.
                        picker.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/json", "text/plain", "application/octet-stream"))
                    }
                    val uri = answer.await() ?: return null
                    val unreadable = getString(Res.string.sources_spotify_unreadable)
                    return withContext(Dispatchers.IO) { requireNotNull(resolver.openInputStream(uri)) { unreadable }.source().use { read(it) } }
                } finally { withContext(NonCancellable + Dispatchers.Main) { if (opening === answer) opening = null } }
            }
        }
    }
}
