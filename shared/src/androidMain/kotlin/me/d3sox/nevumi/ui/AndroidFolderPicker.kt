package me.d3sox.nevumi.ui

import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*

@Composable
internal actual fun rememberFolderPicker(): FolderPicker {
    val pick = rememberUriPicker(ActivityResultContracts.OpenDocumentTree())
    return remember(pick) {
        FolderPicker {
            pick(Uri.parse("content://com.android.externalstorage.documents/document/primary%3AMusic"))?.let { uri ->
                require(uri.authority == "com.android.externalstorage.documents") { "Choose a folder on your device or SD card" }
                val document = DocumentsContract.getTreeDocumentId(uri)
                val volume = document.substringBefore(':')
                val path = document.substringAfter(':', "").trim('/')
                val root = if (volume == "primary") "/storage/emulated/0" else "/storage/$volume"
                if (path.isEmpty()) root else "$root/$path"
            }
        }
    }
}
