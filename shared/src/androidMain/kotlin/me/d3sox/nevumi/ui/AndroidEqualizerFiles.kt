package me.d3sox.nevumi.ui

import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal actual fun rememberEqualizerFiles(): EqualizerFiles {
    val resolver = LocalContext.current.contentResolver
    val pick = rememberUriPicker(ActivityResultContracts.OpenDocument())
    return remember(resolver, pick) { EqualizerFiles {
        pick(arrayOf("text/plain", "application/octet-stream"))?.let { uri -> withContext(Dispatchers.IO) {
            val unavailable = "The selected equalizer file is unavailable"
            val name = resolver.documentName(uri, unavailable).substringBeforeLast('.').removeSuffix(" ParametricEQ").removeSuffix(" FixedBandEQ")
            EqualizerDocument(name, requireNotNull(resolver.openInputStream(uri)) { unavailable }.use(::readEqualizer))
        } }
    } }
}
