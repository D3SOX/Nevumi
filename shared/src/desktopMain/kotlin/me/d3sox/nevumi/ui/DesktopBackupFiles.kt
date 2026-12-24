package me.d3sox.nevumi.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.backup_export
import me.d3sox.nevumi.resources.backup_file_type
import me.d3sox.nevumi.resources.backup_restore
import okio.BufferedSink
import okio.Source
import okio.source
import org.jetbrains.compose.resources.getString

@Composable
internal actual fun rememberBackupFiles(): BackupFiles = remember { DesktopBackupFiles() }

class DesktopBackupFiles(address: String? = null) : BackupFiles {
    private val chooser = desktopFileChooser(address)
    private suspend fun types() = FileTypes(getString(Res.string.backup_file_type), "json")

    override suspend fun <T : Any> open(read: suspend (Source) -> T): T? =
        chooser.choose(getString(Res.string.backup_restore), types = types())?.let { file ->
            withContext(Dispatchers.IO) { file.source().use { read(it) } }
        }

    override suspend fun save(name: String, write: suspend (BufferedSink) -> Unit): Boolean =
        chooser.save(getString(Res.string.backup_export), types(), name, write)
}
