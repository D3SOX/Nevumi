package me.d3sox.nevumi.ui

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.getString

/** Opens the system picker of [contract] and waits for the chosen address, or null when nothing was chosen. Closing the screen ends the wait. */
@Composable
internal fun <I> rememberUriPicker(contract: ActivityResultContract<I, Uri?>): suspend (I) -> Uri? {
    var pending by remember { mutableStateOf<CompletableDeferred<Uri?>?>(null) }
    val launcher = rememberLauncherForActivityResult(contract) { pending?.complete(it) }
    DisposableEffect(Unit) { onDispose { pending?.cancel() } }
    return remember(launcher) { { input ->
        val busy = getString(Res.string.backup_error_picker_open)
        withContext(Dispatchers.Main) {
            check(pending == null) { busy }
            val answer = CompletableDeferred<Uri?>()
            pending = answer
            try { launcher.launch(input); answer.await() } finally { pending = null }
        }
    } }
}

/** The file name of the document at [uri], or an error with [unavailable]. */
internal fun ContentResolver.documentName(uri: Uri, unavailable: String): String =
    requireNotNull(query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)) { unavailable }.use {
        check(it.moveToFirst()) { unavailable }
        it.getString(0)
    }
