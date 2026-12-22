package me.d3sox.nevumi.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.recap_share_save
import org.jetbrains.compose.resources.getString
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import java.awt.Toolkit
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.io.File
import javax.imageio.ImageIO

internal actual fun encodePng(image: ImageBitmap): ByteArray =
    requireNotNull(Image.makeFromBitmap(image.asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)) { "The image could not be encoded" }.bytes

@Composable
internal actual fun rememberRecapImageSharer(): RecapImageSharer = remember { DesktopRecapImageSharer() }

/** Linux has no common share sheet, so an image goes to the clipboard, or to files through the desktop's portal. */
internal class DesktopRecapImageSharer(address: String? = null,
    private val clipboard: () -> Clipboard = { Toolkit.getDefaultToolkit().systemClipboard }) : RecapImageSharer {
    private val portal = PortalFileChooser(address)
    override val copies = true

    override suspend fun share(images: List<RecapImage>) = withContext(Dispatchers.IO) {
        val image = ImageIO.read(images.single().png.inputStream())
        clipboard().setContents(object : Transferable {
            override fun getTransferDataFlavors() = arrayOf(DataFlavor.imageFlavor)
            override fun isDataFlavorSupported(flavor: DataFlavor) = flavor == DataFlavor.imageFlavor
            override fun getTransferData(flavor: DataFlavor): Any = if (isDataFlavorSupported(flavor)) image else throw UnsupportedFlavorException(flavor)
        }, null)
    }

    override suspend fun save(images: List<RecapImage>): Boolean {
        val title = getString(Res.string.recap_share_save)
        images.singleOrNull()?.let { return portal.save(title, portalFilter("PNG", "*.png", "image/png"), it.name, it.png) }
        val folder = portal.choose(title, directory = true) ?: return false
        withContext(Dispatchers.IO) { for (image in images) unused(folder, image.name).writeBytes(image.png) }
        return true
    }

    /** A folder chooser does not ask before replacing files, so an image saved earlier keeps its name and this one gets a number. */
    private fun unused(folder: File, name: String): File = generateSequence(1) { it + 1 }
        .map { File(folder, if (it == 1) name else "${name.removeSuffix(".png")} ($it).png") }.first { !it.exists() }
}
