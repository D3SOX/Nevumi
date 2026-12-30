package me.d3sox.nevumi.ui

import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.getString

@Composable
internal actual fun rememberArtworkPicker(): ArtworkPicker {
    val resolver = LocalContext.current.contentResolver
    val pick = rememberUriPicker(ActivityResultContracts.OpenDocument())
    // Held until the image is read, so a slow image cannot replace one that was chosen after it.
    val choosing = remember { Mutex() }
    return remember(resolver, pick) {
        ArtworkPicker {
            check(choosing.tryLock()) { getString(Res.string.backup_error_picker_open) }
            try {
                pick(arrayOf("image/png", "image/jpeg"))?.let { uri -> withContext(Dispatchers.IO) {
                    requireNotNull(resolver.openInputStream(uri)) { "The selected image is unavailable" }.use(::readArtwork)
                } }
            } finally { choosing.unlock() }
        }
    }
}
