package me.d3sox.nevumi.ui

import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal actual fun rememberArtworkPicker(): ArtworkPicker {
    val resolver = LocalContext.current.contentResolver
    val pick = rememberUriPicker(ActivityResultContracts.OpenDocument())
    return remember(resolver, pick) {
        ArtworkPicker {
            pick(arrayOf("image/png", "image/jpeg"))?.let { uri -> withContext(Dispatchers.IO) {
                requireNotNull(resolver.openInputStream(uri)) { "The selected image is unavailable" }.use(::readArtwork)
            } }
        }
    }
}
