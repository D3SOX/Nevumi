package me.d3sox.nevumi.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.getString

@Composable
internal actual fun rememberArtworkPicker(): ArtworkPicker = remember { DesktopArtworkPicker() }

class DesktopArtworkPicker(address: String? = null) : ArtworkPicker {
    private val chooser = desktopFileChooser(address)
    override suspend fun pick(): ByteArray? {
        val file = chooser.choose(getString(Res.string.sources_choose_artwork), types = FileTypes(getString(Res.string.sources_images), "png", "jpg", "jpeg", "jpe", "jfif")) ?: return null
        return withContext(Dispatchers.IO) { file.inputStream().use(::readArtwork) }
    }
}
