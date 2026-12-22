package me.d3sox.nevumi.ui

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

internal actual fun encodePng(image: ImageBitmap): ByteArray =
    ByteArrayOutputStream().also { image.asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()

@Composable
internal actual fun rememberRecapImageSharer(): RecapImageSharer {
    val context = LocalContext.current
    return remember(context) { AndroidRecapImageSharer(context) }
}

private class AndroidRecapImageSharer(private val context: Context) : RecapImageSharer {
    override val copies = false

    override suspend fun share(images: List<RecapImage>) {
        val uris = withContext(Dispatchers.IO) {
            // Only this folder is open to other apps, and only for images the user shares. An app may read them long after the share
            // sheet closed, so images stay for a day and every share has a folder of its own.
            val shared = File(context.cacheDir, "recap")
            shared.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 86_400_000 }?.forEach { it.deleteRecursively() }
            val folder = File(shared, UUID.randomUUID().toString()).apply { mkdirs() }
            images.map { image ->
                val file = File(folder, image.name).apply { writeBytes(image.png) }
                FileProvider.getUriForFile(context, "${context.packageName}.recap-images", file)
            }
        }
        val send = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris.single())
            else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList<Uri>(uris))
        send.setType("image/png").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // The share sheet previews, and passes on, only images that are also in the clip data.
        send.clipData = ClipData.newRawUri(null, uris.first()).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Saves to the gallery's Nevumi album, which needs no permission. */
    override suspend fun save(images: List<RecapImage>): Boolean = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        for (image in images) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, image.name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Nevumi")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)) { "The gallery did not accept the image" }
            try {
                checkNotNull(resolver.openOutputStream(uri)) { "The gallery did not accept the image" }.use { it.write(image.png) }
                resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            } catch (error: Exception) { resolver.delete(uri, null, null); throw error }
        }
        true
    }
}
