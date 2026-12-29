package me.d3sox.nevumi.ui

import android.os.storage.StorageManager
import android.provider.DocumentsContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@Composable
internal actual fun rememberPlaylistFiles(): PlaylistFiles {
    val context = LocalContext.current
    val resolver = context.contentResolver
    val choose = rememberUriPicker(ActivityResultContracts.OpenDocument())
    val create = rememberUriPicker(ActivityResultContracts.CreateDocument("audio/x-mpegurl"))
    return remember(resolver, choose, create) {
        object : PlaylistFiles {
            override suspend fun open(): PlaylistDocument? = choose(arrayOf("audio/x-mpegurl", "audio/mpegurl", "application/x-mpegurl",
                "application/vnd.apple.mpegurl", "text/plain", "application/octet-stream"))?.let { uri -> withContext(Dispatchers.IO) {
                val unavailable = "The selected playlist is unavailable"
                val name = resolver.documentName(uri, unavailable)
                val base = runCatching {
                    check(uri.authority == "com.android.externalstorage.documents")
                    val id = DocumentsContract.getDocumentId(uri)
                    val volume = context.getSystemService(StorageManager::class.java).storageVolumes.first {
                        if (id.substringBefore(':') == "primary") it.isPrimary else it.uuid == id.substringBefore(':')
                    }
                    File(requireNotNull(volume.directory), id.substringAfter(':')).parent.orEmpty()
                }.getOrDefault("")
                PlaylistDocument(name.substringBeforeLast('.', name),
                    requireNotNull(resolver.openInputStream(uri)) { unavailable }.use(::readPlaylist), base)
            } }

            override suspend fun save(name: String, text: String): Boolean {
                val uri = create(name) ?: return false
                withContext(Dispatchers.IO) {
                    requireNotNull(resolver.openOutputStream(uri, "wt")) { "The playlist could not be saved" }
                        .bufferedWriter(Charsets.UTF_8).use { it.write(text) }
                }
                return true
            }
        }
    }
}
