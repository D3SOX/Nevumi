package me.d3sox.nevumi.ui

import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.d3sox.nevumi.backup.BackupFile
import me.d3sox.nevumi.resources.*
import okio.BufferedSink
import okio.Source
import okio.buffer
import okio.sink
import okio.source
import org.jetbrains.compose.resources.getString

@Composable
internal actual fun rememberBackupFiles(): BackupFiles {
    val resolver = LocalContext.current.contentResolver
    val choose = rememberUriPicker(ActivityResultContracts.OpenDocument())
    val create = rememberUriPicker(ActivityResultContracts.CreateDocument("application/json"))
    return remember(resolver, choose, create) {
        object : BackupFiles {
            override suspend fun <T : Any> open(read: suspend (Source) -> T): T? {
                val uri = choose(arrayOf("application/json", "text/plain", "application/octet-stream")) ?: return null
                val unreadable = getString(Res.string.backup_error_unreadable)
                return withContext(Dispatchers.IO) { requireNotNull(resolver.openInputStream(uri)) { unreadable }.source().use { read(it) } }
            }

            override suspend fun save(name: String, write: suspend (BufferedSink) -> Unit): Boolean {
                // Written in full before the picker opens, so an export that fails cannot leave a broken file behind.
                val complete = BackupFile()
                withContext(Dispatchers.IO) { complete.sink().buffer().use { write(it) } }
                val uri = create(name) ?: return false
                val unwritable = getString(Res.string.backup_error_unwritable)
                withContext(Dispatchers.IO) {
                    requireNotNull(resolver.openOutputStream(uri, "wt")) { unwritable }.sink().buffer().use { output ->
                        complete.source().use(output::writeAll)
                    }
                }
                return true
            }
        }
    }
}
