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
import me.d3sox.nevumi.backup.BackupFile
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.backup_error_picker_open
import me.d3sox.nevumi.resources.backup_error_unreadable
import me.d3sox.nevumi.resources.backup_error_unwritable
import okio.BufferedSink
import okio.buffer
import okio.sink
import okio.source
import org.jetbrains.compose.resources.getString
import java.io.File

@Composable
internal actual fun rememberBackupFiles(): BackupFiles {
    val context = LocalContext.current.applicationContext
    val resolver = context.contentResolver
    var opening by remember { mutableStateOf<CompletableDeferred<Uri?>?>(null) }
    var saving by remember { mutableStateOf<CompletableDeferred<Uri?>?>(null) }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { opening?.complete(it) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { saving?.complete(it) }
    DisposableEffect(Unit) { onDispose { opening?.cancel(); saving?.cancel() } }
    return remember(context, open, save) {
        object : BackupFiles {
            override suspend fun open(): BackupFile? {
                val answer = CompletableDeferred<Uri?>()
                try {
                    val busy = getString(Res.string.backup_error_picker_open)
                    withContext(Dispatchers.Main) {
                        check(opening == null && saving == null) { busy }
                        opening = answer
                        open.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
                    }
                    val uri = answer.await() ?: return null
                    val unreadable = getString(Res.string.backup_error_unreadable)
                    return BackupFile { requireNotNull(resolver.openInputStream(uri)) { unreadable }.source() }
                } finally { withContext(NonCancellable + Dispatchers.Main) { if (opening === answer) opening = null } }
            }

            override suspend fun save(name: String, write: suspend (BufferedSink) -> Unit): Boolean {
                val answer = CompletableDeferred<Uri?>()
                // Written in full before the picker opens, so an export that fails cannot leave a broken file behind.
                val complete = File(context.cacheDir, "backup-export.json")
                try {
                    withContext(Dispatchers.IO) { complete.sink().buffer().use { write(it) } }
                    val busy = getString(Res.string.backup_error_picker_open)
                    withContext(Dispatchers.Main) {
                        check(opening == null && saving == null) { busy }
                        saving = answer
                        save.launch(name)
                    }
                    val uri = answer.await() ?: return false
                    val unwritable = getString(Res.string.backup_error_unwritable)
                    withContext(Dispatchers.IO) {
                        requireNotNull(resolver.openOutputStream(uri, "wt")) { unwritable }.use { output ->
                            complete.inputStream().use { it.copyTo(output) }
                        }
                    }
                    return true
                } finally {
                    withContext(NonCancellable + Dispatchers.Main) { if (saving === answer) saving = null }
                    withContext(NonCancellable + Dispatchers.IO) { complete.delete() }
                }
            }
        }
    }
}
